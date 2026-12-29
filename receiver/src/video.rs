//! The image channel: one monitor of this PC, captured and encoded by ffmpeg
//! and sent to the phone.
//!
//! The wire format is described in `docs/image-protocol.md`.
//!
//! ffmpeg runs only while a phone asks for the image, so the PC captures and
//! encodes nothing otherwise.

use std::fs::File;
use std::io::{self, BufReader, ErrorKind, Read, Write};
use std::os::windows::process::CommandExt;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender, TrySendError};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::desktop::Link;
use crate::hub::{self, Hub};
use crate::monitors::{self, Monitor};
use crate::pipe;
use crate::secure::{self, Cut, Stream};

/// The first bytes of an image connection.
pub const MAGIC: [u8; 4] = *b"CFXV";
pub const VERSION: u8 = 2;

const CONFIG: u8 = 1;
const FRAME: u8 = 2;
const ERROR: u8 = 3;
const KEEP_ALIVE: u8 = 4;
const MONITORS: u8 = 5;

const CODEC_H264: u8 = 1;
const FLAG_KEYFRAME: u8 = 1;

/// The ffmpeg encoder used unless the receiver is started with another one.
pub const DEFAULT_ENCODER: &str = "h264_nvenc";

const DEFAULT_FPS: u8 = 60;
const DEFAULT_BITRATE_KBPS: u32 = 12_000;

/// How many frames may wait for the network. When more pile up, frames are
/// dropped up to the next keyframe, so the image stays current instead of
/// falling behind.
const QUEUE_FRAMES: usize = 30;

/// The quality NVENC aims for, on its scale where lower is better.
const NVENC_QUALITY: &str = "22";

/// A still screen produces no pictures, so this often a keep-alive is sent
/// instead. Writing it is how the receiver notices that the phone has left.
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_millis(500);

/// How often a connection looks whether the input went to another desktop,
/// which is how long the secure desktop can be up before its capture starts.
const LOOK: Duration = Duration::from_millis(50);

/// How many captures of the secure desktop may end without a picture before
/// the connection stops asking for one, until the input is back on the
/// ordinary desktop.
const SECURE_STRIKES: u32 = 2;

/// How long the connection stays with the ordinary capture after that,
/// before it asks for the secure desktop once more. A desktop that is just
/// coming up can refuse its capture for a while.
const SECURE_RETRY: Duration = Duration::from_secs(if cfg!(test) { 2 } else { 5 });

/// How often the capture of the ordinary desktop is started again when it
/// ends without a picture right after the secure desktop went away.
const ORDINARY_RETRIES: u32 = 2;

/// The pause before a capture that just failed is tried again.
const RETRY_PAUSE: Duration = Duration::from_millis(300);

/// How long the end of a capture is waited for after it was told to stop.
const STOP_LIMIT: Duration = Duration::from_secs(2);

/// Keeps ffmpeg from opening a console window next to the receiver's window.
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// What the phone asks for when it opens the connection.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Request {
    monitor: u8,
    fps: u8,
    bitrate_kbps: u32,
}

impl Request {
    /// Zero stands for the default in each field.
    fn read(reader: &mut impl Read) -> io::Result<Request> {
        let mut bytes = [0u8; 6];
        reader.read_exact(&mut bytes)?;
        let fps = if bytes[1] == 0 { DEFAULT_FPS } else { bytes[1] };
        let bitrate = u32::from_le_bytes([bytes[2], bytes[3], bytes[4], bytes[5]]);
        Ok(Request {
            monitor: bytes[0],
            fps: fps.min(120),
            bitrate_kbps: if bitrate == 0 {
                DEFAULT_BITRATE_KBPS
            } else {
                bitrate.clamp(500, 100_000)
            },
        })
    }

    fn describe(&self, encoder: &str, monitors: &[Monitor]) -> String {
        let size = monitors
            .get(usize::from(self.monitor))
            .map(|monitor| format!(" ({}x{})", monitor.width, monitor.height))
            .unwrap_or_default();
        format!(
            "monitor {} of {}{size}, up to {} fps and {} Mbit/s, {encoder}",
            self.monitor + 1,
            monitors.len(),
            self.fps,
            self.bitrate_kbps as f32 / 1000.0
        )
    }
}

/// Tells the phone which monitors exist and which one it is getting.
fn write_monitors(writer: &mut impl Write, monitors: &[Monitor], shown: u8) -> io::Result<()> {
    let monitors = &monitors[..monitors.len().min(usize::from(u8::MAX))];
    let mut message = vec![MONITORS, monitors.len() as u8, shown];
    for monitor in monitors {
        message.extend_from_slice(&monitor.width.to_le_bytes());
        message.extend_from_slice(&monitor.height.to_le_bytes());
        message.push(u8::from(monitor.primary));
    }
    writer.write_all(&message)
}

/// The ffmpeg command line for the ordinary desktop.
fn ffmpeg_args(request: &Request, encoder: &str) -> Vec<String> {
    // This filter sends a picture only when the screen changes, and measured
    // steadier than ddagrab, which repeats pictures of a still screen in bursts.
    let capture = format!(
        "gfxcapture=monitor_idx={}:max_framerate={}:capture_cursor=1",
        request.monitor, request.fps
    );
    encode_args(capture, request.fps, request.bitrate_kbps, encoder)
}

/// The ffmpeg command line for the secure desktop, which the helper runs.
/// Windows Graphics Capture does not work for the system account, so this is
/// Desktop Duplication, told to pass on only pictures that changed. It
/// numbers the monitors in its own way, which on most PCs is the same.
pub fn secure_ffmpeg_args(monitor: u8, fps: u8, bitrate_kbps: u32, encoder: &str) -> Vec<String> {
    let capture = format!("ddagrab=output_idx={monitor}:framerate={fps}:dup_frames=0");
    encode_args(capture, fps, bitrate_kbps, encoder)
}

/// Capture with `capture`, encode for low delay, and write FLV to standard
/// output.
///
/// FLV is used because it frames every picture with its size. A raw H.264
/// stream would show where a picture ends only when the next one starts, which
/// costs a frame of delay.
fn encode_args(capture: String, fps: u8, bitrate_kbps: u32, encoder: &str) -> Vec<String> {
    let bitrate = format!("{bitrate_kbps}k");
    let mut args: Vec<String> = [
        "-hide_banner",
        "-loglevel",
        "error",
        "-nostdin",
        "-f",
        "lavfi",
    ]
    .map(String::from)
    .to_vec();
    if encoder.ends_with("_nvenc") {
        // NVENC takes the captured frames straight from the graphics card.
        args.extend(["-i".to_string(), capture]);
        args.extend(
            [
                "-c:v",
                encoder,
                "-preset",
                "p1",
                "-tune",
                "ull",
                "-zerolatency",
                "1",
                // Without this the encoder holds pictures back until it has
                // several of them.
                "-delay",
                "0",
                // A quality target, because a still screen gets no further
                // pictures that could sharpen a coarse first one. The bit
                // rate asked for only caps it.
                "-rc",
                "vbr",
                "-cq",
                NVENC_QUALITY,
                "-b:v",
                "0",
            ]
            .map(String::from),
        );
        args.extend([
            "-maxrate".to_string(),
            bitrate,
            "-bufsize".to_string(),
            format!("{}k", bitrate_kbps / 2),
        ]);
    } else {
        // Other encoders get the frames copied to main memory, which every
        // one of them accepts.
        args.extend([
            "-i".to_string(),
            format!("{capture},hwdownload,format=bgra"),
        ]);
        args.extend(["-c:v", encoder].map(String::from));
        args.extend([
            "-b:v".to_string(),
            bitrate.clone(),
            "-maxrate".to_string(),
            bitrate,
        ]);
    }
    // No B-frames, because they delay the picture. One keyframe a second, so
    // that a viewer that dropped frames recovers quickly.
    args.extend([
        "-bf".to_string(),
        "0".to_string(),
        "-g".to_string(),
        fps.to_string(),
    ]);
    args.extend(
        [
            "-f",
            "flv",
            "-flvflags",
            "no_duration_filesize",
            "-flush_packets",
            "1",
            "pipe:1",
        ]
        .map(String::from),
    );
    args
}

/// Where the pictures of a connection come from: ffmpeg on the ordinary
/// desktop, or the helper while the input is on another one.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Ordinary,
    Secure,
}

/// What an image connection captures with. The real one is [`Captures`], and
/// the tests put captures of their own in its place.
pub trait Sources {
    /// Whether the input is on a desktop that only the helper captures.
    fn secure(&self) -> bool;
    fn open(&self, kind: Kind, request: &Request) -> io::Result<Box<dyn Source>>;
}

/// One running capture, which writes an FLV stream.
pub trait Source {
    /// The stream. It is taken once.
    fn reader(&mut self) -> Box<dyn Read + Send>;
    /// Ends the stream, whatever its reader waits for. It can be asked twice.
    fn stop(&mut self);
    /// What the capture said about its end, if it said anything.
    fn explanation(&self) -> String;
}

/// The captures of a receiver: ffmpeg for the ordinary desktop, and the
/// helper for the secure one.
struct Captures {
    link: Arc<Link>,
    encoder: String,
}

impl Sources for Captures {
    fn secure(&self) -> bool {
        self.link.secure()
    }

    fn open(&self, kind: Kind, request: &Request) -> io::Result<Box<dyn Source>> {
        Ok(match kind {
            Kind::Ordinary => Box::new(Encoder::start(request, &self.encoder)?),
            Kind::Secure => Box::new(HelperStream {
                pipe: Arc::new(self.link.open_stream(
                    request.monitor,
                    request.fps,
                    request.bitrate_kbps,
                    &self.encoder,
                )?),
            }),
        })
    }
}

/// A running ffmpeg, stopped when the value goes away.
struct Encoder {
    child: Child,
    stderr: StderrTail,
}

impl Encoder {
    fn start(request: &Request, encoder: &str) -> io::Result<Encoder> {
        let mut child = Command::new("ffmpeg")
            .args(ffmpeg_args(request, encoder))
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .map_err(|error| {
                if error.kind() == ErrorKind::NotFound {
                    io::Error::new(
                        ErrorKind::NotFound,
                        "ffmpeg was not found on the PC. Install it and make sure it is in PATH.",
                    )
                } else {
                    io::Error::new(
                        error.kind(),
                        format!("ffmpeg could not be started: {error}"),
                    )
                }
            })?;
        let stderr = child.stderr.take().expect("stderr was piped");
        let stderr = StderrTail::collect(stderr);
        Ok(Encoder { child, stderr })
    }
}

impl Source for Encoder {
    fn reader(&mut self) -> Box<dyn Read + Send> {
        Box::new(self.child.stdout.take().expect("stdout was piped"))
    }

    fn stop(&mut self) {
        let _ = self.child.kill();
    }

    fn explanation(&self) -> String {
        self.stderr.text()
    }
}

impl Drop for Encoder {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// The stream of the secure desktop, which the helper produces and sends
/// through its pipe. The helper stops its ffmpeg when the pipe is closed.
struct HelperStream {
    pipe: Arc<File>,
}

/// Reads from a pipe that another value can still reach, to end the read.
struct PipeRead(Arc<File>);

impl Read for PipeRead {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        (&*self.0).read(buffer)
    }
}

impl Source for HelperStream {
    fn reader(&mut self) -> Box<dyn Read + Send> {
        Box::new(PipeRead(Arc::clone(&self.pipe)))
    }

    fn stop(&mut self) {
        pipe::cancel(&self.pipe);
    }

    fn explanation(&self) -> String {
        // The helper says what happened through the connection that watches it.
        String::new()
    }
}

/// What ffmpeg wrote to standard error, which is where it explains a failure.
#[derive(Clone)]
pub struct StderrTail(Arc<Mutex<String>>);

impl StderrTail {
    pub fn collect(mut stderr: impl Read + Send + 'static) -> StderrTail {
        let tail = StderrTail(Arc::new(Mutex::new(String::new())));
        let shared = tail.clone();
        thread::spawn(move || {
            let mut buffer = [0u8; 1024];
            while let Ok(count) = stderr.read(&mut buffer) {
                if count == 0 {
                    break;
                }
                let mut text = shared.0.lock().unwrap_or_else(|p| p.into_inner());
                text.push_str(&String::from_utf8_lossy(&buffer[..count]));
                // Only the end matters, and a broken ffmpeg can be chatty.
                if text.len() > 2000 {
                    let cut = text.len() - 1500;
                    let cut = (cut..text.len())
                        .find(|&i| text.is_char_boundary(i))
                        .unwrap_or(0);
                    text.drain(..cut);
                }
            }
        });
        tail
    }

    pub fn text(&self) -> String {
        let text = self.0.lock().unwrap_or_else(|p| p.into_inner());
        text.split_whitespace().collect::<Vec<_>>().join(" ")
    }
}

/// One video packet out of ffmpeg, already in the form the phone needs.
#[derive(Debug, PartialEq, Eq)]
enum Packet {
    /// The parameter sets of the stream, as an Annex B byte stream.
    Config(Vec<u8>),
    /// One picture, as an Annex B byte stream.
    Frame {
        keyframe: bool,
        timestamp_ms: u32,
        data: Vec<u8>,
    },
}

const START_CODE: [u8; 4] = [0, 0, 0, 1];

/// Reads the video packets of an FLV stream that carries H.264.
struct Flv<R: Read> {
    reader: R,
    /// Size in bytes of the length in front of each NAL unit, from the config.
    nal_length_size: usize,
}

impl<R: Read> Flv<R> {
    fn open(mut reader: R) -> io::Result<Flv<R>> {
        // Signature, version, flags, header size, and the size of the tag
        // before the first one, which is zero.
        let mut header = [0u8; 13];
        reader.read_exact(&mut header)?;
        if &header[..3] != b"FLV" {
            return Err(invalid("ffmpeg did not produce an FLV stream"));
        }
        Ok(Flv {
            reader,
            nal_length_size: 4,
        })
    }

    /// Returns the next video packet, skipping tags of other kinds.
    fn next_packet(&mut self) -> io::Result<Packet> {
        loop {
            let mut tag = [0u8; 11];
            self.reader.read_exact(&mut tag)?;
            let kind = tag[0] & 0x1F;
            let size = usize::from(tag[1]) << 16 | usize::from(tag[2]) << 8 | usize::from(tag[3]);
            let timestamp = u32::from(tag[7]) << 24
                | u32::from(tag[4]) << 16
                | u32::from(tag[5]) << 8
                | u32::from(tag[6]);
            let mut data = vec![0u8; size];
            self.reader.read_exact(&mut data)?;
            let mut previous_size = [0u8; 4];
            self.reader.read_exact(&mut previous_size)?;

            const VIDEO: u8 = 9;
            if kind != VIDEO || data.len() < 5 {
                continue;
            }
            const AVC: u8 = 7;
            if data[0] & 0x0F != AVC {
                return Err(invalid("the stream is not H.264"));
            }
            let keyframe = data[0] >> 4 == 1;
            let body = &data[5..];
            match data[1] {
                0 => return Ok(Packet::Config(self.read_config(body)?)),
                1 => {
                    return Ok(Packet::Frame {
                        keyframe,
                        timestamp_ms: timestamp,
                        data: to_annex_b(body, self.nal_length_size)?,
                    });
                }
                // End of sequence, which carries nothing.
                _ => continue,
            }
        }
    }

    /// Turns an AVC decoder configuration record into Annex B parameter sets.
    fn read_config(&mut self, record: &[u8]) -> io::Result<Vec<u8>> {
        let truncated = || invalid("the H.264 configuration is cut short");
        if record.len() < 6 {
            return Err(truncated());
        }
        self.nal_length_size = usize::from(record[4] & 0x03) + 1;
        let mut rest = &record[5..];
        let mut output = Vec::new();
        // Sequence parameter sets come first, counted in five bits, then
        // picture parameter sets, counted in a byte.
        for count_mask in [0x1Fu8, 0xFF] {
            let (&count, after) = rest.split_first().ok_or_else(truncated)?;
            rest = after;
            for _ in 0..count & count_mask {
                if rest.len() < 2 {
                    return Err(truncated());
                }
                let length = usize::from(rest[0]) << 8 | usize::from(rest[1]);
                let set = rest.get(2..2 + length).ok_or_else(truncated)?;
                output.extend_from_slice(&START_CODE);
                output.extend_from_slice(set);
                rest = &rest[2 + length..];
            }
        }
        Ok(output)
    }
}

/// Replaces the length in front of each NAL unit with a start code.
fn to_annex_b(mut units: &[u8], length_size: usize) -> io::Result<Vec<u8>> {
    let mut output = Vec::with_capacity(units.len() + 8);
    while !units.is_empty() {
        let truncated = || invalid("a picture is cut short");
        let prefix = units.get(..length_size).ok_or_else(truncated)?;
        let length = prefix
            .iter()
            .fold(0usize, |sum, &byte| sum << 8 | usize::from(byte));
        let unit = units
            .get(length_size..length_size + length)
            .ok_or_else(truncated)?;
        output.extend_from_slice(&START_CODE);
        output.extend_from_slice(unit);
        units = &units[length_size + length..];
    }
    Ok(output)
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(ErrorKind::InvalidData, message)
}

/// Moves packets from ffmpeg to the queue, dropping pictures when the network
/// cannot keep up and counting them in `dropped`.
fn pump(stream: Box<dyn Read + Send>, queue: SyncSender<Packet>, dropped: Arc<AtomicU64>) {
    let Ok(mut flv) = Flv::open(BufReader::new(stream)) else {
        return;
    };
    // After a drop the following pictures refer to the lost one, so nothing
    // can be shown until a keyframe arrives.
    let mut waiting_for_keyframe = false;
    while let Ok(packet) = flv.next_packet() {
        match packet {
            Packet::Config(_) => {
                if queue.send(packet).is_err() {
                    return;
                }
            }
            Packet::Frame { keyframe, .. } => {
                if waiting_for_keyframe && !keyframe {
                    dropped.fetch_add(1, Ordering::Relaxed);
                    continue;
                }
                match queue.try_send(packet) {
                    Ok(()) => waiting_for_keyframe = false,
                    Err(TrySendError::Full(_)) => {
                        waiting_for_keyframe = true;
                        dropped.fetch_add(1, Ordering::Relaxed);
                    }
                    Err(TrySendError::Disconnected(_)) => return,
                }
            }
        }
    }
}

fn write_packet(writer: &mut impl Write, packet: &Packet) -> io::Result<()> {
    match packet {
        Packet::Config(sets) => {
            writer.write_all(&[CONFIG, CODEC_H264])?;
            writer.write_all(&(sets.len() as u32).to_le_bytes())?;
            writer.write_all(sets)
        }
        Packet::Frame {
            keyframe,
            timestamp_ms,
            data,
        } => {
            // One write for header and picture, so that they do not leave as
            // separate small packets.
            let mut message = Vec::with_capacity(10 + data.len());
            message.push(FRAME);
            message.push(if *keyframe { FLAG_KEYFRAME } else { 0 });
            message.extend_from_slice(&timestamp_ms.to_le_bytes());
            message.extend_from_slice(&(data.len() as u32).to_le_bytes());
            message.extend_from_slice(data);
            writer.write_all(&message)
        }
    }
}

fn write_error(writer: &mut impl Write, message: &str) {
    let bytes = &message.as_bytes()[..message.len().min(usize::from(u16::MAX))];
    let _ = writer.write_all(&[ERROR]);
    let _ = writer.write_all(&(bytes.len() as u16).to_le_bytes());
    let _ = writer.write_all(bytes);
}

/// Serves one image connection whose magic bytes have already been read.
pub fn run(stream: &mut Stream, peer: &str, hub: &Mutex<Hub>, cut: &Cut) {
    let mut version = [0u8; 1];
    let request = stream
        .read_exact(&mut version)
        .and_then(|()| Request::read(stream));
    let request = match request {
        Ok(request) if version[0] == VERSION => request,
        Ok(_) => {
            let text = format!(
                "image for {peer} refused: it uses protocol version {}, and this receiver \
                 needs version {VERSION}",
                version[0]
            );
            write_error(stream, &text);
            hub::lock(hub).note(&text);
            return;
        }
        Err(error) => {
            hub::lock(hub).note(&format!("image for {peer} sent no request: {error}"));
            return;
        }
    };

    let monitors = monitors::list();
    let mut request = request;
    // A monitor that is gone, for example after unplugging it, becomes the first one.
    if usize::from(request.monitor) >= monitors.len() {
        request.monitor = 0;
    }
    if let Err(error) = write_monitors(stream, &monitors, request.monitor) {
        hub::lock(hub).note(&format!("image for {peer} failed: {error}"));
        return;
    }

    let (encoder, link) = {
        let hub = hub::lock(hub);
        (hub.video_encoder.clone(), Arc::clone(&hub.desktop))
    };
    let description = request.describe(&encoder, &monitors);
    let captures = Captures { link, encoder };
    let reason = serve(stream, peer, hub, cut, &request, &description, &captures);
    hub::lock(hub).image_ended(peer, &reason);
}

/// Counts the captures of the secure desktop that showed nothing.
struct Strikes {
    count: u32,
    last: Instant,
}

impl Strikes {
    /// Whether the secure desktop is not asked for at the moment.
    fn out(&self) -> bool {
        self.count >= SECURE_STRIKES && self.last.elapsed() < SECURE_RETRY
    }

    fn strike(&mut self) {
        self.count += 1;
        self.last = Instant::now();
    }

    /// For a capture that could not even be asked for.
    fn strike_out(&mut self) {
        self.count = self.count.max(SECURE_STRIKES - 1);
        self.strike();
    }

    fn clear(&mut self) {
        self.count = 0;
    }
}

/// How the sending of one capture ended.
enum End {
    /// The connection is over, for the reason given.
    Connection(String),
    /// The input went to another desktop, or came back from it.
    Switch,
    /// The capture ended by itself.
    Capture,
}

/// Sends the pictures of one connection until it ends, and returns why it
/// ended. The capture changes whenever the input goes to the secure desktop
/// or comes back. Every capture starts with its parameter sets and a
/// keyframe, which is all a client needs to follow the change.
fn serve(
    writer: &mut impl Write,
    peer: &str,
    hub: &Mutex<Hub>,
    cut: &Cut,
    request: &Request,
    description: &str,
    sources: &dyn Sources,
) -> String {
    let dropped = Arc::new(AtomicU64::new(0));
    let mut last_write = Instant::now();
    // Captures of the secure desktop that ended without a picture. At
    // `SECURE_STRIKES` the connection stays with the ordinary capture for a
    // while, which stands still while the secure desktop is up, as it did
    // before there was a helper.
    let mut strikes = Strikes {
        count: 0,
        last: Instant::now(),
    };
    let mut ordinary_retries = 0;
    let mut announced = false;
    loop {
        if !sources.secure() {
            strikes.clear();
        }
        let kind = if sources.secure() && !strikes.out() {
            Kind::Secure
        } else {
            Kind::Ordinary
        };
        let mut source = match sources.open(kind, request) {
            Ok(source) => source,
            Err(error) if kind == Kind::Secure => {
                strikes.strike_out();
                hub::lock(hub).note(&format!(
                    "image for {peer}: the secure desktop cannot be shown: {error}"
                ));
                continue;
            }
            Err(error) => {
                let text = error.to_string();
                write_error(writer, &text);
                if !announced {
                    // Nothing was sent yet, so there is no stream to end.
                    hub::lock(hub).note(&format!("image for {peer} failed: {text}"));
                }
                return text;
            }
        };
        if !announced {
            hub::lock(hub).image_started(peer, description);
            announced = true;
        }
        match kind {
            Kind::Secure => {
                hub::lock(hub).note(&format!("image for {peer}: showing the secure desktop"));
                ordinary_retries = ORDINARY_RETRIES;
            }
            Kind::Ordinary if ordinary_retries > 0 => {
                hub::lock(hub).note(&format!("image for {peer}: showing the ordinary desktop"));
            }
            Kind::Ordinary => {}
        }

        let (queue, packets) = mpsc::sync_channel(QUEUE_FRAMES);
        let reader = source.reader();
        let pump_dropped = Arc::clone(&dropped);
        let pumping = thread::spawn(move || pump(reader, queue, pump_dropped));
        let mut delivered = false;
        let end = loop {
            // No picture goes to a device the receiver has cut off.
            if cut.is_set() {
                break End::Connection(secure::ENDED_BY_RECEIVER.to_string());
            }
            let secure = sources.secure();
            if !secure {
                strikes.clear();
            }
            if (secure && !strikes.out()) != (kind == Kind::Secure) {
                break End::Switch;
            }
            let written = match packets.recv_timeout(LOOK) {
                Ok(packet) => {
                    delivered = true;
                    let written = write_packet(writer, &packet);
                    if let (Ok(()), Packet::Frame { data, .. }) = (&written, &packet) {
                        hub::lock(hub).image_frame(data.len(), dropped.load(Ordering::Relaxed));
                    }
                    written
                }
                Err(RecvTimeoutError::Timeout) if last_write.elapsed() < KEEP_ALIVE_INTERVAL => {
                    continue;
                }
                Err(RecvTimeoutError::Timeout) => writer.write_all(&[KEEP_ALIVE]),
                // The queue ended, which means the capture stopped by itself.
                Err(RecvTimeoutError::Disconnected) => break End::Capture,
            };
            last_write = Instant::now();
            if let Err(error) = written {
                break End::Connection(match error.kind() {
                    ErrorKind::ConnectionReset
                    | ErrorKind::ConnectionAborted
                    | ErrorKind::BrokenPipe => "the phone closed the connection".to_string(),
                    _ => error.to_string(),
                });
            }
        };
        drop(packets);
        stop(source.as_mut(), pumping);

        match (end, kind) {
            (End::Connection(reason), _) => return reason,
            (End::Switch, _) => {}
            // The secure desktop went away, and its capture with it: that is
            // how such a capture ends, and no fault. It is one when nothing
            // was captured at all.
            (End::Capture, Kind::Secure) => {
                if delivered {
                    strikes.clear();
                } else {
                    strikes.strike();
                }
                if sources.secure() {
                    thread::sleep(RETRY_PAUSE);
                }
            }
            // A desktop that is just coming back can refuse a capture.
            (End::Capture, Kind::Ordinary) if !delivered && ordinary_retries > 0 => {
                ordinary_retries -= 1;
                thread::sleep(RETRY_PAUSE);
                continue;
            }
            (End::Capture, Kind::Ordinary) => {
                let explanation = source.explanation();
                let text = if explanation.is_empty() {
                    "ffmpeg stopped".to_string()
                } else {
                    format!("ffmpeg stopped: {explanation}")
                };
                write_error(writer, &text);
                return text;
            }
        }
        if delivered && kind == Kind::Ordinary {
            ordinary_retries = 0;
        }
    }
}

/// Stops a capture and waits until the thread that read from it is done.
fn stop(source: &mut dyn Source, pumping: JoinHandle<()>) {
    let started = Instant::now();
    loop {
        // Asked again and again: a read that begins after the first time
        // would otherwise wait for good.
        source.stop();
        if pumping.is_finished() || started.elapsed() > STOP_LIMIT {
            return;
        }
        thread::sleep(Duration::from_millis(5));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{PipeReader, PipeWriter};
    use std::sync::atomic::AtomicBool;
    use std::sync::mpsc::{Receiver, Sender};

    const WAIT: Duration = Duration::from_secs(5);

    /// What a test writes the stream of one capture into. The capture is
    /// over when the test ends it or the connection stops it.
    #[derive(Clone)]
    struct Feed(Arc<Mutex<Option<PipeWriter>>>);

    impl Feed {
        fn write(&self, bytes: &[u8]) {
            let mut writer = self.0.lock().unwrap();
            writer
                .as_mut()
                .expect("the capture was stopped")
                .write_all(bytes)
                .unwrap();
        }

        /// Ends the stream, as ffmpeg does when it stops by itself.
        fn end(&self) {
            self.0.lock().unwrap().take();
        }

        fn ended(&self) -> bool {
            self.0.lock().unwrap().is_none()
        }
    }

    struct FakeSource {
        reader: Option<PipeReader>,
        feed: Feed,
    }

    impl Source for FakeSource {
        fn reader(&mut self) -> Box<dyn Read + Send> {
            Box::new(self.reader.take().unwrap())
        }

        fn stop(&mut self) {
            self.feed.end();
        }

        fn explanation(&self) -> String {
            "said so".to_string()
        }
    }

    /// Captures that a test feeds, and a desktop that a test moves.
    struct FakeSources {
        secure: AtomicBool,
        /// Whether the helper gives no stream at all.
        no_secure_stream: AtomicBool,
        opened: Mutex<Sender<(Kind, Feed)>>,
    }

    impl Sources for FakeSources {
        fn secure(&self) -> bool {
            self.secure.load(Ordering::SeqCst)
        }

        fn open(&self, kind: Kind, _request: &Request) -> io::Result<Box<dyn Source>> {
            if kind == Kind::Secure && self.no_secure_stream.load(Ordering::SeqCst) {
                return Err(io::Error::other("no helper"));
            }
            let (reader, writer) = io::pipe()?;
            let feed = Feed(Arc::new(Mutex::new(Some(writer))));
            let _ = self.opened.lock().unwrap().send((kind, feed.clone()));
            Ok(Box::new(FakeSource {
                reader: Some(reader),
                feed,
            }))
        }
    }

    /// One message of the image protocol, as a client reads it.
    #[derive(Debug, PartialEq, Eq)]
    enum Sent {
        /// The parameter sets, which the tests make one byte long.
        Config(Vec<u8>),
        Frame {
            keyframe: bool,
        },
        Error(String),
    }

    /// Reads the next message that is not a keep-alive.
    fn next(reader: &mut PipeReader) -> Sent {
        let mut bytes = |count: usize| {
            let mut buffer = vec![0u8; count];
            reader.read_exact(&mut buffer).unwrap();
            buffer
        };
        loop {
            match bytes(1)[0] {
                KEEP_ALIVE => {}
                CONFIG => {
                    assert_eq!(bytes(1)[0], CODEC_H264);
                    let length = u32::from_le_bytes(bytes(4).try_into().unwrap());
                    return Sent::Config(bytes(length as usize));
                }
                FRAME => {
                    let header = bytes(9);
                    let length = u32::from_le_bytes(header[5..9].try_into().unwrap());
                    bytes(length as usize);
                    return Sent::Frame {
                        keyframe: header[0] & FLAG_KEYFRAME != 0,
                    };
                }
                ERROR => {
                    let length = u16::from_le_bytes(bytes(2).try_into().unwrap());
                    return Sent::Error(String::from_utf8(bytes(length.into())).unwrap());
                }
                other => panic!("unknown message {other}"),
            }
        }
    }

    /// The start of an FLV stream whose one parameter set ends in `mark`,
    /// followed by a keyframe.
    fn capture_start(mark: u8) -> Vec<u8> {
        let mut stream = b"FLV\x01\x01\x00\x00\x00\x09\x00\x00\x00\x00".to_vec();
        stream.extend(tag(
            9,
            0,
            &[
                0x17, 0, 0, 0, 0, 1, 0x42, 0, 0x2A, 0xFF, 0xE1, 0, 2, 0x67, mark, 0,
            ],
        ));
        stream.extend(tag(9, 0, &[0x17, 1, 0, 0, 0, 0, 0, 0, 1, 0x65]));
        stream
    }

    fn config(mark: u8) -> Sent {
        Sent::Config(vec![0, 0, 0, 1, 0x67, mark])
    }

    const KEYFRAME: Sent = Sent::Frame { keyframe: true };

    /// A connection that is being served, with everything a test needs to
    /// play the captures and the client.
    struct Served {
        sources: Arc<FakeSources>,
        opened: Receiver<(Kind, Feed)>,
        client: PipeReader,
        cut: Cut,
        hub: Arc<Mutex<Hub>>,
        serving: JoinHandle<String>,
    }

    impl Served {
        fn start() -> Served {
            let (opened_by, opened) = mpsc::channel();
            let sources = Arc::new(FakeSources {
                secure: AtomicBool::new(false),
                no_secure_stream: AtomicBool::new(false),
                opened: Mutex::new(opened_by),
            });
            let (client, mut writer) = io::pipe().unwrap();
            let cut = Cut::default();
            let hub = Arc::new(Mutex::new(Hub::new(Box::new(io::sink()))));
            let serving = {
                let (sources, cut, hub) = (Arc::clone(&sources), cut.clone(), Arc::clone(&hub));
                thread::spawn(move || {
                    let request = Request {
                        monitor: 0,
                        fps: 60,
                        bitrate_kbps: 12_000,
                    };
                    serve(
                        &mut writer,
                        "test",
                        &hub,
                        &cut,
                        &request,
                        "monitor 1",
                        sources.as_ref(),
                    )
                })
            };
            Served {
                sources,
                opened,
                client,
                cut,
                hub,
                serving,
            }
        }

        /// The capture the connection opens next, which has to be of `kind`.
        fn capture(&self, kind: Kind) -> Feed {
            let (opened, feed) = self
                .opened
                .recv_timeout(WAIT)
                .expect("no capture was opened");
            assert_eq!(opened, kind);
            feed
        }

        /// Lets a capture of `kind` start, and sees its start reach the client.
        fn shows(&mut self, kind: Kind, mark: u8) -> Feed {
            let feed = self.capture(kind);
            feed.write(&capture_start(mark));
            assert_eq!(next(&mut self.client), config(mark));
            assert_eq!(next(&mut self.client), KEYFRAME);
            feed
        }

        fn input_on_secure_desktop(&self, secure: bool) {
            self.sources.secure.store(secure, Ordering::SeqCst);
        }

        fn notes(&self) -> Vec<String> {
            hub::lock(&self.hub)
                .events
                .iter()
                .map(|event| event.message.clone())
                .collect()
        }

        /// Ends the connection and returns the reason it gave.
        fn end(self) -> String {
            self.cut.set();
            self.serving.join().unwrap()
        }
    }

    #[test]
    fn changes_the_capture_when_the_input_goes_to_the_secure_desktop_and_back() {
        let mut served = Served::start();
        let ordinary = served.shows(Kind::Ordinary, 1);

        served.input_on_secure_desktop(true);
        let secure = served.shows(Kind::Secure, 2);
        assert!(ordinary.ended(), "the ordinary capture went on");

        served.input_on_secure_desktop(false);
        let back = served.shows(Kind::Ordinary, 3);
        assert!(secure.ended(), "the secure capture went on");
        assert!(!back.ended());

        let notes = served.notes();
        assert_eq!(
            notes,
            [
                "image started for test: monitor 1",
                "image for test: showing the secure desktop",
                "image for test: showing the ordinary desktop",
            ]
        );
        assert_eq!(served.end(), secure::ENDED_BY_RECEIVER);
    }

    #[test]
    fn asks_for_the_secure_desktop_again_when_its_capture_ends() {
        let mut served = Served::start();
        served.input_on_secure_desktop(true);
        // The capture ends by itself while the input is still there, as it
        // does when one secure desktop gives way to another.
        served.shows(Kind::Secure, 1).end();
        // And it ends by itself when the secure desktop goes away, a moment
        // before the receiver hears where the input went.
        served.shows(Kind::Secure, 2).end();
        served.input_on_secure_desktop(false);
        served.shows(Kind::Ordinary, 3);
        served.end();
    }

    #[test]
    fn stays_with_the_ordinary_capture_when_the_helper_gives_no_stream() {
        let mut served = Served::start();
        served
            .sources
            .no_secure_stream
            .store(true, Ordering::SeqCst);
        served.shows(Kind::Ordinary, 1);

        served.input_on_secure_desktop(true);
        // The ordinary capture is started again and stands still, as it did
        // before there was a helper.
        served.shows(Kind::Ordinary, 2);
        assert!(served.notes().contains(
            &"image for test: the secure desktop cannot be shown: no helper".to_string()
        ));

        // The next secure desktop is asked for again.
        served.input_on_secure_desktop(false);
        served
            .sources
            .no_secure_stream
            .store(false, Ordering::SeqCst);
        thread::sleep(LOOK * 4);
        served.input_on_secure_desktop(true);
        served.shows(Kind::Secure, 3);
        served.end();
    }

    #[test]
    fn gives_up_on_a_secure_capture_that_shows_nothing() {
        let mut served = Served::start();
        served.shows(Kind::Ordinary, 1);
        served.input_on_secure_desktop(true);
        for _ in 0..SECURE_STRIKES {
            served.capture(Kind::Secure).end();
        }
        served.shows(Kind::Ordinary, 2);
        served.end();
    }

    #[test]
    fn asks_for_the_secure_desktop_again_a_while_after_it_gave_up() {
        let mut served = Served::start();
        served.input_on_secure_desktop(true);
        for _ in 0..SECURE_STRIKES {
            served.capture(Kind::Secure).end();
        }
        let gave_up = Instant::now();
        served.shows(Kind::Ordinary, 1);
        // The input is still on the secure desktop, which may only have
        // needed a moment to let itself be captured.
        served.shows(Kind::Secure, 2);
        assert!(gave_up.elapsed() >= SECURE_RETRY - RETRY_PAUSE);
        served.end();
    }

    #[test]
    fn starts_the_ordinary_capture_again_when_it_fails_as_the_desktop_comes_back() {
        let mut served = Served::start();
        served.input_on_secure_desktop(true);
        served.shows(Kind::Secure, 1);
        served.input_on_secure_desktop(false);
        served.capture(Kind::Ordinary).end();
        served.shows(Kind::Ordinary, 2);
        served.end();
    }

    #[test]
    fn tells_the_client_when_the_ordinary_capture_stops() {
        let mut served = Served::start();
        served.shows(Kind::Ordinary, 1).end();
        assert_eq!(
            next(&mut served.client),
            Sent::Error("ffmpeg stopped: said so".to_string())
        );
        assert_eq!(served.serving.join().unwrap(), "ffmpeg stopped: said so");
    }

    #[test]
    fn builds_the_ffmpeg_command_for_the_secure_desktop() {
        let command = secure_ffmpeg_args(1, 30, 8_000, "h264_nvenc").join(" ");
        assert!(
            command.contains("-i ddagrab=output_idx=1:framerate=30:dup_frames=0 -c:v h264_nvenc")
        );
        assert!(command.contains("-maxrate 8000k -bufsize 4000k -bf 0 -g 30"));
        assert!(command.ends_with("-f flv -flvflags no_duration_filesize -flush_packets 1 pipe:1"));
        // No argument holds a space, so the helper can join them with spaces.
        assert!(
            secure_ffmpeg_args(0, 60, 12_000, "h264_mf")
                .iter()
                .all(|a| !a.contains(' '))
        );
    }

    fn tag(kind: u8, timestamp: u32, data: &[u8]) -> Vec<u8> {
        let size = data.len() as u32;
        let mut bytes = vec![
            kind,
            (size >> 16) as u8,
            (size >> 8) as u8,
            size as u8,
            (timestamp >> 16) as u8,
            (timestamp >> 8) as u8,
            timestamp as u8,
            (timestamp >> 24) as u8,
            0,
            0,
            0,
        ];
        bytes.extend_from_slice(data);
        bytes.extend_from_slice(&(size + 11).to_be_bytes());
        bytes
    }

    fn sample_stream() -> Vec<u8> {
        let mut stream = b"FLV\x01\x01\x00\x00\x00\x09\x00\x00\x00\x00".to_vec();
        // A script tag, which the reader has to skip.
        stream.extend(tag(18, 0, &[2, 0, 10]));
        // Configuration: 4-byte lengths, one SPS (67 42) and one PPS (68 CE).
        stream.extend(tag(
            9,
            0,
            &[
                0x17, 0, 0, 0, 0, 1, 0x42, 0, 0x2A, 0xFF, 0xE1, 0, 2, 0x67, 0x42, 1, 0, 2, 0x68,
                0xCE,
            ],
        ));
        // A keyframe of two NAL units, then an ordinary picture.
        stream.extend(tag(
            9,
            16,
            &[0x17, 1, 0, 0, 0, 0, 0, 0, 2, 0x65, 0xAA, 0, 0, 0, 1, 0x06],
        ));
        stream.extend(tag(9, 0x0100_0021, &[0x27, 1, 0, 0, 0, 0, 0, 0, 1, 0x41]));
        stream
    }

    #[test]
    fn reads_config_and_frames_from_flv() {
        let stream = sample_stream();
        let mut flv = Flv::open(stream.as_slice()).unwrap();
        assert_eq!(
            flv.next_packet().unwrap(),
            Packet::Config(vec![0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE])
        );
        assert_eq!(
            flv.next_packet().unwrap(),
            Packet::Frame {
                keyframe: true,
                timestamp_ms: 16,
                data: vec![0, 0, 0, 1, 0x65, 0xAA, 0, 0, 0, 1, 0x06],
            }
        );
        // The fourth timestamp byte of a tag holds the top eight bits.
        assert_eq!(
            flv.next_packet().unwrap(),
            Packet::Frame {
                keyframe: false,
                timestamp_ms: 0x0100_0021,
                data: vec![0, 0, 0, 1, 0x41],
            }
        );
        assert_eq!(
            flv.next_packet().unwrap_err().kind(),
            ErrorKind::UnexpectedEof
        );
    }

    #[test]
    fn rejects_streams_it_cannot_send() {
        assert!(Flv::open(b"RIFF\x00\x00\x00\x00\x00\x00\x00\x00\x00".as_slice()).is_err());

        let mut not_h264 = b"FLV\x01\x01\x00\x00\x00\x09\x00\x00\x00\x00".to_vec();
        not_h264.extend(tag(9, 0, &[0x12, 0, 0, 0, 0, 0]));
        let mut flv = Flv::open(not_h264.as_slice()).unwrap();
        assert_eq!(
            flv.next_packet().unwrap_err().kind(),
            ErrorKind::InvalidData
        );

        assert!(to_annex_b(&[0, 0, 0, 5, 1, 2], 4).is_err());
    }

    #[test]
    fn writes_packets_in_the_wire_format() {
        let mut bytes = Vec::new();
        write_packet(&mut bytes, &Packet::Config(vec![9, 8, 7])).unwrap();
        write_packet(
            &mut bytes,
            &Packet::Frame {
                keyframe: true,
                timestamp_ms: 0x0102_0304,
                data: vec![5, 6],
            },
        )
        .unwrap();
        write_error(&mut bytes, "no");
        assert_eq!(
            bytes,
            [
                1, 1, 3, 0, 0, 0, 9, 8, 7, // config
                2, 1, 4, 3, 2, 1, 2, 0, 0, 0, 5, 6, // frame
                3, 2, 0, b'n', b'o', // error
            ]
        );
    }

    #[test]
    fn writes_the_monitor_list_and_describes_the_choice() {
        let monitors = [
            Monitor {
                width: 1920,
                height: 1080,
                primary: true,
            },
            Monitor {
                width: 1680,
                height: 1050,
                primary: false,
            },
        ];
        let mut bytes = Vec::new();
        write_monitors(&mut bytes, &monitors, 1).unwrap();
        assert_eq!(
            bytes,
            [
                5, 2, 1, 0x80, 0x07, 0x38, 0x04, 1, 0x90, 0x06, 0x1A, 0x04, 0
            ]
        );

        let request = Request {
            monitor: 1,
            fps: 60,
            bitrate_kbps: 12_000,
        };
        assert_eq!(
            request.describe("h264_nvenc", &monitors),
            "monitor 2 of 2 (1680x1050), up to 60 fps and 12 Mbit/s, h264_nvenc"
        );
    }

    #[test]
    fn reads_requests_with_defaults_and_limits() {
        let defaults = Request::read(&mut [0u8; 6].as_slice()).unwrap();
        assert_eq!(
            defaults,
            Request {
                monitor: 0,
                fps: DEFAULT_FPS,
                bitrate_kbps: DEFAULT_BITRATE_KBPS
            }
        );

        let custom = Request::read(&mut [1u8, 30, 0x40, 0x1F, 0, 0].as_slice()).unwrap();
        assert_eq!(
            custom,
            Request {
                monitor: 1,
                fps: 30,
                bitrate_kbps: 8_000
            }
        );

        let extreme = Request::read(&mut [0u8, 255, 1, 0, 0, 0].as_slice()).unwrap();
        assert_eq!((extreme.fps, extreme.bitrate_kbps), (120, 500));
    }

    #[test]
    fn builds_the_ffmpeg_command_for_the_encoder() {
        let request = Request {
            monitor: 1,
            fps: 30,
            bitrate_kbps: 8_000,
        };
        let nvenc = ffmpeg_args(&request, "h264_nvenc").join(" ");
        assert!(nvenc.contains(
            "-i gfxcapture=monitor_idx=1:max_framerate=30:capture_cursor=1 -c:v h264_nvenc"
        ));
        assert!(nvenc.contains(
            "-zerolatency 1 -delay 0 -rc vbr -cq 22 -b:v 0 -maxrate 8000k -bufsize 4000k -bf 0 -g 30"
        ));
        assert!(nvenc.ends_with("-f flv -flvflags no_duration_filesize -flush_packets 1 pipe:1"));

        let other = ffmpeg_args(&request, "h264_mf").join(" ");
        assert!(other.contains(
            "capture_cursor=1,hwdownload,format=bgra -c:v h264_mf -b:v 8000k -maxrate 8000k -bf 0 -g 30"
        ));
        assert!(!other.contains("-tune"));
    }
}
