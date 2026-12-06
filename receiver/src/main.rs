//! Windows receiver for the Conflux apps. Accepts the connections of paired
//! devices over TLS, appends their log lines to a file and shows the
//! connections in a window.
//!
//! Every line is written to the file as received, prefixed with the PC receive
//! time in milliseconds since the Unix epoch. Lines starting with `#` after
//! that prefix are the receiver's own notes.

// A release build is a window application and must not open a console.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod audio;
mod desktop;
#[cfg(test)]
mod flow_tests;
mod helper;
mod hub;
mod input;
mod keys;
mod monitors;
mod pipe;
mod secure;
mod system_input;
mod trust;
mod ui;
mod video;

use std::env;
use std::fs::{self, OpenOptions};
use std::net::{IpAddr, TcpListener, UdpSocket};
use std::path::{self, PathBuf};
use std::sync::{Arc, Mutex};

use chrono::Local;

use hub::Hub;
use secure::Gate;
use trust::Trust;

const DEFAULT_PORT: u16 = 47800;

const USAGE: &str = "\
Usage: conflux-receiver [--port PORT] [--dir DIR] [--data DIR] [--video-encoder NAME]

  --port PORT            port to listen on (default 47800)
  --dir DIR              directory for log files (default logs)
  --data DIR             directory for the key of the receiver and the paired
                         devices (default %LOCALAPPDATA%\\Conflux)
  --video-encoder NAME   ffmpeg encoder for the image (default h264_nvenc)";

struct Options {
    port: u16,
    dir: PathBuf,
    /// Where the key and the paired devices are kept. None means the default.
    data: Option<PathBuf>,
    video_encoder: String,
}

/// A receiver that is listening and writing to its log file.
pub struct Receiver {
    pub hub: Arc<Mutex<Hub>>,
    /// The paired devices, the pairing window and the open connections.
    pub gate: Arc<Mutex<Gate>>,
    pub log_path: PathBuf,
    pub address: Option<IpAddr>,
    pub port: u16,
}

fn main() -> eframe::Result {
    // The same program is the helper for the secure desktop, when the
    // scheduled task of the system account starts it as such. It has no
    // window then and listens on no network.
    let arguments: Vec<String> = env::args().skip(1).collect();
    if arguments.first().map(String::as_str) == Some(helper::FLAG) {
        std::process::exit(helper::main(&arguments[1..]));
    }
    // There is no console to report to, so a failed start is shown in the window.
    ui::run(start(arguments.into_iter()))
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

    let data = options.data.or_else(default_data_dir).ok_or_else(|| {
        "Cannot tell where to keep the key of the receiver: LOCALAPPDATA is not set. Name a \n         directory with --data."
            .to_string()
    })?;
    let trust = Trust::load(&data)?;
    let config = secure::server_config(&trust)?;
    let paired = trust.devices.len();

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
    hub.note(&format!(
        "{paired} paired devices, kept with the key of the receiver in {}",
        data.display()
    ));
    let hub = Arc::new(Mutex::new(hub));
    // The tests start receivers too, and none of them is to reach for the
    // helper of the PC it runs on.
    if !cfg!(test) {
        let link = desktop::Link::start(Arc::clone(&hub));
        hub::lock(&hub).desktop = link;
    }
    let gate = Arc::new(Mutex::new(Gate::new(trust)));
    hub::serve(listener, Arc::clone(&hub), Arc::clone(&gate), config);
    Ok(Receiver {
        hub,
        gate,
        log_path,
        address: local_address(),
        port: options.port,
    })
}

fn parse_args(mut args: impl Iterator<Item = String>) -> Result<Options, String> {
    let mut options = Options {
        port: DEFAULT_PORT,
        dir: PathBuf::from("logs"),
        data: None,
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
            "--data" => {
                let value = args
                    .next()
                    .ok_or_else(|| invalid("Missing value after --data".to_string()))?;
                options.data = Some(PathBuf::from(value));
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

/// The directory of the user for the data of programs, with one for Conflux in it.
fn default_data_dir() -> Option<PathBuf> {
    env::var_os("LOCALAPPDATA").map(|base| PathBuf::from(base).join("Conflux"))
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
    fn starts_with_a_key_of_its_own_and_nobody_paired() {
        let logs = trust::tests::scratch_dir("start-logs");
        let data = trust::tests::scratch_dir("start-data");
        let options = [
            "--port",
            "0",
            "--dir",
            logs.to_str().unwrap(),
            "--data",
            data.to_str().unwrap(),
        ];
        let receiver = start(args(&options)).ok().unwrap();
        assert!(data.join("receiver-key.der").exists());
        assert!(data.join("receiver-certificate.der").exists());
        let first_key = hub::lock_gate(&receiver.gate).trust.fingerprint;
        assert!(hub::lock_gate(&receiver.gate).trust.devices.is_empty());
        let notes: Vec<String> = hub::lock(&receiver.hub)
            .events
            .iter()
            .map(|event| event.message.clone())
            .collect();
        assert!(notes[1].starts_with("0 paired devices"), "{notes:?}");

        // The next start finds the same key.
        let again = start(args(&options)).ok().unwrap();
        assert_eq!(hub::lock_gate(&again.gate).trust.fingerprint, first_key);
    }

    #[test]
    fn parses_arguments() {
        let defaults = parse_args(args(&[])).ok().unwrap();
        assert_eq!(defaults.port, DEFAULT_PORT);
        assert_eq!(defaults.dir, PathBuf::from("logs"));

        assert_eq!(defaults.data, None);

        let custom = parse_args(args(&["--port", "5000", "--dir", "out", "--data", "keys"]))
            .ok()
            .unwrap();
        assert_eq!(custom.port, 5000);
        assert_eq!(custom.dir, PathBuf::from("out"));
        assert_eq!(custom.data, Some(PathBuf::from("keys")));

        assert!(
            parse_args(args(&["--port", "abc"])).is_err_and(|e| e.starts_with("Invalid port: abc"))
        );
        assert!(parse_args(args(&["--port"])).is_err_and(|e| e.starts_with("Missing value")));
        assert!(parse_args(args(&["--nope"])).is_err_and(|e| e.starts_with("Unknown argument")));
    }
}
