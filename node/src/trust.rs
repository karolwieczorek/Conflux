//! Who may connect: the key of this node, the devices paired with it and
//! the code that pairs a new one. The rules are in docs/pairing-protocol.md.
//!
//! Nothing here writes a code or a key to a log.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use aws_lc_rs::rand::{SecureRandom, SystemRandom};
use aws_lc_rs::{digest, hmac};

/// How long a device stays paired.
pub const PAIRING_LASTS: Duration = Duration::from_secs(7 * 24 * 60 * 60);

/// How long the pairing window stays open, and with it how long a code lives.
pub const WINDOW_LASTS: Duration = Duration::from_secs(5 * 60);

/// After this many wrong tries a code no longer pairs anything.
pub const WRONG_TRIES: u8 = 3;

pub const CODE_LENGTH: usize = 12;

/// The characters of a code: digits and capital letters without 0, O, 1 and
/// I, which are easily taken for each other. There are 32 of them.
pub const ALPHABET: &[u8; 32] = b"23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

/// The first bytes of what a proof is computed over, so that it can be taken
/// for nothing else.
const PROOF_LABEL: &[u8] = b"Conflux pairing proof";

/// The role of the app in a proof, and that of the node. They differ, so
/// that the proof of one side is of no use as the proof of the other.
pub const ROLE_APP: &[u8] = b"app";
/// The node was called the receiver when the proof was laid down. The word is
/// part of what both sides compute, so it stays.
pub const ROLE_NODE: &[u8] = b"receiver";

// Named before the receiver became the node. Under another name the key would
// not be found, and every device would have to be paired again.
const KEY_FILE: &str = "receiver-key.der";
const CERTIFICATE_FILE: &str = "receiver-certificate.der";
const DEVICES_FILE: &str = "paired-devices.txt";

/// The longest name a device may give itself, in characters.
const NAME_LIMIT: usize = 64;

/// How stale the stored time of the last connection may get before the list
/// is written again for it alone.
const LAST_SEEN_STEP: u64 = 60 * 60;

/// The SHA-256 of a certificate. It stands for the key in it.
pub type Fingerprint = [u8; 32];

pub fn fingerprint(certificate: &[u8]) -> Fingerprint {
    let mut result = [0u8; 32];
    result.copy_from_slice(digest::digest(&digest::SHA256, certificate).as_ref());
    result
}

/// A device that was paired with this node.
#[derive(Clone, Debug, PartialEq)]
pub struct Device {
    pub fingerprint: Fingerprint,
    /// The model and the kind of app, as the device named itself.
    pub name: String,
    /// Seconds since the Unix epoch.
    pub paired_at: u64,
    pub last_seen: u64,
    /// The version of the app and the key exchange of its last connection.
    /// Known only while the node runs.
    pub app: Option<String>,
    pub key_exchange: Option<String>,
}

impl Device {
    pub fn ends_at(&self) -> u64 {
        self.paired_at + PAIRING_LASTS.as_secs()
    }

    pub fn ended(&self, now: u64) -> bool {
        now >= self.ends_at()
    }
}

/// How a device that connects stands with this node.
#[derive(Debug, PartialEq)]
pub enum Standing {
    Paired {
        ends_at: u64,
    },
    /// It was paired, and the week is over.
    Ended,
    Unknown,
}

/// The answer to a try to pair.
#[derive(Debug, PartialEq)]
pub enum Attempt {
    /// With the proof of the node and the time the pairing ends.
    Paired {
        proof: [u8; 32],
        ends_at: u64,
    },
    WrongCode {
        tries_left: u8,
    },
    /// The pairing window is not open.
    NotOpen,
    /// The code had three wrong tries and pairs nothing any more.
    Stopped,
}

/// The pairing window while it is open: the code and what happened to it.
/// It pairs one device.
pub struct Window {
    code: String,
    opened: Instant,
    pub wrong_tries: u8,
    /// Where the last wrong try came from.
    pub last_wrong_from: Option<String>,
}

impl Window {
    fn new(code: String) -> Self {
        Window {
            code,
            opened: Instant::now(),
            wrong_tries: 0,
            last_wrong_from: None,
        }
    }

    /// The code in three groups of four, as the window shows it.
    pub fn code_in_groups(&self) -> String {
        self.code
            .as_bytes()
            .chunks(4)
            .map(|group| String::from_utf8_lossy(group).into_owned())
            .collect::<Vec<_>>()
            .join("-")
    }

    pub fn time_left(&self) -> Duration {
        WINDOW_LASTS.saturating_sub(self.opened.elapsed())
    }

    pub fn stopped(&self) -> bool {
        self.wrong_tries >= WRONG_TRIES
    }
}

pub struct Trust {
    dir: PathBuf,
    /// The certificate of this node and its key, as DER.
    pub certificate: Vec<u8>,
    pub key: Vec<u8>,
    pub fingerprint: Fingerprint,
    pub devices: Vec<Device>,
    window: Option<Window>,
    /// Why the list of devices could not be written, if it could not.
    pub store_error: Option<String>,
}

impl Trust {
    /// Reads the key of the node and the paired devices from `dir`, and
    /// makes the key on the first start.
    pub fn load(dir: &Path) -> Result<Trust, String> {
        fs::create_dir_all(dir)
            .map_err(|error| format!("Cannot create the directory {}: {error}", dir.display()))?;
        let key_path = dir.join(KEY_FILE);
        let certificate_path = dir.join(CERTIFICATE_FILE);
        let (certificate, key) = match (fs::read(&certificate_path), fs::read(&key_path)) {
            (Ok(certificate), Ok(key)) => (certificate, key),
            (Err(first), Err(second))
                if first.kind() == io::ErrorKind::NotFound
                    && second.kind() == io::ErrorKind::NotFound =>
            {
                let (certificate, key) = new_identity()?;
                // The key goes first: a certificate without its key is what
                // the next start would stumble over.
                fs::write(&key_path, &key)
                    .and_then(|()| fs::write(&certificate_path, &certificate))
                    .map_err(|error| {
                        format!(
                            "Cannot store the key of the node in {}: {error}",
                            dir.display()
                        )
                    })?;
                (certificate, key)
            }
            _ => {
                return Err(format!(
                    "The key of the node in {} cannot be read. It is the pair of files \
                     {KEY_FILE} and {CERTIFICATE_FILE}. Deleting both makes a new key, and \
                     every device then has to be paired again.",
                    dir.display()
                ));
            }
        };
        let devices = match fs::read_to_string(dir.join(DEVICES_FILE)) {
            Ok(text) => text.lines().filter_map(parse_device).collect(),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Vec::new(),
            Err(error) => {
                return Err(format!(
                    "Cannot read the paired devices in {}: {error}",
                    dir.display()
                ));
            }
        };
        Ok(Trust {
            dir: dir.to_path_buf(),
            fingerprint: fingerprint(&certificate),
            certificate,
            key,
            devices,
            window: None,
            store_error: None,
        })
    }

    pub fn standing(&self, device: &Fingerprint, now: u64) -> Standing {
        match self
            .devices
            .iter()
            .find(|known| &known.fingerprint == device)
        {
            Some(known) if known.ended(now) => Standing::Ended,
            Some(known) => Standing::Paired {
                ends_at: known.ends_at(),
            },
            None => Standing::Unknown,
        }
    }

    /// Notes that a paired device connected, with what it said about itself.
    pub fn seen(&mut self, device: &Fingerprint, now: u64, app: &str, key_exchange: &str) {
        let Some(known) = self
            .devices
            .iter_mut()
            .find(|known| &known.fingerprint == device)
        else {
            return;
        };
        let stale = now.saturating_sub(known.last_seen) >= LAST_SEEN_STEP;
        known.last_seen = now;
        known.app = Some(app.to_string());
        known.key_exchange = Some(key_exchange.to_string());
        if stale {
            self.store();
        }
    }

    /// Opens the pairing window with a new code. Opening it again makes
    /// another code, and the one before is gone.
    pub fn open_window(&mut self) {
        self.window = Some(Window::new(new_code()));
    }

    pub fn close_window(&mut self) {
        self.window = None;
    }

    /// The pairing window, if it is open. It closes by itself when its time is up.
    pub fn window(&mut self) -> Option<&Window> {
        if self
            .window
            .as_ref()
            .is_some_and(|window| window.time_left().is_zero())
        {
            self.window = None;
        }
        self.window.as_ref()
    }

    pub fn window_open(&mut self) -> bool {
        self.window().is_some()
    }

    /// Checks the proof a device sent with the code of the open window, and
    /// pairs the device when it holds, which closes the window. `peer` is
    /// where the try came from.
    pub fn try_pair(
        &mut self,
        device: &Fingerprint,
        name: &str,
        proof: &[u8],
        peer: &str,
        now: u64,
    ) -> Attempt {
        let node = self.fingerprint;
        if self.window().is_none() {
            return Attempt::NotOpen;
        }
        let Some(window) = self.window.as_mut() else {
            return Attempt::NotOpen;
        };
        if window.stopped() {
            return Attempt::Stopped;
        }
        let key = hmac::Key::new(hmac::HMAC_SHA256, window.code.as_bytes());
        let expected = proof_message(ROLE_APP, device, &node);
        // The comparison takes the same time whatever the proof is.
        if hmac::verify(&key, &expected, proof).is_err() {
            window.wrong_tries += 1;
            window.last_wrong_from = Some(peer.to_string());
            return Attempt::WrongCode {
                tries_left: WRONG_TRIES - window.wrong_tries,
            };
        }
        let answer = hmac::sign(&key, &proof_message(ROLE_NODE, device, &node));
        let mut proof = [0u8; 32];
        proof.copy_from_slice(answer.as_ref());

        // A window pairs one device. With that done it closes, and its
        // code is gone: the next device gets a window and a code of its own.
        self.window = None;

        let name = clean_name(name);
        // Pairing again starts a new week for a device that is known.
        self.devices.retain(|known| &known.fingerprint != device);
        let paired = Device {
            fingerprint: *device,
            name,
            paired_at: now,
            last_seen: now,
            app: None,
            key_exchange: None,
        };
        let ends_at = paired.ends_at();
        self.devices.push(paired);
        self.store();
        Attempt::Paired { proof, ends_at }
    }

    /// Takes a device off the list. It has to be paired again to connect.
    pub fn remove(&mut self, device: &Fingerprint) {
        self.devices.retain(|known| &known.fingerprint != device);
        self.store();
    }

    /// The devices whose week is over.
    pub fn ended(&self, now: u64) -> Vec<Fingerprint> {
        self.devices
            .iter()
            .filter(|device| device.ended(now))
            .map(|device| device.fingerprint)
            .collect()
    }

    pub fn name_of(&self, device: &Fingerprint) -> Option<&str> {
        self.devices
            .iter()
            .find(|known| &known.fingerprint == device)
            .map(|known| known.name.as_str())
    }

    /// Writes the list of devices next to the key. A failure is kept for the
    /// window to show, and the list in memory stays in force.
    fn store(&mut self) {
        let text: String = self.devices.iter().map(format_device).collect();
        let path = self.dir.join(DEVICES_FILE);
        let partial = self.dir.join(format!("{DEVICES_FILE}.new"));
        self.store_error = fs::write(&partial, text)
            .and_then(|()| fs::rename(&partial, &path))
            .err()
            .map(|error| format!("{}: {error}", path.display()));
    }
}

/// What both proofs are computed over: the label, the role of the side that
/// proves, and the certificates of the app and of the node, each as its
/// SHA-256. The key of the HMAC is the code.
fn proof_message(role: &[u8], app: &Fingerprint, node: &Fingerprint) -> Vec<u8> {
    let mut message = Vec::with_capacity(PROOF_LABEL.len() + role.len() + 2 + 64);
    message.extend_from_slice(PROOF_LABEL);
    message.push(0);
    message.extend_from_slice(role);
    message.push(0);
    message.extend_from_slice(app);
    message.extend_from_slice(node);
    message
}

/// The proof of one side, for the tests and for a client written in Rust.
#[cfg(test)]
pub fn proof(code: &str, role: &[u8], app: &Fingerprint, node: &Fingerprint) -> [u8; 32] {
    let key = hmac::Key::new(hmac::HMAC_SHA256, code.as_bytes());
    let mut result = [0u8; 32];
    result.copy_from_slice(hmac::sign(&key, &proof_message(role, app, node)).as_ref());
    result
}

#[cfg(test)]
impl Trust {
    /// Opens the window with a code the test knows.
    pub fn open_window_with(&mut self, code: &str) {
        self.window = Some(Window::new(code.to_string()));
    }

    /// Moves the day a device was paired, to try what happens a week later.
    pub fn set_paired_at(&mut self, device: &Fingerprint, paired_at: u64) {
        for known in &mut self.devices {
            if &known.fingerprint == device {
                known.paired_at = paired_at;
            }
        }
    }
}

/// A code of [`CODE_LENGTH`] characters from the random numbers of the system.
/// Every character has 32 values, which a byte gives without a bias.
fn new_code() -> String {
    let mut bytes = [0u8; CODE_LENGTH];
    SystemRandom::new()
        .fill(&mut bytes)
        .expect("the system gives random numbers");
    bytes
        .iter()
        .map(|byte| char::from(ALPHABET[usize::from(byte & 31)]))
        .collect()
}

/// A key and a certificate that names it, signed with that key itself. Nobody
/// vouches for it: a device knows the node by this certificate alone.
fn new_identity() -> Result<(Vec<u8>, Vec<u8>), String> {
    let failed = |error: rcgen::Error| format!("Cannot make the key of the node: {error}");
    let key = rcgen::KeyPair::generate().map_err(failed)?;
    let certificate = rcgen::CertificateParams::new(vec!["conflux-node".to_string()])
        .and_then(|params| params.self_signed(&key))
        .map_err(failed)?;
    Ok((certificate.der().to_vec(), key.serialize_der()))
}

/// A name is shown in the window and written to the log, so it is kept to
/// one short line.
fn clean_name(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .filter(|character| !character.is_control())
        .take(NAME_LIMIT)
        .collect();
    let cleaned = cleaned.trim();
    if cleaned.is_empty() {
        "unnamed device".to_string()
    } else {
        cleaned.to_string()
    }
}

/// One line of the file: fingerprint, day of pairing, last connection, name.
fn format_device(device: &Device) -> String {
    format!(
        "{}\t{}\t{}\t{}\n",
        hex(&device.fingerprint),
        device.paired_at,
        device.last_seen,
        device.name
    )
}

fn parse_device(line: &str) -> Option<Device> {
    let mut fields = line.splitn(4, '\t');
    let fingerprint = unhex(fields.next()?)?;
    let paired_at = fields.next()?.parse().ok()?;
    let last_seen = fields.next()?.parse().ok()?;
    let name = fields.next()?.to_string();
    Some(Device {
        fingerprint,
        name,
        paired_at,
        last_seen,
        app: None,
        key_exchange: None,
    })
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn unhex(text: &str) -> Option<Fingerprint> {
    if text.len() != 64 || !text.is_ascii() {
        return None;
    }
    let mut result = [0u8; 32];
    for (index, byte) in result.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).ok()?;
    }
    Some(result)
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    /// A directory of its own for one test, under the temporary directory.
    pub fn scratch_dir(name: &str) -> PathBuf {
        static COUNTER: AtomicU32 = AtomicU32::new(0);
        let dir = std::env::temp_dir().join(format!(
            "conflux-test-{}-{}-{name}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    const CODE: &str = "ABCDEFGH2345";
    const DEVICE: Fingerprint = [7u8; 32];

    fn trust(name: &str) -> Trust {
        Trust::load(&scratch_dir(name)).unwrap()
    }

    #[test]
    fn computes_the_proof_the_apps_compute() {
        // The same numbers are in PairingProofTest.kt of the apps. They were computed
        // with the hmac module of Python.
        let app: Fingerprint = std::array::from_fn(|index| index as u8);
        let node: Fingerprint = std::array::from_fn(|index| 32 + index as u8);
        assert_eq!(
            hex(&proof(CODE, ROLE_APP, &app, &node)),
            "5539ca8396dc57a6fcf771778a35c81edac68ad6cb8bcb4800054ea667720732"
        );
        assert_eq!(
            hex(&proof(CODE, ROLE_NODE, &app, &node)),
            "a11d6788be278922c0d21a2fc04064151714bbcb77e0dc1a03391989064ccd5b"
        );
    }

    #[test]
    fn makes_codes_of_twelve_characters_without_lookalikes() {
        let mut seen = std::collections::HashSet::new();
        for _ in 0..200 {
            let code = new_code();
            assert_eq!(code.len(), CODE_LENGTH);
            assert!(code.bytes().all(|byte| ALPHABET.contains(&byte)), "{code}");
            assert!(!code.contains(['0', 'O', '1', 'I']));
            seen.insert(code);
        }
        assert_eq!(seen.len(), 200);
    }

    #[test]
    fn shows_the_code_in_three_groups() {
        assert_eq!(
            Window::new(CODE.to_string()).code_in_groups(),
            "ABCD-EFGH-2345"
        );
    }

    #[test]
    fn keeps_its_key_and_its_devices_across_starts() {
        let dir = scratch_dir("keeps");
        let mut first = Trust::load(&dir).unwrap();
        first.open_window_with(CODE);
        let proof = proof(CODE, ROLE_APP, &DEVICE, &first.fingerprint);
        assert!(matches!(
            first.try_pair(&DEVICE, "Quest 3, Remote Horizon OS", &proof, "peer", 1_000),
            Attempt::Paired { .. }
        ));

        let second = Trust::load(&dir).unwrap();
        assert_eq!(second.certificate, first.certificate);
        assert_eq!(second.key, first.key);
        assert_eq!(second.devices.len(), 1);
        assert_eq!(second.devices[0].name, "Quest 3, Remote Horizon OS");
        assert_eq!(second.devices[0].paired_at, 1_000);
        assert_eq!(second.devices[0].fingerprint, DEVICE);
    }

    #[test]
    fn pairs_only_with_the_window_open() {
        let mut trust = trust("window");
        let proof = proof(CODE, ROLE_APP, &DEVICE, &trust.fingerprint);
        assert_eq!(
            trust.try_pair(&DEVICE, "phone", &proof, "peer", 0),
            Attempt::NotOpen
        );
        assert_eq!(trust.standing(&DEVICE, 0), Standing::Unknown);

        trust.open_window_with(CODE);
        let node = trust.fingerprint;
        match trust.try_pair(&DEVICE, "phone", &proof, "peer", 0) {
            Attempt::Paired {
                proof: answer,
                ends_at,
            } => {
                assert_eq!(answer, super::proof(CODE, ROLE_NODE, &DEVICE, &node));
                assert_eq!(ends_at, PAIRING_LASTS.as_secs());
            }
            other => panic!("{other:?}"),
        }
        // That was the one device of this window: it has closed, and the
        // same code pairs no other.
        assert!(!trust.window_open());
        let other = [9u8; 32];
        let again = super::proof(CODE, ROLE_APP, &other, &node);
        assert_eq!(
            trust.try_pair(&other, "headset", &again, "peer", 0),
            Attempt::NotOpen
        );
        // A device that is paired stays paired when the window closes.
        assert!(matches!(
            trust.standing(&DEVICE, 1),
            Standing::Paired { .. }
        ));
    }

    #[test]
    fn a_new_window_has_a_new_code() {
        let mut trust = trust("newcode");
        trust.open_window();
        let first = trust.window().unwrap().code.clone();
        trust.open_window();
        assert_ne!(trust.window().unwrap().code, first);
    }

    #[test]
    fn stops_a_code_after_three_wrong_tries() {
        let mut trust = trust("wrong");
        trust.open_window_with(CODE);
        let wrong = proof("ZZZZZZZZZZZZ", ROLE_APP, &DEVICE, &trust.fingerprint);
        let right = proof(CODE, ROLE_APP, &DEVICE, &trust.fingerprint);
        assert_eq!(
            trust.try_pair(&DEVICE, "phone", &wrong, "10.0.0.9:1", 0),
            Attempt::WrongCode { tries_left: 2 }
        );
        assert_eq!(
            trust.try_pair(&DEVICE, "phone", &wrong, "10.0.0.9:2", 0),
            Attempt::WrongCode { tries_left: 1 }
        );
        assert_eq!(
            trust.try_pair(&DEVICE, "phone", &wrong, "10.0.0.9:3", 0),
            Attempt::WrongCode { tries_left: 0 }
        );
        // Now even the right code pairs nothing, and the window says why.
        assert_eq!(
            trust.try_pair(&DEVICE, "phone", &right, "peer", 0),
            Attempt::Stopped
        );
        let window = trust.window().unwrap();
        assert!(window.stopped());
        assert_eq!(window.last_wrong_from.as_deref(), Some("10.0.0.9:3"));
        assert_eq!(trust.standing(&DEVICE, 0), Standing::Unknown);

        // The user makes a new code, and that one works.
        trust.open_window_with("NEWCODE23456");
        let right = proof("NEWCODE23456", ROLE_APP, &DEVICE, &trust.fingerprint);
        assert!(matches!(
            trust.try_pair(&DEVICE, "phone", &right, "peer", 0),
            Attempt::Paired { .. }
        ));
    }

    #[test]
    fn refuses_the_proof_of_another_device_or_of_the_node() {
        let mut trust = trust("other");
        trust.open_window_with(CODE);
        let node = trust.fingerprint;
        // The right code, but the proof was made for another certificate.
        let for_another = proof(CODE, ROLE_APP, &[8u8; 32], &node);
        assert!(matches!(
            trust.try_pair(&DEVICE, "phone", &for_another, "peer", 0),
            Attempt::WrongCode { .. }
        ));
        // The proof of the node sent back as that of the app.
        let reflected = proof(CODE, ROLE_NODE, &DEVICE, &node);
        assert!(matches!(
            trust.try_pair(&DEVICE, "phone", &reflected, "peer", 0),
            Attempt::WrongCode { .. }
        ));
    }

    #[test]
    fn a_pairing_ends_after_a_week_and_starts_again_when_paired_again() {
        let mut trust = trust("week");
        trust.open_window_with(CODE);
        let right = proof(CODE, ROLE_APP, &DEVICE, &trust.fingerprint);
        trust.try_pair(&DEVICE, "phone", &right, "peer", 100);
        let week = PAIRING_LASTS.as_secs();

        assert_eq!(
            trust.standing(&DEVICE, 100 + week - 1),
            Standing::Paired {
                ends_at: 100 + week
            }
        );
        assert_eq!(trust.standing(&DEVICE, 100 + week), Standing::Ended);
        assert_eq!(trust.ended(100 + week), [DEVICE]);
        assert!(trust.ended(100 + week - 1).is_empty());

        trust.open_window_with(CODE);
        trust.try_pair(&DEVICE, "phone", &right, "peer", 100 + week);
        assert_eq!(trust.devices.len(), 1);
        assert_eq!(
            trust.standing(&DEVICE, 100 + week),
            Standing::Paired {
                ends_at: 100 + 2 * week
            }
        );
    }

    #[test]
    fn removes_a_device() {
        let dir = scratch_dir("remove");
        let mut trust = Trust::load(&dir).unwrap();
        trust.open_window_with(CODE);
        let right = proof(CODE, ROLE_APP, &DEVICE, &trust.fingerprint);
        trust.try_pair(&DEVICE, "phone", &right, "peer", 0);
        trust.remove(&DEVICE);
        assert_eq!(trust.standing(&DEVICE, 0), Standing::Unknown);
        assert!(Trust::load(&dir).unwrap().devices.is_empty());
    }

    #[test]
    fn keeps_a_name_to_one_short_line() {
        assert_eq!(
            clean_name("  Quest 3,\tRemote\nHorizon "),
            "Quest 3,RemoteHorizon"
        );
        assert_eq!(clean_name(""), "unnamed device");
        assert_eq!(clean_name(&"x".repeat(200)).len(), NAME_LIMIT);
    }

    #[test]
    fn reads_back_what_it_writes() {
        let device = Device {
            fingerprint: DEVICE,
            name: "POCO F5, Remote Android".to_string(),
            paired_at: 1_800_000_000,
            last_seen: 1_800_000_500,
            app: None,
            key_exchange: None,
        };
        let line = format_device(&device);
        assert_eq!(parse_device(line.trim_end_matches('\n')), Some(device));
        assert_eq!(parse_device("not a device"), None);
    }
}
