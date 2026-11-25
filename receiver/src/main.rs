//! Windows receiver for the Conflux Android probe. Accepts the probe's log
//! lines over TCP, appends them to a file and shows the connection in a window.
//!
//! Every line is written to the file as received, prefixed with the PC receive
//! time in milliseconds since the Unix epoch. Lines starting with `#` after
//! that prefix are the receiver's own notes.

// A release build is a window application and must not open a console.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod hub;
mod input;
mod keys;
mod monitors;
mod system_input;
mod ui;
mod video;

use std::env;
use std::fs::{self, OpenOptions};
use std::net::{IpAddr, TcpListener, UdpSocket};
use std::path::{self, PathBuf};
use std::sync::{Arc, Mutex};

use chrono::Local;

use hub::Hub;

const DEFAULT_PORT: u16 = 47800;

const USAGE: &str = "\
Usage: conflux-receiver [--port PORT] [--dir DIR] [--video-encoder NAME]

  --port PORT            port to listen on (default 47800)
  --dir DIR              directory for log files (default logs)
  --video-encoder NAME   ffmpeg encoder for the image (default h264_nvenc)";

struct Options {
    port: u16,
    dir: PathBuf,
    video_encoder: String,
}

/// A receiver that is listening and writing to its log file.
pub struct Receiver {
    pub hub: Arc<Mutex<Hub>>,
    pub log_path: PathBuf,
    pub address: Option<IpAddr>,
    pub port: u16,
}

fn main() -> eframe::Result {
    // There is no console to report to, so a failed start is shown in the window.
    ui::run(start(env::args().skip(1)))
}

fn start(args: impl Iterator<Item = String>) -> Result<Receiver, String> {
    let options = parse_args(args)?;

    fs::create_dir_all(&options.dir).map_err(|error| {
        format!(
            "Cannot create the log directory {}: {error}",
            options.dir.display()
        )
    })?;
    let file_name = format!("conflux-{}.log", Local::now().format("%Y%m%d-%H%M%S"));
    let log_path = options.dir.join(file_name);
    let log_path = path::absolute(&log_path).unwrap_or(log_path);
    let file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path)
        .map_err(|error| format!("Cannot open the log file {}: {error}", log_path.display()))?;

    let listener = TcpListener::bind(("0.0.0.0", options.port))
        .map_err(|error| format!("Cannot listen on port {}: {error}", options.port))?;

    let mut hub = Hub::new(Box::new(file));
    hub.video_encoder = options.video_encoder;
    // The first line of every log file says which receiver wrote it.
    hub.note(&format!(
        "receiver v{} listening on port {}",
        hub::VERSION,
        options.port
    ));
    let hub = Arc::new(Mutex::new(hub));
    hub::serve(listener, Arc::clone(&hub));
    Ok(Receiver {
        hub,
        log_path,
        address: local_address(),
        port: options.port,
    })
}

fn parse_args(mut args: impl Iterator<Item = String>) -> Result<Options, String> {
    let mut options = Options {
        port: DEFAULT_PORT,
        dir: PathBuf::from("logs"),
        video_encoder: video::DEFAULT_ENCODER.to_string(),
    };
    let invalid = |message: String| format!("{message}\n\n{USAGE}");
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--port" => {
                let value = args
                    .next()
                    .ok_or_else(|| invalid("Missing value after --port".to_string()))?;
                options.port = value
                    .parse()
                    .map_err(|_| invalid(format!("Invalid port: {value}")))?;
            }
            "--dir" => {
                let value = args
                    .next()
                    .ok_or_else(|| invalid("Missing value after --dir".to_string()))?;
                options.dir = PathBuf::from(value);
            }
            "--video-encoder" => {
                options.video_encoder = args
                    .next()
                    .ok_or_else(|| invalid("Missing value after --video-encoder".to_string()))?;
            }
            "--help" | "-h" => return Err(USAGE.to_string()),
            other => return Err(invalid(format!("Unknown argument: {other}"))),
        }
    }
    Ok(options)
}

/// The address of the interface used for outgoing traffic, which is normally
/// the one the phone can reach. Connecting a UDP socket sends no packet.
fn local_address() -> Option<IpAddr> {
    let socket = UdpSocket::bind(("0.0.0.0", 0)).ok()?;
    socket.connect(("192.0.2.1", 9)).ok()?;
    socket.local_addr().ok().map(|address| address.ip())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(list: &[&str]) -> impl Iterator<Item = String> {
        list.iter()
            .map(|arg| arg.to_string())
            .collect::<Vec<_>>()
            .into_iter()
    }

    #[test]
    fn parses_arguments() {
        let defaults = parse_args(args(&[])).ok().unwrap();
        assert_eq!(defaults.port, DEFAULT_PORT);
        assert_eq!(defaults.dir, PathBuf::from("logs"));

        let custom = parse_args(args(&["--port", "5000", "--dir", "out"]))
            .ok()
            .unwrap();
        assert_eq!(custom.port, 5000);
        assert_eq!(custom.dir, PathBuf::from("out"));

        assert!(
            parse_args(args(&["--port", "abc"])).is_err_and(|e| e.starts_with("Invalid port: abc"))
        );
        assert!(parse_args(args(&["--port"])).is_err_and(|e| e.starts_with("Missing value")));
        assert!(parse_args(args(&["--nope"])).is_err_and(|e| e.starts_with("Unknown argument")));
    }
}
