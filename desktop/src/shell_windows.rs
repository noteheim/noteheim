//! The window's frame on Windows. The page draws the bar at the top with the window buttons, see WindowButtons.svelte.
//! An invisible window over the buttons gets the mouse. The system shows its snap layouts only over a window which says
//! that it's a maximize button, and unlike the page it works under an open dialog too.

use std::{
    cell::Cell,
    sync::atomic::{AtomicIsize, Ordering},
};
use tauri::WebviewWindow;
use windows::{
    core::{w, PCWSTR},
    Win32::{
        Foundation::{HWND, LPARAM, LRESULT, POINT, WPARAM},
        Graphics::Gdi::{ScreenToClient, ValidateRect},
        UI::{
            Controls::WM_MOUSELEAVE,
            Input::KeyboardAndMouse::{TrackMouseEvent, TME_LEAVE, TME_NONCLIENT, TRACKMOUSEEVENT},
            Shell::{DefSubclassProc, SetWindowSubclass},
            WindowsAndMessaging::*,
        },
    },
};

type Result = std::result::Result<(), Box<dyn std::error::Error>>;

/// Of one button, the same as in web/src/shell.css.
const WIDTH: f64 = 46.0;
const HEIGHT: f64 = 48.0;

static OVER: AtomicIsize = AtomicIsize::new(0);

struct Buttons {
    window: WebviewWindow,
    parent: HWND,
    /// The button under the mouse, and the one being pressed. They are the numbers of WM_NCHITTEST.
    hot: Cell<u32>,
    down: Cell<u32>,
}

impl Buttons {
    fn set(&self, hot: u32, down: u32) {
        if (self.hot.replace(hot), self.down.replace(down)) == (hot, down) {
            return;
        }
        let name = match hot {
            HTMINBUTTON => "minimize",
            HTMAXBUTTON => "maximize",
            HTCLOSE => "close",
            _ => "",
        };
        let pressed = if hot != 0 && hot == down { " pressed" } else { "" };
        let _ = self.window.eval(format!("document.documentElement.dataset.button = '{name}{pressed}'"));
    }

    fn press(&self, button: u32) {
        let command = match button {
            HTMINBUTTON => SC_MINIMIZE,
            HTCLOSE => SC_CLOSE,
            _ if self.window.is_maximized().unwrap_or(false) => SC_RESTORE,
            _ => SC_MAXIMIZE,
        };
        // SAFETY: a plain call.
        let _ = unsafe { PostMessageW(Some(self.parent), WM_SYSCOMMAND, WPARAM(command as usize), LPARAM(0)) };
    }
}

pub fn dress(window: &WebviewWindow) -> Result {
    let parent = window.hwnd()?;
    let buttons = Box::new(Buttons { window: window.clone(), parent, hot: Cell::new(0), down: Cell::new(0) });
    // SAFETY: setup runs on the thread of the window. `buttons` is never freed, there is one window until the app ends.
    unsafe {
        let over = CreateWindowExW(Default::default(), w!("STATIC"), PCWSTR::null(), WS_CHILD | WS_CLIPSIBLINGS, 0, 0, 0, 0, Some(parent), None, None, None)?;
        SetWindowSubclass(over, Some(on_message), 1, Box::into_raw(buttons) as usize).ok()?;
        OVER.store(over.0 as isize, Ordering::Relaxed);
    }
    refresh(window);
    Ok(())
}

/// Puts it where the buttons are. In full screen there are none.
pub fn refresh(window: &WebviewWindow) {
    let over = HWND(OVER.load(Ordering::Relaxed) as _);
    let (Ok(size), Ok(scale)) = (window.inner_size(), window.scale_factor()) else { return };
    if over.is_invalid() {
        return;
    }
    let full = window.is_fullscreen().unwrap_or(false);
    let (width, height) = ((3.0 * WIDTH * scale).round() as i32, (HEIGHT * scale).round() as i32);
    let flags = SWP_NOACTIVATE | if full { SWP_HIDEWINDOW } else { SWP_SHOWWINDOW };
    // SAFETY: a plain call.
    let _ = unsafe { SetWindowPos(over, Some(HWND_TOP), size.width as i32 - width, 0, width, height, flags) };
    let maximized = window.is_maximized().unwrap_or(false);
    let _ = window.eval(format!("for (const [name, on] of [['fullscreen', {full}], ['maximized', {maximized}]]) document.documentElement.classList.toggle(name, on)"));
}

unsafe extern "system" fn on_message(over: HWND, message: u32, w: WPARAM, l: LPARAM, _: usize, data: usize) -> LRESULT {
    // SAFETY: it's the pointer from `dress`.
    let buttons = unsafe { &*(data as *const Buttons) };
    let hit = w.0 as u32;
    match message {
        WM_NCHITTEST => {
            // Negative on a screen to the left of the main one.
            let mut at = POINT { x: l.0 as i16 as i32, y: (l.0 >> 16) as i16 as i32 };
            // SAFETY: a plain call.
            let _ = unsafe { ScreenToClient(over, &mut at) };
            let width = WIDTH * buttons.window.scale_factor().unwrap_or(1.0);
            return LRESULT([HTMINBUTTON, HTMAXBUTTON, HTCLOSE][((at.x as f64 / width) as usize).min(2)] as isize);
        }
        WM_NCMOUSEMOVE => {
            buttons.set(hit, buttons.down.get());
            let mut track = TRACKMOUSEEVENT { cbSize: size_of::<TRACKMOUSEEVENT>() as u32, dwFlags: TME_LEAVE | TME_NONCLIENT, hwndTrack: over, dwHoverTime: 0 };
            // SAFETY: a plain call.
            let _ = unsafe { TrackMouseEvent(&mut track) };
        }
        WM_NCMOUSELEAVE | WM_MOUSELEAVE => buttons.set(0, 0),
        WM_NCLBUTTONDOWN | WM_NCLBUTTONDBLCLK => {
            buttons.set(hit, hit);
            return LRESULT(0);
        }
        WM_NCLBUTTONUP => {
            if buttons.down.get() == hit {
                buttons.press(hit);
            }
            buttons.set(hit, 0);
            return LRESULT(0);
        }
        WM_ERASEBKGND => return LRESULT(1),
        WM_PAINT => {
            // SAFETY: a plain call.
            let _ = unsafe { ValidateRect(Some(over), None) };
            return LRESULT(0);
        }
        _ => {}
    }
    // SAFETY: called from a subclass, with what it got.
    unsafe { DefSubclassProc(over, message, w, l) }
}
