#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
mod controller;
#[cfg(windows)]
mod ui;

#[cfg(windows)]
fn main() {
    if let Err(err) = ui::run() {
        ui::error(&err.to_string());
    }
}

#[cfg(not(windows))]
fn main() {
    eprintln!("This launcher requires Windows.");
}
