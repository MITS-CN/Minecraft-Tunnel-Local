use std::collections::HashMap;
use std::io::BufReader;
use std::net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpStream};
use std::sync::OnceLock;
use socket2::{Domain, Protocol, SockAddr, Socket, Type};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use crate::logger::Logger;
use crate::mc::*;
use crate::protocol::ProtocolStateProfile;
use crate::util::*;

static GLOBAL_UPLOAD: AtomicU64 = AtomicU64::new(0);
static NEXT_PROXY_SOURCE_IP: AtomicU64 = AtomicU64::new(2);
static PROXY_SOURCE_IPS: OnceLock<Mutex<HashMap<IpAddr, Ipv4Addr>>> = OnceLock::new();

/// ViaProxy's TransferDataHolder correlates a pending transfer by the peer IP
/// of its client channel. All clients normally appear as 127.0.0.1 because this
/// Rust process relays their sockets. Give each stable LAN peer IP its own
/// loopback source IP so concurrent players do not overwrite each other's
/// pending transfer redirects.
fn proxy_source_ip(peer_ip: IpAddr) -> Ipv4Addr {
    let addresses = PROXY_SOURCE_IPS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut addresses = addresses.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    *addresses.entry(peer_ip).or_insert_with(|| {
        let index = NEXT_PROXY_SOURCE_IP.fetch_add(1, Ordering::Relaxed);
        // Allocate 127.0.0.2 through the rest of 127/8, avoiding .0 and .255
        // in each final octet. The loopback /8 is local-only on Windows/Linux.
        let zero_based = index.saturating_sub(1);
        let octet = (zero_based % 254) as u8 + 1;
        let third = ((zero_based / 254) % 256) as u8;
        let second = ((zero_based / (254 * 256)) % 256) as u8;
        Ipv4Addr::new(127, second, third, octet)
    })
}
static GLOBAL_DOWNLOAD: AtomicU64 = AtomicU64::new(0);
pub static TOTAL_CONNECTIONS: AtomicU64 = AtomicU64::new(0);

fn lock_players(players: &Players) -> std::sync::MutexGuard<'_, HashMap<u64, Player>> {
    players.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
 }
pub static ACTIVE_CONNECTIONS: AtomicU64 = AtomicU64::new(0);

pub fn global_up() -> u64 {
    GLOBAL_UPLOAD.load(Ordering::Relaxed)
}
pub fn global_down() -> u64 {
    GLOBAL_DOWNLOAD.load(Ordering::Relaxed)
}

const CONNECT_TIMEOUT_SECS: u64 = 10;
const CONNECT_RETRY: u32 = 1;
const HANDSHAKE_TIMEOUT_SECS: u64 = 5;
const IDLE_TIMEOUT_SECS: u64 = 180;
const WRITE_TIMEOUT_SECS: u64 = 30;
pub const MAX_ACTIVE_CONNECTIONS: u64 = 256;

/// Reserves an active-connection slot before the accept loop creates a worker thread.
pub fn reserve_connection() -> Option<ConnectionPermit> {
    let mut active = ACTIVE_CONNECTIONS.load(Ordering::Relaxed);
    loop {
        if active >= MAX_ACTIVE_CONNECTIONS {
            return None;
        }
        match ACTIVE_CONNECTIONS.compare_exchange_weak(
            active, active + 1, Ordering::AcqRel, Ordering::Relaxed,
        ) {
            Ok(_) => return Some(ConnectionPermit),
            Err(actual) => active = actual,
        }
    }
}

pub struct ConnectionPermit;
impl Drop for ConnectionPermit {
    fn drop(&mut self) {
        ACTIVE_CONNECTIONS.fetch_sub(1, Ordering::AcqRel);
    }
}

pub struct Player {
    pub state: ConnState,
    pub compression_threshold: i32,
    pub config_finish_sent: bool,
    pub protocol_version: i32,
}

pub type Players = Arc<Mutex<HashMap<u64, Player>>>;

pub fn handle_client(
    mut client: TcpStream,
    t_host: String,
    t_port: u16,
    players: Players,
    logger: Arc<Logger>,
    _permit: ConnectionPermit,
    force_transfer: bool,
) {
    // The listener is nonblocking for accept(); explicitly make each accepted
    // client stream blocking before handing it to the packet-reading threads.
    // On Windows an accepted socket can otherwise surface WSAEWOULDBLOCK
    // when no packet is immediately available, which must not mean disconnect.
    if let Err(e) = client.set_nonblocking(false) {
        logger.error(&format!("无法将客户端套接字设为阻塞模式: {}", e));
        return;
    }

    // Avoid Nagle/delayed-ACK latency for small Minecraft packets.
    if let Err(e) = client.set_nodelay(true) {
        logger.warn(&format!("无法为客户端套接字启用 TCP_NODELAY: {}", e));
    }

    let total = TOTAL_CONNECTIONS.fetch_add(1, Ordering::Relaxed) + 1;
    let active = ACTIVE_CONNECTIONS.load(Ordering::Relaxed);
    let conn_id = format!("#{}", total);
    let start_ts = SystemTime::now();

    let peer_addr = client.peer_addr().ok();
    let peer = peer_addr
        .map(|address| address.to_string())
        .unwrap_or_else(|| "unknown".to_string());
    let source_ip = proxy_source_ip(
        peer_addr.map(|address| address.ip()).unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST))
    );
    logger.debug(&format!("[{}] ViaProxy client source address={}", conn_id, source_ip));

    logger.info(&format!(
        "[{}] {} {} | 活跃 {} | 累计 {}",
        conn_id,
        pick_text(&logger.texts().new_conn_msgs),
        peer,
        active,
        total
    ));

    // ---- 读握手（带 5s 超时）----
    let _ = client.set_read_timeout(Some(Duration::from_secs(HANDSHAKE_TIMEOUT_SECS)));
    let hs_pkt = match read_packet_opt(&mut client) {
        Ok(Some(p)) if !p.is_empty() => p,
        Ok(Some(_)) => {
            logger.warn(&format!(
                "[{}] {}",
                conn_id,
                pick_text(&logger.texts().no_data_msgs)
            ));
            return;
        }
        Ok(None) => {
            logger.warn(&format!(
                "[{}] {}",
                conn_id,
                pick_text(&logger.texts().read_timeout_msgs)
            ));
            return;
        }
        Err(e) => {
            logger.warn(&format!(
                "[{}] {} {}",
                conn_id,
                pick_text(&logger.texts().read_error_msgs),
                e
            ));
            return;
        }
    };
    let _ = client.set_read_timeout(None);

    logger.debug(&format!("[{}] 握手 payload 长度={} 前缀={:02X?}", conn_id, hs_pkt.len(), &hs_pkt[..hs_pkt.len().min(16)]));
    let handshake = parse_handshake(&hs_pkt);
    let protocol_version = handshake.as_ref().map(|h| h.protocol).unwrap_or(-1);

    match &handshake {
        Some(h) => {
            logger.info(&format!(
                "[{}] {} 协议={} 虚拟地址={}:{} 状态={}",
                conn_id,
                pick_text(&logger.texts().handshake_msgs),
                h.protocol,
                h.host,
                h.port,
                next_state_name(h.next_state)
            ));
            // Minecraft 1.20.5+ defines intention 3 as a transferred connection.
            // Login-Hall uses the protocol Transfer packet, so this is a valid
            // handshake and must be forwarded to ViaProxy like Login/Status.
            if !matches!(h.next_state, 1 | 2 | 3) {
                logger.warn(&format!(
                    "[{}] {} 状态={} 拒绝转发",
                    conn_id,
                    pick_text(&logger.texts().illegal_msgs),
                    h.next_state
                ));
                return;
            }
        }
        None => {
            logger.info(&format!(
                "[{}] {}",
                conn_id,
                pick_text(&logger.texts().handshake_incomplete_msgs)
            ));
        }
    }

    // ---- 连后端 ----
    logger.info(&format!(
        "[{}] {} {}:{}",
        conn_id,
        pick_text(&logger.texts().connecting_msgs),
        t_host,
        t_port
    ));

    let backend = match connect_with_retry(&t_host, t_port, &conn_id, &logger, source_ip) {
        Ok(s) => s,
        Err(e) => {
            logger.error(&format!(
                "[{}] {} {}",
                conn_id,
                pick_text(&logger.texts().target_fail_msgs),
                e
            ));
            return;
        }
    };

    if let Err(e) = backend.set_nodelay(true) {
        logger.warn(&format!("[{}] 无法为 ViaProxy 套接字启用 TCP_NODELAY: {}", conn_id, e));
    }

    // Bound idle reads and stalled writes on both tunnel legs. Minecraft keep-alive
    // traffic normally keeps healthy sessions active well inside this window.
    if let Err(e) = client.set_read_timeout(Some(Duration::from_secs(IDLE_TIMEOUT_SECS))) {
        logger.warn(&format!("[{}] 设置客户端空闲超时失败: {}", conn_id, e));
    }
    if let Err(e) = client.set_write_timeout(Some(Duration::from_secs(WRITE_TIMEOUT_SECS))) {
        logger.warn(&format!("[{}] 设置客户端写入超时失败: {}", conn_id, e));
    }
    if let Err(e) = backend.set_read_timeout(Some(Duration::from_secs(IDLE_TIMEOUT_SECS))) {
        logger.warn(&format!("[{}] 设置后端空闲超时失败: {}", conn_id, e));
    }
    if let Err(e) = backend.set_write_timeout(Some(Duration::from_secs(WRITE_TIMEOUT_SECS))) {
        logger.warn(&format!("[{}] 设置后端写入超时失败: {}", conn_id, e));
    }

    logger.info(&format!(
        "[{}] {} 对端 {}",
        conn_id,
        pick_text(&logger.texts().target_ok_msgs),
        backend
            .peer_addr()
            .map(|a| a.to_string())
            .unwrap_or_else(|_| "?".into())
    ));

    // Apply the configured Transfer-intent compatibility policy before ViaProxy sees the handshake.
    let forwarded_handshake = if handshake.as_ref().is_some_and(|h| h.next_state == 3) {
        match prepare_transfer_intention(&hs_pkt, force_transfer) {
            Some(packet) if force_transfer => {
                logger.info(&format!("[{}] 强制转服：已将握手意图 Intent 3 改写为 Intent 2（登录）", conn_id));
                packet
            }
            Some(packet) => {
                logger.info(&format!("[{}] 强制转服已关闭：保持 Transfer Intent 3 原样转发", conn_id));
                packet
            }
            None => {
                logger.warn(&format!("[{}] 转服握手无法安全处理，拒绝转发", conn_id));
                return;
            }
        }
    } else {
        hs_pkt.clone()
    };

    // 转发握手
    {
        let mut bw = match backend.try_clone() {
            Ok(s) => s,
            Err(_) => {
                return;
            }
        };
        if let Err(e) = write_packet(&mut bw, &forwarded_handshake) {
            logger.warn(&format!("[{}] 握手转发失败: {}", conn_id, e));
            return;
        }
    }

    // 注册 player
    let client_writer = match client.try_clone() {
        Ok(s) => Arc::new(Mutex::new(s)),
        Err(_) => {
            return;
        }
    };
    lock_players(&players).insert(
        total,
        Player {
            state: ConnState::Login,
            compression_threshold: -1,
            config_finish_sent: false,
            protocol_version,
        },
    );

    // ---- 上行线程 ----
    let up_bytes = Arc::new(AtomicU64::new(0));
    let up_bytes_c = up_bytes.clone();

    let c_reader = match client.try_clone() {
        Ok(s) => s,
        Err(_) => {
            return;
        }
    };
    let mut b_writer = match backend.try_clone() {
        Ok(s) => s,
        Err(_) => {
            return;
        }
    };
    let mut c_reader = BufReader::with_capacity(16 * 1024, c_reader);
    let players_up = players.clone();
    let lg_up = logger.clone();
    let cid_up = conn_id.clone();
    let up_handle = std::thread::Builder::new()
        .name(format!("nekoproxy-upstream-{}", conn_id))
        .stack_size(512 * 1024)
        .spawn(move || {
        let mut packet_count = 0u64;
        let mut frame_buffer = Vec::with_capacity(16 * 1024);
        loop {
            let pkt = match read_packet(&mut c_reader) {
                Ok(p) if !p.is_empty() => p,
                Ok(_) => {
                    lg_up.debug(&format!("[{}] 上行读取到空包/连接关闭", cid_up));
                    break;
                }
                Err(e) => {
                    lg_up.debug(&format!("[{}] 上行读取结束: {}", cid_up, e));
                    break;
                }
            };
            packet_count += 1;
            if packet_count <= 8 {
                let (pid, _) = read_varint_slice(&pkt);
                lg_up.debug(&format!("[{}] 上行包 #{} len={} packet_id=0x{:X}", cid_up, packet_count, pkt.len(), pid));
            }
            up_bytes_c.fetch_add(pkt.len() as u64, Ordering::Relaxed);
            GLOBAL_UPLOAD.fetch_add(pkt.len() as u64, Ordering::Relaxed);

            {
                let mut lock = lock_players(&players_up);
                if let Some(p) = lock.get_mut(&total) {
                    let profile = ProtocolStateProfile::for_version(p.protocol_version);
                    if p.state == ConnState::Config && p.config_finish_sent {
                        if let Some(plain) = unwrap_payload(&pkt, p.compression_threshold) {
                            let (pid, _) = read_varint_slice(&plain);
                            if pid == profile.configuration_finish_ack_packet_id {
                                p.state = ConnState::Play;
                                lg_up.info(&format!("[{}] -> Play", cid_up));
                            }
                        }
                    }
                }
            }

            if write_packet_reuse(&mut b_writer, &pkt, &mut frame_buffer).is_err() {
                break;
            }
        }
        let _ = b_writer.shutdown(Shutdown::Both);
    });
    let up_handle = match up_handle {
        Ok(handle) => handle,
        Err(error) => {
            logger.error(&format!(
                "[{}] 无法创建上行工作线程: {}",
                conn_id, error
            ));
            let _ = client.shutdown(Shutdown::Both);
            let _ = backend.shutdown(Shutdown::Both);
            let _ = lock_players(&players).remove(&total);
            return;
        }
    };

    // ---- 下行 ----
    let mut b_reader = BufReader::with_capacity(16 * 1024, backend);
    let mut down_frame_buffer = Vec::with_capacity(16 * 1024);
    let mut down_bytes: u64 = 0;
    let mut down_packets = 0u64;
    loop {
        let pkt = match read_packet(&mut b_reader) {
            Ok(p) if !p.is_empty() => p,
            Ok(_) => {
                logger.debug(&format!("[{}] 下行读取到空包/连接关闭", conn_id));
                break;
            }
            Err(e) => {
                logger.debug(&format!("[{}] 下行读取结束: {}", conn_id, e));
                break;
            }
        };
        down_packets += 1;
        if down_packets <= 8 {
            let (pid, _) = read_varint_slice(&pkt);
            logger.debug(&format!("[{}] 下行包 #{} len={} packet_id=0x{:X}", conn_id, down_packets, pkt.len(), pid));
        }
        down_bytes += pkt.len() as u64;
        GLOBAL_DOWNLOAD.fetch_add(pkt.len() as u64, Ordering::Relaxed);

        {
            let mut lock = lock_players(&players);
            if let Some(p) = lock.get_mut(&total) {
                let thresh = p.compression_threshold;
                if let Some(plain) = unwrap_payload(&pkt, thresh) {
                    let (pid, off) = read_varint_slice(&plain);
                    let profile = ProtocolStateProfile::for_version(p.protocol_version);
                    if p.state == ConnState::Login && pid == profile.login_set_compression_packet_id {
                        let (threshold, _) = read_varint_slice(&plain[off..]);
                        p.compression_threshold = threshold;
                        logger.info(&format!("[{}] Set Compression t={}", conn_id, threshold));
                    } else if p.state == ConnState::Login && pid == profile.login_success_packet_id {
                        p.state = if profile.has_configuration_state {
                            ConnState::Config
                        } else {
                            ConnState::Play
                        };
                        logger.info(&format!("[{}] Login Success -> {:?}", conn_id, p.state));
                    } else if p.state == ConnState::Config && pid == profile.configuration_finish_packet_id {
                        p.config_finish_sent = true;
                        logger.info(&format!("[{}] Finish Config 下发", conn_id));
                    }
                }
            }
        }

        if let Ok(mut w) = client_writer.lock() {
            if write_packet_reuse(&mut *w, &pkt, &mut down_frame_buffer).is_err() {
                break;
            }
        } else {
            break;
        }
    }

    let _ = client_writer.lock().map(|w| w.shutdown(Shutdown::Both));
    let _ = up_handle.join();
    let _ = lock_players(&players).remove(&total);

    let duration = SystemTime::now()
        .duration_since(start_ts)
        .unwrap_or_default();
    let up = up_bytes.load(Ordering::Relaxed);
    let total_b = up + down_bytes;
    logger.info(&format!(
        "[{}] {} {} 时长={:.2}s 上行={} 下行={} 合计={} 活跃={}",
        conn_id,
        pick_text(&logger.texts().abort_msgs),
        peer,
        duration.as_secs_f64(),
        format_bytes(up),
        format_bytes(down_bytes),
        format_bytes(total_b),
        ACTIVE_CONNECTIONS.load(Ordering::Relaxed)
    ));
}

fn connect_with_retry(
    host: &str,
    port: u16,
    _conn_id: &str,
    logger: &Logger,
    source_ip: Ipv4Addr,
) -> std::io::Result<TcpStream> {
    use std::net::ToSocketAddrs;
    let addr = format!("{}:{}", host, port);
    let mut last_err: Option<std::io::Error> = None;
    for attempt in 0..=CONNECT_RETRY {
        let resolved: Vec<std::net::SocketAddr> =
            match addr.to_socket_addrs().map(|it| it.collect()) {
                Ok(v) => v,
                Err(e) => {
                    last_err = Some(e);
                    continue;
                }
            };
        for sa in resolved {
            let socket = match Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP)) {
                Ok(socket) => socket,
                Err(error) => {
                    last_err = Some(error);
                    continue;
                }
            };
            let local = SockAddr::from(SocketAddr::new(IpAddr::V4(source_ip), 0));
            if let Err(error) = socket.bind(&local) {
                last_err = Some(error);
                continue;
            }
            let remote = SockAddr::from(sa);
            match socket.connect_timeout(&remote, Duration::from_secs(CONNECT_TIMEOUT_SECS)) {
                Ok(()) => return Ok(socket.into()),
                Err(error) => last_err = Some(error),
            }
        }
        if attempt < CONNECT_RETRY {
            logger.debug(&format!(
                "目标连接重试 ({}/{})",
                attempt + 1,
                CONNECT_RETRY
            ));
            std::thread::sleep(Duration::from_millis(200));
        }
    }
    Err(last_err.unwrap_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::Other, "未知连接错误")
    }))
}

#[cfg(test)]
mod transfer_handshake_tests {
    use super::*;

    #[test]
    fn connection_permit_reserves_and_releases_one_slot() {
        let before = ACTIVE_CONNECTIONS.load(Ordering::Relaxed);
        let permit = reserve_connection().expect("connection slot should be available");
        assert_eq!(ACTIVE_CONNECTIONS.load(Ordering::Relaxed), before + 1);
        drop(permit);
        assert_eq!(ACTIVE_CONNECTIONS.load(Ordering::Relaxed), before);
    }

    #[test]
    fn loopback_source_ip_is_stable_per_lan_peer_and_unique_between_peers() {
        let first_peer = IpAddr::V4(Ipv4Addr::new(26, 1, 2, 3));
        let second_peer = IpAddr::V4(Ipv4Addr::new(26, 1, 2, 4));

        let first = proxy_source_ip(first_peer);
        assert_eq!(first, proxy_source_ip(first_peer));
        assert_ne!(first, proxy_source_ip(second_peer));
        assert!(first.is_loopback());
    }

    #[test]
    fn loopback_alias_can_connect_to_the_local_viaproxy_listener() {
        use std::net::TcpListener;

        let listener = TcpListener::bind(("127.0.0.1", 0)).expect("bind local listener");
        let source_ip = Ipv4Addr::new(127, 0, 0, 250);
        let socket = Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP))
            .expect("create source-bound socket");
        socket.bind(&SockAddr::from(SocketAddr::new(IpAddr::V4(source_ip), 0)))
            .expect("bind loopback source alias");
        socket.connect_timeout(
            &SockAddr::from(listener.local_addr().expect("listener address")),
            Duration::from_secs(1),
        ).expect("connect from loopback source alias");

        let (_stream, peer) = listener.accept().expect("accept local connection");
        assert_eq!(peer.ip(), IpAddr::V4(source_ip));
    }
}
