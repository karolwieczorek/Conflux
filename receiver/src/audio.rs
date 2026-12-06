//! Sends the sound of the PC to a client, as described in docs/audio-protocol.md.
//!
//! The sound is what the default playback device of Windows plays. It is
//! taken with WASAPI loopback through cpal, which turns an input stream opened
//! on a playback device into one. Each connection captures by itself, so
//! nothing is captured while no client asks for sound.

use std::io::{ErrorKind, Read, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{FromSample, Sample, SampleFormat, SizedSample};

use crate::hub::{self, Hub};
use crate::secure::{self, Cut, Stream};

/// The first bytes of a sound connection.
pub const MAGIC: [u8; 4] = *b"CFXA";
pub const VERSION: u8 = 1;

const CONFIG: u8 = 1;
const SAMPLES: u8 = 2;
const ERROR: u8 = 3;
const KEEP_ALIVE: u8 = 4;

/// Signed 16-bit samples, little-endian, the channels interleaved.
const FORMAT_PCM_S16LE: u8 = 1;

/// What is sent, whatever the playback device has: left and right.
const CHANNELS: u8 = 2;

/// Windows hands over nothing while nothing plays, so this is sent instead.
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_millis(500);

/// Packets that may wait for the network. Windows hands over one about every
/// ten milliseconds, so this is half a second. What does not fit is dropped,
/// because sound that arrives late is worse than a gap.
const QUEUE_PACKETS: usize = 50;

enum Packet {
    /// Samples in the wire format.
    Samples(Vec<u8>),
    /// The capture ended, with the reason.
    Failed(String),
}

/// A running capture. It ends when this is dropped.
struct Capture {
    _stream: cpal::Stream,
    sample_rate: u32,
    device: String,
}

impl Capture {
    fn start(queue: SyncSender<Packet>, dropped: Arc<AtomicU64>) -> Result<Capture, String> {
        let device = cpal::default_host()
            .default_output_device()
            .ok_or("Windows has no playback device")?;
        let name = device
            .description()
            .map(|description| description.name().to_string())
            .unwrap_or_else(|_| "?".to_string());
        let supported = device
            .default_output_config()
            .map_err(|error| format!("the playback device {name} gives no format: {error}"))?;
        let sample_rate = supported.sample_rate();
        let channels = usize::from(supported.channels());
        let config = supported.config();

        let stream = match supported.sample_format() {
            SampleFormat::F32 => build::<f32>(&device, config, channels, queue, dropped),
            SampleFormat::I16 => build::<i16>(&device, config, channels, queue, dropped),
            SampleFormat::I32 => build::<i32>(&device, config, channels, queue, dropped),
            other => {
                return Err(format!(
                    "the playback device {name} uses the sample format {other}, which is not handled"
                ));
            }
        }
        .map_err(|error| format!("the sound of {name} cannot be captured: {error}"))?;
        stream
            .play()
            .map_err(|error| format!("the capture of {name} did not start: {error}"))?;

        Ok(Capture {
            _stream: stream,
            sample_rate,
            device: name,
        })
    }
}

fn build<T>(
    device: &cpal::Device,
    config: cpal::StreamConfig,
    channels: usize,
    queue: SyncSender<Packet>,
    dropped: Arc<AtomicU64>,
) -> Result<cpal::Stream, cpal::Error>
where
    T: SizedSample,
    i16: FromSample<T>,
{
    let failures = queue.clone();
    device.build_input_stream(
        config,
        move |samples: &[T], _: &cpal::InputCallbackInfo| {
            let packet = Packet::Samples(to_stereo_s16le(samples, channels));
            if queue.try_send(packet).is_err() {
                dropped.fetch_add(1, Ordering::Relaxed);
            }
        },
        move |error: cpal::Error| {
            // A glitch does not end the capture. Anything else does, for
            // example when the playback device is unplugged, and the client
            // then connects again and gets the device that is the default now.
            let glitch = matches!(
                error.kind(),
                cpal::ErrorKind::Xrun | cpal::ErrorKind::RealtimeDenied
            );
            if !glitch {
                let _ = failures.send(Packet::Failed(error.to_string()));
            }
        },
        None,
    )
}

/// Turns interleaved samples of `channels` channels into the wire format.
/// One channel is sent on both sides. Of more than two, the first two are
/// sent, which are front left and front right.
fn to_stereo_s16le<T>(samples: &[T], channels: usize) -> Vec<u8>
where
    T: SizedSample,
    i16: FromSample<T>,
{
    let channels = channels.max(1);
    let mut bytes = Vec::with_capacity(samples.len() / channels * 4);
    for frame in samples.chunks_exact(channels) {
        let left = i16::from_sample(frame[0]);
        let right = if channels > 1 {
            i16::from_sample(frame[1])
        } else {
            left
        };
        bytes.extend_from_slice(&left.to_le_bytes());
        bytes.extend_from_slice(&right.to_le_bytes());
    }
    bytes
}

fn config_message(sample_rate: u32) -> Vec<u8> {
    let mut message = vec![CONFIG];
    message.extend_from_slice(&sample_rate.to_le_bytes());
    message.push(CHANNELS);
    message.push(FORMAT_PCM_S16LE);
    message
}

/// One message, so that it leaves in one piece on a connection without delay.
fn samples_message(samples: &[u8]) -> Vec<u8> {
    let mut message = Vec::with_capacity(5 + samples.len());
    message.push(SAMPLES);
    message.extend_from_slice(&(samples.len() as u32).to_le_bytes());
    message.extend_from_slice(samples);
    message
}

fn write_error(writer: &mut impl Write, message: &str) {
    let bytes = &message.as_bytes()[..message.len().min(usize::from(u16::MAX))];
    let _ = writer.write_all(&[ERROR]);
    let _ = writer.write_all(&(bytes.len() as u16).to_le_bytes());
    let _ = writer.write_all(bytes);
}

/// Serves one sound connection until the client closes it or the capture ends.
pub fn run(stream: &mut Stream, peer: &str, hub: &Mutex<Hub>, cut: &Cut) {
    let mut version = [0u8; 1];
    match stream.read_exact(&mut version) {
        Ok(()) if version[0] == VERSION => {}
        Ok(()) => {
            let text = format!(
                "sound for {peer} refused: it uses protocol version {}, and this receiver \
                 needs version {VERSION}",
                version[0]
            );
            write_error(stream, &text);
            hub::lock(hub).note(&text);
            return;
        }
        Err(error) => {
            hub::lock(hub).note(&format!("sound for {peer} sent no request: {error}"));
            return;
        }
    }

    let (queue, packets) = mpsc::sync_channel(QUEUE_PACKETS);
    let dropped = Arc::new(AtomicU64::new(0));
    let capture = match Capture::start(queue, Arc::clone(&dropped)) {
        Ok(capture) => capture,
        Err(text) => {
            write_error(stream, &text);
            hub::lock(hub).note(&format!("sound for {peer} failed: {text}"));
            return;
        }
    };
    if let Err(error) = stream.write_all(&config_message(capture.sample_rate)) {
        hub::lock(hub).note(&format!("sound for {peer} failed: {error}"));
        return;
    }
    hub::lock(hub).note(&format!(
        "sound started for {peer}: {}, {} Hz",
        capture.device, capture.sample_rate
    ));

    let started = Instant::now();
    let mut sent_bytes = 0u64;
    let reason = loop {
        // No sound goes to a device the receiver has cut off.
        if cut.is_set() {
            break secure::ENDED_BY_RECEIVER.to_string();
        }
        let written = match packets.recv_timeout(KEEP_ALIVE_INTERVAL) {
            Ok(Packet::Samples(samples)) => {
                sent_bytes += samples.len() as u64;
                stream.write_all(&samples_message(&samples))
            }
            Ok(Packet::Failed(text)) => {
                write_error(stream, &text);
                break text;
            }
            Err(RecvTimeoutError::Timeout) => stream.write_all(&[KEEP_ALIVE]),
            Err(RecvTimeoutError::Disconnected) => break "the capture stopped".to_string(),
        };
        if let Err(error) = written {
            break match error.kind() {
                ErrorKind::ConnectionReset
                | ErrorKind::ConnectionAborted
                | ErrorKind::BrokenPipe => "the client closed the connection".to_string(),
                _ => error.to_string(),
            };
        }
    };

    // Four bytes are one moment of sound: two channels of two bytes.
    let sent_seconds = sent_bytes / 4 / u64::from(capture.sample_rate.max(1));
    drop(capture);
    hub::lock(hub).note(&format!(
        "sound ended for {peer}: {reason}, after {} s, sent {sent_seconds} s of sound, \
         dropped {} packets",
        started.elapsed().as_secs(),
        dropped.load(Ordering::Relaxed)
    ));
}

/// Reads one message back, for the tests.
#[cfg(test)]
fn read_message(reader: &mut impl Read) -> std::io::Result<(u8, Vec<u8>)> {
    let mut kind = [0u8; 1];
    reader.read_exact(&mut kind)?;
    let length = match kind[0] {
        CONFIG => 6,
        SAMPLES => {
            let mut length = [0u8; 4];
            reader.read_exact(&mut length)?;
            u32::from_le_bytes(length) as usize
        }
        ERROR => {
            let mut length = [0u8; 2];
            reader.read_exact(&mut length)?;
            usize::from(u16::from_le_bytes(length))
        }
        _ => 0,
    };
    let mut body = vec![0u8; length];
    reader.read_exact(&mut body)?;
    Ok((kind[0], body))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_two_channels_as_they_are() {
        let bytes = to_stereo_s16le(&[1i16, -2, 300, -400], 2);
        assert_eq!(bytes, [1, 0, 0xFE, 0xFF, 0x2C, 0x01, 0x70, 0xFE]);
    }

    #[test]
    fn sends_one_channel_on_both_sides() {
        let bytes = to_stereo_s16le(&[5i16, -1], 1);
        assert_eq!(bytes, [5, 0, 5, 0, 0xFF, 0xFF, 0xFF, 0xFF]);
    }

    #[test]
    fn sends_the_front_pair_of_more_channels() {
        // Two moments of 5.1: only front left and front right are kept.
        let samples = [1i16, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];
        assert_eq!(to_stereo_s16le(&samples, 6), [1, 0, 2, 0, 7, 0, 8, 0]);
    }

    #[test]
    fn turns_floats_into_sixteen_bits() {
        let bytes = to_stereo_s16le(&[0.0f32, 1.0, -1.0, 0.5], 2);
        let values: Vec<i16> = bytes
            .as_chunks::<2>()
            .0
            .iter()
            .map(|pair| i16::from_le_bytes(*pair))
            .collect();
        assert_eq!(values[0], 0);
        assert_eq!(values[1], i16::MAX);
        assert_eq!(values[2], i16::MIN);
        assert!((values[3] - 16_384).abs() <= 1);
    }

    #[test]
    fn writes_messages_in_the_wire_format() {
        let mut wire = config_message(48_000);
        wire.extend(samples_message(&[1, 2, 3, 4]));
        write_error(&mut wire, "no device");
        let mut reader = wire.as_slice();

        let (kind, body) = read_message(&mut reader).unwrap();
        assert_eq!(kind, CONFIG);
        assert_eq!(body, [0x80, 0xBB, 0, 0, CHANNELS, FORMAT_PCM_S16LE]);

        let (kind, body) = read_message(&mut reader).unwrap();
        assert_eq!(kind, SAMPLES);
        assert_eq!(body, [1, 2, 3, 4]);

        let (kind, body) = read_message(&mut reader).unwrap();
        assert_eq!(kind, ERROR);
        assert_eq!(body, b"no device");
        assert!(reader.is_empty());
    }

    /// Opens the capture of this PC for a second and says how much sound
    /// arrived. It needs a playback device. Windows hands over nothing while
    /// nothing plays, so the test plays silence meanwhile, which nobody hears
    /// and which arrives as samples all the same.
    /// Run it by name: `cargo test captures_the_sound_of_this_pc -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn captures_the_sound_of_this_pc() {
        let (queue, packets) = mpsc::sync_channel(QUEUE_PACKETS);
        let dropped = Arc::new(AtomicU64::new(0));
        let capture = Capture::start(queue, Arc::clone(&dropped)).expect("capture starts");

        let device = cpal::default_host().default_output_device().unwrap();
        let supported = device.default_output_config().unwrap();
        let silence = (supported.sample_format() == SampleFormat::F32).then(|| {
            let stream = device
                .build_output_stream(
                    supported.config(),
                    |samples: &mut [f32], _: &cpal::OutputCallbackInfo| samples.fill(0.0),
                    |_| {},
                    None,
                )
                .expect("silence plays");
            stream.play().expect("silence starts");
            stream
        });
        println!("playing_silence={}", silence.is_some());

        std::thread::sleep(Duration::from_secs(1));
        let mut count = 0;
        let mut bytes = 0;
        while let Ok(packet) = packets.try_recv() {
            match packet {
                Packet::Samples(samples) => {
                    count += 1;
                    bytes += samples.len();
                }
                Packet::Failed(text) => panic!("the capture failed: {text}"),
            }
        }
        println!(
            "device=\"{}\" rate={} packets={count} bytes={bytes} ms_of_sound={} dropped={}",
            capture.device,
            capture.sample_rate,
            bytes as u64 * 1000 / 4 / u64::from(capture.sample_rate),
            dropped.load(Ordering::Relaxed)
        );
    }
}
