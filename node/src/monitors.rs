//! The monitors of this PC.

use std::mem::size_of;
use std::ptr::{null, null_mut};

use windows_sys::Win32::Foundation::{LPARAM, RECT};
use windows_sys::Win32::Graphics::Gdi::{
    EnumDisplayMonitors, GetMonitorInfoW, HDC, HMONITOR, MONITORINFO,
};

/// Set in `MONITORINFO::dwFlags` for the primary monitor.
const MONITORINFOF_PRIMARY: u32 = 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Monitor {
    pub width: u16,
    pub height: u16,
    pub primary: bool,
}

/// Lists the monitors in the order Windows enumerates them, which is the
/// order in which ffmpeg's capture filter numbers them.
pub fn list() -> Vec<Monitor> {
    let mut monitors: Vec<Monitor> = Vec::new();
    // SAFETY: the callback runs only during this call, and the pointer it gets
    // is to `monitors`, which lives until after the call.
    unsafe {
        EnumDisplayMonitors(
            null_mut(),
            null(),
            Some(collect),
            &mut monitors as *mut Vec<Monitor> as LPARAM,
        );
    }
    monitors
}

unsafe extern "system" fn collect(
    monitor: HMONITOR,
    _context: HDC,
    _area: *mut RECT,
    data: LPARAM,
) -> i32 {
    const EMPTY: RECT = RECT {
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
    };
    let mut info = MONITORINFO {
        cbSize: size_of::<MONITORINFO>() as u32,
        rcMonitor: EMPTY,
        rcWork: EMPTY,
        dwFlags: 0,
    };
    // SAFETY: `data` is the pointer passed by `list`, and `info` has its size set.
    unsafe {
        if GetMonitorInfoW(monitor, &mut info) != 0 {
            let monitors = &mut *(data as *mut Vec<Monitor>);
            monitors.push(Monitor {
                width: (info.rcMonitor.right - info.rcMonitor.left) as u16,
                height: (info.rcMonitor.bottom - info.rcMonitor.top) as u16,
                primary: info.dwFlags & MONITORINFOF_PRIMARY != 0,
            });
        }
    }
    // Non-zero continues the enumeration.
    1
}
