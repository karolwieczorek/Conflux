//! The protection around every connection: TLS 1.3 with a certificate on
//! both sides, the two lines that open a connection, and the exchange that
//! pairs a device. All of it is described in docs/pairing-protocol.md.
//!
//! The cryptography is that of rustls and of the library behind it. This
//! file only says what is asked of them.

use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpStream};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use rustls::crypto::{CryptoProvider, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{DigitallySignedStruct, DistinguishedName, ServerConfig, ServerConnection};

use crate::trust::{self, Attempt, Fingerprint, Trust};

/// A connection inside TLS.
pub type Stream = rustls::StreamOwned<ServerConnection, TcpStream>;

/// Starts a connection that pairs a device.
pub const PAIR_MAGIC: [u8; 4] = *b"CFXP";

/// The answers to a try to pair, as the first byte of the reply.
pub const PAIRED: u8 = 0;
pub const WRONG_CODE: u8 = 1;
pub const NOT_OPEN: u8 = 2;
pub const STOPPED: u8 = 3;

/// The longest line a device may open a connection with.
const LINE_LIMIT: usize = 256;

/// How long the same refusal of the same address stays out of the log after
/// it was written there. A device that is not paired tries again and again.
const REFUSAL_QUIET: Duration = Duration::from_secs(60);

/// How many refusals the window keeps.
const REFUSALS_KEPT: usize = 8;

/// Takes the certificate of every device. Which devices may connect is
/// decided afterwards, from the certificate, by the list of paired devices:
/// no authority vouches for a device, so there is no chain to check here.
/// What is checked is that the device holds the key of its certificate,
/// which is the signature of the handshake.
#[derive(Debug)]
struct AnyDevice(Arc<CryptoProvider>);

impl ClientCertVerifier for AnyDevice {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, rustls::Error> {
        Ok(ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        Err(rustls::Error::General("only TLS 1.3 is spoken".to_string()))
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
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

/// What rustls is asked for: TLS 1.3 only, the certificate of this receiver,
/// and a certificate from every device. The key exchanges are those rustls
/// prefers, which puts X25519 with ML-KEM first.
pub fn server_config(trust: &Trust) -> Result<Arc<ServerConfig>, String> {
    let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
    let certificate = CertificateDer::from(trust.certificate.clone());
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(trust.key.clone()));
    ServerConfig::builder_with_provider(Arc::clone(&provider))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .and_then(|builder| {
            builder
                .with_client_cert_verifier(Arc::new(AnyDevice(provider)))
                .with_single_cert(vec![certificate], key)
        })
        .map(|mut config| {
            // Every connection does the whole handshake, so that both sides
            // show their certificate every time and none is taken on trust
            // from an earlier connection.
            config.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
            config.send_tls13_tickets = 0;
            Arc::new(config)
        })
        .map_err(|error| format!("Cannot use the key of the receiver: {error}"))
}

/// Does the handshake. The error says why it failed, in words for the log.
pub fn accept(config: &Arc<ServerConfig>, tcp: TcpStream) -> Result<Stream, String> {
    let connection =
        ServerConnection::new(Arc::clone(config)).map_err(|error| error.to_string())?;
    let mut stream = rustls::StreamOwned::new(connection, tcp);
    while stream.conn.is_handshaking() {
        if let Err(error) = stream.conn.complete_io(&mut stream.sock) {
            let text = error.to_string();
            // An app from before v0.2.0 opens with its four bytes and no TLS.
            return Err(if text.contains("InvalidContentType") {
                "it does not speak TLS, as an app older than v0.2.0 does not".to_string()
            } else {
                format!("the TLS handshake failed: {text}")
            });
        }
    }
    Ok(stream)
}

/// The fingerprint of the certificate the device showed.
pub fn device_of(stream: &Stream) -> Option<Fingerprint> {
    stream
        .conn
        .peer_certificates()
        .and_then(|certificates| certificates.first())
        .map(|certificate| trust::fingerprint(certificate.as_ref()))
}

/// The name of the key exchange the connection got, for example `X25519MLKEM768`.
pub fn key_exchange(stream: &Stream) -> String {
    stream.conn.negotiated_key_exchange_group().map_or_else(
        || "unknown".to_string(),
        |group| format!("{:?}", group.name()),
    )
}

/// Tells the device that the connection ends here, so that it does not take
/// the end for a fault.
pub fn finish(stream: &mut Stream) {
    stream.conn.send_close_notify();
    let _ = stream.conn.complete_io(&mut stream.sock);
}

/// Reads one line of text, without its line ending. It is read byte by byte,
/// so that nothing after the line is taken.
pub fn read_line(reader: &mut impl Read) -> io::Result<String> {
    let mut line = Vec::new();
    let mut byte = [0u8; 1];
    loop {
        reader.read_exact(&mut byte)?;
        if byte[0] == b'\n' {
            break;
        }
        if line.len() == LINE_LIMIT {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "the first line is too long",
            ));
        }
        line.push(byte[0]);
    }
    if line.last() == Some(&b'\r') {
        line.pop();
    }
    String::from_utf8(line)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "the first line is not text"))
}

/// The value of `key` in a line of `key=value` pairs separated by spaces.
pub fn value<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    line.split(' ').find_map(|pair| {
        pair.split_once('=')
            .filter(|(name, _)| *name == key)
            .map(|(_, value)| value)
    })
}

/// Reads what a device sends to be paired, after the magic number: the
/// length of its name, the name, and the proof. Returns the name and the proof.
pub fn read_pairing(reader: &mut impl Read) -> io::Result<(String, [u8; 32])> {
    let mut length = [0u8; 1];
    reader.read_exact(&mut length)?;
    let mut name = vec![0u8; usize::from(length[0])];
    reader.read_exact(&mut name)?;
    let mut proof = [0u8; 32];
    reader.read_exact(&mut proof)?;
    Ok((String::from_utf8_lossy(&name).into_owned(), proof))
}

/// The reply to a try to pair.
pub fn pairing_reply(attempt: &Attempt) -> Vec<u8> {
    match attempt {
        Attempt::Paired { proof, ends_at } => {
            let mut reply = vec![PAIRED];
            reply.extend_from_slice(proof);
            reply.extend_from_slice(&ends_at.to_le_bytes());
            reply
        }
        Attempt::WrongCode { tries_left } => vec![WRONG_CODE, *tries_left],
        Attempt::NotOpen => vec![NOT_OPEN],
        Attempt::Stopped => vec![STOPPED],
    }
}

/// A connection that was refused, for the window.
pub struct Refusal {
    /// The address without the port, which changes with every try.
    pub from: String,
    pub reason: String,
    pub count: u64,
    pub last: Instant,
    noted: Instant,
}

/// An open connection of a paired device, kept so that it can be closed.
struct Link {
    id: u64,
    device: Fingerprint,
    socket: TcpStream,
    cut: Cut,
}

/// Says whether the receiver ended a connection. The gate sets it, and the
/// thread that serves the connection reads it before it uses anything the
/// device sent: Windows can still hand over what arrives after a connection
/// was shut down under a thread that waits on it.
#[derive(Clone, Default)]
pub struct Cut(Arc<AtomicBool>);

impl Cut {
    pub fn is_set(&self) -> bool {
        self.0.load(Ordering::SeqCst)
    }

    pub(crate) fn set(&self) {
        self.0.store(true, Ordering::SeqCst);
    }
}

/// What ends a connection that the receiver cut, in words for the log.
pub const ENDED_BY_RECEIVER: &str = "the receiver ended the connection";

/// Who is let in, and who is in.
pub struct Gate {
    pub trust: Trust,
    links: Vec<Link>,
    next_link: u64,
    pub refusals: Vec<Refusal>,
}

impl Gate {
    pub fn new(trust: Trust) -> Self {
        Gate {
            trust,
            links: Vec::new(),
            next_link: 0,
            refusals: Vec::new(),
        }
    }

    /// Records the connection of a paired device. The number it returns ends
    /// the record with [`Gate::unlink`], and the other value says when the
    /// receiver has ended the connection.
    pub fn link(&mut self, device: Fingerprint, socket: TcpStream) -> (u64, Cut) {
        self.next_link += 1;
        let cut = Cut::default();
        self.links.push(Link {
            id: self.next_link,
            device,
            socket,
            cut: cut.clone(),
        });
        (self.next_link, cut)
    }

    pub fn unlink(&mut self, id: u64) {
        self.links.retain(|link| link.id != id);
    }

    /// How many connections of a device are open and not ended by the receiver.
    pub fn links_of(&self, device: &Fingerprint) -> usize {
        self.links
            .iter()
            .filter(|link| &link.device == device && !link.cut.is_set())
            .count()
    }

    /// Closes every open connection of a device at once, and says how many.
    /// From that moment nothing the device sends is used and nothing is sent
    /// to it. The threads that serve the connections end by themselves, when
    /// they next look at their [`Cut`].
    pub fn close_links(&mut self, device: &Fingerprint) -> usize {
        let mut closed = 0;
        for link in &self.links {
            if &link.device == device && !link.cut.is_set() {
                // The mark comes first, so that whatever still arrives
                // finds it set.
                link.cut.set();
                let _ = link.socket.shutdown(Shutdown::Both);
                closed += 1;
            }
        }
        closed
    }

    /// Counts a refused connection, and says whether it belongs in the log:
    /// the first of its kind from an address does, and the same again does
    /// only after a while.
    pub fn refuse(&mut self, peer: &str, reason: &str) -> bool {
        let from = address_of(peer);
        let now = Instant::now();
        if let Some(known) = self
            .refusals
            .iter_mut()
            .find(|refusal| refusal.from == from && refusal.reason == reason)
        {
            known.count += 1;
            known.last = now;
            if now.duration_since(known.noted) < REFUSAL_QUIET {
                return false;
            }
            known.noted = now;
            return true;
        }
        if self.refusals.len() == REFUSALS_KEPT {
            self.refusals.remove(0);
        }
        self.refusals.push(Refusal {
            from: from.to_string(),
            reason: reason.to_string(),
            count: 1,
            last: now,
            noted: now,
        });
        true
    }
}

/// `192.168.1.83` of `192.168.1.83:51234`.
fn address_of(peer: &str) -> &str {
    peer.rsplit_once(':').map_or(peer, |(address, _)| address)
}

/// Writes all of `bytes` and sends them on their way.
pub fn send(stream: &mut Stream, bytes: &[u8]) -> io::Result<()> {
    stream.write_all(bytes)?;
    stream.flush()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_a_line_and_leaves_what_follows() {
        let mut source: &[u8] = b"app=0.2.0 client=quest\r\nCFXI";
        assert_eq!(read_line(&mut source).unwrap(), "app=0.2.0 client=quest");
        assert_eq!(source, b"CFXI");

        let mut long: &[u8] = &[b'a'; 300];
        assert!(read_line(&mut long).is_err());
        let mut unfinished: &[u8] = b"app=0.2.0";
        assert!(read_line(&mut unfinished).is_err());
    }

    #[test]
    fn finds_the_value_of_a_key() {
        let line = "app=0.2.0 client=quest";
        assert_eq!(value(line, "app"), Some("0.2.0"));
        assert_eq!(value(line, "client"), Some("quest"));
        assert_eq!(value(line, "pp"), None);
        assert_eq!(value("", "app"), None);
    }

    #[test]
    fn reads_a_try_to_pair() {
        let mut bytes = vec![5];
        bytes.extend_from_slice(b"phone");
        bytes.extend_from_slice(&[9u8; 32]);
        let (name, proof) = read_pairing(&mut bytes.as_slice()).unwrap();
        assert_eq!(name, "phone");
        assert_eq!(proof, [9u8; 32]);
        // A connection that ends before the proof is not a try.
        assert!(read_pairing(&mut &bytes[..20]).is_err());
    }

    #[test]
    fn writes_the_replies_to_a_try() {
        let paired = pairing_reply(&Attempt::Paired {
            proof: [4u8; 32],
            ends_at: 0x0102030405060708,
        });
        assert_eq!(paired.len(), 41);
        assert_eq!(paired[0], PAIRED);
        assert_eq!(&paired[1..33], &[4u8; 32]);
        assert_eq!(&paired[33..], &[8, 7, 6, 5, 4, 3, 2, 1]);
        assert_eq!(
            pairing_reply(&Attempt::WrongCode { tries_left: 2 }),
            [WRONG_CODE, 2]
        );
        assert_eq!(pairing_reply(&Attempt::NotOpen), [NOT_OPEN]);
        assert_eq!(pairing_reply(&Attempt::Stopped), [STOPPED]);
    }

    #[test]
    fn notes_a_refusal_once_and_counts_the_rest() {
        let trust = Trust::load(&crate::trust::tests::scratch_dir("refusals")).unwrap();
        let mut gate = Gate::new(trust);
        assert!(gate.refuse("10.0.0.5:1000", "not paired"));
        assert!(!gate.refuse("10.0.0.5:1001", "not paired"));
        assert!(!gate.refuse("10.0.0.5:1002", "not paired"));
        // Another reason, or another address, is news.
        assert!(gate.refuse("10.0.0.5:1003", "its pairing has ended"));
        assert!(gate.refuse("10.0.0.6:1000", "not paired"));
        assert_eq!(gate.refusals.len(), 3);
        assert_eq!(gate.refusals[0].from, "10.0.0.5");
        assert_eq!(gate.refusals[0].count, 3);
    }
}
