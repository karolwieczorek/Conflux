//! The named pipe between the receiver and its helper for the secure desktop.
//!
//! The helper runs as the system account and can answer a UAC prompt, so the
//! pipe decides who reaches it. It is made so that only the system account
//! and an elevated administrator can open it, and the receiver in turn checks
//! that the pipe it opened belongs to the system account.
//!
//! A connection carries one line from the receiver that says what it wants,
//! and after that data in one direction only. A handle that is not opened for
//! overlapped use lets one operation through at a time, so a thread that
//! waits to read would hold up every write on the same connection.

use std::fs::{File, OpenOptions};
use std::io::{self, Read};
use std::mem::size_of;
use std::os::windows::fs::OpenOptionsExt;
use std::os::windows::io::{AsRawHandle, FromRawHandle};
use std::ptr::{null, null_mut};
use std::thread;
use std::time::Duration;

use windows_sys::Win32::Foundation::{
    ERROR_PIPE_BUSY, ERROR_PIPE_CONNECTED, HANDLE, INVALID_HANDLE_VALUE, LocalFree,
};
use windows_sys::Win32::Security::Authorization::{
    ConvertStringSecurityDescriptorToSecurityDescriptorW, GetSecurityInfo, SDDL_REVISION_1,
    SE_KERNEL_OBJECT,
};
use windows_sys::Win32::Security::{
    IsWellKnownSid, OWNER_SECURITY_INFORMATION, PSECURITY_DESCRIPTOR, PSID, SECURITY_ATTRIBUTES,
    WinLocalSystemSid,
};
use windows_sys::Win32::Storage::FileSystem::{
    FILE_FLAG_FIRST_PIPE_INSTANCE, PIPE_ACCESS_DUPLEX, SECURITY_IDENTIFICATION,
};
use windows_sys::Win32::System::IO::CancelIoEx;
use windows_sys::Win32::System::Pipes::{
    ConnectNamedPipe, CreateNamedPipeW, PIPE_READMODE_BYTE, PIPE_REJECT_REMOTE_CLIENTS,
    PIPE_TYPE_BYTE, PIPE_UNLIMITED_INSTANCES, PIPE_WAIT, PeekNamedPipe,
};

/// The name of the pipe of the helper.
pub const NAME: &str = r"\\.\pipe\conflux-secure-desktop";

/// The version of what the two halves say to each other. Version 2 added
/// the connection for input.
pub const PROTOCOL: u32 = 2;

/// The longest line either half sends. A line can hold the path of ffmpeg.
const LINE_LIMIT: usize = 4096;

/// The owner is the system account, which no program of a user can name as
/// the owner of what it makes. The system account and the administrators get
/// everything and nobody else anything, and the label keeps out every process
/// that is not elevated, whoever it runs as.
const ELEVATED_ONLY: &str = "O:SYD:P(A;;GA;;;SY)(A;;GA;;;BA)S:(ML;;NW;;;HI)";

/// Who may open a pipe.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Access {
    /// The system account and elevated administrators. Only the system
    /// account can make such a pipe.
    Elevated,
    /// Whoever Windows lets in by default, which includes the user who made
    /// the pipe. For tests, which run without rights.
    #[cfg(test)]
    Default,
}

/// Makes one end of the pipe for a receiver to connect to. `first` asks that
/// no pipe of that name exists yet, so that the helper is the one that made it.
pub fn listen(name: &str, first: bool, access: Access) -> io::Result<File> {
    let name = wide(name);
    let mut descriptor: PSECURITY_DESCRIPTOR = null_mut();
    if access == Access::Elevated {
        let rule = wide(ELEVATED_ONLY);
        // SAFETY: the string is terminated, and the descriptor is freed below.
        let converted = unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                rule.as_ptr(),
                SDDL_REVISION_1,
                &mut descriptor,
                null_mut(),
            )
        };
        if converted == 0 {
            return Err(io::Error::last_os_error());
        }
    }
    let attributes = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: descriptor,
        bInheritHandle: 0,
    };
    let open_mode = PIPE_ACCESS_DUPLEX
        | if first {
            FILE_FLAG_FIRST_PIPE_INSTANCE
        } else {
            0
        };
    // SAFETY: the name is terminated and the attributes outlive the call.
    let handle = unsafe {
        CreateNamedPipeW(
            name.as_ptr(),
            open_mode,
            PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT | PIPE_REJECT_REMOTE_CLIENTS,
            PIPE_UNLIMITED_INSTANCES,
            1 << 16,
            1 << 16,
            0,
            if descriptor.is_null() {
                null()
            } else {
                &attributes
            },
        )
    };
    let error = io::Error::last_os_error();
    if !descriptor.is_null() {
        // SAFETY: the descriptor came from the conversion above.
        unsafe {
            LocalFree(descriptor);
        }
    }
    if handle == INVALID_HANDLE_VALUE {
        return Err(error);
    }
    // SAFETY: the handle is open and owned by nobody else.
    Ok(unsafe { File::from_raw_handle(handle) })
}

/// Waits until a receiver has connected to this end.
pub fn accept(end: &File) -> io::Result<()> {
    // SAFETY: the handle is open for as long as `end` lives.
    if unsafe { ConnectNamedPipe(handle(end), null_mut()) } != 0 {
        return Ok(());
    }
    let error = io::Error::last_os_error();
    // A receiver that connected before the wait began is there all the same.
    if error.raw_os_error() == Some(ERROR_PIPE_CONNECTED as i32) {
        Ok(())
    } else {
        Err(error)
    }
}

/// Opens a connection to the helper. The helper learns who connects and
/// cannot act in the name of the receiver.
pub fn connect(name: &str) -> io::Result<File> {
    let mut tries = 0;
    loop {
        let opened = OpenOptions::new()
            .read(true)
            .write(true)
            .security_qos_flags(SECURITY_IDENTIFICATION)
            .open(name);
        match opened {
            // The helper makes the next end right after it took a connection.
            Err(error) if error.raw_os_error() == Some(ERROR_PIPE_BUSY as i32) && tries < 25 => {
                tries += 1;
                thread::sleep(Duration::from_millis(20));
            }
            other => return other,
        }
    }
}

/// Whether the pipe belongs to the system account. A program that took the
/// name of the pipe before the helper did cannot make it so.
pub fn owner_is_system(pipe: &File) -> io::Result<bool> {
    let mut owner: PSID = null_mut();
    let mut descriptor: PSECURITY_DESCRIPTOR = null_mut();
    // SAFETY: the handle is open, and the descriptor is freed below.
    let error = unsafe {
        GetSecurityInfo(
            handle(pipe),
            SE_KERNEL_OBJECT,
            OWNER_SECURITY_INFORMATION,
            &mut owner,
            null_mut(),
            null_mut(),
            null_mut(),
            &mut descriptor,
        )
    };
    if error != 0 {
        return Err(io::Error::from_raw_os_error(error as i32));
    }
    // SAFETY: `owner` points into the descriptor, which is still there.
    let system = !owner.is_null() && unsafe { IsWellKnownSid(owner, WinLocalSystemSid) } != 0;
    // SAFETY: the descriptor came from the call above.
    unsafe {
        LocalFree(descriptor);
    }
    Ok(system)
}

/// Whether the other end of the pipe has gone. It reads nothing.
pub fn gone(pipe: &File) -> bool {
    let mut waiting = 0u32;
    // SAFETY: the handle is open, and no buffer is passed.
    let peeked = unsafe {
        PeekNamedPipe(
            handle(pipe),
            null_mut(),
            0,
            null_mut(),
            &mut waiting,
            null_mut(),
        )
    };
    peeked == 0
}

/// Ends whatever waits on the pipe at this moment, in any thread. A read
/// that waits fails then.
pub fn cancel(pipe: &File) {
    // SAFETY: the handle is open for as long as `pipe` lives.
    unsafe {
        CancelIoEx(handle(pipe), null());
    }
}

fn handle(file: &File) -> HANDLE {
    file.as_raw_handle()
}

/// Reads one line, without its line ending, byte by byte, so that nothing
/// after the line is taken.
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
                "the line is too long",
            ));
        }
        line.push(byte[0]);
    }
    String::from_utf8(line)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "the line is not text"))
}

/// The value of `key` in a line of `key=value` fields separated by tabs. A
/// value can hold spaces, as a path does.
pub fn field<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    line.split('\t').find_map(|pair| {
        pair.split_once('=')
            .filter(|(name, _)| *name == key)
            .map(|(_, value)| value)
    })
}

pub fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use std::io::Write;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::time::Instant;

    /// A name no other test and no other run of the tests uses.
    pub fn scratch_name(name: &str) -> String {
        static COUNTER: AtomicU32 = AtomicU32::new(0);
        format!(
            r"\\.\pipe\conflux-test-{}-{}-{name}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        )
    }

    #[test]
    fn carries_a_line_and_then_data_the_other_way() {
        let name = scratch_name("line");
        let end = listen(&name, true, Access::Default).unwrap();
        let server = thread::spawn(move || {
            accept(&end).unwrap();
            let mut end = end;
            let line = read_line(&mut end).unwrap();
            end.write_all(b"answer").unwrap();
            line
        });
        let mut pipe = connect(&name).unwrap();
        pipe.write_all(b"stream\tmonitor=1\tffmpeg=C:\\Program Files\\f f.exe\n")
            .unwrap();
        let mut answer = Vec::new();
        pipe.read_to_end(&mut answer).unwrap();
        assert_eq!(answer, b"answer");
        let line = server.join().unwrap();
        assert_eq!(field(&line, "monitor"), Some("1"));
        assert_eq!(field(&line, "ffmpeg"), Some("C:\\Program Files\\f f.exe"));
        assert_eq!(field(&line, "onitor"), None);
    }

    #[test]
    fn lets_only_one_make_the_first_end() {
        let name = scratch_name("first");
        let _end = listen(&name, true, Access::Default).unwrap();
        assert!(listen(&name, true, Access::Default).is_err());
        // The one that has the pipe makes further ends of it.
        assert!(listen(&name, false, Access::Default).is_ok());
    }

    #[test]
    fn tells_that_a_pipe_of_a_user_is_not_that_of_the_system_account() {
        let name = scratch_name("owner");
        let end = listen(&name, true, Access::Default).unwrap();
        let pipe = connect(&name).unwrap();
        accept(&end).unwrap();
        assert!(!owner_is_system(&pipe).unwrap());
    }

    #[test]
    fn notices_that_the_other_end_has_gone() {
        let name = scratch_name("gone");
        let end = listen(&name, true, Access::Default).unwrap();
        let pipe = connect(&name).unwrap();
        accept(&end).unwrap();
        assert!(!gone(&end));
        drop(pipe);
        assert!(gone(&end));
    }

    #[test]
    fn ends_a_read_that_waits() {
        let name = scratch_name("cancel");
        let end = listen(&name, true, Access::Default).unwrap();
        let pipe = Arc::new(connect(&name).unwrap());
        accept(&end).unwrap();
        let reading = Arc::clone(&pipe);
        let reader = thread::spawn(move || {
            let mut byte = [0u8; 1];
            (&*reading).read(&mut byte).is_err()
        });
        let started = Instant::now();
        while !reader.is_finished() {
            assert!(
                started.elapsed() < Duration::from_secs(5),
                "the read went on"
            );
            cancel(&pipe);
            thread::sleep(Duration::from_millis(5));
        }
        assert!(reader.join().unwrap());
    }
}
