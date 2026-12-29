//! A probe for the open item of stage 2 in ROADMAP.md: can the UAC prompt be
//! shown and answered from a distance?
//!
//! Windows shows the prompt on the secure desktop, which only the system
//! account reaches. This program does what a receiver would have to do, in the
//! smallest form, and writes down what works:
//!
//! - `launch` runs as the system account outside every session, which is where
//!   a service or a scheduled task of that account runs. It starts the second
//!   half inside the session of the user.
//! - `watch` runs there, still as the system account. It follows which desktop
//!   takes the input. When that becomes the secure desktop, it attaches a
//!   thread to it, moves the pointer a little and back, and lets ffmpeg
//!   capture a few pictures of it.
//!
//! It listens on no network, clicks nothing, types nothing and keeps no
//! picture. Everything it finds goes to a log file.

use std::ffi::c_void;
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::mem::{size_of, zeroed};
use std::os::windows::io::AsRawHandle;
use std::ptr::{null, null_mut};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use std::{env, process, thread};

use windows_sys::Win32::Foundation::{
    CloseHandle, GENERIC_ALL, GetLastError, HANDLE, HANDLE_FLAG_INHERIT, POINT,
    SetHandleInformation,
};
use windows_sys::Win32::Security::{
    DuplicateTokenEx, SecurityImpersonation, SetTokenInformation, TOKEN_ALL_ACCESS, TokenPrimary,
    TokenSessionId,
};
use windows_sys::Win32::System::RemoteDesktop::{ProcessIdToSessionId, WTSGetActiveConsoleSessionId};
use windows_sys::Win32::System::StationsAndDesktops::{
    CloseDesktop, GetUserObjectInformationW, HDESK, OpenInputDesktop, SetThreadDesktop, UOI_NAME,
};
use windows_sys::Win32::System::Threading::{
    CREATE_NO_WINDOW, CreateProcessAsUserW, CreateProcessW, GetCurrentProcess, GetCurrentProcessId,
    GetExitCodeProcess, OpenProcessToken, PROCESS_INFORMATION, STARTF_USESTDHANDLES, STARTUPINFOW,
    TerminateProcess, WaitForSingleObject,
};
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_MOUSE, MOUSEEVENTF_MOVE, MOUSEINPUT, SendInput,
};
use windows_sys::Win32::UI::WindowsAndMessaging::GetCursorPos;

/// How far the pointer is moved and moved back, in the units of the mouse.
const NUDGE: i32 = 40;

/// How long ffmpeg may take for its pictures before it is stopped.
const CAPTURE_LIMIT: Duration = Duration::from_secs(8);

/// How many times another desktop than the ordinary one is tested in one
/// watch: a UAC prompt and the lock screen, and one to spare.
const MAX_ROUNDS: u32 = 3;

/// How long a capture of a desktop that went away may go on before it is
/// stopped.
const AFTER_LEAVING: Duration = Duration::from_secs(5);

const ORDINARY: &str = "winsta0\\default";

/// The settings the receiver gives NVENC, for 60 pictures per second and its
/// default bit rate.
const NVENC: &str = "-c:v h264_nvenc -preset p1 -tune ull -zerolatency 1 -delay 0 -rc vbr -cq 22 \
                     -b:v 0 -maxrate 12000k -bufsize 6000k -bf 0 -g 60";

const WAIT_OBJECT_0: u32 = 0;

fn main() {
    let args: Vec<String> = env::args().collect();
    let usage = "usage: secure-desktop-probe launch|watch LOG FFMPEG SECONDS";
    if args.len() != 5 {
        eprintln!("{usage}");
        process::exit(2);
    }
    let mut log = Log::open(&args[2]);
    let seconds: u64 = args[4].parse().unwrap_or(120);
    match args[1].as_str() {
        "launch" => launch(&mut log, &args[2], &args[3], seconds),
        "watch" => watch(&mut log, &args[2], &args[3], seconds),
        _ => {
            eprintln!("{usage}");
            process::exit(2);
        }
    }
}

/// Starts `watch` inside the session of the user, with the token of this
/// process, which is that of the system account.
fn launch(log: &mut Log, log_path: &str, ffmpeg: &str, seconds: u64) {
    log.line(&format!(
        "launch pid={} session={}",
        process::id(),
        own_session()
    ));
    // SAFETY: plain calls with pointers to locals that outlive them.
    unsafe {
        let mut own: HANDLE = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut own) == 0 {
            log.line(&format!("launch FAILED OpenProcessToken error={}", GetLastError()));
            return;
        }
        let mut token: HANDLE = null_mut();
        if DuplicateTokenEx(own, TOKEN_ALL_ACCESS, null(), SecurityImpersonation, TokenPrimary, &mut token) == 0 {
            log.line(&format!("launch FAILED DuplicateTokenEx error={}", GetLastError()));
            return;
        }
        let session = WTSGetActiveConsoleSessionId();
        let set = SetTokenInformation(
            token,
            TokenSessionId,
            &session as *const u32 as *const c_void,
            size_of::<u32>() as u32,
        );
        if set == 0 {
            // Only the system account may move a token to another session.
            log.line(&format!(
                "launch FAILED SetTokenInformation session={session} error={}",
                GetLastError()
            ));
            return;
        }

        let exe = env::current_exe().map(|path| path.display().to_string()).unwrap_or_default();
        let command = format!("\"{exe}\" watch \"{log_path}\" \"{ffmpeg}\" {seconds}");
        match spawn(Some(token), &command, "winsta0\\default", None) {
            Ok(child) => {
                log.line(&format!("launch started watch pid={} in session={session}", child.id));
                child.close();
            }
            Err(error) => log.line(&format!("launch FAILED CreateProcessAsUser error={error}")),
        }
        CloseHandle(token);
        CloseHandle(own);
    }
}

/// Follows the desktop that takes the input and tests every other one than
/// the ordinary desktop, up to `MAX_ROUNDS` times: the secure desktop of a UAC
/// prompt, and the lock screen.
fn watch(log: &mut Log, log_path: &str, ffmpeg: &str, seconds: u64) {
    log.line(&format!(
        "watch pid={} session={} for {seconds} s",
        process::id(),
        own_session()
    ));
    let tools = Tools {
        log_path: log_path.to_string(),
        ffmpeg: ffmpeg.to_string(),
    };

    // The ordinary desktop, captured by the system account: Desktop
    // Duplication to compare with, and the capture the receiver uses, to tell
    // whether it fails on the secure desktop or for the system account.
    log.line("captures on the ordinary desktop, as the system account");
    run(
        log,
        &tools,
        ORDINARY,
        "default.ddagrab",
        "-loglevel error -f lavfi -i ddagrab=output_idx=0:framerate=30,hwdownload,format=bgra -frames:v 30 -f null -",
    );
    run(log, &tools, ORDINARY, "default.gfxcapture", &gfxcapture_once());

    let end = Instant::now() + Duration::from_secs(seconds);
    let mut last = String::new();
    let mut rounds = 0;
    while Instant::now() < end {
        let name = input_desktop_name();
        if name != last {
            log.line(&format!("input desktop: {name}"));
            last = name.clone();
        }
        let other = !name.eq_ignore_ascii_case("Default") && !name.starts_with('(');
        if other && rounds < MAX_ROUNDS {
            rounds += 1;
            // Threads of their own, because a thread is attached to one
            // desktop and this one goes on watching.
            let (worker_tools, round) = (tools.clone(), rounds);
            let worker = thread::spawn(move || {
                let mut log = Log::open(&worker_tools.log_path);
                test_other_desktop(&mut log, &worker_tools, round, &name, end);
            });
            let _ = worker.join();
            // Back on the ordinary desktop: does input from the system
            // account arrive there as well?
            let log_path = tools.log_path.clone();
            let worker = thread::spawn(move || {
                let mut log = Log::open(&log_path);
                test_input(&mut log, &format!("after round {round}"));
            });
            let _ = worker.join();
        }
        thread::sleep(Duration::from_millis(200));
    }
    log.line(&format!("watch ended after {rounds} rounds on another desktop"));
}

/// Attaches this thread to the desktop that takes the input, moves the
/// pointer a little to the right and back, and writes down where it was.
/// Returns the desktop, which the caller closes, or null.
fn test_input(log: &mut Log, label: &str) -> HDESK {
    // SAFETY: plain calls; the handle is returned to be closed by the caller.
    unsafe {
        let desktop = OpenInputDesktop(0, 0, GENERIC_ALL);
        if desktop.is_null() {
            log.line(&format!("{label} FAILED OpenInputDesktop error={}", GetLastError()));
            return desktop;
        }
        if SetThreadDesktop(desktop) == 0 {
            log.line(&format!("{label} FAILED SetThreadDesktop error={}", GetLastError()));
            CloseDesktop(desktop);
            return null_mut();
        }
        let name = input_desktop_name();
        let before = cursor();
        nudge(NUDGE);
        thread::sleep(Duration::from_millis(80));
        let moved = cursor();
        nudge(-NUDGE);
        thread::sleep(Duration::from_millis(80));
        let after = cursor();
        log.line(&format!(
            "{label} input on {name}: pointer before={before:?} moved={moved:?} back={after:?} verdict={}",
            match (before, moved) {
                (Some(a), Some(b)) if a.0 != b.0 => "moved",
                (Some(_), Some(_)) => "did not move",
                _ => "pointer position unreadable",
            }
        ));
        desktop
    }
}

fn test_other_desktop(log: &mut Log, tools: &Tools, round: u32, name: &str, end: Instant) {
    let label = format!("round {round}");
    let desktop = test_input(log, &label);
    if desktop.is_null() {
        return;
    }
    let target = format!("winsta0\\{name}");
    let tag = format!("round{round}");

    // What the receiver would send: Desktop Duplication that passes on only
    // changed pictures, encoded by NVENC with the settings of the receiver,
    // written as FLV and thrown away.
    let progress = format!("{}.{tag}.ddagrab-nvenc.progress.txt", tools.log_path);
    run(
        log,
        tools,
        &target,
        &format!("{tag}.ddagrab-nvenc"),
        &format!(
            "-loglevel error -progress \"{progress}\" -stats_period 0.2 -f lavfi \
             -i ddagrab=output_idx=0:framerate=60:dup_frames=0 {NVENC} -t 3 \
             -f flv -flvflags no_duration_filesize -y NUL"
        ),
    );
    log.line(&format!("{label} ddagrab-nvenc progress: {}", read_progress(&progress)));

    // The second monitor. ffmpeg names the size of what it captures.
    run(
        log,
        tools,
        &target,
        &format!("{tag}.ddagrab-second"),
        "-loglevel info -nostats -f lavfi -i ddagrab=output_idx=1:framerate=30 -frames:v 1 -f null -",
    );
    run(log, tools, &target, &format!("{tag}.gfxcapture"), &gfxcapture_once());

    // What a capture does when the desktop it captures goes away.
    let long = format!("{tag}.ddagrab-long");
    let arguments = "-loglevel error -f lavfi -i ddagrab=output_idx=0:framerate=30 -t 600 -f null -";
    match start(tools, &target, &long, arguments) {
        Ok(child) => {
            let started = Instant::now();
            let mut left: Option<Instant> = None;
            let outcome = loop {
                if let Some(code) = child.exit_code() {
                    break format!(
                        "ended by itself with code {code}, {}",
                        match left {
                            Some(at) => format!("{} ms after the desktop went away", at.elapsed().as_millis()),
                            None => "while the desktop was still there".to_string(),
                        }
                    );
                }
                if left.is_none() && !input_desktop_name().eq_ignore_ascii_case(name) {
                    left = Some(Instant::now());
                    log.line(&format!("{label}: the input left {name}"));
                }
                if left.is_some_and(|at| at.elapsed() > AFTER_LEAVING) {
                    child.stop();
                    break format!("still ran {} s after the desktop went away, stopped", AFTER_LEAVING.as_secs());
                }
                if Instant::now() > end {
                    child.stop();
                    break "still ran at the end of the watch, stopped".to_string();
                }
                thread::sleep(Duration::from_millis(50));
            };
            child.close();
            log.line(&format!(
                "{long}: {outcome}, {} ms after its start{}",
                started.elapsed().as_millis(),
                said(tools, &long)
            ));
        }
        Err(error) => log.line(&format!("{long} FAILED to start ffmpeg: {error}")),
    }

    // SAFETY: the handle came from `test_input` and is closed once.
    unsafe {
        CloseDesktop(desktop);
    }
}

/// The capture the receiver uses, for one picture. It sends a picture only
/// when the screen changes, so more than the first may never come.
fn gfxcapture_once() -> String {
    "-loglevel error -f lavfi \
     -i gfxcapture=monitor_idx=0:max_framerate=30:capture_cursor=1,hwdownload,format=bgra \
     -frames:v 1 -f null -"
        .to_string()
}

#[derive(Clone)]
struct Tools {
    log_path: String,
    ffmpeg: String,
}

/// Starts ffmpeg on `desktop`. What it writes goes to a file named after `name`.
fn start(tools: &Tools, desktop: &str, name: &str, arguments: &str) -> Result<Child, String> {
    let errors_path = format!("{}.{name}.ffmpeg.txt", tools.log_path);
    let errors = File::create(&errors_path).map_err(|error| format!("cannot create {errors_path}: {error}"))?;
    let command = format!("\"{}\" -hide_banner -nostdin {arguments}", tools.ffmpeg);
    spawn(None, &command, desktop, Some(&errors)).map_err(|error| format!("error={error}"))
}

/// Lets ffmpeg run on `desktop` until it ends or `CAPTURE_LIMIT` is over, and
/// writes down how it ended. The pictures are thrown away.
fn run(log: &mut Log, tools: &Tools, desktop: &str, name: &str, arguments: &str) {
    let started = Instant::now();
    match start(tools, desktop, name, arguments) {
        Ok(child) => {
            let outcome = match child.wait(CAPTURE_LIMIT) {
                Some(code) => format!("ended with code {code}"),
                None => format!("did not end in {} s, stopped", CAPTURE_LIMIT.as_secs()),
            };
            child.close();
            log.line(&format!(
                "{name}: {outcome} after {} ms{}",
                started.elapsed().as_millis(),
                said(tools, name)
            ));
        }
        Err(error) => log.line(&format!("{name} FAILED to start ffmpeg: {error}")),
    }
}

/// The line of ffmpeg that matters most: the one that names the video it
/// captured, or else the first one, which is the first complaint.
fn said(tools: &Tools, name: &str) -> String {
    let text = std::fs::read_to_string(format!("{}.{name}.ffmpeg.txt", tools.log_path)).unwrap_or_default();
    let line = text
        .lines()
        .find(|line| line.contains("Stream #0:0: Video"))
        .or_else(|| text.lines().next())
        .unwrap_or("")
        .trim();
    if line.is_empty() {
        String::new()
    } else {
        format!(" ffmpeg said: {line}")
    }
}

/// The last count of pictures and bytes ffmpeg reported while it ran.
fn read_progress(path: &str) -> String {
    let text = std::fs::read_to_string(path).unwrap_or_default();
    let last = |key: &str| {
        text.lines()
            .rev()
            .find_map(|line| line.strip_prefix(key))
            .unwrap_or("?")
            .trim()
            .to_string()
    };
    format!("pictures={} bytes={}", last("frame="), last("total_size="))
}

struct Child {
    process: HANDLE,
    id: u32,
}

impl Child {
    /// Waits for the end of the process and returns its exit code. A process
    /// that does not end in time is stopped, and the answer is `None`.
    fn wait(&self, limit: Duration) -> Option<u32> {
        // SAFETY: the handle is open until `close`.
        unsafe {
            if WaitForSingleObject(self.process, limit.as_millis() as u32) != WAIT_OBJECT_0 {
                TerminateProcess(self.process, 1);
                return None;
            }
            let mut code = 0u32;
            GetExitCodeProcess(self.process, &mut code);
            Some(code)
        }
    }

    /// The exit code, if the process has ended.
    fn exit_code(&self) -> Option<u32> {
        // SAFETY: the handle is open until `close`.
        unsafe {
            if WaitForSingleObject(self.process, 0) != WAIT_OBJECT_0 {
                return None;
            }
            let mut code = 0u32;
            GetExitCodeProcess(self.process, &mut code);
            Some(code)
        }
    }

    fn stop(&self) {
        // SAFETY: the handle is open until `close`.
        unsafe {
            TerminateProcess(self.process, 1);
        }
    }

    fn close(self) {
        // SAFETY: the handle came from CreateProcess and is closed once.
        unsafe {
            CloseHandle(self.process);
        }
    }
}

/// Starts a process on `desktop`. With `token` it runs as the owner of that
/// token, otherwise as this process. `errors` receives what it writes to its
/// standard error and output.
fn spawn(token: Option<HANDLE>, command: &str, desktop: &str, errors: Option<&File>) -> Result<Child, u32> {
    let mut command = wide(command);
    let mut desktop = wide(desktop);
    // SAFETY: the buffers outlive the call, and the structures are plain data.
    unsafe {
        let mut startup: STARTUPINFOW = zeroed();
        startup.cb = size_of::<STARTUPINFOW>() as u32;
        startup.lpDesktop = desktop.as_mut_ptr();
        let mut inherit = 0;
        if let Some(file) = errors {
            let handle = file.as_raw_handle() as HANDLE;
            SetHandleInformation(handle, HANDLE_FLAG_INHERIT, HANDLE_FLAG_INHERIT);
            startup.dwFlags = STARTF_USESTDHANDLES;
            startup.hStdOutput = handle;
            startup.hStdError = handle;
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
            return Err(GetLastError());
        }
        CloseHandle(info.hThread);
        Ok(Child {
            process: info.hProcess,
            id: info.dwProcessId,
        })
    }
}

/// The name of the desktop that takes the input now: `Default` for the
/// desktop of the user, `Winlogon` for the secure one.
fn input_desktop_name() -> String {
    // SAFETY: the buffer is as long as the length passed with it.
    unsafe {
        let desktop: HDESK = OpenInputDesktop(0, 0, GENERIC_ALL);
        if desktop.is_null() {
            return format!("(cannot open, error {})", GetLastError());
        }
        let mut name = [0u16; 128];
        let mut needed = 0u32;
        let ok = GetUserObjectInformationW(
            desktop as HANDLE,
            UOI_NAME,
            name.as_mut_ptr() as *mut c_void,
            (name.len() * 2) as u32,
            &mut needed,
        );
        CloseDesktop(desktop);
        if ok == 0 {
            return format!("(no name, error {})", GetLastError());
        }
        let length = name.iter().position(|&unit| unit == 0).unwrap_or(name.len());
        String::from_utf16_lossy(&name[..length])
    }
}

fn cursor() -> Option<(i32, i32)> {
    let mut point = POINT { x: 0, y: 0 };
    // SAFETY: `point` is a valid place for the answer.
    if unsafe { GetCursorPos(&mut point) } == 0 {
        None
    } else {
        Some((point.x, point.y))
    }
}

fn nudge(dx: i32) {
    let input = INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy: 0,
                mouseData: 0,
                dwFlags: MOUSEEVENTF_MOVE,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    };
    // SAFETY: `input` is one fully initialised INPUT and the size matches it.
    unsafe {
        SendInput(1, &input, size_of::<INPUT>() as i32);
    }
}

fn own_session() -> u32 {
    let mut session = 0u32;
    // SAFETY: `session` is a valid place for the answer.
    unsafe {
        ProcessIdToSessionId(GetCurrentProcessId(), &mut session);
    }
    session
}

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(std::iter::once(0)).collect()
}

/// Appends lines to the log file, each with the time in milliseconds since
/// the Unix epoch, like the log of the receiver.
struct Log {
    file: Option<File>,
}

impl Log {
    fn open(path: &str) -> Log {
        Log {
            file: OpenOptions::new().create(true).append(true).open(path).ok(),
        }
    }

    fn line(&mut self, text: &str) {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0);
        if let Some(file) = &mut self.file {
            let _ = writeln!(file, "{now}\t{text}");
        }
    }
}
