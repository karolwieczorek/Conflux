//! The helper for the secure desktop: the same program as the receiver,
//! started as the system account, with no window and no network.
//!
//! Windows shows the UAC prompt and the lock screen on a desktop that only
//! the system account reaches. The receiver cannot be that account, because
//! the capture of the ordinary desktop does not work for it, so this half
//! does what only that account can:
//!
//! - `launch` is what the scheduled task runs. It is outside every session
//!   there, starts `serve` inside the session of the user, and ends.
//! - `serve` listens on a named pipe that only an elevated receiver can
//!   open. It tells the receiver which desktop takes the input, and on
//!   request it lets ffmpeg capture that desktop and passes the stream on.
//!
//! It ends by itself a moment after the last receiver stopped watching.

use std::env;
use std::ffi::c_void;
use std::fs::{File, OpenOptions};
use std::io::{self, PipeReader, Read, Write};
use std::mem::{size_of, zeroed};
use std::os::windows::io::AsRawHandle;
use std::path::PathBuf;
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use windows_sys::Win32::Foundation::{
    CloseHandle, GENERIC_ALL, GetLastError, HANDLE, HANDLE_FLAG_INHERIT, SetHandleInformation,
};
use windows_sys::Win32::Security::{
    DuplicateTokenEx, GetTokenInformation, IsWellKnownSid, SecurityImpersonation,
    SetTokenInformation, TOKEN_ALL_ACCESS, TOKEN_QUERY, TOKEN_USER, TokenPrimary, TokenSessionId,
    TokenUser, WinLocalSystemSid,
};
use windows_sys::Win32::System::JobObjects::{
    AssignProcessToJobObject, CreateJobObjectW, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JobObjectExtendedLimitInformation,
    SetInformationJobObject,
};
use windows_sys::Win32::System::RemoteDesktop::WTSGetActiveConsoleSessionId;
use windows_sys::Win32::System::StationsAndDesktops::{
    CloseDesktop, GetUserObjectInformationW, HDESK, OpenInputDesktop, SetThreadDesktop, UOI_NAME,
};
use windows_sys::Win32::System::Threading::{
    CREATE_NO_WINDOW, CreateProcessAsUserW, CreateProcessW, GetCurrentProcess, GetExitCodeProcess,
    OpenProcessToken, PROCESS_INFORMATION, STARTF_USESTDHANDLES, STARTUPINFOW, TerminateProcess,
    WaitForSingleObject,
};

use crate::hub::VERSION;
use crate::pipe::{self, Access, PROTOCOL, wide};
use crate::system_input::{Event, RECORD};
use crate::video::{self, StderrTail};

/// The first argument of the program when it is to be the helper.
pub const FLAG: &str = "--secure-desktop-helper";

/// The name of the copy of the program that the scheduled task runs.
pub const FILE_NAME: &str = "conflux-secure-desktop.exe";

/// Written next to that copy, where only an administrator can write.
pub const LOG_NAME: &str = "secure-desktop-helper.log";

/// The desktop of the user, as Windows names it.
pub const ORDINARY: &str = "Default";

/// How often the helper looks which desktop takes the input.
const LOOK: Duration = Duration::from_millis(50);

/// How often the helper writes to a receiver that watches, also when nothing
/// changed. That is how it notices that the receiver has gone.
const BEAT: Duration = Duration::from_millis(500);

/// How long the helper waits for its first receiver, and how long it stays
/// after the last one left.
const WAIT_FOR_FIRST: Duration = Duration::from_secs(30);
const STAY_AFTER_LAST: Duration = Duration::from_secs(3);

/// A desktop that is coming or going can refuse a capture. That many times
/// ffmpeg is started for one stream before the helper gives up.
const CAPTURE_TRIES: u32 = 4;
const BETWEEN_TRIES: Duration = Duration::from_millis(150);

const WAIT_OBJECT_0: u32 = 0;
const NO_SESSION: u32 = 0xFFFF_FFFF;

/// Runs the helper. `arguments` are those after [`FLAG`]. The number it
/// returns is the exit code of the process.
pub fn main(arguments: &[String]) -> i32 {
    let log = Log::next_to_the_program();
    match arguments.first().map(String::as_str) {
        Some("launch") => {
            log.start_over();
            launch(&log)
        }
        Some("serve") => {
            if !runs_as_system() {
                log.line("serve refused: this is not the system account");
                return 3;
            }
            match Server::bind(Config::real(log.clone())) {
                Ok(server) => server.run(),
                Err(error) => {
                    log.line(&format!("serve FAILED to make the pipe: {error}"));
                    4
                }
            }
        }
        _ => 2,
    }
}

/// Starts `serve` inside the session of the user, with the token of this
/// process, which is that of the system account.
fn launch(log: &Log) -> i32 {
    log.line(&format!("launch v{VERSION} pid={}", std::process::id()));
    // SAFETY: plain calls with pointers to locals that outlive them.
    unsafe {
        let mut own: HANDLE = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut own) == 0 {
            log.line(&format!(
                "launch FAILED OpenProcessToken error={}",
                GetLastError()
            ));
            return 1;
        }
        let mut token: HANDLE = null_mut();
        let duplicated = DuplicateTokenEx(
            own,
            TOKEN_ALL_ACCESS,
            null(),
            SecurityImpersonation,
            TokenPrimary,
            &mut token,
        );
        CloseHandle(own);
        if duplicated == 0 {
            log.line(&format!(
                "launch FAILED DuplicateTokenEx error={}",
                GetLastError()
            ));
            return 1;
        }
        let session = WTSGetActiveConsoleSessionId();
        if session == NO_SESSION {
            log.line("launch FAILED: nobody is logged in at this PC");
            CloseHandle(token);
            return 1;
        }
        // Only the system account may move a token to another session.
        let moved = SetTokenInformation(
            token,
            TokenSessionId,
            &session as *const u32 as *const c_void,
            size_of::<u32>() as u32,
        );
        if moved == 0 {
            log.line(&format!(
                "launch FAILED SetTokenInformation session={session} error={}",
                GetLastError()
            ));
            CloseHandle(token);
            return 1;
        }

        let program = env::current_exe()
            .map(|path| path.display().to_string())
            .unwrap_or_default();
        let command = format!("\"{program}\" {FLAG} serve");
        let started = start_process(Some(token), &command, "winsta0\\default", None);
        CloseHandle(token);
        match started {
            Ok(process) => {
                log.line(&format!(
                    "launch started serve pid={} in session={session}",
                    process.id
                ));
                0
            }
            Err(error) => {
                log.line(&format!("launch FAILED CreateProcessAsUser: {error}"));
                1
            }
        }
    }
}

/// What a receiver asks for when it wants the pictures of a desktop.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StreamRequest {
    pub monitor: u8,
    pub fps: u8,
    pub bitrate_kbps: u32,
    pub encoder: String,
    /// The full path of ffmpeg. The system account does not have the `PATH`
    /// of the user.
    pub ffmpeg: String,
}

impl StreamRequest {
    /// The line that opens a connection for a stream.
    pub fn line(&self) -> String {
        format!(
            "stream\tprotocol={PROTOCOL}\tmonitor={}\tfps={}\tbitrate={}\tencoder={}\tffmpeg={}\n",
            self.monitor, self.fps, self.bitrate_kbps, self.encoder, self.ffmpeg
        )
    }

    /// Reads that line again. Everything in it ends up in a command line of
    /// the system account, so nothing passes that could be more than it says.
    fn parse(line: &str) -> Result<StreamRequest, String> {
        if pipe::field(line, "protocol") != Some(&PROTOCOL.to_string()) {
            return Err(format!(
                "the receiver speaks another version than {PROTOCOL}"
            ));
        }
        let number = |key: &str| {
            pipe::field(line, key)
                .and_then(|value| value.parse::<u32>().ok())
                .ok_or_else(|| format!("no number for {key}"))
        };
        let encoder = pipe::field(line, "encoder").unwrap_or_default();
        let plain = |character: char| character.is_ascii_alphanumeric() || character == '_';
        if encoder.is_empty() || !encoder.chars().all(plain) {
            return Err("the encoder is not a name".to_string());
        }
        let ffmpeg = pipe::field(line, "ffmpeg").unwrap_or_default();
        if ffmpeg.is_empty() || ffmpeg.contains('"') || !PathBuf::from(ffmpeg).is_absolute() {
            return Err("ffmpeg is not named by its full path".to_string());
        }
        Ok(StreamRequest {
            monitor: u8::try_from(number("monitor")?).map_err(|_| "no such monitor")?,
            fps: u8::try_from(number("fps")?.clamp(1, 120)).unwrap_or(60),
            bitrate_kbps: number("bitrate")?.clamp(500, 100_000),
            encoder: encoder.to_string(),
            ffmpeg: ffmpeg.to_string(),
        })
    }
}

/// What a helper is made of. The real one is [`Config::real`], and the tests
/// put their own pieces in.
#[derive(Clone)]
pub struct Config {
    pub pipe: String,
    pub access: Access,
    /// The name of the desktop that takes the input, if it can be told.
    pub input_desktop: Arc<dyn Fn() -> Option<String> + Send + Sync>,
    /// Where ffmpeg is started. `None` is the desktop that takes the input.
    pub capture_on: Option<String>,
    /// The command line that captures what a receiver asked for.
    pub command: Arc<dyn Fn(&StreamRequest) -> String + Send + Sync>,
    /// Makes what injects the input of one connection.
    pub injector: Arc<dyn Fn() -> Box<dyn Inject> + Send + Sync>,
    pub log: Log,
    /// What happens when no receiver watches any more.
    pub when_idle: Arc<dyn Fn() + Send + Sync>,
}

impl Config {
    fn real(log: Log) -> Config {
        Config {
            pipe: pipe::NAME.to_string(),
            access: Access::Elevated,
            input_desktop: Arc::new(input_desktop),
            capture_on: None,
            command: Arc::new(|request| {
                format!(
                    "\"{}\" {}",
                    request.ffmpeg,
                    video::secure_ffmpeg_args(
                        request.monitor,
                        request.fps,
                        request.bitrate_kbps,
                        &request.encoder
                    )
                    .join(" ")
                )
            }),
            injector: Arc::new(|| Box::new(OnInputDesktop::default())),
            log,
            when_idle: Arc::new(|| std::process::exit(0)),
        }
    }
}

/// A helper that has its pipe and is about to take connections.
pub struct Server {
    shared: Arc<Shared>,
    first: File,
}

struct Shared {
    config: Config,
    /// Every ffmpeg the helper starts is put in here, and Windows ends them
    /// when the helper ends, however it ends.
    job: Option<Process>,
    /// The receivers that watch, each with the notes still to be sent to it.
    watchers: Mutex<Vec<Sender<String>>>,
    watching: AtomicUsize,
    /// When the helper ends, if nobody watches at that time.
    leave_at: Mutex<Instant>,
}

impl Shared {
    /// Writes to the log of the helper and tells every receiver that watches,
    /// which writes it to its own log.
    fn note(&self, text: &str) {
        self.config.log.line(text);
        lock(&self.watchers).retain(|watcher| watcher.send(text.to_string()).is_ok());
    }
}

impl Server {
    /// Makes the pipe. It fails when a pipe of that name exists already,
    /// which is another helper or a program that pretends to be one.
    pub fn bind(config: Config) -> io::Result<Server> {
        let first = pipe::listen(&config.pipe, true, config.access)?;
        Ok(Server {
            shared: Arc::new(Shared {
                job: job_that_ends_with_this_process(),
                watchers: Mutex::new(Vec::new()),
                watching: AtomicUsize::new(0),
                leave_at: Mutex::new(Instant::now() + WAIT_FOR_FIRST),
                config,
            }),
            first,
        })
    }

    /// Takes connections, for as long as the process lives.
    pub fn run(self) -> ! {
        let Server { shared, first } = self;
        shared.config.log.line(&format!(
            "serve v{VERSION} pid={} on {}",
            std::process::id(),
            shared.config.pipe
        ));
        {
            let shared = Arc::clone(&shared);
            thread::spawn(move || {
                loop {
                    thread::sleep(Duration::from_millis(250));
                    let idle = shared.watching.load(Ordering::SeqCst) == 0
                        && Instant::now() > *lock(&shared.leave_at);
                    if idle {
                        (shared.config.when_idle)();
                    }
                }
            });
        }
        let mut end = first;
        loop {
            let accepted = pipe::accept(&end);
            // The next end exists before this one is served, so that a
            // receiver that connects in between finds the pipe.
            let next = loop {
                match pipe::listen(&shared.config.pipe, false, shared.config.access) {
                    Ok(next) => break next,
                    Err(error) => {
                        shared
                            .config
                            .log
                            .line(&format!("FAILED to make the next end of the pipe: {error}"));
                        thread::sleep(Duration::from_secs(1));
                    }
                }
            };
            let connection = std::mem::replace(&mut end, next);
            match accepted {
                Ok(()) => {
                    let shared = Arc::clone(&shared);
                    thread::spawn(move || serve_connection(&shared, connection));
                }
                Err(error) => shared
                    .config
                    .log
                    .line(&format!("FAILED to take a connection: {error}")),
            }
        }
    }
}

fn serve_connection(shared: &Arc<Shared>, mut connection: File) {
    let line = match pipe::read_line(&mut connection) {
        Ok(line) => line,
        Err(error) => {
            shared
                .config
                .log
                .line(&format!("a connection said nothing: {error}"));
            return;
        }
    };
    match line.split('\t').next() {
        Some("watch") => watch(shared, connection),
        Some("stream") => match StreamRequest::parse(&line) {
            Ok(request) => stream(shared, connection, &request),
            Err(reason) => shared.note(&format!("a stream was refused: {reason}")),
        },
        Some("input") => input(shared, connection),
        _ => shared
            .config
            .log
            .line("a connection asked for something unknown"),
    }
}

/// Tells a receiver which desktop takes the input, whenever that changes and
/// twice a second besides, until the receiver goes away.
fn watch(shared: &Arc<Shared>, mut connection: File) {
    let (sender, notes) = mpsc::channel::<String>();
    lock(&shared.watchers).push(sender);
    shared.watching.fetch_add(1, Ordering::SeqCst);
    shared.config.log.line("a receiver watches");

    let hello = format!("helper={VERSION}\tprotocol={PROTOCOL}\n");
    let mut alive = connection.write_all(hello.as_bytes()).is_ok();
    let mut told: Option<String> = None;
    let mut written = Instant::now();
    while alive {
        let mut lines = String::new();
        let name = (shared.config.input_desktop)();
        let beat = written.elapsed() >= BEAT;
        match &name {
            Some(name) if beat || told.as_ref() != Some(name) => {
                lines.push_str(&format!("desktop\t{name}\n"));
                told = Some(name.clone());
            }
            None if beat => lines.push_str("beat\n"),
            _ => {}
        }
        while let Ok(note) = notes.try_recv() {
            lines.push_str(&format!("note\t{}\n", note.replace(['\n', '\r'], " ")));
        }
        if !lines.is_empty() {
            alive = connection.write_all(lines.as_bytes()).is_ok();
            written = Instant::now();
        }
        thread::sleep(LOOK);
    }

    *lock(&shared.leave_at) = Instant::now() + STAY_AFTER_LAST;
    shared.watching.fetch_sub(1, Ordering::SeqCst);
    shared.config.log.line("a receiver stopped watching");
}

/// Injects what a receiver sends, on the desktop that takes the input, until
/// the receiver closes the connection. Which keys they were is written
/// nowhere, only how many events there were.
fn input(shared: &Arc<Shared>, mut connection: File) {
    let mut injector = (shared.config.injector)();
    let mut events = 0u64;
    let mut record = [0u8; RECORD];
    while connection.read_exact(&mut record).is_ok() {
        if let Some(event) = Event::from_bytes(&record) {
            injector.inject(event);
            events += 1;
        }
    }
    shared.note(&format!("input ended after {events} events"));
}

/// Where the input of a receiver ends up. A trait so that the tests need
/// not touch the real pointer and keyboard.
pub trait Inject {
    fn inject(&mut self, event: Event);
}

/// Injects from a thread that is attached to the desktop that takes the
/// input, which is the only place Windows takes input for that desktop from.
#[derive(Default)]
struct OnInputDesktop {
    /// The desktop this thread is attached to, if it attached itself yet.
    attached: Option<HDESK>,
}

impl OnInputDesktop {
    /// Attaches this thread to the desktop that takes the input now.
    fn attach(&mut self) {
        // SAFETY: plain calls; a desktop that was opened is closed again,
        // here or when the value goes away.
        unsafe {
            let desktop = OpenInputDesktop(0, 0, GENERIC_ALL);
            if desktop.is_null() {
                return;
            }
            if SetThreadDesktop(desktop) == 0 {
                CloseDesktop(desktop);
                return;
            }
            if let Some(before) = self.attached.replace(desktop) {
                CloseDesktop(before);
            }
        }
    }
}

impl Inject for OnInputDesktop {
    fn inject(&mut self, event: Event) {
        if self.attached.is_none() {
            self.attach();
        }
        // Windows refuses input from a desktop that no longer has it, which
        // is how this thread learns that the input went elsewhere.
        if !event.inject() {
            self.attach();
            event.inject();
        }
    }
}

impl Drop for OnInputDesktop {
    fn drop(&mut self) {
        if let Some(desktop) = self.attached.take() {
            // SAFETY: the handle came from OpenInputDesktop and is closed once.
            unsafe {
                CloseDesktop(desktop);
            }
        }
    }
}

/// Lets ffmpeg capture the desktop that takes the input and passes what it
/// writes on to the receiver, until ffmpeg ends or the receiver goes away.
fn stream(shared: &Arc<Shared>, connection: File, request: &StreamRequest) {
    let started = Instant::now();
    let what = format!("stream of monitor {}", u32::from(request.monitor) + 1);
    let Some(name) = (shared.config.input_desktop)() else {
        shared.note(&format!(
            "{what} refused: the desktop that takes the input cannot be told"
        ));
        return;
    };
    if name.eq_ignore_ascii_case(ORDINARY) {
        // The receiver captures that one itself.
        shared.note(&format!(
            "{what} refused: the input is on the ordinary desktop"
        ));
        return;
    }
    let desktop = shared
        .config
        .capture_on
        .clone()
        .unwrap_or_else(|| format!("winsta0\\{name}"));
    let command = (shared.config.command)(request);
    let connection = Arc::new(connection);

    let mut tries = 0;
    let outcome = loop {
        tries += 1;
        let (process, output, errors) = match start_capture(shared, &command, &desktop) {
            Ok(started) => started,
            Err(error) => break format!("ffmpeg could not be started: {error}"),
        };
        let process = Arc::new(process);

        // A still screen gives nothing to pass on, so a write would not show
        // for a long time that the receiver has gone. This looks instead.
        let done = Arc::new(AtomicBool::new(false));
        let left = Arc::new(AtomicBool::new(false));
        let watcher = {
            let (connection, process) = (Arc::clone(&connection), Arc::clone(&process));
            let (done, left) = (Arc::clone(&done), Arc::clone(&left));
            thread::spawn(move || {
                while !done.load(Ordering::SeqCst) {
                    if pipe::gone(&connection) {
                        left.store(true, Ordering::SeqCst);
                        process.stop();
                        break;
                    }
                    thread::sleep(Duration::from_millis(100));
                }
            })
        };
        let (bytes, refused) = pass_on(output, &connection);
        if refused {
            left.store(true, Ordering::SeqCst);
            process.stop();
        }
        let code = process.wait(Duration::from_secs(2));
        done.store(true, Ordering::SeqCst);
        let _ = watcher.join();

        if left.load(Ordering::SeqCst) {
            break format!("the receiver closed it after {bytes} bytes");
        }
        let said = errors.text();
        let still_there = (shared.config.input_desktop)().as_deref() == Some(name.as_str());
        if bytes == 0 && tries < CAPTURE_TRIES && still_there {
            thread::sleep(BETWEEN_TRIES);
            continue;
        }
        break format!(
            "ffmpeg ended with {} after {bytes} bytes{}",
            code.map_or_else(|| "no exit code".to_string(), |code| format!("code {code}")),
            if said.is_empty() {
                String::new()
            } else {
                format!(", and said: {said}")
            }
        );
    };
    shared.note(&format!(
        "{what} on {name}: {outcome}; {tries} tries, {} ms",
        started.elapsed().as_millis()
    ));
}

/// Copies what ffmpeg writes to the receiver. Returns how many bytes went
/// over, and whether the receiver refused more.
fn pass_on(mut output: PipeReader, connection: &File) -> (u64, bool) {
    let mut connection = connection;
    let mut buffer = vec![0u8; 64 * 1024];
    let mut bytes = 0u64;
    loop {
        match output.read(&mut buffer) {
            Ok(0) | Err(_) => return (bytes, false),
            Ok(count) => {
                if connection.write_all(&buffer[..count]).is_err() {
                    return (bytes, true);
                }
                bytes += count as u64;
            }
        }
    }
}

/// Starts ffmpeg on `desktop`, with its output and its complaints in pipes
/// of this process.
fn start_capture(
    shared: &Shared,
    command: &str,
    desktop: &str,
) -> io::Result<(Process, PipeReader, StderrTail)> {
    // A new process takes every handle that is marked for it at that moment.
    // Two streams that start together must not take each other's pipes, or
    // one would never see the end of its ffmpeg.
    static ONE_AT_A_TIME: Mutex<()> = Mutex::new(());
    let _one = lock(&ONE_AT_A_TIME);

    let (output, output_end) = io::pipe()?;
    let (errors, errors_end) = io::pipe()?;
    for end in [output_end.as_raw_handle(), errors_end.as_raw_handle()] {
        // SAFETY: the handle is open, and the pipe lives beyond the call.
        if unsafe { SetHandleInformation(end, HANDLE_FLAG_INHERIT, HANDLE_FLAG_INHERIT) } == 0 {
            return Err(io::Error::last_os_error());
        }
    }
    let process = start_process(
        None,
        command,
        desktop,
        Some((output_end.as_raw_handle(), errors_end.as_raw_handle())),
    )?;
    // This process keeps no end to write to, so the pipes end with ffmpeg.
    drop(output_end);
    drop(errors_end);
    if let Some(job) = &shared.job {
        // SAFETY: both handles are open.
        unsafe {
            AssignProcessToJobObject(job.handle, process.handle);
        }
    }
    Ok((process, output, StderrTail::collect(errors)))
}

/// A process this one started.
struct Process {
    handle: HANDLE,
    id: u32,
}

// SAFETY: a process handle may be used from any thread.
unsafe impl Send for Process {}
// SAFETY: the calls made on it take no exclusive state.
unsafe impl Sync for Process {}

impl Process {
    fn stop(&self) {
        // SAFETY: the handle is open until the value is dropped.
        unsafe {
            TerminateProcess(self.handle, 1);
        }
    }

    /// Waits for the end of the process and returns its exit code. A process
    /// that does not end in time is stopped, and the answer is `None`.
    fn wait(&self, limit: Duration) -> Option<u32> {
        // SAFETY: the handle is open until the value is dropped.
        unsafe {
            if WaitForSingleObject(self.handle, limit.as_millis() as u32) != WAIT_OBJECT_0 {
                TerminateProcess(self.handle, 1);
                return None;
            }
            let mut code = 0u32;
            GetExitCodeProcess(self.handle, &mut code);
            Some(code)
        }
    }
}

impl Drop for Process {
    fn drop(&mut self) {
        // SAFETY: the handle came from Windows and is closed once.
        unsafe {
            CloseHandle(self.handle);
        }
    }
}

/// Starts a process on `desktop`. With `token` it runs as the owner of that
/// token, otherwise as this process. `output` is what it gets as its standard
/// output and standard error.
fn start_process(
    token: Option<HANDLE>,
    command: &str,
    desktop: &str,
    output: Option<(HANDLE, HANDLE)>,
) -> io::Result<Process> {
    let mut command = wide(command);
    let mut desktop = wide(desktop);
    // SAFETY: the buffers outlive the call, and the structures are plain data.
    unsafe {
        let mut startup: STARTUPINFOW = zeroed();
        startup.cb = size_of::<STARTUPINFOW>() as u32;
        startup.lpDesktop = desktop.as_mut_ptr();
        let mut inherit = 0;
        if let Some((standard_output, standard_error)) = output {
            startup.dwFlags = STARTF_USESTDHANDLES;
            startup.hStdOutput = standard_output;
            startup.hStdError = standard_error;
            inherit = 1;
        }
        let mut info: PROCESS_INFORMATION = zeroed();
        let created = match token {
            Some(token) => CreateProcessAsUserW(
                token,
                null(),
                command.as_mut_ptr(),
                null(),
                null(),
                inherit,
                CREATE_NO_WINDOW,
                null(),
                null(),
                &startup,
                &mut info,
            ),
            None => CreateProcessW(
                null(),
                command.as_mut_ptr(),
                null(),
                null(),
                inherit,
                CREATE_NO_WINDOW,
                null(),
                null(),
                &startup,
                &mut info,
            ),
        };
        if created == 0 {
            return Err(io::Error::last_os_error());
        }
        CloseHandle(info.hThread);
        Ok(Process {
            handle: info.hProcess,
            id: info.dwProcessId,
        })
    }
}

/// A job whose processes Windows ends when its last handle closes, which is
/// when this process ends.
fn job_that_ends_with_this_process() -> Option<Process> {
    // SAFETY: plain calls; the structure is plain data and outlives the call.
    unsafe {
        let job = CreateJobObjectW(null(), null());
        if job.is_null() {
            return None;
        }
        let mut limits: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = zeroed();
        limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        SetInformationJobObject(
            job,
            JobObjectExtendedLimitInformation,
            &limits as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION as *const c_void,
            size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
        );
        Some(Process { handle: job, id: 0 })
    }
}

/// The name of the desktop that takes the input now: `Default` for the
/// desktop of the user, `Winlogon` for the secure one.
pub fn input_desktop() -> Option<String> {
    // SAFETY: the buffer is as long as the length passed with it.
    unsafe {
        let desktop: HDESK = OpenInputDesktop(0, 0, GENERIC_ALL);
        if desktop.is_null() {
            return None;
        }
        let mut name = [0u16; 128];
        let mut needed = 0u32;
        let named = GetUserObjectInformationW(
            desktop as HANDLE,
            UOI_NAME,
            name.as_mut_ptr() as *mut c_void,
            (name.len() * 2) as u32,
            &mut needed,
        );
        CloseDesktop(desktop);
        if named == 0 {
            return None;
        }
        let length = name
            .iter()
            .position(|&unit| unit == 0)
            .unwrap_or(name.len());
        Some(String::from_utf16_lossy(&name[..length]))
    }
}

/// Whether this process runs as the system account.
fn runs_as_system() -> bool {
    // SAFETY: the buffer is large enough for a user with any identifier, and
    // the token is closed again.
    unsafe {
        let mut token: HANDLE = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token) == 0 {
            return false;
        }
        let mut buffer = [0u64; 32];
        let mut length = 0u32;
        let read = GetTokenInformation(
            token,
            TokenUser,
            buffer.as_mut_ptr() as *mut c_void,
            size_of_val(&buffer) as u32,
            &mut length,
        );
        CloseHandle(token);
        if read == 0 {
            return false;
        }
        let user = &*(buffer.as_ptr() as *const TOKEN_USER);
        IsWellKnownSid(user.User.Sid, WinLocalSystemSid) != 0
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// The log of the helper: lines with the time in milliseconds since the Unix
/// epoch, like the log of the receiver. What matters in it reaches the log of
/// the receiver as well. This file is for what happens before a receiver
/// listens.
#[derive(Clone)]
pub struct Log(Option<PathBuf>);

impl Log {
    fn next_to_the_program() -> Log {
        Log(env::current_exe()
            .ok()
            .map(|program| program.with_file_name(LOG_NAME)))
    }

    #[cfg(test)]
    pub fn none() -> Log {
        Log(None)
    }

    /// Empties the file, so that it holds one run of the helper.
    fn start_over(&self) {
        if let Some(path) = &self.0 {
            let _ = File::create(path);
        }
    }

    pub fn line(&self, text: &str) {
        let Some(path) = &self.0 else {
            return;
        };
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0);
        if let Ok(mut file) = OpenOptions::new().create(true).append(true).open(path) {
            let _ = writeln!(file, "{now}\t{text}");
        }
    }
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use crate::pipe::tests::scratch_name;

    /// What a helper of a test was asked to inject. Nothing is injected.
    pub type Injected = Arc<Mutex<Vec<Event>>>;

    struct Remember(Injected);

    impl Inject for Remember {
        fn inject(&mut self, event: Event) {
            lock(&self.0).push(event);
        }
    }

    /// A helper in a thread of the test, which runs without rights: the pipe
    /// is open to the user, the desktop is what `desktop` says, and ffmpeg is
    /// `command`, started on the desktop of the user.
    pub fn start(desktop: Arc<Mutex<Option<String>>>, command: String) -> String {
        start_with_input(desktop, command, Injected::default())
    }

    /// The same, with a place for the input it is asked to inject.
    pub fn start_with_input(
        desktop: Arc<Mutex<Option<String>>>,
        command: String,
        injected: Injected,
    ) -> String {
        let name = scratch_name("helper");
        let server = Server::bind(Config {
            pipe: name.clone(),
            access: Access::Default,
            input_desktop: Arc::new(move || lock(&desktop).clone()),
            capture_on: Some("winsta0\\default".to_string()),
            command: Arc::new(move |_| command.clone()),
            injector: Arc::new(move || Box::new(Remember(Arc::clone(&injected)))),
            log: Log::none(),
            when_idle: Arc::new(|| {}),
        })
        .unwrap();
        thread::spawn(move || server.run());
        name
    }

    fn request() -> StreamRequest {
        StreamRequest {
            monitor: 1,
            fps: 60,
            bitrate_kbps: 12_000,
            encoder: "h264_nvenc".to_string(),
            ffmpeg: "C:\\Program Files\\ffmpeg\\ffmpeg.exe".to_string(),
        }
    }

    #[test]
    fn reads_the_request_it_writes_and_refuses_what_could_be_more() {
        let line = request().line();
        let line = line.trim_end_matches('\n');
        assert_eq!(StreamRequest::parse(line), Ok(request()));

        let with = |key: &str, value: &str| {
            let fields: Vec<String> = line
                .split('\t')
                .map(|field| match field.split_once('=') {
                    Some((name, _)) if name == key => format!("{name}={value}"),
                    _ => field.to_string(),
                })
                .collect();
            StreamRequest::parse(&fields.join("\t"))
        };
        assert!(with("encoder", "h264_nvenc -f null").is_err());
        assert!(with("encoder", "").is_err());
        assert!(with("ffmpeg", "ffmpeg.exe").is_err());
        assert!(with("ffmpeg", "C:\\f.exe\" -version \"").is_err());
        assert!(with("monitor", "300").is_err());
        assert!(with("protocol", "1").is_err());
        // Numbers out of range are brought into it, as the receiver does.
        assert_eq!(with("fps", "0").unwrap().fps, 1);
        assert_eq!(with("bitrate", "1").unwrap().bitrate_kbps, 500);
    }

    #[test]
    fn tells_a_receiver_which_desktop_takes_the_input() {
        let desktop = Arc::new(Mutex::new(Some("Default".to_string())));
        let name = start(Arc::clone(&desktop), String::new());
        let mut watch = pipe::connect(&name).unwrap();
        watch.write_all(b"watch\tprotocol=1\n").unwrap();
        assert_eq!(
            pipe::read_line(&mut watch).unwrap(),
            format!("helper={VERSION}\tprotocol={PROTOCOL}")
        );
        assert_eq!(pipe::read_line(&mut watch).unwrap(), "desktop\tDefault");
        *lock(&desktop) = Some("Winlogon".to_string());
        assert_eq!(pipe::read_line(&mut watch).unwrap(), "desktop\tWinlogon");
        // Nothing changes, and it says so again, to show that it is there.
        assert_eq!(pipe::read_line(&mut watch).unwrap(), "desktop\tWinlogon");
    }

    #[test]
    fn injects_the_input_a_receiver_sends_and_says_only_how_much_it_was() {
        let desktop = Arc::new(Mutex::new(Some("Winlogon".to_string())));
        let injected = Injected::default();
        let name = start_with_input(desktop, String::new(), Arc::clone(&injected));
        let mut watch = pipe::connect(&name).unwrap();
        watch.write_all(b"watch\tprotocol=1\n").unwrap();
        let mut input = pipe::connect(&name).unwrap();
        input.write_all(b"input\tprotocol=1\n").unwrap();
        let events = [
            Event::Move { dx: 3, dy: -4 },
            Event::Key {
                key: crate::keys::WindowsKey::Scan {
                    code: 0x1E,
                    extended: false,
                },
                pressed: true,
            },
        ];
        for event in events {
            input.write_all(&event.to_bytes()).unwrap();
        }
        // Bytes that are no event are passed over.
        input.write_all(&[0u8; RECORD]).unwrap();
        drop(input);
        let note = loop {
            let line = pipe::read_line(&mut watch).unwrap();
            if let Some(note) = line.strip_prefix("note\t") {
                break note.to_string();
            }
        };
        assert_eq!(note, "input ended after 2 events");
        assert_eq!(*lock(&injected), events);
    }

    #[test]
    fn passes_on_what_the_capture_writes_and_reports_its_end() {
        let desktop = Arc::new(Mutex::new(Some("Winlogon".to_string())));
        let name = start(
            Arc::clone(&desktop),
            "cmd.exe /d /c \"echo pictures& echo complaint 1>&2\"".to_string(),
        );
        let mut watch = pipe::connect(&name).unwrap();
        watch.write_all(b"watch\tprotocol=1\n").unwrap();

        let mut stream = pipe::connect(&name).unwrap();
        stream.write_all(request().line().as_bytes()).unwrap();
        let mut received = String::new();
        stream.read_to_string(&mut received).unwrap();
        assert_eq!(received.trim_end(), "pictures");

        let note = loop {
            let line = pipe::read_line(&mut watch).unwrap();
            if let Some(note) = line.strip_prefix("note\t") {
                break note.to_string();
            }
        };
        assert!(
            note.starts_with("stream of monitor 2 on Winlogon: ffmpeg ended with code 0 after "),
            "{note}"
        );
        assert!(note.contains("and said: complaint"), "{note}");
        assert!(note.contains("; 1 tries, "), "{note}");
    }

    #[test]
    fn tries_a_capture_again_that_gave_nothing() {
        let desktop = Arc::new(Mutex::new(Some("Winlogon".to_string())));
        let name = start(Arc::clone(&desktop), "cmd.exe /d /c \"exit 5\"".to_string());
        let mut watch = pipe::connect(&name).unwrap();
        watch.write_all(b"watch\tprotocol=1\n").unwrap();
        let mut stream = pipe::connect(&name).unwrap();
        stream.write_all(request().line().as_bytes()).unwrap();
        let mut received = Vec::new();
        stream.read_to_end(&mut received).unwrap();
        assert!(received.is_empty());
        let note = loop {
            let line = pipe::read_line(&mut watch).unwrap();
            if let Some(note) = line.strip_prefix("note\t") {
                break note.to_string();
            }
        };
        assert!(
            note.contains("ffmpeg ended with code 5 after 0 bytes; 4 tries"),
            "{note}"
        );
    }

    #[test]
    fn captures_nothing_on_the_ordinary_desktop() {
        let desktop = Arc::new(Mutex::new(Some("Default".to_string())));
        let name = start(
            Arc::clone(&desktop),
            "cmd.exe /d /c \"echo pictures\"".to_string(),
        );
        let mut stream = pipe::connect(&name).unwrap();
        stream.write_all(request().line().as_bytes()).unwrap();
        let mut received = Vec::new();
        stream.read_to_end(&mut received).unwrap();
        assert!(received.is_empty());
    }

    #[test]
    fn stops_the_capture_when_the_receiver_closes_the_stream() {
        let desktop = Arc::new(Mutex::new(Some("Winlogon".to_string())));
        // Writes a word and then waits for a minute, as a capture of a still
        // screen waits. It is one process, as ffmpeg is.
        let name = start(
            Arc::clone(&desktop),
            "powershell.exe -NoProfile -Command \"[Console]::Out.Write('pictures'); \
             Start-Sleep 60\""
                .to_string(),
        );
        let mut watch = pipe::connect(&name).unwrap();
        watch.write_all(b"watch\tprotocol=1\n").unwrap();
        let mut stream = pipe::connect(&name).unwrap();
        stream.write_all(request().line().as_bytes()).unwrap();
        let mut first = [0u8; 8];
        stream.read_exact(&mut first).unwrap();
        assert_eq!(&first, b"pictures");
        drop(stream);
        let started = Instant::now();
        let note = loop {
            let line = pipe::read_line(&mut watch).unwrap();
            if let Some(note) = line.strip_prefix("note\t") {
                break note.to_string();
            }
        };
        assert!(note.contains("the receiver closed it after"), "{note}");
        assert!(started.elapsed() < Duration::from_secs(5));
    }
}
