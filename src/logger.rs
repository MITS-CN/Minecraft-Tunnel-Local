use std::fs::OpenOptions;
use std::path::Path;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::mpsc::{self, Sender};
use std::thread;

use serde_json::Value;

use crate::util::{level_name, now_str};

#[derive(Default, Clone)]
pub struct TextsData {
    pub banner_tails: Vec<String>,
    pub start_msgs: Vec<String>,
    pub stop_msgs: Vec<String>,
    pub ready_msgs: Vec<String>,
    pub no_lan_ip_warn: Vec<String>,
    pub new_conn_msgs: Vec<String>,
    pub handshake_msgs: Vec<String>,
    pub handshake_incomplete_msgs: Vec<String>,
    pub illegal_msgs: Vec<String>,
    pub read_timeout_msgs: Vec<String>,
    pub read_error_msgs: Vec<String>,
    pub no_data_msgs: Vec<String>,
    pub connecting_msgs: Vec<String>,
    pub target_ok_msgs: Vec<String>,
    pub target_fail_msgs: Vec<String>,
    pub abort_msgs: Vec<String>,
    pub udp_bind_msgs: Vec<String>,
    pub udp_bind_fail_msgs: Vec<String>,
    pub udp_start_msgs: Vec<String>,
    pub udp_send_fail_msgs: Vec<String>,
    pub traffic_msgs: Vec<String>,
}

fn get_string_array(v: &Value, key: &str) -> Vec<String> {
    v.get(key)
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|x| x.as_str().map(String::from))
                .collect()
        })
        .unwrap_or_default()
}

fn load_texts(path: &Path) -> TextsData {
    let v: Value = match std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
    {
        Some(v) => v,
        None => {
            eprintln!("[警告] 读取 {} 失败，使用空文本池", path.display());
            return TextsData::default();
        }
    };
    TextsData {
        banner_tails: get_string_array(&v, "banner_tails"),
        start_msgs: get_string_array(&v, "start_msgs"),
        stop_msgs: get_string_array(&v, "stop_msgs"),
        ready_msgs: get_string_array(&v, "ready_msgs"),
        no_lan_ip_warn: get_string_array(&v, "no_lan_ip_warn"),
        new_conn_msgs: get_string_array(&v, "new_conn_msgs"),
        handshake_msgs: get_string_array(&v, "handshake_msgs"),
        handshake_incomplete_msgs: get_string_array(&v, "handshake_incomplete_msgs"),
        illegal_msgs: get_string_array(&v, "illegal_msgs"),
        read_timeout_msgs: get_string_array(&v, "read_timeout_msgs"),
        read_error_msgs: get_string_array(&v, "read_error_msgs"),
        no_data_msgs: get_string_array(&v, "no_data_msgs"),
        connecting_msgs: get_string_array(&v, "connecting_msgs"),
        target_ok_msgs: get_string_array(&v, "target_ok_msgs"),
        target_fail_msgs: get_string_array(&v, "target_fail_msgs"),
        abort_msgs: get_string_array(&v, "abort_msgs"),
        udp_bind_msgs: get_string_array(&v, "udp_bind_msgs"),
        udp_bind_fail_msgs: get_string_array(&v, "udp_bind_fail_msgs"),
        udp_start_msgs: get_string_array(&v, "udp_start_msgs"),
        udp_send_fail_msgs: get_string_array(&v, "udp_send_fail_msgs"),
        traffic_msgs: get_string_array(&v, "traffic_msgs"),
    }
}


struct LogRecord { line: String }

pub struct Logger {
    texts: TextsData,
    log_tx: Sender<LogRecord>,
    level: AtomicU8,
}

impl Logger {
    pub fn new(data_dir: &Path, log_file: &Path, min_level: u8) -> std::io::Result<Self> {
        let texts = load_texts(&data_dir.join("texts.json"));

        let file = if let Some(parent) = log_file.parent() {
            let _ = std::fs::create_dir_all(parent);
            if let Ok(meta) = std::fs::metadata(log_file) {
                if meta.len() > 5 * 1024 * 1024 {
                    let _ = std::fs::rename(log_file, log_file.with_extension("log.1"));
                }
            }
            OpenOptions::new()
                .create(true)
                .append(true)
                .open(log_file)
                .ok()
        } else {
            None
        };

        let (log_tx, log_rx) = mpsc::channel::<LogRecord>();
        thread::Builder::new().name("nekoproxy-logger".to_string()).spawn(move || {
            let mut file = file;
            while let Ok(record) = log_rx.recv() {
                use std::io::Write;
                let _ = std::io::stdout().write_all(record.line.as_bytes());
                let _ = std::io::stdout().flush();
                if let Some(output) = file.as_mut() {
                    let _ = output.write_all(record.line.as_bytes());
                    let _ = output.flush();
                }
            }
        })?;

        Ok(Logger {
            texts,
            log_tx,
            level: AtomicU8::new(min_level),
        })
    }

    pub fn texts(&self) -> &TextsData {
        &self.texts
    }


    fn log(&self, level: u8, msg: &str) {
        let (source, message) = split_log_source(msg);
        self.log_formatted(level, source, "-", message);
    }

    /// Publish a parsed child-process line through the same output queue and file sink.
    pub fn external(&self, level: u8, source: &str, thread: &str, message: &str) {
        self.log_formatted(level, source, thread, message);
    }

    fn log_formatted(&self, level: u8, source: &str, thread: &str, message: &str) {
        if level < self.level.load(Ordering::Relaxed) {
            return;
        }
        for message_line in message.lines() {
            let line = format!(
                "[{}] [{:<8}] [{:<12}] [{:<20}] {}\n",
                now_str(),
                level_name(level),
                source,
                thread,
                message_line
            );
            let _ = self.log_tx.send(LogRecord { line });
        }
    }

        pub fn debug(&self, m: &str) {
        self.log(crate::util::LVL_DEBUG, m);
    }
    pub fn info(&self, m: &str) {
        self.log(crate::util::LVL_INFO, m);
    }
    pub fn warn(&self, m: &str) {
        self.log(crate::util::LVL_WARNING, m);
    }
    pub fn error(&self, m: &str) {
        self.log(crate::util::LVL_ERROR, m);
    }


}


/// Move common subsystem prefixes into the dedicated source column.
fn split_log_source(message: &str) -> (&str, &str) {
    const PREFIXES: &[(&str, &str)] = &[
        ("[ViaProxy] ", "ViaProxy"),
        ("[NekoGate]", "NekoGate"),
        ("[Console] ", "Console"),
        ("[UDP] ", "UDP"),
        ("[流量] ", "Traffic"),
        ("[MusicPlay] ", "MusicPlay"),
        ("[PlayerKernel] ", "PlayerKernel"),
    ];

    for (prefix, source) in PREFIXES {
        if let Some(rest) = message.strip_prefix(prefix) {
            return (source, rest.trim_start());
        }
    }
    ("NekoProxy", message)
}
