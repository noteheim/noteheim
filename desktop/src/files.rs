//! Files of notes: their names, decrypting them, and which ones may be opened.

use crate::Result;
use aes_gcm::{aead::Aead, Aes256Gcm, KeyInit, Nonce};
use std::{
    fs::File,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::LazyLock,
};

/// The name comes from the server, so it must not be able to choose a folder.
pub fn safe_name(name: &str) -> String {
    let clean: String = name
        .chars()
        .map(|c| if c.is_control() || r#"/\:*?"<>|"#.contains(c) { '_' } else { c })
        .collect();
    let clean = clean.trim_matches(['.', ' ']).to_string();
    if clean.is_empty() { "file".into() } else { clean }
}

/// "photo.jpg", then "photo (1).jpg", and so on.
pub fn free_path(dir: &Path, name: &str) -> PathBuf {
    let name = safe_name(name);
    let (stem, ext) = match name.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s.to_string(), format!(".{e}")),
        _ => (name.clone(), String::new()),
    };
    (0..)
        .map(|i| dir.join(if i == 0 { name.clone() } else { format!("{stem} ({i}){ext}") }))
        .find(|p| !p.exists())
        .expect("endless iterator")
}

const FRAME: u64 = 64 * 1024;
const SEALED_FRAME: u64 = FRAME + 16;

/// A file on the server and what is needed to decrypt it. The format is described in web/src/lib/crypto.ts.
#[derive(serde::Deserialize)]
pub struct Source {
    pub url: String,
    pub key: String,
    pub size: u64,
    #[cfg_attr(target_os = "linux", allow(dead_code))]
    pub mime: String,
    pub name: String,
}

/// Keeps connections open, so that a player that skips around doesn't start with a new one every time.
static AGENT: LazyLock<ureq::Agent> = LazyLock::new(ureq::Agent::new);

impl Source {
    /// Writes the part from `start` to `end`. Fails if anything was changed or is missing.
    pub fn read(&self, start: u64, end: u64, out: &mut impl Write) -> Result<()> {
        if !self.url.starts_with("https://") && !self.url.starts_with("http://") {
            return Err("Unsupported address".into());
        }
        let end = end.min(self.size);
        if start >= end {
            return Ok(());
        }
        let first = start / FRAME;
        let sealed_size = self.size + self.size.div_ceil(FRAME) * 16;
        let last_byte = (end.div_ceil(FRAME) * SEALED_FRAME).min(sealed_size) - 1;
        let range = format!("bytes={}-{last_byte}", first * SEALED_FRAME);
        let body = AGENT.get(&self.url).set("Range", &range).call().map_err(|e| e.to_string())?.into_reader();
        self.decrypt(body, start, end, out)
    }

    /// `sealed` begins with the frame that contains `start`.
    fn decrypt(&self, mut sealed: impl Read, start: u64, end: u64, out: &mut impl Write) -> Result<()> {
        let cipher = Aes256Gcm::new(&key_from_hex(&self.key).ok_or("Invalid key")?.into());
        let mut frame = Vec::with_capacity(SEALED_FRAME as usize);
        for i in start / FRAME..end.div_ceil(FRAME) {
            let at = i * FRAME;
            let len = FRAME.min(self.size - at);
            frame.clear();
            sealed.by_ref().take(len + 16).read_to_end(&mut frame).map_err(|e| e.to_string())?;
            let mut nonce = [0; 12];
            nonce[8..].copy_from_slice(&u32::try_from(i).map_err(|e| e.to_string())?.to_be_bytes());
            let plain = cipher.decrypt(&Nonce::from(nonce), &frame[..]).map_err(|_| "The file is damaged")?;
            if plain.len() as u64 != len {
                return Err("The file is not complete".into());
            }
            let part = start.saturating_sub(at) as usize..(end - at).min(len) as usize;
            out.write_all(&plain[part]).map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    pub fn download(&self, dir: &Path) -> Result<PathBuf> {
        write_new(dir, &self.name, |file| self.read(0, self.size, file))
    }
}

/// Leaves nothing behind when it fails.
pub fn write_new(dir: &Path, name: &str, write: impl FnOnce(&mut File) -> Result<()>) -> Result<PathBuf> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let path = free_path(dir, name);
    let mut file = File::create(&path).map_err(|e| e.to_string())?;
    if let Err(e) = write(&mut file) {
        let _ = std::fs::remove_file(&path);
        return Err(e);
    }
    Ok(path)
}

fn key_from_hex(s: &str) -> Option<[u8; 32]> {
    let mut key = [0; 32];
    if s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    for (i, b) in key.iter_mut().enumerate() {
        *b = u8::from_str_radix(&s[2 * i..2 * i + 2], 16).ok()?;
    }
    Some(key)
}

/// The system decides by the extension what to do with a file, and some start a program: Windows runs a .js, whose type
/// is text/javascript. The type comes from whoever made the note, so it doesn't count here.
pub fn opens_safely(name: &str) -> bool {
    const SAFE: &[&str] = &[
        "pdf", "txt", "md", "log", "csv", "json", "xml", "html", "htm", "svg", "png", "jpg", "jpeg", "gif", "webp", "avif", "heic", "bmp",
        "tif", "tiff", "mp4", "m4v", "mov", "webm", "mkv", "avi", "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac",
    ];
    safe_name(name).rsplit_once('.').is_some_and(|(_, e)| SAFE.contains(&e.to_ascii_lowercase().as_str()))
}

/// The first and last byte a player asks for with "bytes=0-" or "bytes=0-1", at most 4 MiB. It asks again for the rest.
#[cfg(not(target_os = "linux"))]
pub fn range(header: Option<&str>, size: u64) -> Option<(u64, u64)> {
    let (from, to) = header.unwrap_or("bytes=0-").strip_prefix("bytes=")?.split_once('-')?;
    let (from, to) = match (from, to) {
        ("", n) => (size.checked_sub(n.parse().ok()?)?, size),
        (n, "") => (n.parse().ok()?, size),
        (a, b) => (a.parse().ok()?, b.parse::<u64>().ok()?.checked_add(1)?.min(size)),
    };
    (from < to).then(|| (from, to.min(from + 4 * 1024 * 1024) - 1))
}

/// Links that may be opened in another program.
pub fn known_link(url: &str) -> bool {
    ["https://", "http://", "mailto:"].iter().any(|known| url.starts_with(known))
}

/// Compresses a picture to WebP where the webview can't. `pixels` are RGBA.
pub fn to_webp(pixels: &[u8], width: u32, height: u32, quality: u32) -> Result<Vec<u8>> {
    // The encoder reads as many pixels as the size says. WebP has at most 16383 on a side.
    if ![width, height].iter().all(|n| (1..=16_383).contains(n)) || pixels.len() != width as usize * height as usize * 4 {
        return Err("Not a picture".into());
    }
    let webp = webp::Encoder::from_rgba(pixels, width, height).encode_simple(false, quality.min(100) as f32);
    webp.map(|w| w.to_vec()).map_err(|e| format!("{e:?}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_from_the_server_stay_in_the_folder() {
        assert_eq!(safe_name("../../.zshrc"), "_.._.zshrc");
        assert_eq!(safe_name(r"C:\x.exe"), "C__x.exe");
        assert_eq!(safe_name(".."), "file");
        assert_eq!(safe_name("Faktúra 1.pdf"), "Faktúra 1.pdf");
        assert!(free_path(Path::new("/nowhere"), "a/b").starts_with("/nowhere"));
    }

    #[test]
    fn programs_are_not_opened() {
        for ok in ["a.pdf", "Photo.JPG", "a.b.txt"] {
            assert!(opens_safely(ok), "{ok}");
        }
        for bad in ["a.js", "a.txt.exe", "a.exe. ", "a.command", "a.desktop", "a.lnk", "a.pdf:x.exe", "pdf", "", ".."] {
            assert!(!opens_safely(bad), "{bad}");
        }
    }

    #[test]
    fn pictures_become_webp_and_stay_transparent() {
        let pixels: Vec<u8> = (0..64 * 32).flat_map(|i| if i % 64 < 32 { [200, 30, 30, 255] } else { [0, 0, 0, 0] }).collect();
        let webp = to_webp(&pixels, 64, 32, 80).unwrap();
        assert_eq!((&webp[..4], &webp[8..12]), (&b"RIFF"[..], &b"WEBP"[..]));
        let back = webp::Decoder::new(&webp).decode().unwrap();
        assert_eq!((back.width(), back.height(), back.is_alpha()), (64, 32, true));
        assert!(back[0] > 170 && back[3] == 255 && back[63 * 4 + 3] == 0);
        for (width, height) in [(65, 32), (0, 0), (u32::MAX, u32::MAX)] {
            assert!(to_webp(&pixels, width, height, 80).is_err());
        }
        assert!(to_webp(&[], 0, 0, 80).is_err());
    }

    /// The same file is in web/tests/crypto.spec.ts.
    #[test]
    fn files_are_decrypted_from_any_point() {
        use sha2::{Digest, Sha256};
        let plain: Vec<u8> = (0..150_000u32).map(|i| (i % 251) as u8).collect();
        let cipher = Aes256Gcm::new(&[7; 32].into());
        let mut sealed = Vec::new();
        for (i, frame) in plain.chunks(FRAME as usize).enumerate() {
            let mut nonce = [0; 12];
            nonce[11] = i as u8;
            sealed.extend(cipher.encrypt(&Nonce::from(nonce), frame).unwrap());
        }
        let hash: String = Sha256::digest(&sealed).iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hash, "c74b51dc2e9c9501456dd003770d8dab3b8945c4c5717e387ad673d4b1b2ae53");

        let file = |size| Source { url: String::new(), key: "07".repeat(32), size, mime: String::new(), name: String::new() };
        let read = |size, sealed: &[u8], from: u64, to: u64| {
            let mut out = Vec::new();
            file(size).decrypt(&sealed[(from / FRAME * SEALED_FRAME) as usize..], from, to, &mut out).map(|()| out)
        };
        for (from, to) in [(0, 150_000), (0, 2), (65_535, 65_537), (65_536, 131_072), (149_999, 150_000)] {
            assert_eq!(read(150_000, &sealed, from, to).unwrap(), plain[from as usize..to as usize], "{from}-{to}");
        }
        assert!(read(150_000, &sealed[..131_104], 0, 150_000).is_err()); // the last piece is missing
        assert!(read(140_000, &sealed, 0, 140_000).is_err());
        assert!(read(150_000, &sealed[SEALED_FRAME as usize..], 0, 10).is_err()); // pieces in another order
    }

    #[test]
    #[cfg(not(target_os = "linux"))]
    fn ranges() {
        assert_eq!(range(None, 10), Some((0, 9)));
        assert_eq!(range(Some("bytes=0-1"), 10), Some((0, 1)));
        assert_eq!(range(Some("bytes=4-99"), 10), Some((4, 9)));
        assert_eq!(range(Some("bytes=-3"), 10), Some((7, 9)));
        assert_eq!(range(Some("bytes=5-"), 1 << 30), Some((5, 4 * 1024 * 1024 + 4)));
        for bad in ["bytes=10-", "bytes=5-4", "bytes=x-", "bytes=0-18446744073709551615", "items=0-1"] {
            assert_eq!(range(Some(bad), 10), None, "{bad}");
        }
    }
}
