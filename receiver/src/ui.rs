//! The receiver's window: connection details on top, received events below.

use std::process::Command;
use std::time::{Duration, Instant};

use chrono::{DateTime, Local};
use eframe::egui::{self, Color32, RichText};

use crate::Receiver;
use crate::desktop::Status;
use crate::hub::{self, Connection, Disconnect, Hub};
use crate::secure::Gate;

/// How often the window refreshes on its own, for the timers and the rate.
const REFRESH: Duration = Duration::from_millis(500);

/// How long a refused connection stays in the connection details.
const REFUSAL_SHOWN: Duration = Duration::from_secs(60);

const GREEN: Color32 = Color32::from_rgb(70, 190, 110);
const AMBER: Color32 = Color32::from_rgb(230, 170, 50);
const RED: Color32 = Color32::from_rgb(225, 90, 90);
const BLUE: Color32 = Color32::from_rgb(90, 160, 230);
const PURPLE: Color32 = Color32::from_rgb(170, 130, 220);
const TEAL: Color32 = Color32::from_rgb(70, 190, 190);

/// The title of the window before anything connected.
const WAITING: &str = "Waiting for a device";

const CONNECT_HINT: &str = "Enter this address in the app under Connections and tap Join. Then press \
Pair a device here and type the code it shows into the app. The phone must be on the same \
network as this PC. If the app stays on \"connecting\", allow Conflux Receiver through the \
firewall of this PC for private networks.";

pub fn run(startup: Result<Receiver, String>) -> eframe::Result {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title(format!("Conflux Receiver v{}", hub::VERSION))
            .with_inner_size([920.0, 640.0])
            .with_min_inner_size([560.0, 380.0]),
        ..Default::default()
    };
    eframe::run_native(
        "conflux-receiver",
        options,
        Box::new(move |creation| {
            if let Ok(receiver) = &startup {
                let context = creation.egui_ctx.clone();
                hub::lock(&receiver.hub).set_on_change(move || context.request_repaint());
            }
            Ok(Box::new(App {
                startup,
                rate: RateMeter::new(),
                image_frames: RateMeter::new(),
                image_bytes: RateMeter::new(),
                devices_open: false,
            }))
        }),
    )
}

struct App {
    startup: Result<Receiver, String>,
    rate: RateMeter,
    image_frames: RateMeter,
    image_bytes: RateMeter,
    /// Whether the list of paired devices is shown.
    devices_open: bool,
}

/// Rates measured by the window, as the hub only keeps totals.
struct Rates {
    movement: f32,
    image_fps: f32,
    image_mbit: f32,
}

impl eframe::App for App {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let Self {
            startup,
            rate,
            image_frames,
            image_bytes,
            devices_open,
        } = self;
        match startup {
            Err(message) => show_startup_error(ui, message),
            Ok(receiver) => {
                // Held for the whole frame, which is short next to the network.
                // The hub is locked before the gate, and only here both at once.
                let mut hub = hub::lock(&receiver.hub);
                let mut gate = hub::lock_gate(&receiver.gate);
                let (frames, bytes) = hub
                    .image
                    .as_ref()
                    .map_or((0, 0), |image| (image.frames, image.bytes));
                let rates = Rates {
                    movement: rate.update(hub.movement_lines),
                    image_fps: image_frames.update(frames),
                    image_mbit: image_bytes.update(bytes) * 8.0 / 1_000_000.0,
                };
                egui::Panel::top("status").show(ui, |ui| {
                    show_status(ui, receiver, &mut hub, &mut gate, &rates, devices_open);
                });
                egui::CentralPanel::default().show(ui, |ui| show_events(ui, &hub));
                show_pairing(ui.ctx(), &mut hub, &mut gate);
                show_devices(ui.ctx(), &mut hub, &mut gate, devices_open);
                ui.ctx().request_repaint_after(REFRESH);
            }
        }
    }
}

/// Movement events per second, measured over the refresh interval.
struct RateMeter {
    sampled_at: Instant,
    count: u64,
    per_second: f32,
}

impl RateMeter {
    fn new() -> Self {
        RateMeter {
            sampled_at: Instant::now(),
            count: 0,
            per_second: 0.0,
        }
    }

    fn update(&mut self, count: u64) -> f32 {
        let elapsed = self.sampled_at.elapsed();
        if elapsed >= REFRESH {
            self.per_second = count.saturating_sub(self.count) as f32 / elapsed.as_secs_f32();
            self.count = count;
            self.sampled_at = Instant::now();
        }
        self.per_second
    }
}

fn show_startup_error(ui: &mut egui::Ui, message: &str) {
    egui::CentralPanel::default().show(ui, |ui| {
        ui.add_space(12.0);
        ui.label(
            RichText::new("Conflux Receiver did not start")
                .size(20.0)
                .strong(),
        );
        ui.add_space(8.0);
        ui.label(RichText::new(message).monospace());
    });
}

fn show_status(
    ui: &mut egui::Ui,
    receiver: &Receiver,
    hub: &mut Hub,
    gate: &mut Gate,
    rates: &Rates,
    devices_open: &mut bool,
) {
    let connected = !hub.connections.is_empty();
    let any_channel = connected || hub.input.is_some() || hub.image.is_some();
    let was_connected = hub.last_disconnect.is_some()
        || hub.last_input_disconnect.is_some()
        || hub.last_image_end.is_some();
    let (color, title) = match (any_channel, was_connected) {
        (true, _) => (GREEN, "Connected"),
        (false, true) => (RED, "Disconnected"),
        (false, false) => (AMBER, WAITING),
    };

    ui.add_space(10.0);
    ui.horizontal(|ui| {
        let (dot, _) = ui.allocate_exact_size(egui::vec2(16.0, 16.0), egui::Sense::hover());
        ui.painter().circle_filled(dot.center(), 6.0, color);
        ui.label(RichText::new(title).size(20.0).strong());
    });
    ui.add_space(8.0);

    ui.spacing_mut().item_spacing.y = 7.0;
    row(ui, "Address for the phone", |ui| {
        let address = match receiver.address {
            Some(ip) => format!("{ip}:{}", receiver.port),
            None => format!("<IP of this PC>:{}", receiver.port),
        };
        ui.label(RichText::new(&address).monospace().size(18.0).strong());
        if receiver.address.is_some() && ui.small_button("Copy").clicked() {
            ui.ctx().copy_text(address);
        }
    });
    row(ui, "Devices", |ui| {
        if ui.small_button("Pair a device").clicked() {
            gate.trust.open_window();
            hub.note("the pairing window was opened");
        }
        if ui.small_button("Paired devices").clicked() {
            *devices_open = true;
        }
        ui.add(egui::Label::new(devices_text(gate)).truncate());
    });
    if let Some(text) = refusal_text(gate) {
        row(ui, "Refused", |ui| {
            ui.add(egui::Label::new(RichText::new(text).color(AMBER)).truncate());
        });
    }
    row(ui, "Input", |ui| {
        ui.checkbox(&mut hub.apply_input, "Control this PC");
        let text = connection_text(hub.input.as_ref(), 0, hub.last_input_disconnect.as_ref());
        ui.add(egui::Label::new(text).truncate());
    });
    row(ui, "Image", |ui| {
        ui.add(egui::Label::new(image_text(hub, rates)).truncate());
    });
    row(ui, "Secure desktop", |ui| {
        show_secure_desktop(ui, receiver, hub)
    });
    row(ui, "Logs", |ui| {
        let text = connection_text(
            hub.connections.first(),
            hub.connections.len().saturating_sub(1),
            hub.last_disconnect.as_ref(),
        );
        ui.add(egui::Label::new(text).truncate());
    });
    row(ui, "Phone", |ui| {
        ui.add(egui::Label::new(hub.phone.as_deref().unwrap_or("–")).truncate());
    });
    row(ui, "Mouse capture", |ui| {
        match (connected, hub.capture) {
            (true, Some(true)) => ui.label(RichText::new("on").color(GREEN).strong()),
            (true, Some(false)) => ui.label("off"),
            _ => ui.label("–"),
        };
    });
    row(ui, "Log file", |ui| {
        // The button comes first so that a long path cannot push it out of view.
        if ui.small_button("Show in folder").clicked() {
            // Explorer selects the file when given "/select," and the path.
            let _ = Command::new("explorer")
                .arg("/select,")
                .arg(&receiver.log_path)
                .spawn();
        }
        let path = receiver.log_path.display().to_string();
        ui.add(egui::Label::new(RichText::new(path).monospace()).truncate());
    });

    if title == WAITING {
        ui.add_space(8.0);
        ui.label(RichText::new(CONNECT_HINT).weak());
    }
    if let Some(error) = &hub.write_error {
        ui.add_space(8.0);
        ui.colored_label(RED, format!("Writing to the log file failed: {error}"));
    }

    ui.add_space(10.0);
    ui.separator();
    ui.add_space(6.0);
    ui.horizontal(|ui| {
        stat(ui, "Input messages", hub.input_messages.to_string(), None);
        stat(ui, "Lines received", hub.lines.to_string(), None);
        stat(ui, "Movement events", hub.movement_lines.to_string(), None);
        stat(
            ui,
            "Movement rate",
            format!("{:.0}/s", rates.movement),
            None,
        );
        let missing_color = (hub.missing_lines > 0).then_some(RED);
        stat(
            ui,
            "Missing lines",
            hub.missing_lines.to_string(),
            missing_color,
        );
    });
    ui.add_space(8.0);
}

/// The helper that shows the UAC prompt and the lock screen: where the
/// receiver stands with it, and the buttons that put it on the PC and take
/// it off.
fn show_secure_desktop(ui: &mut egui::Ui, receiver: &Receiver, hub: &Hub) {
    let view = hub.desktop.view();
    if let Some(busy) = view.busy {
        ui.label(format!("{busy}…"));
        return;
    }
    let (install, remove, text) = match &view.status {
        Status::Off => (None, false, RichText::new("–")),
        Status::NotElevated => (
            None,
            false,
            RichText::new(
                "needs a receiver started as administrator. The UAC prompt and the lock \
                 screen are not shown and take no input",
            ),
        ),
        Status::NotInstalled => (
            Some("Install"),
            false,
            RichText::new(
                "not installed. With it the UAC prompt and the lock screen are shown in the image",
            ),
        ),
        Status::Starting => (None, true, RichText::new("starting the helper…")),
        Status::Ready => match &view.other_desktop {
            Some(name) => (
                None,
                true,
                RichText::new(format!("showing the desktop {name}"))
                    .color(AMBER)
                    .strong(),
            ),
            None => (None, true, RichText::new("ready").color(GREEN)),
        },
        Status::Failed(reason) => (
            Some("Install again"),
            true,
            RichText::new(reason).color(RED),
        ),
    };
    if let Some(label) = install
        && ui.small_button(label).clicked()
    {
        hub.desktop.install(std::sync::Arc::clone(&receiver.hub));
    }
    if remove && ui.small_button("Remove").clicked() {
        hub.desktop.remove(std::sync::Arc::clone(&receiver.hub));
    }
    ui.add(egui::Label::new(text).truncate());
}

fn show_events(ui: &mut egui::Ui, hub: &Hub) {
    ui.horizontal(|ui| {
        ui.label(RichText::new("Events").strong());
        ui.label(RichText::new("logs and input except movement, newest at the bottom").weak());
    });
    ui.add_space(4.0);

    if hub.events.is_empty() {
        ui.label(RichText::new("Nothing received yet.").weak());
        return;
    }

    ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Extend);
    let weak = ui.visuals().weak_text_color();
    let row_height = ui.text_style_height(&egui::TextStyle::Monospace);
    egui::ScrollArea::both()
        .auto_shrink(false)
        .stick_to_bottom(true)
        .show_rows(ui, row_height, hub.events.len(), |ui, rows| {
            for event in hub.events.range(rows) {
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = 10.0;
                    let time = event.time.format("%H:%M:%S%.3f").to_string();
                    let seq = event.seq.map(|seq| seq.to_string()).unwrap_or_default();
                    ui.label(
                        RichText::new(format!("{time} {seq:>7}"))
                            .monospace()
                            .color(weak),
                    );
                    ui.label(
                        RichText::new(format!("{:<9}", event.tag))
                            .monospace()
                            .color(tag_color(&event.tag, weak)),
                    );
                    ui.label(RichText::new(&event.message).monospace());
                });
            }
        });
}

/// The pairing window: the code, how long it lasts, and what happened to it.
/// It is open exactly as long as the receiver pairs, and gone once a device
/// is paired.
fn show_pairing(context: &egui::Context, hub: &mut Hub, gate: &mut Gate) {
    let Some(window) = gate.trust.window() else {
        return;
    };
    let code = window.code_in_groups();
    let left = window.time_left();
    let stopped = window.stopped();
    let last_wrong_from = window.last_wrong_from.clone();
    let wrong_tries = window.wrong_tries;

    let mut open = true;
    let mut new_code = false;
    let mut close = false;
    egui::Window::new("Pair a device")
        .open(&mut open)
        .collapsible(false)
        .resizable(false)
        .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
        .show(context, |ui| {
            ui.add_space(6.0);
            if stopped {
                ui.colored_label(
                    RED,
                    format!(
                        "There were three wrong tries, the last from {}.\nThis code no longer \
                         works. Make a new code.",
                        last_wrong_from.as_deref().unwrap_or("an unknown address")
                    ),
                );
            } else {
                ui.label("Type this code into the app, at the PC it is to be paired with.");
                ui.add_space(8.0);
                ui.label(RichText::new(&code).monospace().size(34.0).strong());
                ui.add_space(8.0);
                ui.label(format!(
                    "The code pairs one device. This window closes when it has, or by itself \
                     in {}. A device stays paired for a week.",
                    clock(left)
                ));
                if wrong_tries > 0 {
                    ui.colored_label(
                        AMBER,
                        format!(
                            "{wrong_tries} wrong tries, the last from {}. After three the code \
                             stops working.",
                            last_wrong_from.as_deref().unwrap_or("an unknown address")
                        ),
                    );
                }
            }
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                new_code = ui.button("New code").clicked();
                close = ui.button("Close").clicked();
            });
        });

    if new_code {
        gate.trust.open_window();
        hub.note("a new pairing code was made");
    } else if close || !open {
        gate.trust.close_window();
        hub.note("the pairing window was closed");
    }
}

/// The list of paired devices, with a way to remove one.
fn show_devices(context: &egui::Context, hub: &mut Hub, gate: &mut Gate, open: &mut bool) {
    if !*open {
        return;
    }
    let now = hub::unix_now();
    let mut remove = None;
    egui::Window::new("Paired devices")
        .open(open)
        .collapsible(false)
        .default_width(520.0)
        .show(context, |ui| {
            if gate.trust.devices.is_empty() {
                ui.label(
                    RichText::new("No device is paired. Pair one with the button Pair a device.")
                        .weak(),
                );
            }
            for device in &gate.trust.devices {
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new(&device.name).strong());
                    if ui.small_button("Remove").clicked() {
                        remove = Some(device.fingerprint);
                    }
                });
                if device.ended(now) {
                    ui.colored_label(
                        RED,
                        format!(
                            "Its pairing ended on {}. It has to be paired again.",
                            date(device.ends_at())
                        ),
                    );
                } else {
                    ui.label(format!(
                        "Paired on {}, for another {}.",
                        date(device.paired_at),
                        span(device.ends_at() - now)
                    ));
                }
                let connections = gate.links_of(&device.fingerprint);
                let mut detail = if connections > 0 {
                    format!("Connected now, with {connections} connections")
                } else {
                    format!("Last connected on {}", date(device.last_seen))
                };
                if let (Some(app), Some(key_exchange)) = (&device.app, &device.key_exchange) {
                    detail.push_str(&format!(", app {app}, key exchange {key_exchange}"));
                }
                ui.label(RichText::new(detail).weak());
                ui.separator();
            }
            if let Some(error) = &gate.trust.store_error {
                ui.colored_label(RED, format!("The list could not be written: {error}"));
            }
        });
    if let Some(device) = remove {
        hub::remove_device(hub, gate, &device);
    }
}

/// The row about the paired devices in the connection details.
fn devices_text(gate: &Gate) -> String {
    let now = hub::unix_now();
    let devices = &gate.trust.devices;
    if devices.is_empty() {
        return "none is paired, so nothing can connect".to_string();
    }
    let connected = devices
        .iter()
        .filter(|device| gate.links_of(&device.fingerprint) > 0)
        .count();
    let ended = devices.iter().filter(|device| device.ended(now)).count();
    let mut text = format!("{} paired, {connected} connected", devices.len());
    if ended > 0 {
        text.push_str(&format!(", {ended} to be paired again"));
    }
    text
}

/// The latest refusal, while it is fresh enough to matter.
fn refusal_text(gate: &Gate) -> Option<String> {
    gate.refusals
        .iter()
        .filter(|refusal| refusal.last.elapsed() < REFUSAL_SHOWN)
        .max_by_key(|refusal| refusal.last)
        .map(|refusal| {
            let mut text = format!("{}: {}", refusal.from, refusal.reason);
            if refusal.count > 1 {
                text.push_str(&format!(" ({} times)", refusal.count));
            }
            text
        })
}

/// A moment given in seconds since the Unix epoch, in the time of this PC.
fn date(seconds: u64) -> String {
    DateTime::from_timestamp(seconds as i64, 0)
        .map(|moment| {
            moment
                .with_timezone(&Local)
                .format("%Y-%m-%d %H:%M")
                .to_string()
        })
        .unwrap_or_else(|| "?".to_string())
}

/// A length of time in its two largest units, as `6 d 3 h` or `12 min`.
fn span(seconds: u64) -> String {
    let days = seconds / 86_400;
    let hours = seconds % 86_400 / 3_600;
    let minutes = seconds % 3_600 / 60;
    if days > 0 {
        format!("{days} d {hours} h")
    } else if hours > 0 {
        format!("{hours} h {minutes} min")
    } else {
        format!("{} min", minutes.max(1))
    }
}

fn caption(text: &str) -> RichText {
    RichText::new(text).weak()
}

/// A captioned line of the connection details, with the values aligned.
fn row(ui: &mut egui::Ui, name: &str, add_value: impl FnOnce(&mut egui::Ui)) {
    const CAPTION_WIDTH: f32 = 150.0;
    ui.horizontal(|ui| {
        let width = ui.label(caption(name)).rect.width();
        ui.add_space((CAPTION_WIDTH - width - ui.spacing().item_spacing.x).max(0.0));
        add_value(ui);
    });
}

fn stat(ui: &mut egui::Ui, name: &str, value: String, color: Option<Color32>) {
    ui.vertical(|ui| {
        ui.label(caption(name));
        let mut text = RichText::new(value).monospace().size(18.0);
        if let Some(color) = color {
            text = text.color(color);
        }
        ui.label(text);
    });
    ui.add_space(28.0);
}

fn image_text(hub: &Hub, rates: &Rates) -> String {
    if let Some(image) = &hub.image {
        let mut text = format!(
            "to {}, for {}, {}, now {:.0} fps and {:.1} Mbit/s",
            image.peer,
            clock(image.since.elapsed()),
            image.description,
            rates.image_fps,
            rates.image_mbit
        );
        if image.dropped > 0 {
            text.push_str(&format!(", dropped {}", image.dropped));
        }
        text
    } else if let Some(last) = &hub.last_image_end {
        format!(
            "ended {} ago for {}: {}",
            clock(last.at.elapsed()),
            last.peer,
            last.reason
        )
    } else {
        "not requested, so nothing is captured".to_string()
    }
}

/// Describes the input or the log channel: the current connection, or how the last one ended.
fn connection_text(
    current: Option<&Connection>,
    others: usize,
    last: Option<&Disconnect>,
) -> String {
    if let Some(connection) = current {
        let mut text = format!(
            "from {}, for {}",
            connection.peer,
            clock(connection.since.elapsed())
        );
        if others > 0 {
            text.push_str(&format!(" (+{others} more)"));
        }
        text
    } else if let Some(last) = last {
        format!(
            "lost {} ago from {}: {}",
            clock(last.at.elapsed()),
            last.peer,
            last.reason
        )
    } else {
        "none yet".to_string()
    }
}

/// A duration as `mm:ss`, or `h:mm:ss` from one hour up.
fn clock(duration: Duration) -> String {
    let seconds = duration.as_secs();
    if seconds >= 3600 {
        format!(
            "{}:{:02}:{:02}",
            seconds / 3600,
            seconds % 3600 / 60,
            seconds % 60
        )
    } else {
        format!("{:02}:{:02}", seconds / 60, seconds % 60)
    }
}

fn tag_color(tag: &str, weak: Color32) -> Color32 {
    match tag {
        "INPUT" => TEAL,
        "CAP" | "UNCAP" => BLUE,
        "CAPTURE" | "SESSION" => GREEN,
        "DEVICE" => AMBER,
        "KEY" | "BACK" => PURPLE,
        "CRASH" | "?" => RED,
        _ => weak,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_durations() {
        assert_eq!(clock(Duration::from_secs(5)), "00:05");
        assert_eq!(clock(Duration::from_secs(83)), "01:23");
        assert_eq!(clock(Duration::from_secs(3_725)), "1:02:05");
    }

    #[test]
    fn formats_spans() {
        assert_eq!(span(6 * 86_400 + 3 * 3_600 + 59), "6 d 3 h");
        assert_eq!(span(5 * 3_600 + 12 * 60), "5 h 12 min");
        assert_eq!(span(12 * 60 + 5), "12 min");
        assert_eq!(span(20), "1 min");
    }
}
