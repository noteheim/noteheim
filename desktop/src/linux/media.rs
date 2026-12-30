//! Videos and sounds. WebKitGTK plays them only from the network, and nothing but short ones from memory, so a small server
//! that only this computer reaches gives them to it. GStreamer compresses videos, and reads those that a web view can't.

use super::{cache_dir, text};
use crate::{
    files::{range, to_webp, Source},
    Result,
};
use base64::Engine;
use gst::prelude::*;
use serde_json::{json, Value};
use std::{
    fs::{File, OpenOptions},
    io::{BufRead, BufReader, Read, Seek, SeekFrom, Write},
    net::{Ipv4Addr, TcpListener, TcpStream},
    path::PathBuf,
    time::{Duration, Instant},
};

/// Files that the page has handed over in pieces. They are deleted when it's done with them, and when the app starts.
pub fn held_dir() -> PathBuf {
    cache_dir().join("held")
}

/// The page only chooses the id, never a path.
fn held(id: &str) -> Result<PathBuf> {
    Ok(held_dir().join(uuid::Uuid::parse_str(id).map_err(text)?.to_string()))
}

pub fn hold(id: &str, offset: u64, piece: &[u8]) -> Result<()> {
    std::fs::create_dir_all(held_dir()).map_err(text)?;
    let mut file = OpenOptions::new().create(true).truncate(offset == 0).write(true).open(held(id)?).map_err(text)?;
    file.seek(SeekFrom::Start(offset)).map_err(text)?;
    file.write_all(piece).map_err(text)
}

/// Also stops [`convert`], which looks whether its file is still there.
pub fn release(id: &str) -> Result<()> {
    std::fs::remove_file(held(id)?).map_err(text)
}

/* ---------- The server ---------- */

/// Returns the address that everything begins with. It has the key, because every program on this computer can ask.
pub fn listen(key: &str) -> Result<String> {
    let server = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).map_err(text)?;
    let port = server.local_addr().map_err(text)?.port();
    let start = format!("/{key}/");
    std::thread::spawn(move || {
        for connection in server.incoming().flatten() {
            let start = start.clone();
            // A player that has enough closes the connection, and that ends its thread.
            std::thread::spawn(move || give(connection, &start));
        }
    });
    Ok(format!("http://127.0.0.1:{port}/{key}/"))
}

/// One answer for each connection. The address ends with a [`Source`] as JSON, whose url is "held:" and an id for a held file.
fn give(mut connection: TcpStream, start: &str) -> Option<()> {
    let mut lines = BufReader::new(connection.try_clone().ok()?).take(64 * 1024).lines();
    let first = lines.next()?.ok()?;
    let (mut asked, mut fetched) = (None, false);
    for line in lines {
        let line = line.ok()?;
        match line.split_once(':') {
            Some((name, value)) if name.eq_ignore_ascii_case("range") => asked = Some(value.trim().to_string()),
            Some((name, _)) if name.eq_ignore_ascii_case("origin") => fetched = true, // a script does that, a player doesn't
            None if line.is_empty() => break,
            _ => {}
        }
    }
    let (method, path) = first.split_once(' ')?;
    let source = path.split(' ').next()?.strip_prefix(start).and_then(|json| {
        let json = percent_encoding::percent_decode_str(json).decode_utf8().ok()?;
        serde_json::from_str::<Source>(&json).ok()
    });
    let known = |mime: &str| (mime.starts_with("video/") || mime.starts_with("audio/")) && !mime.contains(char::is_control);
    let Some(source) = source.filter(|s| known(&s.mime) && (method == "GET" || method == "HEAD")) else {
        return connection.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").ok();
    };
    let Some((from, to)) = range(asked.as_deref(), source.size, u64::MAX) else {
        return connection.write_all(b"HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").ok();
    };
    let (mime, size, length) = (&source.mime, source.size, to + 1 - from);
    let status = if asked.is_some() { format!("206 Partial Content\r\nContent-Range: bytes {from}-{to}/{size}") } else { "200 OK".into() };
    // Nothing is sent before the first piece is there, so that a player sees an error and not an empty video.
    let mut out = Answer {
        head: format!("HTTP/1.1 {status}\r\nContent-Type: {mime}\r\nContent-Length: {length}\r\nAccept-Ranges: bytes\r\nAccess-Control-Allow-Origin: tauri://localhost\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"),
        connection,
        pace: (!fetched).then(|| (Instant::now(), 0)),
    };
    if method == "HEAD" {
        return out.write(b"").map(|_| ()).ok();
    }
    let sent = match source.url.strip_prefix("held:") {
        Some(id) => held(id).and_then(|path| {
            let mut file = File::open(path).map_err(text)?;
            file.seek(SeekFrom::Start(from)).map_err(text)?;
            std::io::copy(&mut file.take(length), &mut out).map(|_| ()).map_err(text)
        }),
        None => source.read(from, to + 1, &mut out),
    };
    if sent.is_err() && !out.head.is_empty() {
        out.connection.write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").ok()?;
    }
    Some(())
}

/// How many bytes a player gets in a second. WebKitGTK stops the connection when it has 2 MB, and asks again for the rest.
/// When everything has arrived before it could do that, it loses the rest and takes that place for the end of the video.
// ponytail: a video with more than 100 Mbit/s waits now and then. Feed it by what it has played if somebody has such ones.
const PACE: u64 = 13_000_000;

/// Writes the head in front of the first piece, and doesn't write faster than [`PACE`] when it has a beginning.
struct Answer {
    head: String,
    connection: TcpStream,
    pace: Option<(Instant, u64)>,
}

impl Write for Answer {
    fn write(&mut self, piece: &[u8]) -> std::io::Result<usize> {
        if !self.head.is_empty() {
            self.connection.write_all(std::mem::take(&mut self.head).as_bytes())?;
        }
        let written = self.connection.write(&piece[..piece.len().min(64 * 1024)])?;
        if let Some((start, sent)) = &mut self.pace {
            *sent += written as u64;
            std::thread::sleep(Duration::from_micros(*sent * 1_000_000 / PACE).saturating_sub(start.elapsed()));
        }
        Ok(written)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.connection.flush()
    }
}

/* ---------- Converting ---------- */

/// Stops when it goes out of scope, because GStreamer keeps its threads otherwise.
struct Pipeline(gst::Pipeline);

impl Drop for Pipeline {
    fn drop(&mut self) {
        let _ = self.0.set_state(gst::State::Null);
    }
}

/// In a description. It has to be there from the start, because decodebin3 begins to read as soon as it's linked.
fn quoted(path: &std::path::Path) -> String {
    format!("\"{}\"", path.to_string_lossy().replace('\\', "\\\\").replace('"', "\\\""))
}

impl Pipeline {
    fn new(description: &str) -> Result<Self> {
        gst::init().map_err(text)?;
        let pipeline = gst::parse::launch(description).map_err(text)?;
        Ok(Self(pipeline.downcast().map_err(|_| "Not a pipeline")?))
    }

    /// Whether it has come to one of the messages. Waits for a fifth of a second.
    fn reached(&self, kind: gst::MessageType) -> Result<bool> {
        let bus = self.0.bus().ok_or("There is no bus")?;
        match bus.timed_pop_filtered(gst::ClockTime::from_mseconds(200), &[kind, gst::MessageType::Error]) {
            Some(message) => match message.view() {
                gst::MessageView::Error(e) => Err(e.error().to_string()),
                _ => Ok(true),
            },
            None => Ok(false),
        }
    }
}

/// What writes H.264 and AAC here. It depends on what the system has installed.
fn encoders(bitrate: u32) -> Result<(String, String)> {
    gst::init().map_err(text)?;
    let there = |name: &&str| gst::ElementFactory::find(name).is_some();
    let picture = match ["x264enc", "openh264enc"].into_iter().find(there) {
        Some("x264enc") => format!("x264enc bitrate={} speed-preset=faster key-int-max=150", bitrate / 1000),
        Some(_) => format!("openh264enc bitrate={bitrate} rate-control=bitrate gop-size=150 complexity=high scene-change-detection=true"),
        None => return Err("H.264 can't be written here".into()),
    };
    let sound = ["avenc_aac", "fdkaacenc", "voaacenc"].into_iter().find(there).ok_or("AAC can't be written here")?;
    Ok((picture, format!("{sound} bitrate=96000")))
}

/// How big and long a video is, whether it has a sound, and a picture from its start.
pub fn look(id: &str) -> Result<Value> {
    encoders(0)?; // otherwise there is no use in it
    let pipeline = Pipeline::new(&format!(
        "filesrc location={} ! decodebin3 name=all ! videoconvertscale ! video/x-raw,format=RGBA,pixel-aspect-ratio=1/1 ! fakesink name=out sync=false",
        quoted(&held(id)?)
    ))?;
    pipeline.0.set_state(gst::State::Paused).map_err(text)?;
    let mut tries = 0;
    while !pipeline.reached(gst::MessageType::AsyncDone)? {
        tries += 1;
        if tries > 40 {
            return Err("Not a video".into());
        }
    }
    let sample = pipeline.0.by_name("out").and_then(|out| out.property::<Option<gst::Sample>>("last-sample")).ok_or("There is no picture")?;
    let caps = sample.caps().and_then(|c| c.structure(0)).ok_or("There is no picture")?;
    let side = |name| caps.get::<i32>(name).map_err(text);
    let (width, height) = (side("width")?, side("height")?);
    let duration = pipeline.0.query_duration::<gst::ClockTime>().ok_or("It has no length")?;
    let pixels = sample.buffer().and_then(|b| b.map_readable().ok()).ok_or("There is no picture")?;
    let picture = to_webp(&pixels, width as u32, height as u32, 80)?;
    let sound = pipeline.0.by_name("all").is_some_and(|all| all.src_pads().iter().any(|pad| pad.name().starts_with("audio")));
    Ok(json!({
        "width": width,
        "height": height,
        "duration": duration.mseconds() as f64 / 1000.0,
        "silent": !sound,
        "picture": format!("data:image/webp;base64,{}", base64::engine::general_purpose::STANDARD.encode(picture)),
    }))
}

#[derive(serde::Deserialize)]
pub struct Wish {
    pub id: String,
    /// The id of the new file.
    to: String,
    width: u32,
    height: u32,
    /// Bits per second.
    bitrate: u32,
    silent: bool,
}

/// Writes the video as an MP4 and returns its size.
pub fn convert(wish: Wish, progress: impl Fn(f64)) -> Result<u64> {
    let (picture, sound) = encoders(wish.bitrate)?;
    // The sound may run ahead as far as it likes. The encoder looks at seconds of pictures before it writes the first one, and
    // until then nothing is taken from here, so a full queue would stop the pictures too.
    let sound = match wish.silent {
        true => String::new(),
        false => format!("all. ! queue max-size-time=0 max-size-bytes=0 max-size-buffers=0 ! audioconvert ! audioresample ! audio/x-raw,channels=[1,2],rate=[8000,48000] ! {sound} ! aacparse ! mux."),
    };
    let (from, to) = (held(&wish.id)?, held(&wish.to)?);
    let pipeline = Pipeline::new(&format!(
        "filesrc location={} ! decodebin3 name=all mp4mux name=mux faststart=true ! filesink location={} \
         all. ! queue ! videorate name=rate drop-only=true max-rate=30 ! videoflip video-direction=auto ! videoconvertscale add-borders=false ! video/x-raw,format=I420,width={},height={},pixel-aspect-ratio=1/1 \
         ! {picture} ! h264parse ! mux. {sound}",
        quoted(&from), quoted(&to), wish.width, wish.height
    ))?;
    let rate = pipeline.0.by_name("rate").ok_or("There is no rate")?;
    // Every second one of 60, and not three of five from 50.
    rate.static_pad("sink").ok_or("There is no rate")?.add_probe(gst::PadProbeType::EVENT_DOWNSTREAM, |pad, info| {
        if let Some(gst::EventView::Caps(caps)) = info.event().map(|e| e.view()) {
            let had = caps.caps().structure(0).and_then(|s| s.get::<gst::Fraction>("framerate").ok()).map_or(0.0, |f| f.numer() as f64 / f.denom() as f64);
            if let Some(rate) = pad.parent_element().filter(|_| had > 30.5) {
                rate.set_property("max-rate", (had / (had / 30.5).ceil()).round() as i32);
            }
        }
        gst::PadProbeReturn::Ok
    });
    // A phone writes where it was, and which side is up. The picture is turned already.
    for pad in pipeline.0.by_name("mux").iter().flat_map(|mux| mux.sink_pads()) {
        pad.add_probe(gst::PadProbeType::EVENT_DOWNSTREAM, |_, info| match info.event().map(|e| e.type_()) {
            Some(gst::EventType::Tag) => gst::PadProbeReturn::Drop,
            _ => gst::PadProbeReturn::Ok,
        });
    }
    let done = (|| -> Result<()> {
        pipeline.0.set_state(gst::State::Playing).map_err(text)?;
        let (mut last, mut moved) = (0, Instant::now());
        while !pipeline.reached(gst::MessageType::Eos)? {
            if !from.exists() {
                return Err("It was stopped".into());
            }
            let position = pipeline.0.query_position::<gst::ClockTime>().unwrap_or_default().mseconds();
            if position != last {
                (last, moved) = (position, Instant::now());
            } else if moved.elapsed().as_secs() > 20 {
                return Err("It doesn't go on".into());
            }
            let whole = pipeline.0.query_duration::<gst::ClockTime>().map_or(u64::MAX, |d| d.mseconds().max(1));
            progress(position as f64 / whole as f64);
        }
        Ok(())
    })();
    drop(pipeline);
    if done.is_err() {
        let _ = std::fs::remove_file(&to);
    }
    done?;
    Ok(std::fs::metadata(&to).map_err(text)?.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Not among the files of the real app.
    fn apart() {
        static ONCE: std::sync::Once = std::sync::Once::new();
        ONCE.call_once(|| std::env::set_var("XDG_CACHE_HOME", std::env::temp_dir().join(format!("noteheim-{}", uuid::Uuid::new_v4()))));
    }

    #[test]
    fn only_the_page_gets_a_file_and_any_part_of_it() {
        apart();
        let id = uuid::Uuid::new_v4().to_string();
        hold(&id, 0, b"0123").unwrap();
        hold(&id, 4, b"456789").unwrap();
        assert!(hold("../x", 0, b"").is_err());
        let base = listen("secret").unwrap();
        let address = |base: &str, url: &str, mime: &str| {
            let source = json!({ "url": url, "key": "", "size": 10, "mime": mime, "name": "" }).to_string();
            base.to_string() + &percent_encoding::utf8_percent_encode(&source, percent_encoding::NON_ALPHANUMERIC).to_string()
        };
        let get = |url: &str, range: Option<&str>| {
            let request = ureq::get(url);
            let answer = match range { Some(r) => request.set("Range", r), None => request }.call();
            match answer {
                Ok(r) => (r.status(), r.header("Content-Range").unwrap_or_default().to_string(), r.into_string().unwrap()),
                Err(ureq::Error::Status(status, _)) => (status, String::new(), String::new()),
                Err(e) => panic!("{e}"),
            }
        };
        let file = address(&base, &format!("held:{id}"), "video/mp4");
        assert_eq!(get(&file, None), (200, "".into(), "0123456789".into()));
        assert_eq!(get(&file, Some("bytes=2-4")), (206, "bytes 2-4/10".into(), "234".into()));
        assert_eq!(get(&file, Some("bytes=8-")), (206, "bytes 8-9/10".into(), "89".into()));
        assert_eq!(get(&file, Some("bytes=10-")).0, 416);
        // A player loses the rest when it comes too fast.
        let long = uuid::Uuid::new_v4().to_string();
        hold(&long, 0, &vec![b'x'; PACE as usize / 10]).unwrap();
        let start = Instant::now();
        assert_eq!(get(&address(&base, &format!("held:{long}"), "video/mp4").replace("size%22%3A10", &format!("size%22%3A{}", PACE / 10)), None).0, 200);
        assert!(start.elapsed() >= Duration::from_millis(95));
        release(&long).unwrap();
        assert_eq!(get(&file.replace("secret", "wrong"), None).0, 404);
        assert_eq!(get(&address(&base, &format!("held:{id}"), "text/html"), None).0, 404);
        assert_eq!(get(&address(&base, "held:../../etc/passwd", "video/mp4"), None).0, 502);
        assert_eq!(get(&address(&base, "file:///etc/passwd", "video/mp4"), None).0, 502);
        release(&id).unwrap();
        assert_eq!(get(&file, None).0, 502);
        let _ = std::fs::remove_dir(held_dir()); // unless the other test needs it
    }

    #[test]
    fn a_turned_video_with_a_title_becomes_a_small_one_without() {
        if encoders(0).is_err() {
            return;
        }
        apart();
        let ids = [(); 2].map(|_| uuid::Uuid::new_v4().to_string());
        std::fs::create_dir_all(held_dir()).unwrap();
        let from = Pipeline::new(&format!(
            "videotestsrc num-buffers=100 ! video/x-raw,width=320,height=180,framerate=50/1 ! x264enc speed-preset=ultrafast \
             ! taginject tags=\"title=Secret,image-orientation=rotate-90\" ! h264parse ! mp4mux ! filesink location={}",
            quoted(&held(&ids[0]).unwrap())
        ));
        let Ok(from) = from else { return };
        from.0.set_state(gst::State::Playing).unwrap();
        while !from.reached(gst::MessageType::Eos).unwrap() {}
        drop(from);
        assert!(std::fs::read(held(&ids[0]).unwrap()).unwrap().windows(6).any(|w| w == b"Secret"));
        let wish = Wish { id: ids[0].clone(), to: ids[1].clone(), width: 90, height: 160, bitrate: 200_000, silent: true };
        let parts = std::cell::RefCell::new(vec![]);
        convert(wish, |part| parts.borrow_mut().push(part)).unwrap();
        assert!(parts.borrow().iter().all(|part| (0.0..=1.0).contains(part)));
        let seen = look(&ids[1]).unwrap();
        assert_eq!((&seen["width"], &seen["height"], &seen["silent"]), (&json!(90), &json!(160), &json!(true)));
        assert!((seen["duration"].as_f64().unwrap() - 2.0).abs() < 0.1);
        assert!(!std::fs::read(held(&ids[1]).unwrap()).unwrap().windows(6).any(|w| w == b"Secret"));
        ids.iter().for_each(|id| release(id).unwrap());
        let _ = std::fs::remove_dir(held_dir());
    }
}
