use std::io::{BufRead, BufReader};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::logger::Logger;
use crate::util::{level_from_str, LVL_ERROR, LVL_INFO, LVL_WARNING};

const VIAPROXY_STARTUP_TIMEOUT: Duration = Duration::from_secs(30);
const VIAPROXY_CONNECT_TIMEOUT: Duration = Duration::from_millis(200);
const VIAPROXY_POLL_INTERVAL: Duration = Duration::from_millis(100);

/// 启动 ViaProxy 子进程
pub fn start_viaproxy(
    jar_path: &str,
    bind_addr: &str,
    target_host: &str,
    target_port: u16,
    working_dir: &Path,
    logger: Arc<Logger>,
) -> std::io::Result<Child> {
    let target_addr = format!("{}:{}", target_host, target_port);
    let bind_addresses: Vec<_> = bind_addr.to_socket_addrs()?.collect();
    if bind_addresses.is_empty() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("无法解析 ViaProxy 监听地址: {}", bind_addr),
        ));
    }

    // 避免把其他进程已经占用的端口误判为 ViaProxy 已就绪。
    if bind_addresses
        .iter()
        .any(|addr| TcpStream::connect_timeout(addr, VIAPROXY_CONNECT_TIMEOUT).is_ok())
    {
        return Err(std::io::Error::new(
            std::io::ErrorKind::AddrInUse,
            format!("ViaProxy 监听地址 {} 已有服务在监听", bind_addr),
        ));
    }

    logger.info(&format!(
        "[ViaProxy] 正在启动: java -jar {} cli --bind-address {} --target-address {}",
        jar_path, bind_addr, target_addr
    ));

    let mut child = Command::new("java")
        .current_dir(working_dir)
        // Keep ViaProxy from inheriting the parent terminal: its interactive
        // command handler otherwise races the Rust stdin console for input.
        .stdin(Stdio::null())
        .arg("-jar")
        .arg(jar_path)
        .arg("cli")
        .arg("--bind-address")
        .arg(bind_addr)
        .arg("--target-address")
        .arg(&target_addr)
        .arg("--auth-method")
        .arg("NONE")
        .arg("--proxy-online-mode")
        .arg("false")
        .arg("--ignore-protocol-translation-errors")
        .arg("true")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()?;

    // 将 ViaProxy 的输出实时转发到主程序日志，避免丢失启动错误。
    let stdout = match child.stdout.take() {
        Some(stdout) => stdout,
        None => {
            let _ = child.kill();
            let _ = child.wait();
            return Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "ViaProxy stdout pipe was not captured",
            ).into());
        }
    };
    let stdout_logger = logger.clone();
    let stdout_thread = thread::spawn(move || {
        for line in BufReader::new(stdout).lines() {
            match line {
                Ok(line) if !line.is_empty() => {
                    publish_viaproxy_line(&stdout_logger, &line, false);
                }
                Ok(_) => {}
                Err(error) => {
                    stdout_logger.warn(&format!("[ViaProxy] 读取标准输出失败: {}", error));
                    break;
                }
            }
        }
    });

    let stderr = match child.stderr.take() {
        Some(stderr) => stderr,
        None => {
            let _ = child.kill();
            let _ = child.wait();
            let _ = stdout_thread.join();
            return Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "ViaProxy stderr pipe was not captured",
            ).into());
        }
    };
    let stderr_logger = logger.clone();
    let stderr_thread = thread::spawn(move || {
        for line in BufReader::new(stderr).lines() {
            match line {
                Ok(line) if !line.is_empty() => {
                    publish_viaproxy_line(&stderr_logger, &line, true);
                }
                Ok(_) => {}
                Err(error) => {
                    stderr_logger.warn(&format!("[ViaProxy] 读取错误输出失败: {}", error));
                    break;
                }
            }
        }
    });

    // 只有在目标监听端口确实可连接、且子进程仍存活时才报告就绪。
    let startup_deadline = Instant::now() + VIAPROXY_STARTUP_TIMEOUT;
    loop {
        let listener_ready = bind_addresses
            .iter()
            .any(|addr| TcpStream::connect_timeout(addr, VIAPROXY_CONNECT_TIMEOUT).is_ok());

        if listener_ready {
            if let Some(status) = child.try_wait()? {
                let _ = stdout_thread.join();
                let _ = stderr_thread.join();
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    format!("ViaProxy 在监听端口就绪前退出，状态: {:?}", status),
                ));
            }

            logger.info(&format!("[ViaProxy] 已开始监听 {}，启动就绪", bind_addr));
            return Ok(child);
        }

        if let Some(status) = child.try_wait()? {
            // 子进程已退出，等待输出读取线程排空管道，确保错误信息写入日志。
            let _ = stdout_thread.join();
            let _ = stderr_thread.join();
            return Err(std::io::Error::new(
                std::io::ErrorKind::Other,
                format!("ViaProxy 在监听端口就绪前退出，状态: {:?}", status),
            ));
        }

        if Instant::now() >= startup_deadline {
            logger.error(&format!(
                "[ViaProxy] 等待监听地址 {} 超时（{} 秒），正在终止子进程",
                bind_addr,
                VIAPROXY_STARTUP_TIMEOUT.as_secs()
            ));
            let _ = child.kill();
            let _ = child.wait();
            let _ = stdout_thread.join();
            let _ = stderr_thread.join();
            return Err(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                format!(
                    "ViaProxy 在 {} 秒内未能监听 {}",
                    VIAPROXY_STARTUP_TIMEOUT.as_secs(),
                    bind_addr
                ),
            ));
        }

        thread::sleep(VIAPROXY_POLL_INTERVAL);
    }
}

/// 优雅停止 ViaProxy
pub fn stop_viaproxy(mut child: Child, logger: Arc<Logger>) {
    logger.info("[ViaProxy] 正在关闭...");
    let _ = child.kill();
    let _ = child.wait();
    logger.info("[ViaProxy] 已关闭");
}


/// Parse ViaProxy/Netty's console envelope and send a normalized record to Logger.
fn publish_viaproxy_line(logger: &Logger, raw: &str, from_stderr: bool) {
    let (level, source, thread_name, message) = parse_viaproxy_line(raw, from_stderr);
    logger.external(level, &source, &thread_name, &message);
}

fn parse_viaproxy_line(raw: &str, from_stderr: bool) -> (u8, String, String, String) {
    // ViaProxy may colorize its console output before writing to the pipe.
    // Strip ANSI control sequences first, otherwise the leading ESC byte
    // prevents the timestamp envelope from being recognized.
    let clean_line = strip_ansi_sequences(raw);
    let mut line = clean_line.trim_end();
    let mut level = if from_stderr { LVL_WARNING } else { LVL_INFO };
    let mut thread_name = if from_stderr { "STDERR" } else { "STDOUT" }.to_string();

    // ViaProxy commonly emits: [time] [thread/LEVEL] (LoggerPrintStream) ...
    if let Some(rest) = line.strip_prefix('[') {
        if let Some((_, after_time)) = rest.split_once("] [") {
            if let Some((header, after_header)) = after_time.split_once(']') {
                if let Some((thread, level_name)) = header.rsplit_once('/') {
                    level = level_from_str(level_name);
                    thread_name = normalize_thread_name(thread);
                    line = after_header.trim_start();
                }
            }
        }
    }

    if let Some(rest) = line.strip_prefix("(LoggerPrintStream) ") {
        line = rest;
        if let Some(rest) = line.strip_prefix("[STDOUT]: ") {
            line = rest;
        } else if let Some(rest) = line.strip_prefix("[STDERR]: ") {
            line = rest;
        }
    } else if let Some(rest) = line.strip_prefix("(ViaProxy) ") {
        line = rest;
    }

    // Netty may write warnings and stack traces directly to stderr.
    if from_stderr && level == LVL_WARNING {
        let upper = line.to_ascii_uppercase();
        if upper.contains("ERROR") || upper.contains("EXCEPTION") || upper.starts_with("CAUSED BY:") {
            level = LVL_ERROR;
        } else if upper.contains("WARNING") || upper.contains("WARN") {
            level = LVL_WARNING;
        }
    }

    let (source, message) = split_child_source(line);
    (level, source.to_string(), thread_name, message.to_string())
}

/// Remove ANSI CSI/OSC escape sequences while preserving UTF-8 text.
fn strip_ansi_sequences(input: &str) -> String {
    let mut output = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();

    while let Some(ch) = chars.next() {
        if ch != '\u{1b}' {
            output.push(ch);
            continue;
        }

        match chars.next() {
            Some('[') => {
                // CSI: consume parameters/intermediates through the final byte.
                for sequence_char in chars.by_ref() {
                    if ('@'..='~').contains(&sequence_char) {
                        break;
                    }
                }
            }
            Some(']') => {
                // OSC: terminate on BEL or ST (ESC \\).
                while let Some(sequence_char) = chars.next() {
                    if sequence_char == '\u{7}' {
                        break;
                    }
                    if sequence_char == '\u{1b}' {
                        if chars.peek() == Some(&'\\') {
                            chars.next();
                        }
                        break;
                    }
                }
            }
            Some(_) | None => {
                // Single-character escape sequence; the introducer is consumed.
            }
        }
    }

    output
}

fn normalize_thread_name(thread: &str) -> String {
    if let Some(index) = thread.strip_prefix("Netty NIO Server Child IO #") {
        return format!("Netty-Srv-Child#{index}");
    }
    if let Some(index) = thread.strip_prefix("Netty NIO Client IO #") {
        return format!("Netty-Client-IO#{index}");
    }
    if let Some(index) = thread.strip_prefix("ForkJoinPool.commonPool-worker-") {
        return format!("ForkJoin-Worker#{index}");
    }
    if thread.chars().count() > 20 {
        let shortened: String = thread.chars().take(17).collect();
        return format!("{shortened}...");
    }
    thread.to_string()
}

fn split_child_source(message: &str) -> (&str, &str) {
    const SOURCES: &[(&str, &str)] = &[
        // Match legacy embedded command output before the generic NekoGate prefix.
        ("[NekoGate][CommandsAPI] ", "CommandAPI"),
        ("[NekoGate]", "NekoGate"),
        ("[Login-Hall] ", "Login-Hall"),
        ("[Login] ", "Login"),
        ("[NameTag] ", "NameTag"),
        ("[MusicPlay] ", "MusicPlay"),
        // Match the more specific integrated command prefixes before the generic
        // PlayerKernel prefix. `[PlayerKernel][Commands]` also covers the
        // `[PlayerKernel][Commands][DEBUG]` form, keeping the `[DEBUG]` marker in
        // the message body.
        ("[PlayerKernel][Commands]", "PlayerKernel"),
        ("[PlayerKernel] ", "PlayerKernel"),
        // Keep classifying output from the earlier standalone runtime.
        ("[ViaProxy-CommandAPI] ", "CommandAPI"),
    ];
    for (prefix, source) in SOURCES {
        if let Some(rest) = message.strip_prefix(prefix) {
            return (source, rest.trim_start());
        }
    }
    ("ViaProxy", message)
}


#[cfg(test)]
mod console_log_tests {
    use super::{
        normalize_thread_name, parse_viaproxy_line, split_child_source, strip_ansi_sequences,
    };
    use crate::util::{LVL_INFO, LVL_WARNING};

    #[test]
    fn parses_viaproxy_loggerprintstream_envelope() {
        let (level, source, thread, message) = parse_viaproxy_line(
            "[16:48:20] [Netty NIO Server Child IO #1/INFO] (LoggerPrintStream) [STDOUT]: [NekoGate] Enabled extension",
            false,
        );
        assert_eq!(level, LVL_INFO);
        assert_eq!(source, "NekoGate");
        assert_eq!(thread, "Netty-Srv-Child#1");
        assert_eq!(message, "Enabled extension");
    }

    #[test]
    fn parses_colorized_plugin_log_envelopes_and_extracts_plugin_source() {
        let raw = "\u{1b}[32m[17:57:36] [main/INFO] (LoggerPrintStream) [STDOUT]: [MusicPlay] Enabled.\u{1b}[0m";
        let (level, source, thread, message) = parse_viaproxy_line(raw, false);
        assert_eq!(level, LVL_INFO);
        assert_eq!(source, "MusicPlay");
        assert_eq!(thread, "main");
        assert_eq!(message, "Enabled.");
    }

    #[test]
    fn strips_ansi_csi_and_osc_sequences_without_corrupting_utf8() {
        let input = "\u{1b}[32m喵\u{1b}[0m \u{1b}]0;title\u{7}OK";
        assert_eq!(strip_ansi_sequences(input), "喵 OK");
    }

    #[test]
    fn parses_stderr_warning_without_marking_it_as_error() {
        let (level, source, thread, message) = parse_viaproxy_line(
            "WARNING: Please consider reporting this to the maintainers",
            true,
        );
        assert_eq!(level, LVL_WARNING);
        assert_eq!(source, "ViaProxy");
        assert_eq!(thread, "STDERR");
        assert!(message.starts_with("WARNING:"));
    }

    #[test]
    fn shortens_long_netty_thread_names_for_aligned_columns() {
        assert_eq!(normalize_thread_name("Netty NIO Client IO #0"), "Netty-Client-IO#0");
    }

    #[test]
    fn classifies_integrated_playerkernel_command_logs() {
        assert_eq!(
            split_child_source("[PlayerKernel][Commands] Could not inject command tree: boom"),
            ("PlayerKernel", "Could not inject command tree: boom"),
        );
        assert_eq!(
            split_child_source("[PlayerKernel][Commands][DEBUG] packet trace"),
            ("PlayerKernel", "[DEBUG] packet trace"),
        );
        assert_eq!(
            split_child_source("[PlayerKernel] enabled"),
            ("PlayerKernel", "enabled"),
        );
    }

    #[test]
    fn keeps_legacy_commandapi_logs_classified() {
        assert_eq!(
            split_child_source("[ViaProxy-CommandAPI] legacy output"),
            ("CommandAPI", "legacy output"),
        );
        assert_eq!(
            split_child_source("[NekoGate][CommandsAPI] embedded output"),
            ("CommandAPI", "embedded output"),
        );
    }
}
