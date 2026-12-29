//! What the node knows about the phone: the lines it sent, the log file
//! they go to, the state of the input channel, and the server behind them,
//! which lets in only the devices that are paired.

use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Cursor, ErrorKind, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use chrono::{DateTime, Local};
use rustls::ServerConfig;

use crate::audio;
use crate::desktop::Link;
use crate::input::{self, Message};
use crate::secure::{self, Cut, Gate, Stream};
use crate::trust::{Attempt, Fingerprint, Standing};
use crate::video;

/// How many events are kept for the window. The log file keeps everything.
const MAX_EVENTS: usize = 2_000;

/// How long a new connection may take over the handshake and the bytes that
/// identify it.
const FIRST_BYTES_TIMEOUT: Duration = Duration::from_secs(5);

/// How often the pairings are looked at for one whose week is over.
const WATCH_INTERVAL: Duration = Duration::from_secs(1);

/// How long a log connection waits for a line before it looks up.
const LOG_WAIT: Duration = Duration::from_secs(1);

/// The version of this node, without the `v` it is written with.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Starts a connection that asks what this node is, described in
/// docs/info-protocol.md.
const INFO_MAGIC: [u8; 4] = *b"CFXQ";

/// A line worth showing: anything from the phone except movement, plus the
/// node's own notes (tag `#`), lines it could not parse (tag `?`) and
/// button and wheel input (tag `INPUT`).
pub struct Event {
    pub time: DateTime<Local>,
    pub seq: Option<u64>,
    pub tag: String,
    pub message: String,
}

pub struct Connection {
    pub peer: String,
    pub since: Instant,
}

pub struct Disconnect {
    pub peer: String,
    pub reason: String,
    pub at: Instant,
}

/// An image stream being sent to a phone.
pub struct ImageStream {
    pub peer: String,
    pub since: Instant,
    /// Monitor, frame rate, bit rate and encoder, for the window.
    pub description: String,
    pub frames: u64,
    pub bytes: u64,
    /// Pictures dropped because the network could not keep up.
    pub dropped: u64,
}

pub struct Hub {
    writer: Box<dyn Write + Send>,
    /// Last sequence number seen. Kept across connections, so lines lost when
    /// a connection drops show up as a gap after the reconnect.
    last_seq: Option<u64>,
    on_change: Option<Box<dyn Fn() + Send>>,

    pub connections: Vec<Connection>,
    pub last_disconnect: Option<Disconnect>,
    /// Phone model and Android version from the last `SESSION` line.
    pub phone: Option<String>,
    /// Pointer capture state reported by the app.
    pub capture: Option<bool>,
    pub lines: u64,
    pub movement_lines: u64,
    pub missing_lines: u64,
    pub write_error: Option<String>,
    pub events: VecDeque<Event>,

    /// The input connection, if the phone has one open.
    pub input: Option<Connection>,
    pub last_input_disconnect: Option<Disconnect>,
    /// Input messages received, not counting pings.
    pub input_messages: u64,
    /// Whether input is applied to this PC or only counted.
    pub apply_input: bool,

    /// The image stream, if a phone is showing the screen.
    pub image: Option<ImageStream>,
    pub last_image_end: Option<Disconnect>,
    /// The ffmpeg encoder used for the image.
    pub video_encoder: String,

    /// The connection to the helper that shows the secure desktop.
    pub desktop: Arc<Link>,
}

impl Hub {
    pub fn new(writer: Box<dyn Write + Send>) -> Self {
        Hub {
            writer,
            last_seq: None,
            on_change: None,
            connections: Vec::new(),
            last_disconnect: None,
            phone: None,
            capture: None,
            lines: 0,
            movement_lines: 0,
            missing_lines: 0,
            write_error: None,
            events: VecDeque::new(),
            input: None,
            last_input_disconnect: None,
            input_messages: 0,
            apply_input: true,
            image: None,
            last_image_end: None,
            video_encoder: video::DEFAULT_ENCODER.to_string(),
            desktop: Link::none(),
        }
    }

    /// Registers a callback that runs after every change, for repainting.
    pub fn set_on_change(&mut self, callback: impl Fn() + Send + 'static) {
        self.on_change = Some(Box::new(callback));
    }

    pub fn connected(&mut self, peer: &str) {
        self.connections.push(Connection {
            peer: peer.to_string(),
            since: Instant::now(),
        });
        self.note(&format!("connected from {peer}"));
    }

    pub fn disconnected(&mut self, peer: &str, reason: &str) {
        if let Some(index) = self.connections.iter().position(|c| c.peer == peer) {
            self.connections.remove(index);
        }
        self.last_disconnect = Some(Disconnect {
            peer: peer.to_string(),
            reason: reason.to_string(),
            at: Instant::now(),
        });
        self.note(&format!("disconnected from {peer}: {reason}"));
    }

    /// Takes one line as received from the phone, without the line ending.
    pub fn accept(&mut self, raw: &[u8]) {
        self.lines += 1;
        let text = String::from_utf8_lossy(raw);
        let Some(line) = Line::parse(&text) else {
            self.write(raw);
            self.push_event(None, "?", &text);
            self.changed();
            return;
        };

        // A lower number means the app was restarted, which is not a gap.
        if let Some(last) = self.last_seq
            && line.seq > last + 1
        {
            let missing = line.seq - last - 1;
            self.missing_lines += missing;
            self.note(&format!(
                "sequence gap: {missing} lines missing after seq {last}"
            ));
        }
        self.last_seq = Some(line.seq);
        self.write(raw);

        match line.tag {
            "SESSION" => {
                self.phone = Some(describe_phone(line.message));
                self.capture = Some(false);
            }
            "CAPTURE" if line.message.starts_with("state=on") => self.capture = Some(true),
            "CAPTURE" if line.message.starts_with("state=off") => self.capture = Some(false),
            _ => {}
        }

        // Movement arrives hundreds of times a second, so it is only counted.
        if line.is_movement() {
            self.movement_lines += 1;
        } else {
            self.push_event(Some(line.seq), line.tag, line.message);
        }
        self.changed();
    }

    pub fn input_connected(&mut self, peer: &str) {
        self.input = Some(Connection {
            peer: peer.to_string(),
            since: Instant::now(),
        });
        self.note(&format!("input connected from {peer}"));
    }

    /// `released` is how many buttons and keys were still down.
    pub fn input_disconnected(&mut self, peer: &str, reason: &str, released: usize) {
        // A newer connection may already have taken the place of this one.
        if self.input.as_ref().is_some_and(|input| input.peer == peer) {
            self.input = None;
        }
        self.last_input_disconnect = Some(Disconnect {
            peer: peer.to_string(),
            reason: reason.to_string(),
            at: Instant::now(),
        });
        self.note(&format!(
            "input disconnected from {peer}: {reason}, released {released} buttons and keys"
        ));
    }

    /// Counts an input message and returns whether it should be applied.
    pub fn input_message(&mut self, message: &Message) -> bool {
        if !matches!(message, Message::Ping(_)) {
            self.input_messages += 1;
            if let Some(text) = message.describe() {
                self.push_event(None, "INPUT", &text);
            }
            self.changed();
        }
        self.apply_input
    }

    pub fn image_started(&mut self, peer: &str, description: &str) {
        self.image = Some(ImageStream {
            peer: peer.to_string(),
            since: Instant::now(),
            description: description.to_string(),
            frames: 0,
            bytes: 0,
            dropped: 0,
        });
        self.note(&format!("image started for {peer}: {description}"));
    }

    /// Counts a picture that was sent. It does not ask for a repaint, because
    /// the window refreshes often enough for counters by itself.
    pub fn image_frame(&mut self, bytes: usize, dropped: u64) {
        if let Some(image) = &mut self.image {
            image.frames += 1;
            image.bytes += bytes as u64;
            image.dropped = dropped;
        }
    }

    pub fn image_ended(&mut self, peer: &str, reason: &str) {
        let Some(image) = self.image.take_if(|image| image.peer == peer) else {
            return;
        };
        self.last_image_end = Some(Disconnect {
            peer: peer.to_string(),
            reason: reason.to_string(),
            at: Instant::now(),
        });
        self.note(&format!(
            "image ended for {peer}: {reason}, sent {} pictures, dropped {}",
            image.frames, image.dropped
        ));
    }

    /// Records a note from the node itself.
    pub fn note(&mut self, text: &str) {
        self.write(format!("#\t{text}").as_bytes());
        self.push_event(None, "#", text);
        self.changed();
    }

    /// Appends one record to the log, prefixed with the PC receive time.
    /// Unbuffered, so nothing is lost when the node is closed.
    fn write(&mut self, body: &[u8]) {
        let mut record = Vec::with_capacity(body.len() + 16);
        record.extend_from_slice(now_ms().to_string().as_bytes());
        record.push(b'\t');
        record.extend_from_slice(body);
        record.push(b'\n');
        if let Err(error) = self.writer.write_all(&record) {
            self.write_error = Some(error.to_string());
        }
    }

    fn push_event(&mut self, seq: Option<u64>, tag: &str, message: &str) {
        if self.events.len() == MAX_EVENTS {
            self.events.pop_front();
        }
        self.events.push_back(Event {
            time: Local::now(),
            seq,
            tag: tag.to_string(),
            message: message.to_string(),
        });
    }

    fn changed(&self) {
        if let Some(callback) = &self.on_change {
            callback();
        }
    }
}

/// One line of the log of a remote: seq, wall clock, uptime, tag, message.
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

fn describe_phone(session: &str) -> String {
    let get = |key| field(session, key).unwrap_or("?");
    format!(
        "{} {}, Android {} (SDK {}), app {}",
        get("manufacturer"),
        get("model"),
        get("android"),
        get("sdk"),
        get("app")
    )
}

/// The value of `key=value` or `key="quoted value"` in a log message.
fn field<'a>(message: &'a str, key: &str) -> Option<&'a str> {
    let mut rest = message;
    loop {
        let start = rest.find(key)?;
        let at_word_start = start == 0 || rest.as_bytes()[start - 1] == b' ';
        let after_key = &rest[start + key.len()..];
        if at_word_start && let Some(value) = after_key.strip_prefix('=') {
            return Some(match value.strip_prefix('"') {
                Some(quoted) => quoted.split('"').next().unwrap_or(quoted),
                None => value.split(' ').next().unwrap_or(value),
            });
        }
        rest = after_key;
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis() as u64)
        .unwrap_or(0)
}

/// A panic in one connection thread must not stop the others or the window.
pub fn lock(hub: &Mutex<Hub>) -> MutexGuard<'_, Hub> {
    hub.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Accepts connections on a background thread, one more thread per phone,
/// and ends the connections of a device when its pairing ends.
pub fn serve(
    listener: TcpListener,
    hub: Arc<Mutex<Hub>>,
    gate: Arc<Mutex<Gate>>,
    config: Arc<ServerConfig>,
) {
    {
        let hub = Arc::clone(&hub);
        let gate = Arc::clone(&gate);
        thread::spawn(move || {
            loop {
                thread::sleep(WATCH_INTERVAL);
                end_pairings(&hub, &gate, unix_now());
            }
        });
    }
    thread::spawn(move || {
        for stream in listener.incoming() {
            match stream {
                Ok(stream) => {
                    let hub = Arc::clone(&hub);
                    let gate = Arc::clone(&gate);
                    let config = Arc::clone(&config);
                    thread::spawn(move || handle_client(stream, &hub, &gate, &config));
                }
                Err(error) => lock(&hub).note(&format!("failed to accept a connection: {error}")),
            }
        }
    });
}

/// Closes the open connections of every device whose week is over.
fn end_pairings(hub: &Mutex<Hub>, gate: &Mutex<Gate>, now: u64) {
    let mut ended = Vec::new();
    {
        let mut gate = lock_gate(gate);
        for device in gate.trust.ended(now) {
            let closed = gate.close_links(&device);
            if closed > 0 {
                let name = gate
                    .trust
                    .name_of(&device)
                    .unwrap_or("a device")
                    .to_string();
                ended.push((name, closed));
            }
        }
    }
    for (name, closed) in ended {
        lock(hub).note(&format!(
            "the pairing of {name} has ended after a week: closed {closed} of its connections"
        ));
    }
}

/// Removes a device from the paired ones and closes its connections at once.
pub fn remove_device(hub: &mut Hub, gate: &mut Gate, device: &Fingerprint) {
    let name = gate.trust.name_of(device).unwrap_or("a device").to_string();
    let closed = gate.close_links(device);
    gate.trust.remove(device);
    hub.note(&format!(
        "{name} was removed from the paired devices: closed {closed} of its connections"
    ));
}

pub fn lock_gate(gate: &Mutex<Gate>) -> MutexGuard<'_, Gate> {
    gate.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

pub fn unix_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_secs())
        .unwrap_or(0)
}

/// Writes a refusal to the log, unless the same one was written a moment ago.
fn refuse(hub: &Mutex<Hub>, gate: &Mutex<Gate>, peer: &str, reason: &str) {
    let news = lock_gate(gate).refuse(peer, reason);
    if news {
        lock(hub).note(&format!("refused a connection from {peer}: {reason}"));
    }
}

fn handle_client(tcp: TcpStream, hub: &Mutex<Hub>, gate: &Mutex<Gate>, config: &Arc<ServerConfig>) {
    let peer = tcp
        .peer_addr()
        .map(|address| address.to_string())
        .unwrap_or_else(|_| "?".to_string());

    // The first exchange is small and has to be quick, so nothing waits.
    let _ = tcp.set_nodelay(true);
    let _ = tcp.set_read_timeout(Some(FIRST_BYTES_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(FIRST_BYTES_TIMEOUT));
    // A second handle on the connection, to close it from outside. Without
    // it the connection could not be ended, so it is not taken.
    let socket = match tcp.try_clone() {
        Ok(socket) => socket,
        Err(error) => {
            lock(hub).note(&format!(
                "a connection from {peer} failed to start: {error}"
            ));
            return;
        }
    };

    let mut stream = match secure::accept(config, tcp) {
        Ok(stream) => stream,
        Err(reason) => return refuse(hub, gate, &peer, &reason),
    };
    let Some(device) = secure::device_of(&stream) else {
        return refuse(hub, gate, &peer, "it showed no certificate");
    };
    // Every connection opens with a line from the device and one from the
    // node, which says whether the device is paired.
    let hello = match secure::read_line(&mut stream) {
        Ok(hello) => hello,
        Err(error) => {
            return refuse(hub, gate, &peer, &format!("it sent no first line: {error}"));
        }
    };
    let app = secure::value(&hello, "app").unwrap_or("?").to_string();
    let key_exchange = secure::key_exchange(&stream);

    let now = unix_now();
    let (standing, pairing_open) = {
        let mut gate = lock_gate(gate);
        let standing = gate.trust.standing(&device, now);
        if matches!(standing, Standing::Paired { .. }) {
            gate.trust.seen(&device, now, &app, &key_exchange);
        }
        (standing, gate.trust.window_open())
    };
    let answer = match standing {
        Standing::Paired { ends_at } => {
            format!("receiver={VERSION} paired=1 ends={ends_at} kx={key_exchange}\n")
        }
        Standing::Ended | Standing::Unknown => format!(
            "receiver={VERSION} paired=0 reason={} pairing={}\n",
            if standing == Standing::Ended {
                "ended"
            } else {
                "unknown"
            },
            if pairing_open { "open" } else { "closed" },
        ),
    };
    if secure::send(&mut stream, answer.as_bytes()).is_err() {
        return;
    }

    // Everything arrives on the same port. Input, image, sound, info and
    // pairing connections start with a magic number, a log connection with
    // a line of text.
    let mut first = [0u8; input::MAGIC.len()];
    let paired = matches!(standing, Standing::Paired { .. });
    if let Err(error) = stream.read_exact(&mut first) {
        // A device that is not paired asks, hears no, and goes.
        if paired {
            lock(hub).note(&format!("{peer} connected but sent nothing: {error}"));
        } else {
            refuse(hub, gate, &peer, not_paired(&standing));
        }
        return;
    }

    if first == secure::PAIR_MAGIC {
        pair(&mut stream, &device, &peer, hub, gate, now);
    } else if !paired {
        refuse(hub, gate, &peer, not_paired(&standing));
    } else {
        let _ = stream.sock.set_read_timeout(None);
        let _ = stream.sock.set_write_timeout(None);
        let (link, cut) = lock_gate(gate).link(device, socket);
        if first == input::MAGIC {
            input::run(&mut stream, &peer, hub, &cut);
        } else if first == video::MAGIC {
            video::run(&mut stream, &peer, hub, &cut);
        } else if first == audio::MAGIC {
            audio::run(&mut stream, &peer, hub, &cut);
        } else if first == INFO_MAGIC {
            answer_info(&mut stream);
        } else {
            // A log connection only waits for lines, so it looks up now
            // and then whether the node has ended it.
            let _ = stream.sock.set_read_timeout(Some(LOG_WAIT));
            receive_logs(Cursor::new(first).chain(&mut stream), &peer, hub, &cut);
        }
        lock_gate(gate).unlink(link);
    }
    secure::finish(&mut stream);
}

/// Why a device that is not paired is turned away, for the log and the window.
fn not_paired(standing: &Standing) -> &'static str {
    match standing {
        Standing::Ended => "its pairing has ended, and it has to be paired again",
        _ => "it is not paired",
    }
}

/// Serves a connection that pairs a device. The code never reaches the log.
fn pair(
    stream: &mut Stream,
    device: &Fingerprint,
    peer: &str,
    hub: &Mutex<Hub>,
    gate: &Mutex<Gate>,
    now: u64,
) {
    let (name, proof) = match secure::read_pairing(stream) {
        Ok(request) => request,
        Err(error) => {
            // Without a proof this was no try, so it does not count as one.
            lock(hub).note(&format!("{peer} began to pair and sent no proof: {error}"));
            return;
        }
    };
    let attempt = lock_gate(gate)
        .trust
        .try_pair(device, &name, &proof, peer, now);
    let note = match &attempt {
        Attempt::Paired { .. } => format!("paired a device from {peer}: {name}"),
        Attempt::WrongCode { tries_left: 0 } => format!(
            "wrong pairing code from {peer}. That was the third wrong try, so the code no \
             longer works. Make a new code in the pairing window."
        ),
        Attempt::WrongCode { tries_left } => {
            format!("wrong pairing code from {peer}, {tries_left} tries left")
        }
        Attempt::NotOpen => format!(
            "{peer} tried to pair, and the pairing window is closed. Open it with the \
             button Pair a device."
        ),
        Attempt::Stopped => format!(
            "{peer} tried to pair with a code that had three wrong tries. Make a new code \
             in the pairing window."
        ),
    };
    lock(hub).note(&note);
    let _ = secure::send(stream, &secure::pairing_reply(&attempt));
}

/// Tells the phone what this node is and ends the connection. It is not
/// noted in the log, because the app asks on every connect.
fn answer_info(stream: &mut Stream) {
    // The byte after the magic number is the version of the question. There
    // is one so far, and a later one must still be content with this answer.
    let mut version = [0u8; 1];
    let _ = stream.sock.set_read_timeout(Some(FIRST_BYTES_TIMEOUT));
    if stream.read_exact(&mut version).is_ok() {
        let _ = secure::send(stream, info_line().as_bytes());
    }
}

/// The answer to an info connection: the version of the node and of the
/// protocols it speaks. The key of the first is `receiver`, the former name of
/// the node, which every remote looks for.
pub fn info_line() -> String {
    format!(
        "receiver={VERSION} input={} image={} audio={}\n",
        input::VERSION,
        video::VERSION,
        audio::VERSION
    )
}

/// Takes log lines until the connection ends. `cut` says whether the node
/// ended it. It is looked at whenever the wait for a line runs out, and
/// before a line is taken.
fn receive_logs(source: impl Read, peer: &str, hub: &Mutex<Hub>, cut: &Cut) {
    lock(hub).connected(peer);

    let mut reader = BufReader::new(source);
    let mut line = Vec::new();
    let reason = loop {
        match reader.read_until(b'\n', &mut line) {
            Ok(0) => break "the phone closed the connection".to_string(),
            Ok(_) => {}
            // Nothing came for a while, which is no fault. What was read of
            // a line so far stays in `line` for the next round.
            Err(error) if matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
                if cut.is_set() {
                    break secure::ENDED_BY_NODE.to_string();
                }
                continue;
            }
            // A phone that is switched off or loses the network ends the
            // connection without the goodbye of TLS.
            Err(error) if error.kind() == ErrorKind::UnexpectedEof => {
                break "the phone closed the connection".to_string();
            }
            Err(error) => break error.to_string(),
        }
        if cut.is_set() {
            break secure::ENDED_BY_NODE.to_string();
        }
        if line.last() == Some(&b'\n') {
            line.pop();
        }
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        lock(hub).accept(&line);
        line.clear();
    };
    lock(hub).disconnected(peer, &reason);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io;

    /// A writer whose content the test can read back.
    #[derive(Clone, Default)]
    struct Shared(Arc<Mutex<Vec<u8>>>);

    impl Write for Shared {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            self.0.lock().unwrap().extend_from_slice(bytes);
            Ok(bytes.len())
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    fn line(seq: u64, tag: &str, message: &str) -> Vec<u8> {
        format!("{seq}\t1795312345678\t100\t{tag}\t{message}").into_bytes()
    }

    #[test]
    fn info_names_the_node_and_its_protocols() {
        // The app reads the same line in NodeInfo.kt.
        assert_eq!(
            info_line(),
            format!(
                "receiver={} input=2 image=2 audio=1\n",
                env!("CARGO_PKG_VERSION")
            )
        );
    }

    #[test]
    fn parses_log_lines() {
        let movement = Line::parse("12\t1\t2\tCAP\tact=ACTION_MOVE src=0x20004").unwrap();
        assert_eq!((movement.seq, movement.tag), (12, "CAP"));
        assert!(movement.is_movement());

        let button = Line::parse("13\t1\t2\tCAP\tact=ACTION_BUTTON_PRESS src=0x20004").unwrap();
        assert!(!button.is_movement());

        assert!(Line::parse("not a log line").is_none());
    }

    #[test]
    fn reads_plain_and_quoted_fields() {
        let message = r#"start app=0.1 manufacturer="Xiaomi" model="POCO F5" android=15 sdk=35"#;
        assert_eq!(field(message, "app"), Some("0.1"));
        assert_eq!(field(message, "model"), Some("POCO F5"));
        assert_eq!(field(message, "sdk"), Some("35"));
        assert_eq!(field(message, "missing"), None);
        // "id" must not match inside "android".
        assert_eq!(field("android=15 id=7", "id"), Some("7"));
        assert_eq!(
            describe_phone(message),
            "Xiaomi POCO F5, Android 15 (SDK 35), app 0.1"
        );
    }

    #[test]
    fn counts_lines_and_keeps_movement_out_of_the_event_list() {
        let mut hub = Hub::new(Box::new(io::sink()));
        hub.accept(&line(
            1,
            "SESSION",
            r#"start app=0.1 manufacturer="A" model="B" android=15 sdk=35"#,
        ));
        hub.accept(&line(2, "CAPTURE", "state=on heldButtons=0x0"));
        hub.accept(&line(3, "CAP", "act=ACTION_MOVE src=0x20004 x=1.0"));
        hub.accept(&line(4, "CAP", "act=ACTION_BUTTON_PRESS src=0x20004"));

        assert_eq!(hub.lines, 4);
        assert_eq!(hub.movement_lines, 1);
        assert_eq!(hub.capture, Some(true));
        assert_eq!(
            hub.phone.as_deref(),
            Some("A B, Android 15 (SDK 35), app 0.1")
        );
        let tags: Vec<&str> = hub.events.iter().map(|event| event.tag.as_str()).collect();
        assert_eq!(tags, ["SESSION", "CAPTURE", "CAP"]);
    }

    #[test]
    fn reports_gaps_but_not_restarts() {
        let mut hub = Hub::new(Box::new(io::sink()));
        hub.accept(&line(4, "KEY", "act=DOWN"));
        hub.accept(&line(7, "KEY", "act=UP"));
        assert_eq!(hub.missing_lines, 2);
        assert_eq!(hub.events[1].tag, "#");
        assert!(
            hub.events[1]
                .message
                .contains("2 lines missing after seq 4")
        );

        hub.accept(&line(1, "SESSION", "start"));
        assert_eq!(hub.missing_lines, 2);
    }

    #[test]
    fn writes_every_line_with_a_receive_time_and_notes_before_the_line() {
        let log = Shared::default();
        let mut hub = Hub::new(Box::new(log.clone()));
        hub.connected("10.0.0.2:5000");
        hub.accept(&line(1, "CAP", "act=ACTION_MOVE src=0x20004"));
        hub.accept(&line(3, "KEY", "act=DOWN"));
        hub.accept(b"garbage");
        hub.disconnected("10.0.0.2:5000", "closed");

        let written = String::from_utf8(log.0.lock().unwrap().clone()).unwrap();
        let bodies: Vec<&str> = written
            .lines()
            .map(|record| record.split_once('\t').expect("receive time prefix").1)
            .collect();
        assert_eq!(
            bodies,
            [
                "#\tconnected from 10.0.0.2:5000",
                "1\t1795312345678\t100\tCAP\tact=ACTION_MOVE src=0x20004",
                "#\tsequence gap: 1 lines missing after seq 1",
                "3\t1795312345678\t100\tKEY\tact=DOWN",
                "garbage",
                "#\tdisconnected from 10.0.0.2:5000: closed",
            ]
        );
        assert!(hub.connections.is_empty());
        assert_eq!(
            hub.last_disconnect.as_ref().map(|d| d.reason.as_str()),
            Some("closed")
        );
    }
}
