use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
#[cfg(windows)]
use std::path::Path;
use interprocess::{local_socket::{prelude::*, ConnectOptions, GenericFilePath}, ConnectWaitMode};
use std::time::Duration;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;

use crate::logger::Logger;
use crate::proxy::Players;

fn send_control(request: serde_json::Value) -> Result<serde_json::Value, String> {
    #[cfg(windows)]
    let name = Path::new(r"\\.\pipe\nekogate-control").to_fs_name::<GenericFilePath>()
        .map_err(|e| format!("invalid NekoGate IPC pipe name: {e}"))?;
    #[cfg(unix)]
    let socket_path = std::env::current_dir().map_err(|e| format!("cannot resolve NekoGate IPC working directory: {e}"))?.join("plugins").join("NekoGate").join("nekogate-control.sock");
    #[cfg(unix)]
    let name = socket_path.to_fs_name::<GenericFilePath>()
        .map_err(|e| format!("invalid NekoGate IPC socket path: {e}"))?;

    const CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
    const IO_TIMEOUT: Duration = Duration::from_secs(5);
    let mut stream = ConnectOptions::new()
        .name(name)
        .wait_mode(ConnectWaitMode::Timeout(CONNECT_TIMEOUT))
        .connect_sync()
        .map_err(|e| format!("cannot connect to NekoGate IPC endpoint within 3s: {e}"))?;
    // Windows named pipes do not implement socket-style read/write timeouts.
    // The Java IPC server enforces a five-second request deadline and closes
    // the pipe on expiry, which releases a blocked read without this option.
    #[cfg(not(windows))]
    stream.set_recv_timeout(Some(IO_TIMEOUT))
        .map_err(|e| format!("configure NekoGate IPC read timeout failed: {e}"))?;
    #[cfg(not(windows))]
    stream.set_send_timeout(Some(IO_TIMEOUT))
        .map_err(|e| format!("configure NekoGate IPC write timeout failed: {e}"))?;
    serde_json::to_writer(&mut stream, &request)
        .map_err(|e| format!("encode request failed: {e}"))?;
    stream.write_all(b"\n").map_err(|e| format!("send request failed: {e}"))?;

    let mut response = String::new();
    BufReader::new(stream).take(65_537).read_line(&mut response)
        .map_err(|e| format!("read NekoGate IPC response failed (5s timeout): {e}"))?;
    if response.len() > 65_536 {
        return Err("NekoGate IPC response exceeds 65536 bytes".to_string());
    }
    if response.trim().is_empty() {
        return Err("NekoGate IPC returned an empty response".to_string());
    }
    serde_json::from_str(&response).map_err(|e| format!("invalid NekoGate IPC response: {e}"))
}

fn execute(action: &str, fields: serde_json::Value, logger: &Logger) -> String {
    let mut request = serde_json::Map::new();
    request.insert("action".to_string(), serde_json::Value::String(action.to_string()));
    request.insert("protocolVersion".to_string(), serde_json::Value::from(1));
    if let Some(values) = fields.as_object() {
        request.extend(values.clone());
    }
    match send_control(serde_json::Value::Object(request)) {
        Ok(response) => {
            let ok = response.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
            let message = response.get("message").and_then(|v| v.as_str()).unwrap_or("operation completed");
            if ok {
                logger.info(&format!("[Console] {action}: {message}"));
                if action == "consoleHelp" && message.is_empty() {
                    return String::new();
                }
                if action == "list" {
                    if let Some(players) = response.get("players").and_then(|v| v.as_array()) {
                        let names = players.iter().filter_map(|v| v.as_str()).collect::<Vec<_>>();
                        return if names.is_empty() { "[Players] 当前没有在线玩家".to_string() }
                            else { format!("[Players] {}: {}", names.len(), names.join(", ")) };
                    }
                }
                if action == "banlist" {
                    if let Some(bans) = response.get("bans").and_then(|v| v.as_array()) {
                        if bans.is_empty() { return "[Ban] 封禁名单为空".to_string(); }
                        let lines = bans.iter().map(|entry| {
                            let name = entry.get("player").and_then(|v| v.as_str()).unwrap_or("unknown");
                            let reason = entry.get("reason").and_then(|v| v.as_str()).unwrap_or("");
                            format!("{name} — {reason}")
                        }).collect::<Vec<_>>();
                        return format!("[Ban] {} 条记录:\n{}", lines.len(), lines.join("\n"));
                    }
                }
                format!("[OK] {message}")
            } else {
                format!("[ERR] {message}")
            }
        }
        Err(error) => {
            logger.error(&format!("[Console] {action}: {error}"));
            format!("[ERR] {error}")
        }
    }
}

/// 处理一条控制台命令，返回 (响应, 是否应该退出)
fn handle_cmd(cmd: &str, _players: &Players, logger: &Logger) -> (String, bool) {
    let cmd = cmd.trim();
    if cmd.is_empty() {
        return (String::new(), false);
    }

    let (name, rest) = cmd.split_once(' ').unwrap_or((cmd, ""));
    let rest = rest.trim();
    let response = match name.to_ascii_lowercase().as_str() {
        "say" if !rest.is_empty() => execute("say", serde_json::json!({ "message": rest }), logger),
        "tell" | "msg" | "w" => {
            let mut parts = rest.splitn(2, ' ');
            match (parts.next(), parts.next()) {
                (Some(player), Some(message)) if !player.is_empty() && !message.trim().is_empty() =>
                    execute("tell", serde_json::json!({ "player": player, "message": message.trim() }), logger),
                _ => "[ERR] 用法: tell <player> <message>".to_string(),
            }
        }
        "kick" | "ban" => {
            let mut parts = rest.splitn(2, ' ');
            match parts.next() {
                Some(player) if !player.is_empty() => {
                    let reason = parts.next().unwrap_or("由管理员操作").trim();
                    execute(&name.to_ascii_lowercase(), serde_json::json!({ "player": player, "reason": reason }), logger)
                }
                _ => format!("[ERR] 用法: {name} <player> [reason]"),
            }
        }
        "op" | "deop" => {
            if rest.is_empty() {
                format!("[ERR] 用法: {name} <player|uuid>")
            } else {
                execute(&name.to_ascii_lowercase(), serde_json::json!({ "player": rest }), logger)
            }
        }
        "unban" => {
            if rest.is_empty() { "[ERR] 用法: unban <player|uuid>".to_string() }
            else { execute("unban", serde_json::json!({ "player": rest }), logger) }
        }
        "banlist" => execute("banlist", serde_json::json!({}), logger),
        "list" => execute("list", serde_json::json!({}), logger),
        "help" => {
            let builtins = "[Commands] say <msg> | tell <player> <msg> | kick <player> [reason] | ban <player> [reason] | op <player|uuid> | deop <player|uuid> | unban <player|uuid> | banlist | list | quit";
            let extensions = execute("consoleHelp", serde_json::json!({}), logger);
            if extensions.is_empty() || extensions == "[ERR] unknown action: consoleHelp" {
                builtins.to_string()
            } else {
                format!("{builtins}\\n[Extension commands]\\n{extensions}")
            }
        },
        "quit" | "exit" => {
            let stop = crate::util::pick_text(&logger.texts().stop_msgs);
            logger.info(&stop);
            return (stop, true);
        }
        _ => execute("consoleCommand", serde_json::json!({ "input": cmd }), logger),
    };
    (response, false)
}

const MAX_TCP_CONSOLE_CLIENTS: usize = 8;
const MAX_CONSOLE_LINE_BYTES: usize = 4096;

fn constant_time_token_eq(expected: &[u8], provided: &[u8]) -> bool {
    if expected.len() != provided.len() {
        return false;
    }
    let mut difference = 0u8;
    for (left, right) in expected.iter().zip(provided.iter()) {
        difference |= left ^ right;
    }
    difference == 0
}

fn read_limited_line<R: BufRead>(reader: &mut R, output: &mut String, limit: usize) -> io::Result<usize> {
    let mut bytes = Vec::with_capacity(128);
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            break;
        }
        let count = available.iter().position(|byte| *byte == b'\n')
            .map(|index| index + 1)
            .unwrap_or(available.len());
        if bytes.len() + count > limit {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "console line exceeds size limit"));
        }
        let has_newline = available[count - 1] == b'\n';
        bytes.extend_from_slice(&available[..count]);
        reader.consume(count);
        if has_newline {
            break;
        }
    }
    if bytes.is_empty() {
        output.clear();
        return Ok(0);
    }
    if bytes.last() == Some(&b'\n') { bytes.pop(); }
    if bytes.last() == Some(&b'\r') { bytes.pop(); }
    *output = String::from_utf8(bytes)
        .map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))?;
    Ok(output.len())
}

struct TcpClientGuard(Arc<AtomicUsize>);
impl Drop for TcpClientGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn serve_tcp_console(
    mut stream: TcpStream,
    token: Arc<Vec<u8>>,
    players: Players,
    logger: Arc<Logger>,
    running: Arc<AtomicBool>,
) {
    if stream.set_read_timeout(Some(Duration::from_secs(10))).is_err()
        || stream.set_write_timeout(Some(Duration::from_secs(10))).is_err() {
        return;
    }
    if stream.write_all(b"NekoGate Rust Console - authentication required\nSend token as the first line:\n> ").is_err()
        || stream.flush().is_err() {
        return;
    }

    let reader_stream = match stream.try_clone() {
        Ok(reader) => reader,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_stream);
    let mut line = String::new();
    match read_limited_line(&mut reader, &mut line, MAX_CONSOLE_LINE_BYTES) {
        Ok(0) => return,
        Ok(_) if constant_time_token_eq(token.as_slice(), line.as_bytes()) => {}
        _ => {
            let _ = stream.write_all(b"[ERR] authentication failed\n");
            let _ = stream.flush();
            return;
        }
    }

    if stream.set_read_timeout(Some(Duration::from_secs(300))).is_err() {
        return;
    }
    if stream.write_all(b"[OK] authenticated\n> ").is_err() || stream.flush().is_err() {
        return;
    }

    loop {
        line.clear();
        match read_limited_line(&mut reader, &mut line, MAX_CONSOLE_LINE_BYTES) {
            Ok(0) => break,
            Ok(_) => {}
            Err(error) => {
                let _ = writeln!(stream, "[ERR] invalid command line: {error}");
                break;
            }
        }
        let (response, quit) = handle_cmd(&line, &players, &logger);
        if !response.is_empty() && writeln!(stream, "{response}").is_err() {
            break;
        }
        if quit {
            let _ = stream.write_all(b"bye\n");
            let _ = stream.flush();
            running.store(false, Ordering::SeqCst);
            break;
        }
        if stream.write_all(b"> ").is_err() || stream.flush().is_err() {
            break;
        }
    }
}

/// TCP 控制台只绑定回环地址，并要求显式配置至少 32 字节的共享令牌。
/// 未配置令牌时仅禁用 TCP 管理入口；stdin 控制台仍可正常使用。
pub fn start_tcp_console(players: Players, logger: Arc<Logger>, running: Arc<AtomicBool>) {
    let token = match std::env::var("NEKOGATE_CONSOLE_TOKEN") {
        Ok(value) if value.as_bytes().len() >= 32 => Arc::new(value.into_bytes()),
        _ => {
            logger.warn("[Console] 未设置有效的 NEKOGATE_CONSOLE_TOKEN（至少 32 字节），TCP 管理端口 25625 已禁用；stdin 控制台仍可用");
            return;
        }
    };

    let logger_tcp = logger.clone();
    std::thread::spawn(move || {
        let listener = match TcpListener::bind("127.0.0.1:25625") {
            Ok(listener) => listener,
            Err(error) => {
                logger_tcp.error(&format!("[Console] 绑定 127.0.0.1:25625 失败: {error}"));
                return;
            }
        };
        if let Err(error) = listener.set_nonblocking(true) {
            logger_tcp.error(&format!("[Console] 无法启用非阻塞 accept: {error}"));
            return;
        }
        logger_tcp.info("[Console] 已启用令牌认证，仅监听 127.0.0.1:25625");
        let active_clients = Arc::new(AtomicUsize::new(0));

        while running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((stream, _)) => {
                    let active = active_clients.fetch_add(1, Ordering::AcqRel);
                    if active >= MAX_TCP_CONSOLE_CLIENTS {
                        active_clients.fetch_sub(1, Ordering::AcqRel);
                        drop(stream);
                        logger_tcp.warn("[Console] TCP 管理连接数已达上限，拒绝新连接");
                        continue;
                    }
                    let guard = active_clients.clone();
                    let token = token.clone();
                    let players = players.clone();
                    let log = logger.clone();
                    let running = running.clone();
                    std::thread::spawn(move || {
                        let _guard = TcpClientGuard(guard);
                        serve_tcp_console(stream, token, players, log, running);
                    });
                }
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(50));
                }
                Err(error) => {
                    logger_tcp.error(&format!("[Console] accept 失败: {error}"));
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    });
}

#[cfg(test)]
mod console_security_tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn console_token_comparison_requires_exact_match() {
        assert!(constant_time_token_eq(b"0123456789abcdef0123456789abcdef", b"0123456789abcdef0123456789abcdef"));
        assert!(!constant_time_token_eq(b"0123456789abcdef0123456789abcdef", b"0123456789abcdef0123456789abcdeg"));
        assert!(!constant_time_token_eq(b"secret", b"secret-longer"));
    }

    #[test]
    fn console_line_reader_enforces_limit_and_strips_newline() {
        let mut reader = Cursor::new(b"help\r\n".to_vec());
        let mut line = String::new();
        assert_eq!(read_limited_line(&mut reader, &mut line, 16).unwrap(), 4);
        assert_eq!(line, "help");

        let mut reader = Cursor::new(b"123456789".to_vec());
        assert!(read_limited_line(&mut reader, &mut line, 8).is_err());
    }
}

/// stdin 交互式控制台（跑程序的终端里直接敲）
pub fn start_stdin_console(players: Players, logger: Arc<Logger>, running: Arc<AtomicBool>) {
    std::thread::spawn(move || {
        let stdin = std::io::stdin();
        let mut input = stdin.lock();
        let mut line = String::new();
        while running.load(Ordering::SeqCst) {
            line.clear();
            match input.read_line(&mut line) {
                Ok(0) | Err(_) => break,
                Ok(_) => {
                    let (response, quit) = handle_cmd(&line, &players, &logger);
                    if !response.is_empty() {
                        println!("{response}");
                    }
                    if quit {
                        running.store(false, Ordering::SeqCst);
                        break;
                    }
                }
            }
        }
    });
}
