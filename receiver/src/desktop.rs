//! The receiver's side of the secure desktop: the connection to the helper,
//! what the helper says about the desktop that takes the input, and putting
//! the helper on the PC and taking it off again.
//!
//! The helper is described in `helper.rs`. It is a copy of this program in
//! the directory of Windows for programs, where only an administrator can
//! write, and a scheduled task of the system account that starts it. The
//! task has no trigger: the receiver runs it when it starts, and the helper
//! ends when the receiver stops watching it.
//!
//! Only a receiver that runs as administrator uses the helper. The helper
//! can answer a UAC prompt, so a receiver that any program of the user could
//! pose as must not reach it.

use std::env;
use std::ffi::c_void;
use std::fs::{self, File};
use std::io::{self, Write};
use std::mem::size_of;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::ptr::null_mut;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
use windows_sys::Win32::Security::{
    GetTokenInformation, TOKEN_ELEVATION, TOKEN_QUERY, TokenElevation,
};
use windows_sys::Win32::System::Com::CoTaskMemFree;
use windows_sys::Win32::System::SystemInformation::GetSystemDirectoryW;
use windows_sys::Win32::System::Threading::{GetCurrentProcess, OpenProcessToken};
use windows_sys::Win32::UI::Shell::{FOLDERID_ProgramFiles, SHGetKnownFolderPath};

use crate::helper::{self, StreamRequest};
use crate::hub::{self, Hub, VERSION};
use crate::input::{Button, Injector};
use crate::keys::WindowsKey;
use crate::pipe::{self, PROTOCOL};
use crate::system_input::Event;

/// The name of the scheduled task that starts the helper.
pub const TASK_NAME: &str = "Conflux secure desktop";

/// The directory of the helper, inside the directory of Windows for programs.
const DIRECTORY: &str = "Conflux";

/// How often the task is run for a helper that does not answer, before the
/// receiver waits for the user.
const RUNS: u32 = 3;

/// How long a helper may take from the start of the task to its pipe.
const START_LIMIT: Duration = Duration::from_secs(5);

/// How long the file of a helper that is ending may stay in use.
const FILE_LIMIT: Duration = Duration::from_secs(10);

/// How long input is not offered to a helper that just failed to take it.
const INPUT_PAUSE: Duration = Duration::from_millis(500);

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Where the receiver stands with its helper.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Status {
    /// The receiver does not look for a helper at all.
    Off,
    /// The receiver does not run as administrator, and the helper would not
    /// let it in.
    NotElevated,
    NotInstalled,
    Starting,
    /// The helper answers.
    Ready,
    /// What went wrong, in words for the window.
    Failed(String),
}

/// What the window shows of the link.
pub struct View {
    pub status: Status,
    /// The desktop that takes the input, while it is not the ordinary one.
    pub other_desktop: Option<String>,
    /// What is being done to the helper at the moment.
    pub busy: Option<&'static str>,
}

struct State {
    status: Status,
    /// The desktop that takes the input, as the helper named it last.
    desktop: Option<String>,
    busy: Option<&'static str>,
    /// Set while the helper is installed or removed. The link lets go of
    /// the helper then, so that it ends and frees its file.
    paused: bool,
    connected: bool,
    /// Set when only the user can help. The link tries nothing until then.
    held: bool,
    runs: u32,
    ffmpeg: Option<String>,
}

/// The connection of a receiver to its helper.
pub struct Link {
    pipe: String,
    /// Whether the pipe has to belong to the system account, and whether the
    /// scheduled task is run when nothing answers. Both hold outside tests.
    real: bool,
    secure: AtomicBool,
    state: Mutex<State>,
    wake: Condvar,
}

impl Link {
    fn new(pipe: &str, real: bool, status: Status) -> Arc<Link> {
        Arc::new(Link {
            pipe: pipe.to_string(),
            real,
            secure: AtomicBool::new(false),
            state: Mutex::new(State {
                status,
                desktop: None,
                busy: None,
                paused: false,
                connected: false,
                held: false,
                runs: 0,
                ffmpeg: find_ffmpeg(),
            }),
            wake: Condvar::new(),
        })
    }

    /// A link that never looks for a helper.
    pub fn none() -> Arc<Link> {
        Link::new(pipe::NAME, true, Status::Off)
    }

    /// The link of a receiver. It looks for the helper only when the
    /// receiver runs as administrator.
    pub fn start(hub: Arc<Mutex<Hub>>) -> Arc<Link> {
        if !is_elevated() {
            return Link::new(pipe::NAME, true, Status::NotElevated);
        }
        let link = Link::new(pipe::NAME, true, Status::Starting);
        let running = Arc::clone(&link);
        thread::spawn(move || running.run(&hub));
        link
    }

    /// A link to a helper of a test, which is reached by `pipe`, belongs to
    /// the user and is never started by a task.
    #[cfg(test)]
    pub fn start_for_test(pipe: &str, hub: Arc<Mutex<Hub>>) -> Arc<Link> {
        let link = Link::new(pipe, false, Status::Starting);
        let running = Arc::clone(&link);
        thread::spawn(move || running.run(&hub));
        link
    }

    /// Whether the input is on a desktop that only the helper captures.
    pub fn secure(&self) -> bool {
        self.secure.load(Ordering::SeqCst)
    }

    pub fn view(&self) -> View {
        let state = self.lock();
        View {
            status: state.status.clone(),
            other_desktop: state
                .desktop
                .clone()
                .filter(|name| !name.eq_ignore_ascii_case(helper::ORDINARY)),
            busy: state.busy,
        }
    }

    /// Asks the helper for the pictures of the desktop that takes the input.
    /// What comes back is the FLV stream of ffmpeg, to its end.
    pub fn open_stream(
        &self,
        monitor: u8,
        fps: u8,
        bitrate_kbps: u32,
        encoder: &str,
    ) -> io::Result<File> {
        let ffmpeg = self.lock().ffmpeg.clone().ok_or_else(|| {
            io::Error::other("ffmpeg was not found in PATH, and the helper needs its full path")
        })?;
        let mut stream = self.connect()?;
        let request = StreamRequest {
            monitor,
            fps,
            bitrate_kbps,
            encoder: encoder.to_string(),
            ffmpeg,
        };
        stream.write_all(request.line().as_bytes())?;
        Ok(stream)
    }

    /// Opens a connection that takes input for the desktop that has it.
    fn open_input(&self) -> io::Result<File> {
        let mut input = self.connect()?;
        input.write_all(format!("input\tprotocol={PROTOCOL}\n").as_bytes())?;
        Ok(input)
    }

    /// Opens a connection to the helper and makes sure that it is the helper.
    fn connect(&self) -> io::Result<File> {
        let connection = pipe::connect(&self.pipe)?;
        if self.real && !pipe::owner_is_system(&connection)? {
            return Err(io::Error::other(
                "something else than the helper of the system account answers at its pipe",
            ));
        }
        Ok(connection)
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn set(&self, status: Status) {
        self.lock().status = status;
    }

    /// Waits for `limit`, or until something is done to the helper.
    fn rest(&self, limit: Duration) {
        let state = self.lock();
        let _ = self.wake.wait_timeout(state, limit);
    }

    /// Stops everything until the user does something about the helper.
    fn fail(&self, hub: &Mutex<Hub>, text: String) {
        hub::lock(hub).note(&format!("secure desktop: {text}"));
        let mut state = self.lock();
        state.status = Status::Failed(text);
        state.held = true;
    }

    /// Keeps a connection to the helper for as long as the receiver runs.
    fn run(&self, hub: &Mutex<Hub>) {
        loop {
            let waiting = {
                let state = self.lock();
                state.paused || state.held
            };
            if waiting {
                self.rest(Duration::from_millis(200));
                continue;
            }
            let Some(connection) = self.reach(hub) else {
                continue;
            };
            self.watch(connection, hub);
        }
    }

    /// Opens a connection to the helper, and starts the helper first when
    /// nothing answers.
    fn reach(&self, hub: &Mutex<Hub>) -> Option<File> {
        if let Ok(connection) = pipe::connect(&self.pipe) {
            return Some(connection);
        }
        if !self.real {
            self.rest(Duration::from_millis(50));
            return None;
        }
        if !helper_path().is_some_and(|path| path.exists()) {
            self.set(Status::NotInstalled);
            self.rest(Duration::from_secs(5));
            return None;
        }
        let runs = {
            let mut state = self.lock();
            state.runs += 1;
            state.status = Status::Starting;
            state.runs
        };
        if runs > RUNS {
            self.fail(
                hub,
                format!(
                    "the helper was started {RUNS} times and did not answer{}",
                    last_words_of_the_helper()
                ),
            );
            return None;
        }
        if let Err(error) = schtasks(&["/run", "/tn", TASK_NAME]) {
            self.fail(
                hub,
                format!("the task of the helper cannot be run: {error}"),
            );
            return None;
        }
        let started = Instant::now();
        while started.elapsed() < START_LIMIT {
            thread::sleep(Duration::from_millis(50));
            if let Ok(connection) = pipe::connect(&self.pipe) {
                return Some(connection);
            }
        }
        None
    }

    /// Listens to what the helper says until the connection ends.
    fn watch(&self, mut connection: File, hub: &Mutex<Hub>) {
        match self.real.then(|| pipe::owner_is_system(&connection)) {
            None | Some(Ok(true)) => {}
            Some(_) => {
                self.fail(
                    hub,
                    "something else than the helper of the system account answers at its pipe"
                        .to_string(),
                );
                return;
            }
        }
        let hello = connection
            .write_all(format!("watch\tprotocol={PROTOCOL}\n").as_bytes())
            .and_then(|()| pipe::read_line(&mut connection));
        let hello = match hello {
            Ok(hello) => hello,
            Err(error) => {
                hub::lock(hub).note(&format!(
                    "secure desktop: the helper did not say hello: {error}"
                ));
                self.rest(Duration::from_secs(1));
                return;
            }
        };
        let version = pipe::field(&hello, "helper").unwrap_or("?");
        if version != VERSION {
            self.fail(
                hub,
                format!(
                    "the installed helper is v{version}, and this receiver is v{VERSION}. \
                     Install it again."
                ),
            );
            return;
        }
        if pipe::field(&hello, "protocol") != Some(&PROTOCOL.to_string()) {
            self.fail(
                hub,
                format!(
                    "the installed helper is an earlier build of v{VERSION} than this \
                     receiver. Install it again."
                ),
            );
            return;
        }
        {
            let mut state = self.lock();
            state.status = Status::Ready;
            state.connected = true;
            state.runs = 0;
        }
        hub::lock(hub).note(&format!("secure desktop: the helper v{version} answers"));

        let reason = loop {
            let line = match pipe::read_line(&mut connection) {
                Ok(line) => line,
                Err(error) => break Some(error.to_string()),
            };
            // The helper writes twice a second, so this is looked at as often.
            if self.lock().paused {
                break None;
            }
            match line.split_once('\t') {
                Some(("desktop", name)) => self.input_on(name, hub),
                Some(("note", text)) => {
                    hub::lock(hub).note(&format!("secure desktop helper: {text}"));
                }
                _ => {}
            }
        };

        self.secure.store(false, Ordering::SeqCst);
        {
            let mut state = self.lock();
            state.connected = false;
            state.desktop = None;
            if reason.is_some() {
                state.status = Status::Starting;
            }
        }
        self.wake.notify_all();
        if let Some(reason) = reason {
            hub::lock(hub).note(&format!("secure desktop: the helper went away: {reason}"));
            self.rest(Duration::from_secs(1));
        }
    }

    /// Takes the name of the desktop that takes the input.
    fn input_on(&self, name: &str, hub: &Mutex<Hub>) {
        let before = {
            let mut state = self.lock();
            if state.desktop.as_deref() == Some(name) {
                return;
            }
            state.desktop.replace(name.to_string())
        };
        let secure = !name.eq_ignore_ascii_case(helper::ORDINARY);
        self.secure.store(secure, Ordering::SeqCst);
        if secure {
            hub::lock(hub).note(&format!(
                "secure desktop: the input went to the desktop {name}"
            ));
        } else if before.is_some() {
            hub::lock(hub).note("secure desktop: the input is back on the ordinary desktop");
        }
    }

    /// Lets go of the helper, so that it ends, and says in the window what
    /// is being done.
    fn begin(&self, what: &'static str) {
        let mut state = self.lock();
        state.busy = Some(what);
        state.paused = true;
        let limit = Instant::now() + Duration::from_secs(3);
        while state.connected && Instant::now() < limit {
            state = self
                .wake
                .wait_timeout(state, Duration::from_millis(100))
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .0;
        }
    }

    fn end(&self) {
        {
            let mut state = self.lock();
            state.busy = None;
            state.paused = false;
            state.held = false;
            state.runs = 0;
            if state.status != Status::Ready {
                state.status = Status::Starting;
            }
        }
        self.wake.notify_all();
    }

    /// Puts the helper on this PC: a copy of this program where only an
    /// administrator can write, and the task that starts it. It works in a
    /// thread of its own, and the window shows how it went.
    pub fn install(self: &Arc<Self>, hub: Arc<Mutex<Hub>>) {
        let link = Arc::clone(self);
        thread::spawn(move || {
            link.begin("installing the helper");
            let result = install();
            link.end();
            match result {
                Ok(path) => hub::lock(&hub).note(&format!(
                    "secure desktop: the helper was installed as {}",
                    path.display()
                )),
                Err(error) => link.fail(&hub, format!("the helper was not installed: {error}")),
            }
        });
    }

    /// Takes the helper off this PC again.
    pub fn remove(self: &Arc<Self>, hub: Arc<Mutex<Hub>>) {
        let link = Arc::clone(self);
        thread::spawn(move || {
            link.begin("removing the helper");
            let result = remove();
            link.end();
            match result {
                Ok(()) => hub::lock(&hub).note("secure desktop: the helper was removed"),
                Err(error) => link.fail(&hub, format!("the helper was not removed: {error}")),
            }
        });
    }
}

/// Injects where the input is: with `local` on the desktop of this receiver,
/// and through the helper while the secure desktop has the input. Only the
/// helper reaches that one.
pub struct Routed<L: Injector> {
    local: L,
    link: Arc<Link>,
    /// The connection to the helper, open while the secure desktop is up.
    helper: Option<File>,
    /// When the helper last failed to take input.
    failed: Option<Instant>,
}

impl<L: Injector> Routed<L> {
    pub fn new(local: L, link: Arc<Link>) -> Self {
        Routed {
            local,
            link,
            helper: None,
            failed: None,
        }
    }

    /// Returns the event when it is for the desktop of this receiver, and
    /// sends it to the helper otherwise. An event the helper cannot take is
    /// lost: on the secure desktop nothing else could inject it.
    fn route(&mut self, event: Event) -> Option<Event> {
        if !self.link.secure() {
            self.helper = None;
            return Some(event);
        }
        if self.helper.is_none() {
            if self.failed.is_some_and(|at| at.elapsed() < INPUT_PAUSE) {
                return None;
            }
            match self.link.open_input() {
                Ok(helper) => self.helper = Some(helper),
                Err(_) => {
                    self.failed = Some(Instant::now());
                    return None;
                }
            }
        }
        let sent = self
            .helper
            .as_mut()
            .is_some_and(|helper| helper.write_all(&event.to_bytes()).is_ok());
        if !sent {
            self.helper = None;
            self.failed = Some(Instant::now());
        }
        None
    }
}

impl<L: Injector> Injector for Routed<L> {
    fn move_by(&mut self, dx: i32, dy: i32) {
        if self.route(Event::Move { dx, dy }).is_some() {
            self.local.move_by(dx, dy);
        }
    }

    fn button(&mut self, button: Button, pressed: bool) {
        if self.route(Event::Button { button, pressed }).is_some() {
            self.local.button(button, pressed);
        }
    }

    fn scroll(&mut self, vertical: i32, horizontal: i32) {
        let event = Event::Scroll {
            vertical,
            horizontal,
        };
        if self.route(event).is_some() {
            self.local.scroll(vertical, horizontal);
        }
    }

    fn key(&mut self, key: WindowsKey, pressed: bool) {
        if self.route(Event::Key { key, pressed }).is_some() {
            self.local.key(key, pressed);
        }
    }
}

fn install() -> Result<PathBuf, String> {
    let target = helper_path().ok_or("Windows did not say where its programs are")?;
    let directory = target.parent().ok_or("the helper has no directory")?;
    fs::create_dir_all(directory)
        .map_err(|error| format!("cannot create {}: {error}", directory.display()))?;
    let program = env::current_exe().map_err(|error| error.to_string())?;
    if program != target {
        // A helper that still runs holds its file. It ends a moment after
        // the receiver stopped watching it.
        retry(|| fs::copy(&program, &target).map(|_| ()))
            .map_err(|error| format!("cannot write {}: {error}", target.display()))?;
    }

    // The task is described in a file, because that is the way to say that
    // it has no trigger. Windows reads the file as UTF-16.
    let description = directory.join("task.xml");
    let text: Vec<u8> = std::iter::once(0xFEFFu16)
        .chain(task_description(&target).encode_utf16())
        .flat_map(u16::to_le_bytes)
        .collect();
    fs::write(&description, text)
        .map_err(|error| format!("cannot write {}: {error}", description.display()))?;
    let created = schtasks(&[
        "/create",
        "/tn",
        TASK_NAME,
        "/xml",
        &description.display().to_string(),
        "/f",
    ]);
    let _ = fs::remove_file(&description);
    created
        .map(|_| target)
        .map_err(|error| format!("the task was not registered: {error}"))
}

fn remove() -> Result<(), String> {
    let target = helper_path().ok_or("Windows did not say where its programs are")?;
    let task = schtasks(&["/delete", "/tn", TASK_NAME, "/f"]);
    if target.exists() {
        retry(|| fs::remove_file(&target))
            .map_err(|error| format!("cannot delete {}: {error}", target.display()))?;
    }
    let _ = fs::remove_file(target.with_file_name(helper::LOG_NAME));
    if let Some(directory) = target.parent() {
        // It goes only when nothing else is in it.
        let _ = fs::remove_dir(directory);
    }
    // A task that was not there is as good as one that was deleted, but
    // when the file was there the task should have been too.
    task.map(|_| ())
        .map_err(|error| format!("the task was not deleted: {error}"))
}

/// Tries for a while what fails as long as a file is in use.
fn retry(mut action: impl FnMut() -> io::Result<()>) -> io::Result<()> {
    let started = Instant::now();
    loop {
        match action() {
            Err(_) if started.elapsed() < FILE_LIMIT => thread::sleep(Duration::from_millis(250)),
            result => return result,
        }
    }
}

/// A task of the system account that runs the helper and has no trigger.
fn task_description(helper: &Path) -> String {
    let escape = |text: &str| {
        text.replace('&', "&amp;")
            .replace('<', "&lt;")
            .replace('>', "&gt;")
    };
    format!(
        r#"<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>Starts the helper of Conflux Receiver that shows the UAC prompt and the lock screen. The receiver runs it; it has no trigger.</Description>
  </RegistrationInfo>
  <Principals>
    <Principal id="Author">
      <UserId>S-1-5-18</UserId>
      <RunLevel>HighestAvailable</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>{}</Command>
      <Arguments>{} launch</Arguments>
    </Exec>
  </Actions>
</Task>
"#,
        escape(&helper.display().to_string()),
        helper::FLAG
    )
}

/// Where the copy of the program for the helper lies.
pub fn helper_path() -> Option<PathBuf> {
    Some(program_files()?.join(DIRECTORY).join(helper::FILE_NAME))
}

/// The last lines of the log of the helper, for a helper that does not answer.
fn last_words_of_the_helper() -> String {
    let Some(text) = helper_path()
        .map(|path| path.with_file_name(helper::LOG_NAME))
        .and_then(|log| fs::read_to_string(log).ok())
    else {
        return String::new();
    };
    let lines: Vec<&str> = text
        .lines()
        .rev()
        .take(3)
        .map(|line| line.split_once('\t').map_or(line, |(_, text)| text))
        .collect();
    if lines.is_empty() {
        String::new()
    } else {
        let lines: Vec<&str> = lines.into_iter().rev().collect();
        format!(". Its log ends with: {}", lines.join(" | "))
    }
}

/// Runs the tool of Windows for scheduled tasks and returns what it wrote,
/// or what it complained about.
fn schtasks(arguments: &[&str]) -> Result<String, String> {
    let tool = system_directory()
        .ok_or("Windows did not say where it is")?
        .join("schtasks.exe");
    let output = Command::new(tool)
        .args(arguments)
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map_err(|error| format!("schtasks could not be started: {error}"))?;
    let text = |bytes: &[u8]| {
        String::from_utf8_lossy(bytes)
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    };
    if output.status.success() {
        Ok(text(&output.stdout))
    } else {
        Err(format!("{} {}", text(&output.stderr), text(&output.stdout))
            .trim()
            .to_string())
    }
}

/// The directory of Windows for programs. It is asked of Windows and not
/// read from the environment, which a program of the user can change for a
/// receiver that is started as administrator afterwards.
fn program_files() -> Option<PathBuf> {
    let mut path: *mut u16 = null_mut();
    // SAFETY: the folder is a constant of Windows, and the path is freed below.
    let result = unsafe { SHGetKnownFolderPath(&FOLDERID_ProgramFiles, 0, null_mut(), &mut path) };
    if path.is_null() {
        return None;
    }
    // SAFETY: Windows returned a terminated string.
    let text = unsafe {
        let length = (0..).take_while(|&index| *path.add(index) != 0).count();
        String::from_utf16_lossy(std::slice::from_raw_parts(path, length))
    };
    // SAFETY: the string came from the call above.
    unsafe {
        CoTaskMemFree(path as *const c_void);
    }
    (result == 0).then(|| PathBuf::from(text))
}

/// The directory of Windows with its own tools, asked of Windows for the
/// same reason.
fn system_directory() -> Option<PathBuf> {
    let mut buffer = [0u16; 260];
    // SAFETY: the buffer is as long as the length passed with it.
    let length = unsafe { GetSystemDirectoryW(buffer.as_mut_ptr(), buffer.len() as u32) } as usize;
    (length > 0 && length < buffer.len())
        .then(|| PathBuf::from(String::from_utf16_lossy(&buffer[..length])))
}

/// The full path of ffmpeg, as `PATH` gives it to the receiver.
fn find_ffmpeg() -> Option<String> {
    let path = env::var_os("PATH")?;
    env::split_paths(&path)
        .map(|directory| directory.join("ffmpeg.exe"))
        .find(|candidate| candidate.is_absolute() && candidate.is_file())
        .map(|found| found.display().to_string())
}

/// Whether this process runs with the rights of an administrator.
pub fn is_elevated() -> bool {
    // SAFETY: plain calls with pointers to locals, and the token is closed.
    unsafe {
        let mut token: HANDLE = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token) == 0 {
            return false;
        }
        let mut elevation = TOKEN_ELEVATION { TokenIsElevated: 0 };
        let mut length = 0u32;
        let read = GetTokenInformation(
            token,
            TokenElevation,
            &mut elevation as *mut TOKEN_ELEVATION as *mut c_void,
            size_of::<TOKEN_ELEVATION>() as u32,
            &mut length,
        );
        CloseHandle(token);
        read != 0 && elevation.TokenIsElevated != 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn describes_a_task_of_the_system_account_without_a_trigger() {
        let text = task_description(Path::new(r"C:\Program Files\Conflux\a&b.exe"));
        assert!(text.contains("<UserId>S-1-5-18</UserId>"));
        assert!(text.contains(r"<Command>C:\Program Files\Conflux\a&amp;b.exe</Command>"));
        assert!(text.contains("<Arguments>--secure-desktop-helper launch</Arguments>"));
        assert!(!text.contains("<Triggers>"));
    }

    #[test]
    fn finds_the_directories_of_windows_without_the_environment() {
        let programs = program_files().unwrap();
        assert!(programs.is_absolute() && programs.is_dir(), "{programs:?}");
        assert!(system_directory().unwrap().join("schtasks.exe").is_file());
        assert!(
            helper_path()
                .unwrap()
                .ends_with(r"Conflux\conflux-secure-desktop.exe")
        );
    }

    /// Stands for the desktop of the receiver, and injects nothing.
    #[derive(Default)]
    struct Local(Vec<Event>);

    impl Injector for Local {
        fn move_by(&mut self, dx: i32, dy: i32) {
            self.0.push(Event::Move { dx, dy });
        }

        fn button(&mut self, button: Button, pressed: bool) {
            self.0.push(Event::Button { button, pressed });
        }

        fn scroll(&mut self, vertical: i32, horizontal: i32) {
            self.0.push(Event::Scroll {
                vertical,
                horizontal,
            });
        }

        fn key(&mut self, key: WindowsKey, pressed: bool) {
            self.0.push(Event::Key { key, pressed });
        }
    }

    fn wait_for(what: &str, mut done: impl FnMut() -> bool) {
        let started = Instant::now();
        while !done() {
            assert!(
                started.elapsed() < Duration::from_secs(5),
                "waited in vain for {what}"
            );
            thread::sleep(Duration::from_millis(10));
        }
    }

    #[test]
    fn input_goes_through_the_helper_while_the_secure_desktop_has_it() {
        let desktop = Arc::new(Mutex::new(Some("Default".to_string())));
        let injected = helper::tests::Injected::default();
        let pipe = helper::tests::start_with_input(
            Arc::clone(&desktop),
            String::new(),
            Arc::clone(&injected),
        );
        let hub = Arc::new(Mutex::new(Hub::new(Box::new(io::sink()))));
        let link = Link::start_for_test(&pipe, Arc::clone(&hub));
        wait_for("the helper", || link.view().status == Status::Ready);
        let mut input = Routed::new(Local::default(), Arc::clone(&link));
        let key = WindowsKey::Scan {
            code: 0x1C,
            extended: false,
        };
        let through_helper = || injected.lock().unwrap().clone();

        // On the desktop of the receiver the helper gets nothing.
        input.move_by(1, 2);
        input.key(key, true);
        assert_eq!(input.local.0.len(), 2);

        // The key is still down when the secure desktop comes up, and its
        // release goes where the input is by then.
        *desktop.lock().unwrap() = Some("Winlogon".to_string());
        wait_for("the secure desktop", || link.secure());
        input.key(key, false);
        input.button(Button::Left, true);
        input.button(Button::Left, false);
        input.scroll(-120, 0);
        wait_for("the input to reach the helper", || {
            through_helper().len() == 4
        });
        assert_eq!(
            through_helper(),
            [
                Event::Key {
                    key,
                    pressed: false
                },
                Event::Button {
                    button: Button::Left,
                    pressed: true
                },
                Event::Button {
                    button: Button::Left,
                    pressed: false
                },
                Event::Scroll {
                    vertical: -120,
                    horizontal: 0
                },
            ]
        );
        assert_eq!(input.local.0.len(), 2);

        // Back on the desktop of the receiver, the receiver injects again.
        *desktop.lock().unwrap() = Some("Default".to_string());
        wait_for("the ordinary desktop", || !link.secure());
        input.move_by(5, 5);
        assert_eq!(input.local.0.len(), 3);
        assert_eq!(through_helper().len(), 4);
        let notes: Vec<String> = hub::lock(&hub)
            .events
            .iter()
            .map(|event| event.message.clone())
            .collect();
        wait_for("the word of the helper", || {
            hub::lock(&hub)
                .events
                .iter()
                .any(|event| event.message == "secure desktop helper: input ended after 4 events")
        });
        assert!(
            notes.contains(&"secure desktop: the input went to the desktop Winlogon".to_string()),
            "{notes:?}"
        );
    }

    #[test]
    fn input_for_a_secure_desktop_without_a_helper_is_lost_and_nothing_waits() {
        // A link whose helper never answers, on a secure desktop.
        let link = Link::new(
            &pipe::tests::scratch_name("nobody"),
            false,
            Status::Starting,
        );
        link.secure.store(true, Ordering::SeqCst);
        let mut input = Routed::new(Local::default(), Arc::clone(&link));
        let started = Instant::now();
        for _ in 0..1000 {
            input.move_by(1, 1);
        }
        assert!(input.local.0.is_empty());
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn a_link_that_is_off_shows_nothing_secure() {
        let link = Link::none();
        assert!(!link.secure());
        assert_eq!(link.view().status, Status::Off);
        assert!(link.view().other_desktop.is_none());
    }
}
