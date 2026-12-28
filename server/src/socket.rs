//! WebSockets, only the part that is needed: short messages from the others, long ones from us. Libraries keep a buffer
//! as large as the longest message for every connection. This one keeps nothing while a connection is quiet.
use crate::{auth, Error, Result, IDLE};
use axum::{
    body::{Body, Bytes},
    extract::Request,
    http::{header, HeaderValue, StatusCode},
    response::Response,
};
use base64ct::{Base64, Encoding};
use hyper_util::rt::TokioIo;
use ring::digest::{digest, SHA1_FOR_LEGACY_USE_ONLY};
use serde_json::Value;
use std::{future::Future, sync::Arc};
use tokio::{
    io::AsyncWriteExt,
    net::TcpStream,
    sync::mpsc::Receiver,
    time::{sleep_until, timeout, Instant},
};

/// Of a message to us. The longest one has a position in it, see [`crate::links::POSITION`].
const LONGEST: usize = 1300;
/// Room for the header of a frame, which needs the length of what comes after it.
const ROOM: usize = 10;
const TEXT: u8 = 1;
const CLOSE: u8 = 8;
const PING: u8 = 9;
const PONG: u8 = 10;

/// For whoever is connected.
pub enum Event {
    /// A whole frame, the same for everybody.
    Text(Bytes),
    /// New notes of the account, which every socket reads from the database when it's ready for them. The one that has
    /// sent them (`from`) only gets the new cursor.
    Notes { before: i64, last: i64, from: Option<Arc<str>> },
    Close(u16, &'static str),
}

/// Why a connection ends, for the other side.
pub struct End(pub u16, pub String);

pub const UNEXPECTED: End = End(1008, String::new());

impl From<Error> for End {
    fn from(Error(status, message): Error) -> Self {
        Self(4000 + status.as_u16(), message)
    }
}

pub enum Next {
    Said(String),
    Event(Event),
}

/// Starts a frame. Its text is written behind this, and [`finish`] fills in the rest.
pub fn start() -> Vec<u8> {
    vec![0; ROOM]
}

fn finish_as(kind: u8, mut b: Vec<u8>) -> Bytes {
    let len = b.len() - ROOM;
    let at = match len {
        0..=125 => {
            b[9] = len as u8;
            8
        }
        126..=0xffff => {
            b[7] = 126;
            b[8..ROOM].copy_from_slice(&(len as u16).to_be_bytes());
            6
        }
        _ => {
            b[1] = 127;
            b[2..ROOM].copy_from_slice(&(len as u64).to_be_bytes());
            0
        }
    };
    b[at] = 0x80 | kind;
    Bytes::from(b).slice(at..)
}

pub fn finish(b: Vec<u8>) -> Bytes {
    finish_as(TEXT, b)
}

pub fn text(message: &Value) -> Bytes {
    let mut b = start();
    let _ = serde_json::to_writer(&mut b, message); // memory is always written
    finish(b)
}

/// Takes one frame if all of it is here. An error if it's nothing that our apps and browsers would send.
fn take(buf: &mut Vec<u8>) -> std::result::Result<Option<(u8, Vec<u8>)>, End> {
    let [first, second, ..] = buf[..] else { return Ok(None) };
    let (len, at) = match second & 0x7f {
        126 if buf.len() < 4 => return Ok(None),
        126 => (u16::from_be_bytes([buf[2], buf[3]]) as usize, 4),
        127 => return Err(UNEXPECTED),
        n => (n as usize, 2),
    };
    // In one piece, masked and short.
    if first & 0xf0 != 0x80 || second & 0x80 == 0 || len > LONGEST {
        return Err(UNEXPECTED);
    }
    let Some(masked) = buf.get(at..at + 4 + len) else { return Ok(None) };
    let (mask, data) = masked.split_at(4);
    let data = data.iter().zip(mask.iter().cycle()).map(|(b, m)| b ^ m).collect();
    if buf.len() == at + 4 + len {
        *buf = Vec::new(); // gives the memory back
    } else {
        buf.drain(..at + 4 + len);
    }
    Ok(Some((first & 0x0f, data)))
}

pub struct Socket {
    tcp: TcpStream,
    /// What has arrived of the next frame.
    buf: Vec<u8>,
    /// Browsers and apps say something every minute. Without that, a connection that was lost would stay forever.
    heard: Instant,
}

impl Socket {
    /// What comes next, from the other side or from us.
    pub async fn next(&mut self, events: &mut Receiver<Event>) -> std::result::Result<Next, End> {
        loop {
            if let Some((kind, data)) = take(&mut self.buf)? {
                self.heard = Instant::now();
                match kind {
                    TEXT if data == b"ping" => self.send(&finish([start(), b"pong".to_vec()].concat())).await?,
                    TEXT => return String::from_utf8(data).map(Next::Said).map_err(|_| UNEXPECTED),
                    PING => self.send(&finish_as(PONG, [start(), data].concat())).await?,
                    PONG => {}
                    CLOSE => return Err(End(1000, String::new())),
                    _ => return Err(UNEXPECTED),
                }
                continue;
            }
            tokio::select! {
                e = events.recv() => return match e {
                    Some(Event::Close(code, reason)) => Err(End(code, reason.into())),
                    Some(e) => Ok(Next::Event(e)),
                    None => Err(End(1013, "Too slow".into())),
                },
                _ = self.tcp.readable() => match self.tcp.try_read_buf(&mut self.buf) {
                    Ok(0) => return Err(End(1000, String::new())),
                    Err(e) if e.kind() != std::io::ErrorKind::WouldBlock => return Err(End(1000, String::new())),
                    _ => {}
                },
                _ = sleep_until(self.heard + IDLE) => return Err(End(1001, String::new())),
            }
        }
    }

    pub async fn send(&mut self, frame: &[u8]) -> std::result::Result<(), End> {
        match timeout(IDLE, self.tcp.write_all(frame)).await {
            Ok(Ok(())) => Ok(()),
            _ => Err(End(1001, String::new())),
        }
    }

    pub async fn close(mut self, End(code, reason): End) {
        let mut b = start();
        b.extend(code.to_be_bytes());
        b.extend(reason.bytes().filter(u8::is_ascii).take(100)); // there is room for 123
        if self.send(&finish_as(CLOSE, b)).await.is_ok() {
            crate::hang_up(self.tcp).await;
        }
    }
}

/// Answers a request for a WebSocket and goes on with `f` once it's open.
pub fn open<F: Future<Output = ()> + Send + 'static>(mut req: Request, f: impl FnOnce(Socket) -> F + Send + 'static) -> Result<Response> {
    let is = |name, value: &str| req.headers().get(name).is_some_and(|v| v.as_bytes().eq_ignore_ascii_case(value.as_bytes()));
    let key = req.headers().get(header::SEC_WEBSOCKET_KEY);
    let Some(key) = key.filter(|_| is(header::UPGRADE, "websocket") && is(header::SEC_WEBSOCKET_VERSION, "13")) else {
        return Err(Error(StatusCode::UPGRADE_REQUIRED, "This address is for WebSockets".into()));
    };
    let accept = digest(&SHA1_FOR_LEGACY_USE_ONLY, &[key.as_bytes(), b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"].concat());
    let mut res = Response::new(Body::empty());
    *res.status_mut() = StatusCode::SWITCHING_PROTOCOLS;
    let h = res.headers_mut();
    h.insert(header::CONNECTION, HeaderValue::from_static("upgrade"));
    h.insert(header::UPGRADE, HeaderValue::from_static("websocket"));
    if let Ok(v) = Base64::encode_string(accept.as_ref()).parse() {
        h.insert(header::SEC_WEBSOCKET_ACCEPT, v);
    }
    if auth::protocol(req.headers()).is_some() {
        h.insert(header::SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("noteheim"));
    }
    let upgrade = hyper::upgrade::on(&mut req);
    tokio::spawn(async move {
        let Ok(io) = upgrade.await else { return };
        if let Ok(parts) = io.downcast::<TokioIo<TcpStream>>() {
            f(Socket { tcp: parts.io.into_inner(), buf: parts.read_buf.into(), heard: Instant::now() }).await;
        }
    });
    Ok(res)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// How a browser sends it.
    fn masked(head: &[u8], data: &[u8]) -> Vec<u8> {
        let mask = [1, 2, 3, 4];
        [head, &mask, &data.iter().enumerate().map(|(i, b)| b ^ mask[i % 4]).collect::<Vec<_>>()].concat()
    }

    #[test]
    fn frames_are_read_in_any_pieces() {
        let long = vec![b'x'; 300];
        let all = [masked(&[0x81, 0x84], b"ping"), masked(&[0x81, 0xfe, 1, 44], &long), masked(&[0x88, 0x80], b"")].concat();
        for size in [1, 7, 1000] {
            let (mut buf, mut got) = (vec![], vec![]);
            for piece in all.chunks(size) {
                buf.extend(piece);
                while let Some(frame) = take(&mut buf).ok().unwrap() {
                    got.push(frame);
                }
            }
            assert_eq!(got, [(TEXT, b"ping".to_vec()), (TEXT, long.clone()), (CLOSE, vec![])]);
            assert_eq!(buf.capacity(), 0);
        }
        let too_long = [&[0x81u8, 0xfe][..], &(LONGEST as u16 + 1).to_be_bytes()].concat();
        // Not masked, in pieces, compressed, and too long
        for bad in [&[0x81, 0x01][..], &[0x01, 0x81], &[0x80 | 0x40 | TEXT, 0x81], &[0x81, 0xff], &too_long] {
            assert!(take(&mut bad.to_vec()).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn frames_have_the_shortest_header() {
        for (len, header) in [(3, vec![0x81, 3]), (126, vec![0x81, 126, 0, 126]), (65536, vec![0x81, 127, 0, 0, 0, 0, 0, 1, 0, 0])] {
            let b = finish([start(), vec![b'x'; len]].concat());
            assert_eq!((&b[..header.len()], b.len()), (&header[..], header.len() + len));
        }
    }
}
