use std::collections::HashMap;
use std::io::BufReader;
use std::net::{Shutdown, TcpStream};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use crate::logger::Logger;
use crate::mc::*;
use crate::protocol::ProtocolStateProfile;
use crate::util::*;

static GLOBAL_UPLOAD: AtomicU64 = AtomicU64::new(0);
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

    let peer = client
        .peer_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| "unknown".to_string());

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

    let backend = match connect_with_retry(&t_host, t_port, &conn_id, &logger) {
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

    let forwarded_handshake = if handshake.as_ref().is_some_and(|h| h.next_state == 3) {
        let mut packet = hs_pkt.clone();
        let Some(state_offset) = transfer_intention_offset(&packet) else {
            logger.warn(&format!("[{}] 转服握手格式异常，拒绝转发", conn_id));
            return;
        };
        if packet[state_offset] != 3 {
            logger.warn(&format!("[{}] 转服握手意图编码异常，拒绝转发", conn_id));
            return;
        }
        packet[state_offset] = 2;
        logger.info(&format!("[{}] 强制转服：将握手意图 3 转换为普通登录意图 2", conn_id));
        packet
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
                    if p.state == ConnState::Config && p.config_finish_sent {
                        if let Some(plain) = unwrap_payload(&pkt, p.compression_threshold) {
                            let (pid, _) = read_varint_slice(&plain);
                            if pid == 0x03 {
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
                    match (p.state, pid) {
                        (ConnState::Login, 0x03) => {
                            let (t, _) = read_varint_slice(&plain[off..]);
                            p.compression_threshold = t;
                            logger.info(&format!("[{}] Set Compression t={}", conn_id, t));
                        }
                        (ConnState::Login, 0x02) => {
                            if p.protocol_version >= 764 {
                                p.state = ConnState::Config;
                            } else {
                                p.state = ConnState::Play;
                            }
                            logger.info(&format!(
                                "[{}] Login Success -> {:?}",
                                conn_id, p.state
                            ));
                        }
                        (ConnState::Config, packet_id)
                            if packet_id == profile.configuration_finish_packet_id => {
                            p.config_finish_sent = true;
                            logger.info(&format!("[{}] Finish Config 下发", conn_id));
                        }
                        _ => {}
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
    lock_players(&players).remove(&total);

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

/// Finds the handshake intention byte after validating each VarInt and
/// length boundary. The packet body starts with packet ID, protocol, host,
/// port (two bytes), then intention.
fn transfer_intention_offset(packet: &[u8]) -> Option<usize> {
    let (packet_id, packet_id_len) = read_varint_slice(packet);
    if packet_id != 0 || packet_id_len == 0 {
        return None;
    }

    let protocol_offset = packet_id_len;
    let (_, protocol_len) = read_varint_slice(packet.get(protocol_offset..)?);
    if protocol_len == 0 {
        return None;
    }

    let host_length_offset = protocol_offset.checked_add(protocol_len)?;
    let (host_length, host_length_varint_bytes) =
        read_varint_slice(packet.get(host_length_offset..)?);
    if host_length <= 0 || host_length > 32_767 || host_length_varint_bytes == 0 {
        return None;
    }

    let host_start = host_length_offset.checked_add(host_length_varint_bytes)?;
    let host_end = host_start.checked_add(host_length as usize)?;
    let intention_offset = host_end.checked_add(2)?;
    if intention_offset >= packet.len() {
        return None;
    }
    Some(intention_offset)
}

fn connect_with_retry(
    host: &str,
    port: u16,
    _conn_id: &str,
    logger: &Logger,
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
            match TcpStream::connect_timeout(&sa, Duration::from_secs(CONNECT_TIMEOUT_SECS)) {
                Ok(s) => return Ok(s),
                Err(e) => last_err = Some(e),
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
    fn locates_transfer_intention_after_varint_encoded_host() {
        let host = b"localhost";
        let mut packet = vec![0x00];
        packet.extend(write_varint(774));
        packet.extend(write_varint(host.len() as i32));
        packet.extend_from_slice(host);
        packet.extend_from_slice(&[0x63, 0xdd, 0x03]);

        assert_eq!(transfer_intention_offset(&packet), Some(packet.len() - 1));
    }

    #[test]
    fn rejects_truncated_or_non_handshake_payloads() {
        assert_eq!(transfer_intention_offset(&[]), None);
        assert_eq!(transfer_intention_offset(&[0x01, 0x00, 0x00, 0x00]), None);
        assert_eq!(transfer_intention_offset(&[0x00, 0xFD, 0x05, 0x08, b'a']), None);
    }
}
