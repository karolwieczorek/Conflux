//! The image channel: one monitor of this PC, captured and encoded by ffmpeg
//! and sent to the phone.
//!
//! The wire format is described in `docs/image-protocol.md`.
//!
//! ffmpeg runs only while a phone asks for the image, so the PC captures and
//! encodes nothing otherwise.

use std::io::{self, BufReader, ErrorKind, Read, Write};
use std::os::windows::process::CommandExt;
use std::process::{Child, ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender, TrySendError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use crate::hub::{self, Hub};
use crate::monitors::{self, Monitor};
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

/// Keeps ffmpeg from opening a console window next to the receiver's window.
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// What the phone asks for when it opens the connection.
#[derive(Debug, PartialEq, Eq)]
struct Request {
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

/// The ffmpeg command line: capture one monitor with the cursor, encode it for
/// low delay, and write FLV to standard output.
///
/// FLV is used because it frames every picture with its size. A raw H.264
/// stream would show where a picture ends only when the next one starts, which
/// costs a frame of delay.
fn ffmpeg_args(request: &Request, encoder: &str) -> Vec<String> {
    // This filter sends a picture only when the screen changes, and measured
    // steadier than ddagrab, which repeats pictures of a still screen in bursts.
    let capture = format!(
        "gfxcapture=monitor_idx={}:max_framerate={}:capture_cursor=1",
        request.monitor, request.fps
    );
    let bitrate = format!("{}k", request.bitrate_kbps);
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
            format!("{}k", request.bitrate_kbps / 2),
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
        request.fps.to_string(),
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

/// A running ffmpeg, stopped when the value goes away.
struct Encoder {
    child: Child,
}

impl Encoder {
    fn start(request: &Request, encoder: &str) -> io::Result<(Encoder, ChildStdout, StderrTail)> {
        let mut child = Command::new("ffmpeg")
            .args(ffmpeg_args(request, encoder))
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()?;
        let stdout = child.stdout.take().expect("stdout was piped");
        let stderr = child.stderr.take().expect("stderr was piped");
        let tail = StderrTail::collect(stderr);
        Ok((Encoder { child }, stdout, tail))
    }
}

impl Drop for Encoder {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// What ffmpeg wrote to standard error, which is where it explains a failure.
#[derive(Clone)]
struct StderrTail(Arc<Mutex<String>>);

impl StderrTail {
    fn collect(mut stderr: impl Read + Send + 'static) -> StderrTail {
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

    fn text(&self) -> String {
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
fn pump(stdout: ChildStdout, queue: SyncSender<Packet>, dropped: Arc<AtomicU64>) {
    let Ok(mut flv) = Flv::open(BufReader::new(stdout)) else {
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

    let encoder_name = hub::lock(hub).video_encoder.clone();
    let (encoder, stdout, stderr) = match Encoder::start(&request, &encoder_name) {
        Ok(started) => started,
        Err(error) => {
            let text = if error.kind() == ErrorKind::NotFound {
                "ffmpeg was not found on the PC. Install it and make sure it is in PATH."
                    .to_string()
            } else {
                format!("ffmpeg could not be started: {error}")
            };
            write_error(stream, &text);
            hub::lock(hub).note(&format!("image for {peer} failed: {text}"));
            return;
        }
    };

    hub::lock(hub).image_started(peer, &request.describe(&encoder_name, &monitors));
    let dropped = Arc::new(AtomicU64::new(0));
    let (queue, packets) = mpsc::sync_channel(QUEUE_FRAMES);
    let pump_dropped = Arc::clone(&dropped);
    thread::spawn(move || pump(stdout, queue, pump_dropped));

    let reason = loop {
        // No picture goes to a device the receiver has cut off.
        if cut.is_set() {
            break Some(secure::ENDED_BY_RECEIVER.to_string());
        }
        let written = match packets.recv_timeout(KEEP_ALIVE_INTERVAL) {
            Ok(packet) => {
                let written = write_packet(stream, &packet);
                if let (Ok(()), Packet::Frame { data, .. }) = (&written, &packet) {
                    hub::lock(hub).image_frame(data.len(), dropped.load(Ordering::Relaxed));
                }
                written
            }
            Err(RecvTimeoutError::Timeout) => stream.write_all(&[KEEP_ALIVE]),
            // The queue ended, which means ffmpeg stopped by itself.
            Err(RecvTimeoutError::Disconnected) => break None,
        };
        if let Err(error) = written {
            break Some(match error.kind() {
                ErrorKind::ConnectionReset
                | ErrorKind::ConnectionAborted
                | ErrorKind::BrokenPipe => "the phone closed the connection".to_string(),
                _ => error.to_string(),
            });
        }
    };

    let reason = reason.unwrap_or_else(|| {
        let explanation = stderr.text();
        let text = if explanation.is_empty() {
            "ffmpeg stopped".to_string()
        } else {
            format!("ffmpeg stopped: {explanation}")
        };
        write_error(stream, &text);
        text
    });
    drop(encoder);
    hub::lock(hub).image_ended(peer, &reason);
}

#[cfg(test)]
mod tests {
    use super::*;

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
