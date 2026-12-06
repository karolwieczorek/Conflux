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

/// Follows the desktop that takes the input and tests the secure one once.
fn watch(log: &mut Log, log_path: &str, ffmpeg: &str, seconds: u64) {
    log.line(&format!(
        "watch pid={} session={} for {seconds} s",
        process::id(),
        own_session()
    ));

    // What the same capture gives on the ordinary desktop, to compare with.
    log.line("capture on the ordinary desktop, for comparison");
    capture(log, log_path, ffmpeg, "winsta0\\default", "ddagrab", "default");

    let end = Instant::now() + Duration::from_secs(seconds);
    let mut last = String::new();
    let mut tested = false;
    while Instant::now() < end {
        let name = input_desktop_name();
        if name != last {
            log.line(&format!("input desktop: {name}"));
            last = name.clone();
        }
        if !tested && name.eq_ignore_ascii_case("Winlogon") {
            tested = true;
            // A thread of its own, because a thread is attached to one desktop
            // and this one goes on watching.
            let (log_path, ffmpeg) = (log_path.to_string(), ffmpeg.to_string());
            let worker = thread::spawn(move || {
                let mut log = Log::open(&log_path);
                test_secure_desktop(&mut log, &log_path, &ffmpeg);
            });
            let _ = worker.join();
        }
        thread::sleep(Duration::from_millis(200));
    }
    log.line(if tested {
        "watch ended"
    } else {
        "watch ended without ever seeing the secure desktop"
    });
}

fn test_secure_desktop(log: &mut Log, log_path: &str, ffmpeg: &str) {
    // SAFETY: plain calls; the desktop handle is closed at the end.
    unsafe {
        let desktop = OpenInputDesktop(0, 0, GENERIC_ALL);
        if desktop.is_null() {
            log.line(&format!("secure FAILED OpenInputDesktop error={}", GetLastError()));
            return;
        }
        if SetThreadDesktop(desktop) == 0 {
            log.line(&format!("secure FAILED SetThreadDesktop error={}", GetLastError()));
            CloseDesktop(desktop);
            return;
        }
        log.line("secure: thread attached to the secure desktop");

        // Input: the pointer goes a little to the right and comes back.
        let before = cursor();
        nudge(NUDGE);
        thread::sleep(Duration::from_millis(80));
        let moved = cursor();
        nudge(-NUDGE);
        thread::sleep(Duration::from_millis(80));
        let after = cursor();
        log.line(&format!(
            "secure input: pointer before={before:?} moved={moved:?} back={after:?} verdict={}",
            match (before, moved) {
                (Some(a), Some(b)) if a.0 != b.0 => "moved",
                (Some(_), Some(_)) => "did not move",
                _ => "pointer position unreadable",
            }
        ));

        // Image: Desktop Duplication first, then the capture the receiver uses.
        capture(log, log_path, ffmpeg, "winsta0\\Winlogon", "ddagrab", "secure");
        capture(log, log_path, ffmpeg, "winsta0\\Winlogon", "gfxcapture", "secure");

        CloseDesktop(desktop);
    }
}

/// Lets ffmpeg capture a second of pictures on `desktop` and throw them away.
/// Only whether it got them is kept, and what it complained about.
fn capture(log: &mut Log, log_path: &str, ffmpeg: &str, desktop: &str, method: &str, label: &str) {
    let filter = match method {
        "ddagrab" => "ddagrab=output_idx=0:framerate=30,hwdownload,format=bgra",
        _ => "gfxcapture=monitor_idx=0:max_framerate=30:capture_cursor=1,hwdownload,format=bgra",
    };
    let errors_path = format!("{log_path}.{label}.{method}.ffmpeg.txt");
    let command = format!(
        "\"{ffmpeg}\" -hide_banner -loglevel error -nostdin -f lavfi -i \"{filter}\" -frames:v 30 -f null -"
    );
    let started = Instant::now();
    let errors = match File::create(&errors_path) {
        Ok(file) => file,
        Err(error) => {
            log.line(&format!("capture {label} {method} FAILED to create {errors_path}: {error}"));
            return;
        }
    };
    match spawn(None, &command, desktop, Some(&errors)) {
        Ok(child) => {
            let outcome = child.wait(CAPTURE_LIMIT);
            child.close();
            drop(errors);
            let complaint = std::fs::read_to_string(&errors_path).unwrap_or_default();
            let complaint = complaint.lines().next().unwrap_or("").trim();
            log.line(&format!(
                "capture {label} {method}: {outcome} after {} ms{}",
                started.elapsed().as_millis(),
                if complaint.is_empty() {
                    String::new()
                } else {
                    format!(" ffmpeg said: {complaint}")
                }
            ));
        }
        Err(error) => log.line(&format!("capture {label} {method} FAILED to start ffmpeg error={error}")),
    }
}

struct Child {
    process: HANDLE,
    id: u32,
}

impl Child {
    /// Waits for the end of the process and says how it ended.
    fn wait(&self, limit: Duration) -> String {
        // SAFETY: the handle is open until `close`.
        unsafe {
            if WaitForSingleObject(self.process, limit.as_millis() as u32) != WAIT_OBJECT_0 {
                TerminateProcess(self.process, 1);
                return "no 30 pictures in time, stopped".to_string();
            }
            let mut code = 0u32;
            GetExitCodeProcess(self.process, &mut code);
            if code == 0 {
                "got 30 pictures".to_string()
            } else {
                format!("ffmpeg ended with code {code}")
            }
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
