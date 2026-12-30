//! Files and pictures from the clipboard and those that are dropped. WebKitGTK doesn't give them to web pages, so the page
//! gets them from here, but only those that somebody has pasted or dropped, see `take`.

use super::{app, send, text, App};
use crate::Result;
use gtk::{gdk, gio, glib, prelude::*};
use webkit::prelude::WebViewExt;
use serde_json::{json, Value};
use std::{
    cell::{Cell, RefCell},
    collections::HashMap,
};

enum Content {
    File(gio::File),
    Bytes(glib::Bytes),
}

#[derive(Default)]
pub struct Transfer {
    /// What the page may read, by the path that it was told. Everything only once.
    offered: RefCell<HashMap<String, Content>>,
    count: Cell<u32>,
}

impl Transfer {
    pub async fn take(&self, path: &str) -> Result<glib::Bytes> {
        let content = self.offered.borrow_mut().remove(path).ok_or("This file wasn't chosen by anyone")?;
        match content {
            Content::Bytes(bytes) => Ok(bytes),
            Content::File(file) => file.load_bytes_future().await.map(|(bytes, _)| bytes).map_err(text),
        }
    }

    /// The page reads them and adds them to the note.
    fn offer(&self, contents: Vec<(String, Content)>) {
        let paths: Vec<String> = contents.into_iter().map(|(name, content)| {
            self.count.set(self.count.get() + 1);
            let path = format!("{}/{}", self.count.get(), name.replace('/', "_"));
            self.offered.borrow_mut().insert(path.clone(), content);
            path
        }).collect();
        if !paths.is_empty() {
            send("tauri://drag-drop", json!({ "paths": paths }));
        }
    }

    fn offer_files(&self, files: Vec<gio::File>) {
        let is_folder = |f: &gio::File| f.query_file_type(gio::FileQueryInfoFlags::NONE, gio::Cancellable::NONE) == gio::FileType::Directory;
        let (folders, files): (Vec<_>, Vec<_>) = files.into_iter().partition(is_folder);
        if !folders.is_empty() {
            send("say", "Folders can't be saved. Compress it into a ZIP file first.".into());
        }
        let name = |f: &gio::File| f.basename().map_or("file".into(), |n| n.to_string_lossy().into_owned());
        self.offer(files.into_iter().map(|f| (name(&f), Content::File(f))).collect());
    }
}

/// Pictures as they are, in the order of what loses the least.
const PICTURES: [(&str, &str); 5] = [("image/png", "png"), ("image/jpeg", "jpg"), ("image/webp", "webp"), ("image/gif", "gif"), ("image/avif", "avif")];

/// The clipboard and what is being dropped work the same way.
trait Source {
    fn formats(&self) -> gdk::ContentFormats;
    async fn value(&self, kind: glib::Type) -> Option<glib::Value>;
    async fn stream(&self, mimes: &[&str]) -> Option<(gio::InputStream, glib::GString)>;
}

macro_rules! source {
    ($kind:ty) => {
        impl Source for $kind {
            fn formats(&self) -> gdk::ContentFormats {
                self.formats().union_deserialize_types()
            }
            async fn value(&self, kind: glib::Type) -> Option<glib::Value> {
                self.read_value_future(kind, glib::Priority::DEFAULT).await.ok()
            }
            async fn stream(&self, mimes: &[&str]) -> Option<(gio::InputStream, glib::GString)> {
                self.read_future(mimes, glib::Priority::DEFAULT).await.ok()
            }
        }
    };
}
source!(gdk::Clipboard);
source!(gdk::Drop);

fn has_files(formats: &gdk::ContentFormats) -> bool {
    formats.contains_type(gdk::FileList::static_type())
}

/// Office apps add a picture of copied text. The text is what was meant.
fn has_picture(formats: &gdk::ContentFormats) -> bool {
    let has = |mime| formats.contain_mime_type(mime);
    let written = (has("text/plain") || has("text/plain;charset=utf-8")) && (has("text/html") || has("text/rtf"));
    formats.contains_type(gdk::Texture::static_type()) && !written
}

/// False if there is only text in it.
async fn take_in(source: &impl Source, name: &str) -> bool {
    let formats = source.formats();
    if has_files(&formats) {
        let list = source.value(gdk::FileList::static_type()).await.and_then(|v| v.get::<gdk::FileList>().ok());
        // Browsers give addresses of web pages in the same way as files.
        let files: Vec<gio::File> = list.map(|l| l.files()).unwrap_or_default().into_iter().filter(|f| !f.has_uri_scheme("http") && !f.has_uri_scheme("https")).collect();
        if !files.is_empty() {
            app().transfer.offer_files(files);
            return true;
        }
    }
    if !has_picture(&formats) {
        return false;
    }
    let there: Vec<&str> = PICTURES.iter().map(|p| p.0).filter(|mime| formats.contain_mime_type(mime)).collect();
    if !there.is_empty() {
        if let Some((stream, mime)) = source.stream(&there).await {
            let ending = PICTURES.iter().find(|p| p.0 == mime).map_or("png", |p| p.1);
            let all = gio::MemoryOutputStream::new_resizable();
            let close = gio::OutputStreamSpliceFlags::CLOSE_SOURCE | gio::OutputStreamSpliceFlags::CLOSE_TARGET;
            if all.splice_future(&stream, close, glib::Priority::DEFAULT).await.is_ok_and(|size| size > 0) {
                app().transfer.offer(vec![(format!("{name}.{ending}"), Content::Bytes(all.steal_as_bytes()))]);
                return true;
            }
        }
    }
    let texture = source.value(gdk::Texture::static_type()).await.and_then(|v| v.get::<gdk::Texture>().ok());
    if let Some(texture) = texture {
        app().transfer.offer(vec![(format!("{name}.png"), Content::Bytes(texture.save_to_png_bytes()))]);
        return true;
    }
    false
}

/// Text stays for the web view.
fn useful(formats: &gdk::ContentFormats) -> bool {
    has_files(formats) || has_picture(formats)
}

pub fn connect(app: &'static App) {
    // Both are before the web view, which would only take text.
    let target = gtk::DropTargetAsync::new(None, gdk::DragAction::COPY);
    target.set_propagation_phase(gtk::PropagationPhase::Capture);
    target.connect_accept(move |_, drop| useful(&Source::formats(drop)) && app.covered.get() == 0);
    target.connect_drag_enter(|_, _, _, _| {
        send("tauri://drag-enter", Value::Null);
        gdk::DragAction::COPY
    });
    target.connect_drag_motion(|_, _, _, _| gdk::DragAction::COPY);
    target.connect_drag_leave(|_, _| send("tauri://drag-leave", Value::Null));
    target.connect_drop(|_, drop, _, _| {
        send("tauri://drag-leave", Value::Null);
        let drop = drop.clone();
        glib::spawn_future_local(async move {
            if !take_in(&drop, "Dropped image").await {
                // A link from a browser, which looked like a file.
                if let Some(text) = drop.value(glib::Type::STRING).await.and_then(|v| v.get::<String>().ok()) {
                    send("insert", text.into());
                }
            }
            drop.finish(gdk::DragAction::COPY);
        });
        true
    });
    app.window.everything.add_controller(target);

    let keys = gtk::EventControllerKey::builder().propagation_phase(gtk::PropagationPhase::Capture).build();
    keys.connect_key_pressed(move |_, key, _, state| {
        let clipboard = app.web.clipboard();
        let paste = key.to_lower() == gdk::Key::v && state.contains(gdk::ModifierType::CONTROL_MASK);
        if !paste || app.covered.get() > 0 || !app.web.has_focus() || !useful(&Source::formats(&clipboard)) {
            return glib::Propagation::Proceed;
        }
        glib::spawn_future_local(async move {
            if !take_in(&clipboard, "Pasted image").await {
                app.web.execute_editing_command(webkit::EDITING_COMMAND_PASTE);
            }
        });
        glib::Propagation::Stop
    });
    app.window.window.add_controller(keys);
}
