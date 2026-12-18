mod console;
mod lan;
mod logger;
mod mc;
mod proxy;
mod protocol;
mod traffic;
mod util;
mod viaproxy;

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicBool, Ordering};

use logger::Logger;
use proxy::Players;

const DEFAULT_LISTEN: &str = "0.0.0.0:25565";
const DEFAULT_MOTD: &str = "NekoProxy Minecraft Gateway";

const BANNER: &str = r#"
███    ██ ███████ ██   ██  ██████          ███    ███ ██     ██ ███    ██ ██   ██
████   ██ ██      ██  ██  ██    ██         ████  ████ ██     ██ ████   ██ ██  ██
██ ██  ██ ██      █████   ██    ██ ██████  ██ ████ ██ ██     ██ ██ ██  ██ █████
██  ██ ██ █████   ██ ██   ██    ██ ██████  ██  ██  ██ ██     ██ ██  ██ ██ ██ ██
██   ████ ██      ██  ██  ██    ██         ██      ██ ██     ██ ██   ████ ██  ██
██    ███ ███████ ██   ██  ██████          ██      ██ ███████ ██ ██    ███ ██   ██


NekoProxy  ·  powered by Rust + ViaProxy
  时 光 墟  ·  M C  透 传  代 理
"#;

struct Args {
    listen: String,
    game_listen: Option<String>,
    target: Option<String>,
    motd: String,
    lan_ip: Option<String>,
    no_broadcast: bool,
    log_level: String,
    viaproxy_port: u16,
    force_transfer: bool,
}

fn parse_args() -> Args {
    let args: Vec<String> = std::env::args().collect();
    let mut a = Args {
        listen: DEFAULT_LISTEN.to_string(),
        // Login-Hall /ng start transfers clients to the dedicated game entry.
        // Keep it enabled by default so a normal NekoProxy launch cannot hand
        // clients an address where no listener exists.
        game_listen: Some("0.0.0.0:25566".to_string()),
        target: None,
        motd: DEFAULT_MOTD.to_string(),
        lan_ip: None,
        no_broadcast: false,
        log_level: "INFO".to_string(),
        viaproxy_port: 25568, // ViaProxy 默认监听端口
        force_transfer: true,
    };

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--listen" if i + 1 < args.len() => { a.listen = args[i + 1].clone(); i += 2; }
            "--game-listen" if i + 1 < args.len() => { a.game_listen = Some(args[i + 1].clone()); i += 2; }
            "--no-game-listen" => { a.game_listen = None; i += 1; }
            "--target" if i + 1 < args.len() => { a.target = Some(args[i + 1].clone()); i += 2; }
            "--motd" if i + 1 < args.len() => { a.motd = args[i + 1].clone(); i += 2; }
            "--lan-ip" if i + 1 < args.len() => { a.lan_ip = Some(args[i + 1].clone()); i += 2; }
            "--no-broadcast" => { a.no_broadcast = true; i += 1; }
            "--log-level" if i + 1 < args.len() => { a.log_level = args[i + 1].clone(); i += 2; }
            "--viaproxy-port" if i + 1 < args.len() => { a.viaproxy_port = args[i + 1].parse().unwrap_or(25568); i += 2; }
            "--force-transfer" if i + 1 < args.len() && matches!(args[i + 1].to_ascii_lowercase().as_str(), "true" | "false") => {
                a.force_transfer = args[i + 1].eq_ignore_ascii_case("true");
                i += 2;
            }
            "--force-transfer" => { a.force_transfer = true; i += 1; }
            "--no-force-transfer" => { a.force_transfer = false; i += 1; }
            arg if !arg.starts_with("--") => { a.target = Some(arg.to_string()); i += 1; }
            _ => i += 1,
        }
    }
    a
}

fn has_runtime_layout(directory: &Path) -> bool {
    let scripts = directory.join("scripts");
    (scripts.join("build-viaproxy-plugin.ps1").is_file()
        || scripts.join("build-viaproxy-plugin.sh").is_file())
        && directory.join("viaproxy-plugin").join("build.gradle").is_file()
}

fn resolve_runtime_directory() -> PathBuf {
    let current = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
    if let Ok(executable) = std::env::current_exe() {
        if let Some(executable_directory) = executable.parent() {
            // Handles both packaged layouts and Cargo's target/<profile> layout.
            for candidate in executable_directory.ancestors().take(5) {
                if has_runtime_layout(candidate) {
                    return candidate.to_path_buf();
                }
            }
        }
    }
    current
}

fn is_unspecified_target_host(host: &str) -> bool {
    matches!(
        host.trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_ascii_lowercase()
            .as_str(),
        "0.0.0.0" | "::"
    )
}

fn main() {
    let a = parse_args();
    let target = match a.target.as_deref() {
        Some(target) if !target.trim().is_empty() => target,
        _ => {
            eprintln!("[NekoProxy] 必须显式指定后端地址：--target <host:port>。为避免默认回连自身，不再设置隐式后端。");
            return;
        }
    };

    // A wildcard address is valid for binding/listening, but never as an
    // outbound backend destination. It commonly causes Connection refused
    // when the player follows a Login-Hall /ng start transfer.
    if target.starts_with("0.0.0.0:") || target == "0.0.0.0"
        || target.starts_with("[::]:") || target == "[::]" || target == "::" {
        eprintln!("[NekoProxy] --target 是后端连接地址，不能使用 0.0.0.0 或 :: 通配监听地址。请填写真实后端地址，例如 127.0.0.1:25565；游戏转移入口由 --game-listen 监听。");
        return;
    }

    let runtime_dir = resolve_runtime_directory();
    if let Err(error) = std::env::set_current_dir(&runtime_dir) {
        eprintln!("[NekoProxy] 无法切换到运行目录 {}: {}", runtime_dir.display(), error);
        return;
    }
    // Normalize the process working directory once so Rust paths, Java/ViaProxy,
    // Gradle scripts, plugin data, logs, and Unix IPC all resolve from one root.
    let cwd = runtime_dir.clone();
    // Keep the runtime path available for updater and ViaProxy process paths.
    let base_dir = cwd.clone();

    // Cargo places the executable under target/<profile>, but runtime assets
    // live in the project working directory. Prefer the working directory
    // when it contains the data files, then fall back to the executable dir.
    let data_candidates = [cwd.join("data"), base_dir.join("data")];
    let data_dir = data_candidates
        .iter()
        .find(|path| path.join("faces.json").is_file() || path.join("texts.json").is_file())
        .cloned()
        .unwrap_or_else(|| cwd.join("data"));
    let log_file = cwd.join("Log").join("proxy.log");

    let logger = match Logger::new(
        &data_dir,
        &log_file,
        util::level_from_str(&a.log_level),
    ) {
        Ok(logger) => Arc::new(logger),
        Err(error) => {
            eprintln!("无法启动异步日志线程: {}", error);
            return;
        }
    };

    println!("{}", BANNER.trim_end_matches('\n'));
    println!("            {}", util::pick_text(&logger.texts().banner_tails));
    println!();

    let (l_host, l_port) = util::split_host_port(&a.listen, 25565);
    let (t_host, t_port) = util::split_host_port(target, 25565);
    if is_unspecified_target_host(&t_host) {
        eprintln!(
            "[NekoProxy] 无效的后端目标地址 {}：0.0.0.0 / :: 是监听用通配地址，不能作为 --target。请填写后端可连接的 IP 或域名。",
            target
        );
        return;
    }

    logger.info(&format!(
        "{} 时间={} Rust={} 日志级别={}",
        util::pick_text(&logger.texts().start_msgs),
        util::now_str(),
        env!("CARGO_PKG_VERSION"),
        util::level_name(util::level_from_str(&a.log_level))
    ));
    logger.info(&format!("日志文件 {}", log_file.display()));
    logger.info(&format!("强制转服 Intent 3 → 2: {}", if a.force_transfer { "开启" } else { "关闭" }));
    logger.info(&format!("数据目录 {}", data_dir.display()));
    if let Some(game_listen) = &a.game_listen {
        logger.info(&format!("大厅入口监听 {}:{}；可选游戏入口监听 {} -> 正式服 {}:{}", l_host, l_port, game_listen, t_host, t_port));
    } else {
        logger.info(&format!("监听 {}:{} -> 正式服 {}:{}（Login-Hall 双入口未启用）", l_host, l_port, t_host, t_port));
    }

    if !a.no_broadcast {
        logger.info(&format!(
            "UDP 广播开启 MOTD=\"{}\" 网卡={}",
            a.motd,
            a.lan_ip.clone().unwrap_or_else(|| "未指定".into())
        ));
        if a.lan_ip.is_none() {
            logger.warn(&util::pick_text(&logger.texts().no_lan_ip_warn));
        }
    } else {
        logger.info("UDP 广播关闭");
    }

    // ---------- 下载/更新官方 ViaProxy ----------
    let viaproxy_jar_target = runtime_dir.join("ViaProxy.jar");
    let updater_disabled = std::env::var("NEKOGATE_DISABLE_VIAPROXY_AUTO_UPDATE")
        .map(|value| value == "1")
        .unwrap_or(false);
    if !updater_disabled {
        let updater = runtime_dir.join("scripts").join(if cfg!(windows) {
            "update-viaproxy.ps1"
        } else {
            "update-viaproxy.py"
        });
        if !updater.is_file() {
            logger.warn(&format!(
                "[ViaProxy] 自动更新脚本不存在: {}，尝试使用已有 JAR",
                updater.display()
            ));
        } else {
            #[cfg(windows)]
            let update_result = std::process::Command::new("powershell")
                .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
                .arg(&updater)
                .arg(&viaproxy_jar_target)
                .current_dir(&runtime_dir)
                .status();
            #[cfg(not(windows))]
            let update_result = {
                let python = if std::process::Command::new("python3").arg("--version").output().is_ok() {
                    "python3"
                } else {
                    "python"
                };
                std::process::Command::new(python)
                    .arg(&updater)
                    .arg(&viaproxy_jar_target)
                    .current_dir(&runtime_dir)
                    .status()
            };

            match update_result {
                Ok(status) if status.success() => {
                    logger.info("[ViaProxy] 官方 Release 检查/更新完成");
                }
                Ok(status) => {
                    logger.warn(&format!(
                        "[ViaProxy] 官方更新检查失败（退出状态 {}），将尝试使用已有版本",
                        status
                    ));
                }
                Err(error) => {
                    logger.warn(&format!(
                        "[ViaProxy] 无法执行自动更新器: {}，将尝试使用已有版本",
                        error
                    ));
                }
            }
        }
    } else {
        logger.warn("[ViaProxy] 已通过 NEKOGATE_DISABLE_VIAPROXY_AUTO_UPDATE 禁用自动更新");
    }

    if !viaproxy_jar_target.is_file() {
        logger.error(&format!(
            "[ViaProxy] 运行时 JAR 不存在: {}。请检查网络、Python/PowerShell 和官方 Release 下载。",
            viaproxy_jar_target.display()
        ));
        return;
    }

    // ---------- 安装 ViaProxy 原生聊天注入插件 ----------
    let plugin_candidates = [
        cwd.join("viaproxy-plugin").join("build").join("libs").join("nekogate-viaproxy-plugin.jar"),
        base_dir.join("viaproxy-plugin").join("build").join("libs").join("nekogate-viaproxy-plugin.jar"),
    ];
    // Always run Gradle before launch. Gradle is incremental, and this prevents
    // an existing but stale plugin JAR from surviving after source updates.
    logger.info("[ViaProxy] 正在检查并构建聊天插件（Gradle 增量构建）...");
    // Inherit the console streams instead of buffering them. This keeps Gradle's
    // progress visible and, crucially, ensures startup failures are not hidden
    // when the asynchronous logger thread is stopped by an early return.
    #[cfg(windows)]
    let build_result = std::process::Command::new("powershell")
        .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "scripts/build-viaproxy-plugin.ps1"])
        .current_dir(&cwd)
        .status();
    #[cfg(not(windows))]
    let build_result = std::process::Command::new("sh")
        .args(["scripts/build-viaproxy-plugin.sh"])
        .current_dir(&cwd)
        .status();

    match build_result {
        Ok(status) if status.success() => {
            println!("[ViaProxy] Gradle 插件构建成功。");
        }
        Ok(status) => {
            eprintln!(
                "[ViaProxy] 插件构建失败，Gradle 退出状态: {}。请检查上方 Gradle 输出。",
                status
            );
            return;
        }
        Err(e) => {
            eprintln!(
                "[ViaProxy] 无法执行 Gradle 自动构建脚本: {}。请检查 PowerShell 或 sh 是否可用。",
                e
            );
            return;
        }
    }

    let plugin_jar = match plugin_candidates.iter().find(|path| path.is_file()) {
        Some(path) => path,
        None => {
            logger.error(&format!(
                "[ViaProxy] Gradle 构建完成但插件 JAR 仍不存在，检查位置: {}",
                plugin_candidates.iter().map(|p| p.display().to_string()).collect::<Vec<_>>().join(", ")
            ));
            return;
        }
    };
    let plugins_dir = cwd.join("plugins");
    if let Err(e) = std::fs::create_dir_all(&plugins_dir) {
        logger.error(&format!("无法创建 ViaProxy plugins 目录 {}: {}", plugins_dir.display(), e));
        return;
    }
    let installed_plugin = plugins_dir.join("nekogate-viaproxy-plugin.jar");
    if let Err(e) = std::fs::copy(plugin_jar, &installed_plugin) {
        logger.error(&format!("无法安装 ViaProxy 聊天插件: {}", e));
        return;
    }
    logger.info(&format!("[ViaProxy] 已安装聊天插件: {}", installed_plugin.display()));

    // ---------- 启动 ViaProxy 子进程 ----------
    let viaproxy_jar = &viaproxy_jar_target;

    let viaproxy_host = "127.0.0.1".to_string();
    let viaproxy_addr = format!("{}:{}", viaproxy_host, a.viaproxy_port);
    let viaproxy_jar_string = viaproxy_jar.to_string_lossy().into_owned();
    let viaproxy_child = match viaproxy::start_viaproxy(
        &viaproxy_jar_string,
        &viaproxy_addr,
        &t_host,
        t_port,
        &runtime_dir,
        logger.clone(),
    ) {
        Ok(child) => child,
        Err(e) => {
            logger.error(&format!("无法启动 ViaProxy: {}", e));
            return;
        }
    };

    let running = Arc::new(AtomicBool::new(true));
    let running_ctrlc = running.clone();
    let logger_ctrlc = logger.clone();
    if let Err(error) = ctrlc::set_handler(move || {
        logger_ctrlc.info(&util::pick_text(&logger_ctrlc.texts().stop_msgs));
        running_ctrlc.store(false, Ordering::SeqCst);
    }) {
        logger.error(&format!("设置 Ctrl+C 处理器失败: {}", error));
        viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
        return;
    }

    // ---------- 控制台 & 其他服务 ----------
    let players: Players = Arc::new(Mutex::new(HashMap::new()));
    console::start_tcp_console(players.clone(), logger.clone(), running.clone());
    console::start_stdin_console(players.clone(), logger.clone(), running.clone());

    if !a.no_broadcast {
        lan::start_udp_broadcast(logger.clone(), a.motd.clone(), l_port, a.lan_ip.clone());
    }
    traffic::start_reporter(logger.clone(), 60);

    // ---------- TCP 代理入口（可选 Login-Hall 双入口） ----------
    let listener = match std::net::TcpListener::bind(format!("{}:{}", l_host, l_port)) {
        Ok(l) => l,
        Err(e) => {
            logger.error(&format!("绑定代理入口 {}:{} 失败: {}", l_host, l_port, e));
            viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
            return;
        }
    };
    if let Err(error) = listener.set_nonblocking(true) {
        logger.error(&format!("无法设置代理入口为非阻塞模式: {}", error));
        viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
        return;
    }
    let mut listeners = vec![listener];

    // The second entry point is opt-in. Without --game-listen, NekoProxy keeps
    // its original single-listener behavior and does not reserve another port.
    if let Some(game_listen) = &a.game_listen {
        let game_listener = match std::net::TcpListener::bind(game_listen) {
            Ok(l) => l,
            Err(e) => {
                logger.error(&format!("绑定可选游戏入口 {} 失败: {}", game_listen, e));
                viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
                return;
            }
        };
        if let Err(error) = game_listener.set_nonblocking(true) {
            logger.error(&format!("无法设置可选游戏入口为非阻塞模式: {}", error));
            viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
            return;
        }
        logger.info(&format!("Login-Hall 双入口已启用：大厅 {}:{}；正式游戏 {}", l_host, l_port, game_listen));
        listeners.push(game_listener);
    } else {
        logger.info(&format!("单入口模式：{}:{}（未启用 --game-listen）", l_host, l_port));
        logger.info("Login-Hall 同端口模式可通过 Transfer 重定向进入正式服，无需额外游戏监听端口；双端口部署才需要 --game-listen。");
    }
    logger.info(&util::pick_text(&logger.texts().ready_msgs));

    // When enabled, both public listeners share one ViaProxy frontend. The
    // Login-Hall plugin selects the backend from the original handshake port.
    while running.load(Ordering::SeqCst) {
        let mut accepted_any = false;
        for entry in &listeners {
            match entry.accept() {
                Ok((client, client_addr)) => {
                    accepted_any = true;
                    let permit = match proxy::reserve_connection() {
                        Some(permit) => permit,
                        None => {
                            logger.warn(&format!(
                                "代理连接数已达到上限 {}，拒绝新连接",
                                proxy::MAX_ACTIVE_CONNECTIONS
                            ));
                            drop(client);
                            continue;
                        }
                    };
                    let viaproxy_host = viaproxy_host.clone();
                    let viaproxy_port = a.viaproxy_port;
                    let players = players.clone();
                    let worker_logger = logger.clone();
                    let error_logger = logger.clone();
                    let force_transfer = a.force_transfer;
                    let spawn_result = std::thread::Builder::new()
                        .name(format!("nekoproxy-client-{}", client_addr))
                        .stack_size(512 * 1024)
                        .spawn(move || {
                            proxy::handle_client(
                                client,
                                viaproxy_host,
                                viaproxy_port,
                                players,
                                worker_logger,
                                permit,
                                force_transfer,
                            );
                        });
                    if let Err(error) = spawn_result {
                        error_logger.error(&format!(
                            "无法为客户端 {} 创建代理工作线程: {}",
                            client_addr, error
                        ));
                    }
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                Err(e) => logger.error(&format!("Accept 错误: {}", e)),
            }
        }
        if !accepted_any {
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
    }

    // ---------- 优雅退出 ----------
    logger.info("正在关闭 ViaProxy...");
    viaproxy::stop_viaproxy(viaproxy_child, logger.clone());
    logger.info("代理已完全关闭");
}

#[cfg(test)]
mod transfer_configuration_tests {
    use super::is_unspecified_target_host;

    #[test]
    fn rejects_wildcard_bind_addresses_as_backend_targets() {
        assert!(is_unspecified_target_host("0.0.0.0"));
        assert!(is_unspecified_target_host("::"));
        assert!(is_unspecified_target_host("[::]"));
    }

    #[test]
    fn accepts_loopback_and_domain_backend_targets() {
        assert!(!is_unspecified_target_host("127.0.0.1"));
        assert!(!is_unspecified_target_host("localhost"));
        assert!(!is_unspecified_target_host("backend.example.net"));
    }
}
