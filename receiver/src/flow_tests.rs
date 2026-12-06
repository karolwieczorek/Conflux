//! The whole way of a connection, tried with a client that speaks TLS as an
//! app does: who is let in, how a device is paired, and when it is cut off.

use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct};

use crate::hub::{self, Hub, VERSION, lock, lock_gate, unix_now};
use crate::secure::{self, Gate};
use crate::trust::{self, Fingerprint, PAIRING_LASTS, ROLE_APP, ROLE_RECEIVER, Trust};

const CODE: &str = "ABCDEFGH2345";
const WAIT: Duration = Duration::from_secs(5);

type ClientStream = rustls::StreamOwned<ClientConnection, TcpStream>;

/// Takes the certificate of every receiver, as an app does before it is
/// paired. The tests compare the certificate themselves.
#[derive(Debug)]
struct AnyReceiver(Arc<CryptoProvider>);

impl ServerCertVerifier for AnyReceiver {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Err(rustls::Error::General("only TLS 1.3 is spoken".to_string()))
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.0.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}

/// A device with a key of its own.
struct Device {
    config: Arc<ClientConfig>,
    fingerprint: Fingerprint,
}

impl Device {
    fn new() -> Device {
        let key = rcgen::KeyPair::generate().unwrap();
        let certificate = rcgen::CertificateParams::new(vec!["conflux-device".to_string()])
            .unwrap()
            .self_signed(&key)
            .unwrap();
        let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
        let config = ClientConfig::builder_with_provider(Arc::clone(&provider))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(AnyReceiver(provider)))
            .with_client_auth_cert(
                vec![certificate.der().clone()],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())),
            )
            .unwrap();
        Device {
            config: Arc::new(config),
            fingerprint: trust::fingerprint(certificate.der()),
        }
    }

    /// Opens a connection and returns it with the line the receiver answered.
    fn connect(&self, port: u16) -> (ClientStream, String) {
        let tcp = TcpStream::connect(("127.0.0.1", port)).unwrap();
        tcp.set_read_timeout(Some(WAIT)).unwrap();
        let connection = ClientConnection::new(
            Arc::clone(&self.config),
            ServerName::try_from("conflux").unwrap(),
        )
        .unwrap();
        let mut stream = rustls::StreamOwned::new(connection, tcp);
        stream.write_all(b"app=0.2.0 client=test\n").unwrap();
        let answer = secure::read_line(&mut stream).unwrap();
        (stream, answer)
    }

    /// Tries to pair with `code` and returns the reply of the receiver.
    fn pair(&self, port: u16, receiver: &Fingerprint, code: &str) -> Vec<u8> {
        let (mut stream, _) = self.connect(port);
        let name = b"Test device, test client";
        let mut request = secure::PAIR_MAGIC.to_vec();
        request.push(name.len() as u8);
        request.extend_from_slice(name);
        request.extend_from_slice(&trust::proof(code, ROLE_APP, &self.fingerprint, receiver));
        stream.write_all(&request).unwrap();
        let mut reply = Vec::new();
        let _ = stream.read_to_end(&mut reply);
        reply
    }
}

struct Server {
    port: u16,
    hub: Arc<Mutex<Hub>>,
    gate: Arc<Mutex<Gate>>,
    fingerprint: Fingerprint,
}

fn server(name: &str) -> Server {
    let trust = Trust::load(&trust::tests::scratch_dir(name)).unwrap();
    let config = secure::server_config(&trust).unwrap();
    let fingerprint = trust.fingerprint;
    let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let hub = Arc::new(Mutex::new(Hub::new(Box::new(io::sink()))));
    let gate = Arc::new(Mutex::new(Gate::new(trust)));
    hub::serve(listener, Arc::clone(&hub), Arc::clone(&gate), config);
    Server {
        port,
        hub,
        gate,
        fingerprint,
    }
}

impl Server {
    fn open_window(&self) {
        lock_gate(&self.gate).trust.open_window_with(CODE);
    }

    fn paired_device(&self) -> Device {
        let device = Device::new();
        self.open_window();
        assert_eq!(
            device.pair(self.port, &self.fingerprint, CODE)[0],
            secure::PAIRED
        );
        lock_gate(&self.gate).trust.close_window();
        device
    }

    fn notes(&self) -> Vec<String> {
        lock(&self.hub)
            .events
            .iter()
            .map(|event| event.message.clone())
            .collect()
    }
}

/// Waits until `done` holds, and fails when it never does.
fn wait_for(what: &str, mut done: impl FnMut() -> bool) {
    let started = Instant::now();
    while !done() {
        assert!(started.elapsed() < WAIT, "waited in vain for {what}");
        thread::sleep(Duration::from_millis(20));
    }
}

/// Whether the receiver ended the connection: the next read finds nothing
/// more, or fails with something other than the wait running out.
fn ended(stream: &mut ClientStream) -> bool {
    let mut byte = [0u8; 1];
    match stream.read(&mut byte) {
        Ok(0) => true,
        Ok(_) => false,
        Err(error) => !matches!(
            error.kind(),
            io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
        ),
    }
}

#[test]
fn turns_away_a_device_that_is_not_paired() {
    let server = server("flow-unknown");
    let (mut stream, answer) = Device::new().connect(server.port);
    assert_eq!(
        answer,
        format!("receiver={VERSION} paired=0 reason=unknown pairing=closed")
    );
    // It asks for the version of the receiver all the same, and gets nothing.
    stream.write_all(b"CFXQ\x01").unwrap();
    assert!(ended(&mut stream));
    wait_for("the refusal", || {
        lock_gate(&server.gate)
            .refusals
            .iter()
            .any(|refusal| refusal.reason == "it is not paired")
    });
}

#[test]
fn turns_away_an_app_that_does_not_speak_tls() {
    let server = server("flow-plain");
    let mut old = TcpStream::connect(("127.0.0.1", server.port)).unwrap();
    old.set_read_timeout(Some(WAIT)).unwrap();
    old.write_all(b"CFXI\x02").unwrap();
    let mut rest = Vec::new();
    let _ = old.read_to_end(&mut rest);
    wait_for("the refusal", || {
        lock_gate(&server.gate)
            .refusals
            .iter()
            .any(|refusal| refusal.reason.contains("does not speak TLS"))
    });
}

#[test]
fn pairs_with_the_code_and_then_lets_the_device_in() {
    let server = server("flow-pair");
    let device = Device::new();

    // With the window closed even the right code pairs nothing.
    assert_eq!(
        device.pair(server.port, &server.fingerprint, CODE),
        [secure::NOT_OPEN]
    );

    server.open_window();
    let (_, answer) = device.connect(server.port);
    assert!(
        answer.ends_with("paired=0 reason=unknown pairing=open"),
        "{answer}"
    );

    let reply = device.pair(server.port, &server.fingerprint, CODE);
    assert_eq!(reply.len(), 41);
    assert_eq!(reply[0], secure::PAIRED);
    // The receiver proves in turn that it knows the code.
    assert_eq!(
        &reply[1..33],
        &trust::proof(
            CODE,
            ROLE_RECEIVER,
            &device.fingerprint,
            &server.fingerprint
        )
    );
    let ends_at = u64::from_le_bytes(reply[33..].try_into().unwrap());
    assert!(ends_at > unix_now() + PAIRING_LASTS.as_secs() - 60);

    let (mut stream, answer) = device.connect(server.port);
    assert!(
        answer.starts_with(&format!("receiver={VERSION} paired=1 ends={ends_at} kx=")),
        "{answer}"
    );
    stream.write_all(b"CFXQ\x01").unwrap();
    assert_eq!(
        secure::read_line(&mut stream).unwrap(),
        hub::info_line().trim_end()
    );

    // The window closed with that pairing, so the same code pairs no other device.
    assert_eq!(
        Device::new().pair(server.port, &server.fingerprint, CODE),
        [secure::NOT_OPEN]
    );

    // Another device is still turned away.
    let (_, answer) = Device::new().connect(server.port);
    assert!(answer.contains("paired=0"), "{answer}");
    // The code is in no note of the receiver.
    assert!(server.notes().iter().all(|note| !note.contains(CODE)));
}

#[test]
fn stops_the_code_after_three_wrong_tries_and_counts_no_try_without_a_proof() {
    let server = server("flow-wrong");
    server.open_window();
    let device = Device::new();

    // A connection that begins to pair and sends no proof is not a try.
    let (mut stream, _) = device.connect(server.port);
    stream.write_all(&secure::PAIR_MAGIC).unwrap();
    stream.conn.send_close_notify();
    let _ = stream.flush();
    let _ = stream.sock.shutdown(Shutdown::Both);
    drop(stream);
    wait_for("the note", || {
        server
            .notes()
            .iter()
            .any(|note| note.contains("sent no proof"))
    });
    assert_eq!(
        lock_gate(&server.gate).trust.window().unwrap().wrong_tries,
        0
    );

    let wrong = "ZZZZZZZZZZZZ";
    for tries_left in [2, 1, 0] {
        assert_eq!(
            device.pair(server.port, &server.fingerprint, wrong),
            [secure::WRONG_CODE, tries_left]
        );
    }
    assert_eq!(
        device.pair(server.port, &server.fingerprint, CODE),
        [secure::STOPPED]
    );
    let (_, answer) = device.connect(server.port);
    assert!(answer.contains("paired=0"), "{answer}");
}

#[test]
fn closes_the_connections_of_a_device_that_is_removed() {
    let server = server("flow-remove");
    let device = server.paired_device();
    let (mut stream, _) = device.connect(server.port);
    stream.write_all(b"1\t2\t3\tNET\tconnected\n").unwrap();
    wait_for("the log connection", || {
        !lock(&server.hub).connections.is_empty()
    });
    assert_eq!(lock_gate(&server.gate).links_of(&device.fingerprint), 1);

    {
        let mut hub = lock(&server.hub);
        let mut gate = lock_gate(&server.gate);
        hub::remove_device(&mut hub, &mut gate, &device.fingerprint);
    }
    assert_eq!(lock_gate(&server.gate).links_of(&device.fingerprint), 0);
    assert!(ended(&mut stream));

    // What the device sends after that is not taken, and the thread that
    // served it ends although the device does not close its side.
    let lines = lock(&server.hub).lines;
    for _ in 0..5 {
        let _ = stream.write_all(b"2\t2\t3\tNET\tafter the removal\n");
        let _ = stream.flush();
        thread::sleep(Duration::from_millis(20));
    }
    wait_for("the end of the connection", || {
        lock(&server.hub).connections.is_empty()
    });
    assert_eq!(lock(&server.hub).lines, lines);

    let (_, answer) = device.connect(server.port);
    assert!(answer.contains("paired=0 reason=unknown"), "{answer}");
}

#[test]
fn closes_the_connections_of_a_device_when_its_week_is_over() {
    let server = server("flow-week");
    let device = server.paired_device();
    let (mut stream, _) = device.connect(server.port);
    stream.write_all(b"1\t2\t3\tNET\tconnected\n").unwrap();
    wait_for("the log connection", || {
        !lock(&server.hub).connections.is_empty()
    });

    let week_ago = unix_now() - PAIRING_LASTS.as_secs();
    lock_gate(&server.gate)
        .trust
        .set_paired_at(&device.fingerprint, week_ago);
    // The watch looks every second.
    assert!(ended(&mut stream));
    wait_for("the note", || {
        server
            .notes()
            .iter()
            .any(|note| note.contains("has ended after a week"))
    });
    let (_, answer) = device.connect(server.port);
    assert!(answer.contains("paired=0 reason=ended"), "{answer}");

    // Pairing again starts a new week.
    server.open_window();
    assert_eq!(
        device.pair(server.port, &server.fingerprint, CODE)[0],
        secure::PAIRED
    );
    let (_, answer) = device.connect(server.port);
    assert!(answer.contains("paired=1"), "{answer}");
}

/// Serves the tests of the apps, which speak with the TLS of Java and not
/// with that of this receiver: `worksWithTheReceiver` in SecureLinkTest.kt.
/// It waits for a device to pair with the code of these tests, to ask for
/// the version and to send a line of log, and says what it saw.
///
/// Run by hand, with the address in CONFLUX_CROSS_RECEIVER for the other side:
/// `cargo test serves_for_the_cross_check -- --ignored --nocapture`
#[test]
#[ignore = "waits for the tests of the apps to connect"]
fn serves_for_the_cross_check() {
    let port = std::env::var("CONFLUX_CROSS_PORT")
        .ok()
        .and_then(|port| port.parse().ok())
        .unwrap_or(47899);
    let seconds = std::env::var("CONFLUX_CROSS_SECONDS")
        .ok()
        .and_then(|seconds| seconds.parse().ok())
        .unwrap_or(120);

    let trust = Trust::load(&trust::tests::scratch_dir("cross")).unwrap();
    let config = secure::server_config(&trust).unwrap();
    let listener = TcpListener::bind(("127.0.0.1", port)).unwrap();
    let hub = Arc::new(Mutex::new(Hub::new(Box::new(io::sink()))));
    let gate = Arc::new(Mutex::new(Gate::new(trust)));
    hub::serve(listener, Arc::clone(&hub), Arc::clone(&gate), config);
    lock_gate(&gate).trust.open_window_with(CODE);
    println!("the receiver of the cross check listens on 127.0.0.1:{port} for {seconds} s");

    let started = Instant::now();
    let done = loop {
        let paired = !lock_gate(&gate).trust.devices.is_empty();
        let logged = lock(&hub).lines > 0;
        if paired && logged {
            break true;
        }
        if started.elapsed() > Duration::from_secs(seconds) {
            break false;
        }
        thread::sleep(Duration::from_millis(100));
    };

    for note in lock(&hub).events.iter() {
        println!("  {} {}", note.tag, note.message);
    }
    let mut gate = lock_gate(&gate);
    for device in &gate.trust.devices {
        println!(
            "  paired: {}, app {:?}, key exchange {:?}",
            device.name, device.app, device.key_exchange
        );
    }
    assert!(
        done,
        "no device paired and sent a line of log in {seconds} s"
    );
    // The one wrong try was noted, and the pairing closed the window.
    let wrong_tries = lock(&hub)
        .events
        .iter()
        .filter(|note| note.message.starts_with("wrong pairing code"))
        .count();
    assert_eq!(wrong_tries, 1);
    assert!(!gate.trust.window_open());
    assert_eq!(gate.trust.devices[0].name, "Test phone, test app");
}

/// Reads messages of the image protocol until one of `kind` comes, and
/// returns its first payload byte: the flags of a picture, the codec of the
/// parameter sets. An error message of the receiver fails the test.
fn next_image_message(stream: &mut ClientStream, kind: u8) -> u8 {
    let mut bytes = |count: usize| {
        let mut buffer = vec![0u8; count];
        stream.read_exact(&mut buffer).unwrap();
        buffer
    };
    loop {
        let found = bytes(1)[0];
        let first = match found {
            // Parameter sets: codec, length, data.
            1 => {
                let head = bytes(5);
                bytes(u32::from_le_bytes(head[1..5].try_into().unwrap()) as usize);
                head[0]
            }
            // A picture: flags, timestamp, length, data.
            2 => {
                let head = bytes(9);
                bytes(u32::from_le_bytes(head[5..9].try_into().unwrap()) as usize);
                head[0]
            }
            3 => {
                let length = u16::from_le_bytes(bytes(2).try_into().unwrap());
                panic!(
                    "the receiver said: {}",
                    String::from_utf8_lossy(&bytes(length.into()))
                );
            }
            4 => 0,
            // The monitors: count, shown, five bytes each.
            5 => {
                let head = bytes(2);
                bytes(usize::from(head[0]) * 5);
                head[0]
            }
            other => panic!("unknown message {other}"),
        };
        if found == kind {
            return first;
        }
    }
}

/// Waits for the start of a capture, which is its parameter sets and a
/// keyframe, and returns how long both took.
fn next_capture(stream: &mut ClientStream) -> (Duration, Duration) {
    let started = Instant::now();
    next_image_message(stream, 1);
    let config = started.elapsed();
    while next_image_message(stream, 2) & 1 == 0 {}
    (config, started.elapsed())
}

/// The whole way of the image when the input goes to another desktop and
/// comes back, with everything real except that desktop: a helper in a
/// thread of the test, which runs as the user, says that the input went to
/// `Winlogon` and captures the desktop of the user instead. It captures the
/// screen of this PC for some seconds and keeps nothing of it. Run it by
/// hand, with `--ignored --nocapture`.
#[test]
#[ignore = "captures the screen of this PC with ffmpeg for some seconds"]
fn shows_another_desktop_through_a_helper() {
    use crate::desktop::{Link, Status};
    use crate::{helper, video};

    let server = server("flow-helper");
    let desktop = Arc::new(Mutex::new(Some("Default".to_string())));
    let command = format!(
        "ffmpeg {}",
        video::secure_ffmpeg_args(0, 30, 8_000, video::DEFAULT_ENCODER).join(" ")
    );
    let pipe = helper::tests::start(Arc::clone(&desktop), command);
    let link = Link::start_for_test(&pipe, Arc::clone(&server.hub));
    lock(&server.hub).desktop = link;
    wait_for("the helper to answer", || {
        lock(&server.hub).desktop.view().status == Status::Ready
    });

    let device = server.paired_device();
    let (mut stream, _) = device.connect(server.port);
    // Version 2, the first monitor, 30 pictures per second, the default bit rate.
    stream
        .write_all(b"CFXV\x02\x00\x1e\x00\x00\x00\x00")
        .unwrap();
    next_image_message(&mut stream, 5);
    let (config, keyframe) = next_capture(&mut stream);
    println!("  ordinary desktop: parameter sets after {config:?}, keyframe after {keyframe:?}");

    *desktop.lock().unwrap() = Some("Winlogon".to_string());
    let (config, keyframe) = next_capture(&mut stream);
    println!("  other desktop:    parameter sets after {config:?}, keyframe after {keyframe:?}");
    assert_eq!(
        lock(&server.hub).desktop.view().other_desktop.as_deref(),
        Some("Winlogon")
    );

    *desktop.lock().unwrap() = Some("Default".to_string());
    let (config, keyframe) = next_capture(&mut stream);
    println!("  ordinary again:   parameter sets after {config:?}, keyframe after {keyframe:?}");

    drop(stream);
    wait_for("the end of the image", || {
        server
            .notes()
            .iter()
            .any(|note| note.starts_with("image ended"))
    });
    // The helper tells through the receiver how each of its captures ended.
    wait_for("the word of the helper", || {
        server
            .notes()
            .iter()
            .any(|note| note.contains("the receiver closed it after"))
    });
    for note in server.notes() {
        println!("  # {note}");
    }
}
