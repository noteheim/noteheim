#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

#[cfg(not(target_os = "linux"))]
mod app;
mod files;
#[cfg(target_os = "linux")]
mod linux;
#[cfg(not(target_os = "linux"))]
mod place;
mod preview;
#[cfg(not(target_os = "linux"))]
#[cfg_attr(windows, path = "shell_windows.rs")]
mod shell;
mod update;

type Result<T> = std::result::Result<T, String>;

fn main() {
    #[cfg(not(target_os = "linux"))]
    app::run();
    #[cfg(target_os = "linux")]
    linux::run();
}
