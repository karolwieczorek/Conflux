//! Receives log lines from the Conflux Android probe over TCP, appends them to
//! a file and prints them to the console.
//!
//! Every line is written to the file as received, prefixed with the PC receive
//! time in milliseconds since the Unix epoch. Lines starting with `#` after
//! that prefix are the receiver's own notes.

use std::env;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, BufReader, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const DEFAULT_PORT: u16 = 47800;

const USAGE: &str = "\
Usage: conflux-receiver [--port PORT] [--dir DIR] [--verbose]

  --port PORT    port to listen on (default 47800)
  --dir DIR      directory for log files (default logs)
  --verbose      also print every movement event to the console";

struct Options {
    port: u16,
    dir: PathBuf,
    verbose: bool,
}

struct Sink {
    file: File,
    verbose: bool,
    /// Movement lines written to the file but not yet reported in the console.
    quiet_lines: u64,
    /// Last sequence number seen. Kept across connections, so lines lost when
    /// a connection drops show up as a gap after the reconnect.
    last_seq: Option<u64>,
}

impl Sink {
    /// Appends one record to the file. Unbuffered, so nothing is lost when the
    /// receiver is stopped with Ctrl+C.
    fn write(&mut self, body: &[u8]) {
        let mut record = Vec::with_capacity(body.len() + 16);
        record.extend_from_slice(now_ms().to_string().as_bytes());
        record.push(b'\t');
        record.extend_from_slice(body);
        record.push(b'\n');
        if let Err(error) = self.file.write_all(&record) {
            eprintln!("Failed to write to the log file: {error}");
        }
    }

    /// Records a note from the receiver itself.
    fn note(&mut self, text: &str) {
        self.report_quiet_lines();
        println!("# {text}");
        self.write(format!("#\t{text}").as_bytes());
    }

    fn report_quiet_lines(&mut self) {
        if self.quiet_lines > 0 {
            println!("        … movement events: {}", self.quiet_lines);
            self.quiet_lines = 0;
        }
    }

    fn accept(&mut self, raw: &[u8]) {
        let text = String::from_utf8_lossy(raw);
        let Some(line) = Line::parse(&text) else {
            self.write(raw);
            self.report_quiet_lines();
            println!("{text}");
            return;
        };

        // A lower number means the app was restarted, which is not a gap.
        if let Some(last) = self.last_seq
            && line.seq > last + 1
        {
            self.note(&format!(
                "sequence gap: {} lines missing after seq {last}",
                line.seq - last - 1
            ));
        }
        self.last_seq = Some(line.seq);
        self.write(raw);

        // Printing every movement event would slow the receiver down enough to
        // stall the phone, so the console only gets a count.
        if line.is_movement() && !self.verbose {
            self.quiet_lines += 1;
        } else {
            self.report_quiet_lines();
            println!("{:>7} {:<9} {}", line.seq, line.tag, line.message);
        }
    }
}

/// One line of the probe's format: seq, wall clock, uptime, tag, message.
struct Line<'a> {
    seq: u64,
    tag: &'a str,
    message: &'a str,
}

impl<'a> Line<'a> {
    fn parse(text: &'a str) -> Option<Self> {
        let mut fields = text.splitn(5, '\t');
        let seq = fields.next()?.parse().ok()?;
        let _wall_clock_ms = fields.next()?;
        let _uptime_us = fields.next()?;
        let tag = fields.next()?;
        let message = fields.next()?;
        Some(Line { seq, tag, message })
    }

    fn is_movement(&self) -> bool {
        matches!(self.tag, "CAP" | "UNCAP")
            && (self.message.starts_with("act=ACTION_MOVE ")
                || self.message.starts_with("act=ACTION_HOVER_MOVE "))
    }
}

fn main() -> ExitCode {
    let options = match parse_args(env::args().skip(1)) {
        Ok(Some(options)) => options,
        Ok(None) => {
            println!("{USAGE}");
            return ExitCode::SUCCESS;
        }
        Err(message) => {
            eprintln!("{message}\n\n{USAGE}");
            return ExitCode::from(2);
        }
    };
    match run(options) {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("Error: {error}");
            ExitCode::FAILURE
        }
    }
}

/// Returns `None` when help was requested.
fn parse_args(mut args: impl Iterator<Item = String>) -> Result<Option<Options>, String> {
    let mut options = Options {
        port: DEFAULT_PORT,
        dir: PathBuf::from("logs"),
        verbose: false,
    };
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--port" => {
                let value = args.next().ok_or("Missing value after --port")?;
                options.port = value
                    .parse()
                    .map_err(|_| format!("Invalid port: {value}"))?;
            }
            "--dir" => {
                options.dir = PathBuf::from(args.next().ok_or("Missing value after --dir")?);
            }
            "--verbose" => options.verbose = true,
            "--help" | "-h" => return Ok(None),
            other => return Err(format!("Unknown argument: {other}")),
        }
    }
    Ok(Some(options))
}

fn run(options: Options) -> io::Result<()> {
    fs::create_dir_all(&options.dir)?;
    let path = options.dir.join(format!("conflux-{}.log", file_stamp()));
    let file = OpenOptions::new().create(true).append(true).open(&path)?;
    let listener = TcpListener::bind(("0.0.0.0", options.port))?;

    println!("Writing to: {}", path.display());
    match local_address() {
        Some(ip) => println!("Address to enter on the phone: {ip}:{}", options.port),
        None => println!("Listening on port {}", options.port),
    }
    println!("Stop with Ctrl+C\n");

    let sink = Arc::new(Mutex::new(Sink {
        file,
        verbose: options.verbose,
        quiet_lines: 0,
        last_seq: None,
    }));

    // Reports the movement count once a second while nothing else is printed.
    let ticker = Arc::clone(&sink);
    thread::spawn(move || {
        loop {
            thread::sleep(Duration::from_secs(1));
            lock(&ticker).report_quiet_lines();
        }
    });

    for stream in listener.incoming() {
        match stream {
            Ok(stream) => {
                let sink = Arc::clone(&sink);
                thread::spawn(move || handle_client(stream, sink));
            }
            Err(error) => eprintln!("Failed to accept a connection: {error}"),
        }
    }
    Ok(())
}

fn handle_client(stream: TcpStream, sink: Arc<Mutex<Sink>>) {
    let peer = stream
        .peer_addr()
        .map(|address: SocketAddr| address.to_string())
        .unwrap_or_else(|_| "?".to_string());
    lock(&sink).note(&format!("connected from {peer}"));

    let mut reader = BufReader::new(stream);
    let mut line = Vec::new();
    let reason = loop {
        line.clear();
        match reader.read_until(b'\n', &mut line) {
            Ok(0) => break "the phone closed the connection".to_string(),
            Ok(_) => {}
            Err(error) => break error.to_string(),
        }
        if line.last() == Some(&b'\n') {
            line.pop();
        }
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        lock(&sink).accept(&line);
    };
    lock(&sink).note(&format!("disconnected from {peer}: {reason}"));
}

/// A panic in one connection thread must not stop the others from logging.
fn lock(sink: &Mutex<Sink>) -> MutexGuard<'_, Sink> {
    sink.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// The address of the interface used for outgoing traffic, which is normally
/// the one the phone can reach. Connecting a UDP socket sends no packet.
fn local_address() -> Option<IpAddr> {
    let socket = UdpSocket::bind(("0.0.0.0", 0)).ok()?;
    socket.connect(("192.0.2.1", 9)).ok()?;
    socket.local_addr().ok().map(|address| address.ip())
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis() as u64)
        .unwrap_or(0)
}

/// UTC timestamp for the log file name, for example `20261122-023501Z`.
fn file_stamp() -> String {
    let seconds = now_ms() / 1000;
    let (year, month, day) = civil_from_days((seconds / 86_400) as i64);
    let rest = seconds % 86_400;
    format!(
        "{year:04}{month:02}{day:02}-{:02}{:02}{:02}Z",
        rest / 3600,
        rest % 3600 / 60,
        rest % 60
    )
}

/// Converts days since 1970-01-01 to (year, month, day) in the Gregorian
/// calendar. The standard library has no calendar, and this is the only date
/// arithmetic the receiver needs.
fn civil_from_days(days: i64) -> (i64, i64, i64) {
    let shifted = days + 719_468;
    let era = shifted.div_euclid(146_097);
    let day_of_era = shifted.rem_euclid(146_097);
    let year_of_era =
        (day_of_era - day_of_era / 1_460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_index = (5 * day_of_year + 2) / 153;
    let day = day_of_year - (153 * month_index + 2) / 5 + 1;
    let month = if month_index < 10 { month_index + 3 } else { month_index - 9 };
    let year = year_of_era + era * 400 + if month <= 2 { 1 } else { 0 };
    (year, month, day)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_days_to_dates() {
        assert_eq!(civil_from_days(0), (1970, 1, 1));
        assert_eq!(civil_from_days(59), (1970, 3, 1));
        assert_eq!(civil_from_days(11_016), (2000, 2, 29));
        assert_eq!(civil_from_days(20_779), (2026, 11, 22));
    }

    #[test]
    fn parses_probe_lines() {
        let line = Line::parse("12\t1795312345678\t123456\tCAP\tact=ACTION_MOVE src=0x20004").unwrap();
        assert_eq!(line.seq, 12);
        assert_eq!(line.tag, "CAP");
        assert!(line.is_movement());

        let button = Line::parse("13\t1\t2\tCAP\tact=ACTION_BUTTON_PRESS src=0x20004").unwrap();
        assert!(!button.is_movement());

        assert!(Line::parse("not a probe line").is_none());
    }
}
