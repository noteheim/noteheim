//! Black-box tests against the real binary. Every test starts its own server on its own data folder.
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    io::{BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    path::PathBuf,
    process::{Child, Command, Stdio},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    thread::{sleep, spawn},
    time::{Duration, Instant},
};

static NEXT: AtomicU64 = AtomicU64::new(1);

/// Devices send something derived from the password. To the server it is just 64 hex digits, and notes are any text.
fn auth(password: &str) -> String {
    format!("{:0<64}", password.bytes().map(|b| format!("{b:02x}")).collect::<String>())
}

fn uuid() -> String {
    format!("00000000-0000-7000-8000-{:012x}", NEXT.fetch_add(1, Ordering::Relaxed))
}

struct Server {
    child: Child,
    dir: PathBuf,
    port: u16,
    env: Vec<(&'static str, String)>,
}

impl Server {
    fn start() -> Self {
        Self::start_with(vec![])
    }
    fn start_with(env: Vec<(&'static str, String)>) -> Self {
        Self::start_in(std::env::temp_dir(), env)
    }
    fn start_in(parent: PathBuf, env: Vec<(&'static str, String)>) -> Self {
        let port = TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let dir = parent.join(format!("noteheim-test-{}-{port}", std::process::id()));
        let child = Self::spawn(&dir, port, &env);
        Self { child, dir, port, env }
    }
    /// Doesn't wait until it's listening.
    fn launch(dir: &PathBuf, port: u16, env: &[(&'static str, String)]) -> Child {
        Command::new(env!("CARGO_BIN_EXE_noteheim"))
            .envs(env.iter().cloned())
            .env("NOTEHEIM_DATA", dir)
            .env("NOTEHEIM_PORT", port.to_string())
            .stdout(Stdio::null())
            .spawn()
            .unwrap()
    }
    fn spawn(dir: &PathBuf, port: u16, env: &[(&'static str, String)]) -> Child {
        let child = Self::launch(dir, port, env);
        let t = Instant::now();
        // An answer, because a connection alone can end in the listener that has picked the port: a process that another
        // test is just starting keeps it open for a moment.
        while ureq::get(&format!("http://127.0.0.1:{port}/api/status")).call().is_err() {
            assert!(t.elapsed() < Duration::from_secs(10), "server did not start");
            sleep(Duration::from_millis(10));
        }
        child
    }
    fn crash_and_restart(&mut self) {
        self.child.kill().unwrap(); // SIGKILL
        self.child.wait().unwrap();
        self.child = Self::spawn(&self.dir, self.port, &self.env);
    }
    fn client(&self, path: &str, name: &str) -> Client {
        let base = format!("http://127.0.0.1:{}", self.port);
        let r: Value = ureq::post(&format!("{base}{path}"))
            .send_json(json!({ "name": name, "auth": auth("password1"), "device": "test", "native": true }))
            .unwrap()
            .into_json()
            .unwrap();
        Client { base, token: r["token"].as_str().unwrap().into(), media: r["media_key"].as_str().unwrap().into() }
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

#[derive(Clone)]
struct Client {
    base: String,
    token: String,
    media: String,
}

impl Client {
    fn req(&self, method: &str, path: &str) -> ureq::Request {
        ureq::request(method, &format!("{}{path}", self.base)).set("Authorization", &format!("Bearer {}", self.token))
    }
    /// Status and JSON body.
    fn call(&self, method: &str, path: &str, body: Value) -> (u16, Value) {
        let req = self.req(method, path);
        match if body.is_null() { req.call() } else { req.send_json(body) } {
            Ok(r) | Err(ureq::Error::Status(_, r)) => (r.status(), r.into_json().unwrap_or(Value::Null)),
            Err(_) => (0, Value::Null),
        }
    }
    /// The answers for these notes.
    fn put(&self, notes: Value) -> Vec<Value> {
        let (status, v) = self.call("PUT", "/api/messages", json!({ "messages": notes }));
        assert_eq!(status, 200, "{v}");
        v["messages"].as_array().unwrap().clone()
    }
    fn send(&self, body: &str) -> String {
        let id = uuid();
        assert!(self.put(json!([{ "id": id, "data": body }]))[0]["seq"].is_i64());
        id
    }
    /// The number of the last change.
    fn cursor(&self) -> i64 {
        self.call("GET", "/api/messages", Value::Null).1["cursor"].as_i64().unwrap()
    }
    fn list(&self, query: &str) -> Vec<Value> {
        let (status, v) = self.call("GET", &format!("/api/messages{query}"), Value::Null);
        assert_eq!(status, 200);
        v["messages"].as_array().unwrap().clone()
    }
    /// One of its links, with the state of the file or note.
    fn link(&self, method: &str, target: &str, which: &str, body: Value) -> (u16, Value) {
        self.call(method, &format!("/api/links/{target}/{which}"), body)
    }
    fn socket(&self, path: &str) -> Option<Socket> {
        Socket::open(&self.base, path, &format!("Authorization: Bearer {}\r\n", self.token))
    }
    fn events(&self, since: i64) -> Option<Socket> {
        self.socket(&format!("/api/events?since={since}"))
    }
    fn upload(&self, data: &[u8]) -> String {
        let id = uuid();
        self.req("PATCH", &format!("/api/files/{id}?offset=0&size={}", data.len())).send_bytes(data).unwrap();
        id
    }
}

/// A WebSocket the way browsers have it. Reading it gives the messages until it's closed.
struct Socket {
    tcp: BufReader<TcpStream>,
    head: String,
    closed: Option<(u16, String)>,
}

impl Socket {
    fn open(base: &str, path: &str, headers: &str) -> Option<Self> {
        let mut tcp = TcpStream::connect(base.strip_prefix("http://").unwrap()).ok()?;
        tcp.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        // The key and its answer are from the RFC.
        let upgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";
        write!(tcp, "GET {path} HTTP/1.1\r\nHost: noteheim.test\r\n{upgrade}{headers}\r\n").ok()?;
        let (mut tcp, mut head) = (BufReader::new(tcp), String::new());
        while !head.ends_with("\r\n\r\n") {
            if tcp.read_line(&mut head).ok()? == 0 {
                return None;
            }
        }
        assert!(head.starts_with("HTTP/1.1 101 ") && head.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "{head}");
        Some(Self { tcp, head, closed: None })
    }
    fn frame(&mut self, kind: u8, text: &[u8]) {
        let len = text.len() as u16;
        let mut frame = vec![0x80 | kind, 0x80 | len.min(126) as u8];
        if len >= 126 {
            frame.extend(len.to_be_bytes());
        }
        frame.extend([1, 2, 3, 4]);
        frame.extend(text.iter().zip([1u8, 2, 3, 4].iter().cycle()).map(|(b, m)| b ^ m));
        let _ = self.tcp.get_mut().write_all(&frame);
    }
    fn say(&mut self, message: impl ToString) {
        self.frame(1, message.to_string().as_bytes());
    }
    /// Why the server has closed it. Whatever comes before that is skipped.
    fn end(mut self) -> (u16, String) {
        while self.next().is_some() {}
        self.closed.unwrap_or_default()
    }
    /// Nothing has come, and nothing comes for a moment.
    fn quiet(&mut self) -> bool {
        let tcp = self.tcp.get_ref();
        tcp.set_read_timeout(Some(Duration::from_millis(200))).unwrap();
        let quiet = self.tcp.buffer().is_empty() && tcp.peek(&mut [0]).is_err();
        tcp.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        quiet
    }
    fn read(&mut self) -> std::io::Result<Option<Value>> {
        let mut head = [0; 2];
        self.tcp.read_exact(&mut head)?;
        let mut len = [0; 8];
        match head[1] {
            126 => self.tcp.read_exact(&mut len[6..])?,
            127 => self.tcp.read_exact(&mut len)?,
            n => len[7] = n,
        }
        let mut data = vec![0; u64::from_be_bytes(len) as usize];
        self.tcp.read_exact(&mut data)?;
        if head[0] == 0x88 {
            self.closed = Some((u16::from_be_bytes([data[0], data[1]]), String::from_utf8(data[2..].to_vec()).unwrap()));
            return Ok(None);
        }
        assert!(matches!(head[0], 0x81 | 0x8a));
        Ok(Some(serde_json::from_slice(&data).unwrap_or_else(|_| String::from_utf8(data).unwrap().into())))
    }
}

impl Iterator for Socket {
    type Item = Value;
    fn next(&mut self) -> Option<Value> {
        match self.read() {
            Ok(message) => message,
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => panic!("nothing has come"),
            Err(_) => None,
        }
    }
}

#[test]
fn sync_survives_crashes_disconnects_and_retries() {
    let server = Arc::new(Mutex::new(Server::start()));
    let me = server.lock().unwrap().client("/api/setup", "me");
    let stop = Arc::new(Mutex::new(None::<i64>)); // the final change number, once known

    // Two devices follow the stream and hang up after a few events, over and over.
    let readers: Vec<_> = (0..2)
        .map(|n| {
            let (me, stop) = (me.clone(), stop.clone());
            spawn(move || {
                let (mut cursor, mut state, mut round) = (0, BTreeMap::new(), 0);
                loop {
                    round += 1;
                    if let Some(mut events) = me.events(cursor) {
                        for i in 0.. {
                            let Some(e) = events.next() else { break };
                            assert_eq!(e["reset"], false);
                            for m in e["messages"].as_array().unwrap() {
                                assert!(m["seq"].as_i64().unwrap() > cursor, "went backwards");
                                state.insert(m["id"].as_str().unwrap().to_string(), m.clone());
                            }
                            cursor = e["cursor"].as_i64().unwrap();
                            if stop.lock().unwrap().is_some_and(|last| cursor >= last) {
                                return state;
                            }
                            if i >= (round + n) % 7 {
                                break;
                            }
                            if e["more"] == true {
                                events.say("more");
                            }
                        }
                    }
                    sleep(Duration::from_millis(5));
                }
            })
        })
        .collect();

    // Two devices write one or two notes at once. Every request is retried until it is acknowledged, and some are sent twice.
    let writers: Vec<_> = (0..2)
        .map(|w| {
            let me = me.clone();
            spawn(move || {
                let retry = |method: &str, path: &str, body: Value| {
                    while !matches!(me.call(method, path, body.clone()).0, 200 | 204) {
                        sleep(Duration::from_millis(10));
                    }
                };
                for i in 0..150 {
                    let (id, other) = (uuid(), uuid());
                    let path = format!("/api/messages/{id}");
                    let mut notes = json!([{ "id": id, "data": format!("w{w} m{i}") }]);
                    if i % 5 == 0 {
                        notes.as_array_mut().unwrap().push(json!({ "id": other, "data": "together" }));
                    }
                    let body = json!({ "messages": notes });
                    retry("PUT", "/api/messages", body.clone());
                    match i % 5 {
                        0 => retry("PUT", "/api/messages", body),
                        1 => retry("PATCH", &path, json!({ "data": format!("w{w} m{i} edited") })),
                        2 => retry("DELETE", &path, Value::Null),
                        _ => {}
                    }
                }
            })
        })
        .collect();
    for _ in 0..4 {
        sleep(Duration::from_millis(120));
        server.lock().unwrap().crash_and_restart();
    }
    writers.into_iter().for_each(|w| w.join().unwrap());
    let last = me.cursor();
    *stop.lock().unwrap() = Some(last);
    let last_id = me.send("the end"); // wakes the readers
    let states: Vec<_> = readers.into_iter().map(|r| r.join().unwrap()).collect();

    for mut state in states {
        state.remove(&last_id);
        assert_eq!(state.len(), 360, "lost or duplicated messages");
        let live = state.values().filter(|m| m["data"].is_string()).count();
        assert_eq!((live, state.values().filter(|m| m["deleted"] == true).count()), (300, 60));
        assert_eq!(state.values().filter(|m| m["data"].as_str().is_some_and(|d| d.ends_with("edited"))).count(), 60);
        let times: std::collections::BTreeSet<_> = state.values().map(|m| m["created_at"].as_i64()).collect();
        assert_eq!(times.len(), 360, "the order must be unambiguous");
    }
}

#[test]
fn another_device_gets_a_message_quickly() {
    // In memory, because a message waits for one disk flush. With a slow disk that is most of the time.
    let memory = PathBuf::from("/dev/shm");
    let server = Server::start_in(if memory.is_dir() { memory } else { std::env::temp_dir() }, vec![]);
    let me = server.client("/api/setup", "me");
    let mut events = me.events(0).unwrap();
    assert_eq!(events.next().unwrap()["messages"], json!([]));
    let mut times = vec![];
    for i in 0..20 {
        let t = Instant::now();
        me.send(&i.to_string());
        assert_eq!(events.next().unwrap()["messages"][0]["data"], i.to_string());
        times.push(t.elapsed());
    }
    times.sort();
    let (typical, worst) = (times[10], times[19]);
    println!("typical delivery: {typical:?}, slowest: {worst:?}");
    // Being slow once on a busy machine is fine, every time is not.
    assert!(typical < Duration::from_millis(75) && worst < Duration::from_secs(1), "{times:?}");
}

#[test]
fn messages_edit_delete_and_page() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let edit = |id: &str, body: Value| me.call("PATCH", &format!("/api/messages/{id}"), body).1;
    let a = me.send("a");
    let file = me.upload(b"%PDF");
    let b = uuid();
    let new = json!([{ "id": b, "data": "b", "files": [file] }]);
    let stored = me.put(new.clone()).remove(0);
    assert_eq!(stored, json!({ "id": b, "created_at": stored["created_at"], "seq": 2 }), "the device has the rest");
    assert_eq!(me.put(new), [json!({ "id": b, "data": "b", "created_at": stored["created_at"], "seq": 2 })], "and gets all of it if it asks again");
    let m = edit(&a, json!({ "data": "changed" }));
    assert_eq!(m, json!({ "id": a, "created_at": m["created_at"], "edited_at": m["edited_at"], "seq": 3 }));
    assert!(m["edited_at"].is_i64());
    assert_eq!(me.list("")[1]["data"], "changed");

    // A link preview changes only the version it was made for, and isn't an edit.
    let c = uuid();
    let first = me.put(json!([{ "id": c, "data": "c" }])).remove(0);
    let second = edit(&c, json!({ "data": "with preview", "seq": first["seq"] }));
    assert_eq!(second, json!({ "id": c, "created_at": first["created_at"], "seq": 5 }));
    let late = edit(&c, json!({ "data": "late", "seq": first["seq"] }));
    assert_eq!(late, json!({ "id": c, "data": "with preview", "created_at": first["created_at"], "seq": 5 }));
    assert_eq!(me.call("DELETE", &format!("/api/messages/{c}"), Value::Null).0, 204);
    let gone = json!({ "id": c, "deleted": true, "created_at": first["created_at"], "seq": 6 });
    assert_eq!(edit(&c, json!({ "data": "late", "seq": second["seq"] })), gone);

    // Deleting removes the bytes, and wins over a late edit or create.
    assert!(server.dir.join("files").join(&file).exists());
    assert_eq!(me.call("DELETE", &format!("/api/messages/{b}"), Value::Null).0, 204);
    assert!(!server.dir.join("files").join(&file).exists());
    assert_eq!(edit(&b, json!({ "data": "x" }))["deleted"], true);
    let never_arrived = uuid();
    assert_eq!(me.call("DELETE", &format!("/api/messages/{never_arrived}"), Value::Null).0, 204);
    assert_eq!(me.put(json!([{ "id": never_arrived, "data": "x" }]))[0]["deleted"], true);

    let notes = |from: usize| (from..from + 60).map(|i| json!({ "id": uuid(), "data": format!("m{i}") })).collect::<Value>();
    (me.put(notes(0)), me.put(notes(60)));
    let first = me.list("");
    let second = me.list(&format!("?before={}", first[99]["created_at"]));
    assert_eq!((first.len(), &first[0]["data"], second.len()), (100, &json!("m119"), 21));
    // Long notes come in smaller pages, but at least one at a time.
    for _ in 0..3 {
        me.send(&"x".repeat(800_000));
    }
    let (_, page) = me.call("GET", &format!("/api/messages?before={}", i64::MAX), Value::Null);
    assert_eq!((page["messages"].as_array().unwrap().len(), &page["more"]), (2, &json!(true)));

    // A client that is ahead of the server (restored backup) is told to start over.
    let mut events = me.events(9999).unwrap();
    assert_eq!((&events.next().unwrap()["reset"], events.end().0), (&json!(true), 1000));
}

#[test]
fn many_notes_in_one_request() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let known = me.send("known");
    let new = |data: &str| json!({ "id": uuid(), "data": data });
    let notes = json!([new("one"), { "id": known, "data": "again" }, new(""), { "id": "x", "data": "x" }, { "id": uuid(), "data": "x", "files": [uuid()] }, new("two")]);
    let answers = me.put(notes.clone());
    // One that is refused doesn't stop the others.
    let refused = |i: usize, status: u16, error: &str| assert_eq!(answers[i], json!({ "id": notes[i]["id"], "status": status, "error": error }));
    refused(2, 400, "The message is empty");
    refused(3, 400, "Invalid id");
    refused(4, 409, "files_missing");
    assert_eq!((answers.len(), &answers[0]["seq"], &answers[1]["data"], &answers[5]["seq"]), (6, &json!(2), &json!("known"), &json!(3)));
    assert_eq!(answers[5]["id"], notes[5]["id"]);
    assert_eq!(me.list("").iter().map(|m| m["data"].as_str().unwrap()).collect::<Vec<_>>(), ["two", "one", "known"]);

    let many = |n: usize, data: &str| me.call("PUT", "/api/messages", json!({ "messages": (0..n).map(|_| new(data)).collect::<Value>() })).0;
    assert_eq!((many(201, "x"), many(2, &"x".repeat(950_000))), (400, 413));
    assert_eq!((many(0, ""), many(200, "x"), me.cursor()), (200, 200, 203), "nothing of the others was saved");

    // A device gets them in parts, and the next one only when it asks for it.
    let mut events = me.events(0).unwrap();
    let first = events.next().unwrap();
    assert_eq!((first["messages"].as_array().unwrap().len(), &first["cursor"], &first["more"]), (200, &json!(200), &json!(true)));
    me.send("last");
    assert!(events.quiet());
    events.say("more");
    let rest = events.next().unwrap();
    assert_eq!((rest["messages"].as_array().unwrap().len(), &rest["cursor"], &rest["more"]), (4, &json!(204), &json!(false)));
    assert!(events.quiet());
}

#[test]
fn a_socket_does_not_get_its_own_notes_back() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let open = |name: &str| me.socket(&format!("/api/events?since={}&as={name}", me.cursor())).unwrap();
    let put = |from: &str, data: &str| {
        let id = uuid();
        assert_eq!(me.call("PUT", "/api/messages", json!({ "messages": [{ "id": id, "data": data }], "from": from })).0, 200);
        id
    };
    let (mut mine, mut other) = (open("tab00001"), open("tab00002"));
    (mine.next(), other.next());

    let id = put("tab00001", "one");
    assert_eq!(mine.next().unwrap(), json!({ "messages": [], "cursor": 1, "reset": false, "more": false }));
    assert_eq!(other.next().unwrap()["messages"][0]["data"], "one");
    me.call("PATCH", &format!("/api/messages/{id}"), json!({ "data": "two", "from": "tab00001" }));
    assert_eq!((&mine.next().unwrap()["cursor"], &other.next().unwrap()["messages"][0]["data"]), (&json!(2), &json!("two")));
    // From somebody else, and from nobody in particular
    put("tab00002", "three");
    assert_eq!((&mine.next().unwrap()["messages"][0]["data"], &other.next().unwrap()["messages"]), (&json!("three"), &json!([])));
    put("x", "four");
    assert_eq!((&mine.next().unwrap()["messages"][0]["data"], &other.next().unwrap()["messages"][0]["data"]), (&json!("four"), &json!("four")));

    // A socket that has missed something gets everything.
    let mut late = me.socket("/api/events?since=0&as=tab00003").unwrap();
    assert_eq!(late.next().unwrap()["messages"].as_array().unwrap().len(), 3);
    for _ in 0..2 {
        me.put((0..150).map(|_| json!({ "id": uuid(), "data": "x" })).collect());
    }
    let mut late = me.socket("/api/events?since=0&as=tab00004").unwrap();
    assert_eq!(late.next().unwrap()["more"], true);
    put("tab00004", "mine");
    late.say("more");
    let rest = late.next().unwrap();
    assert_eq!((rest["messages"].as_array().unwrap().last().unwrap()["data"].as_str(), &rest["cursor"]), (Some("mine"), &json!(305)));
}

#[test]
fn notes_from_before_there_was_a_server_keep_their_time() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let put = |client: &Client, data: &str, at: i64| {
        client.put(json!([{ "id": uuid(), "data": data, "created_at": at }]))[0]["created_at"].as_i64().unwrap()
    };
    me.send("now");
    let now = me.list("")[0]["created_at"].as_i64().unwrap();
    assert_eq!(put(&me, "b", 2000), 2000);
    assert_eq!(put(&me, "a", 1000), 1000);
    // Two notes never share a time, otherwise paging would skip one of them.
    assert_eq!((put(&me, "c", 2000), put(&me, "d", 2000)), (2001, 2002));
    assert_eq!(put(&me, "before 1970", -5), 0);
    let future = put(&me, "future", i64::MAX);
    assert!(future >= now && future < now + 60_000);
    let order = |query: &str| me.list(query).iter().map(|m| m["data"].as_str().unwrap().to_string()).collect::<Vec<_>>();
    assert_eq!(order(""), ["future", "now", "d", "c", "b", "a", "before 1970"]);
    assert_eq!(order("?before=2001"), ["b", "a", "before 1970"]);
    // A device that is already here gets them too.
    assert_eq!(me.events(1).unwrap().next().unwrap()["messages"].as_array().unwrap().len(), 6);
}

#[test]
fn accounts_are_isolated() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    assert_eq!(me.call("POST", "/api/users", json!({ "name": "eve", "auth": auth("password1") })).0, 201);
    let eve = server.client("/api/login", "eve");
    let file = me.upload(b"secret");
    let id = uuid();
    me.put(json!([{ "id": id, "data": "secret", "files": [file] }]));
    let path = format!("/api/messages/{id}");

    assert_eq!(eve.list("").len(), 0);
    assert_eq!(eve.events(0).unwrap().next().unwrap()["messages"], json!([]));
    assert_eq!(eve.call("PATCH", &path, json!({ "data": "x" })).0, 404);
    assert_eq!(eve.call("DELETE", &path, Value::Null).0, 404);
    for m in eve.put(json!([{ "id": id, "data": "x" }, { "id": uuid(), "data": "x", "files": [file] }])) {
        assert_eq!((&m["status"], &m["data"]), (&json!(409), &Value::Null));
    }
    assert_eq!(eve.call("GET", &format!("/files/{file}"), Value::Null).0, 404);
    assert_eq!(["offset=0", "offset=0&size=3"].map(|q| eve.call("PATCH", &format!("/api/files/{file}?{q}"), json!("x")).0), [404, 404]);
    assert_eq!(eve.call("GET", "/api/users", Value::Null).0, 403);

    let get = |k: &str| ureq::get(&format!("{}/files/{file}?k={k}", me.base)).call();
    let mine = get(&me.media).unwrap();
    assert!(mine.header("content-type") == Some("application/octet-stream"));
    assert_eq!(mine.into_string().unwrap(), "secret");
    assert!(get(&eve.media).is_err() && get("x").is_err());
    // The media key opens nothing but media.
    assert!(ureq::get(&format!("{}/api/messages?k={}", me.base, me.media)).call().is_err());

    // What one of them does reaches the other one's socket in no way at all.
    let (mut on_me, mut on_eve) = (me.events(me.cursor()).unwrap(), eve.events(0).unwrap());
    (on_me.next(), on_eve.next());
    let note = me.send("x");
    me.link("PUT", &note, "read", json!({ "kind": "note", "data": "x", "seq": 1 }));
    me.call("PUT", &format!("/api/messages/{note}/poll"), json!({ "data": "x", "names": "none", "options": ["x"] }));
    me.call("PUT", &format!("/api/messages/{note}/poll/vote"), json!({ "data": "x", "removed": 0 }));
    me.call("DELETE", &format!("/api/messages/{note}"), Value::Null);
    assert!(on_eve.quiet() && !on_me.quiet());

    // Signing a device out ends its open socket.
    let mut other = server.client("/api/login", "eve").events(0).unwrap();
    other.next();
    assert_eq!(eve.call("POST", "/api/logout", Value::Null).0, 204);
    assert_eq!(on_eve.end(), (4401, "Please sign in".into()));
    assert!(other.quiet());
    assert_eq!(eve.call("GET", "/api/me", Value::Null).0, 401);
}

#[test]
fn who_may_open_a_socket() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let open = |headers: &str| Socket::open(&me.base, "/api/events?since=0", headers).unwrap();
    let mut first = open(&format!("Sec-WebSocket-Protocol: noteheim, {}\r\n", me.token));
    assert!(first.head.to_lowercase().contains("sec-websocket-protocol: noteheim\r\n"));
    let first = first.next().unwrap();
    assert_eq!((&first["me"]["name"], &first["push"], &first["lists"]), (&json!("me"), &json!(false), &json!([])));

    // Any page can make a browser open one, together with the cookie.
    let cookie = format!("Cookie: noteheim={}\r\n", me.token);
    for (origin, ok) in [("Origin: https://noteheim.test\r\n", true), ("Origin: https://evil.test\r\n", false), ("", false), ("Origin: null\r\n", false),
        ("Origin: https://notes.test\r\nX-Forwarded-Host: notes.test\r\n", true)] {
        let mut socket = open(&format!("{cookie}{origin}"));
        if ok {
            assert!(socket.next().unwrap()["me"].is_object());
        } else {
            assert_eq!(socket.end().0, 4403, "{origin}");
        }
    }
    assert_eq!([open("").end().0, open("Authorization: Bearer x\r\n").end().0], [4401, 4401]);
    assert_eq!(me.call("GET", "/api/events?since=0", Value::Null).0, 426);

    // Only short messages that mean something
    let mut socket = me.events(0).unwrap();
    socket.next();
    socket.say("ping");
    assert_eq!(socket.next().unwrap(), "pong");
    socket.frame(9, b"x");
    assert_eq!(socket.next().unwrap(), "x");
    for wrong in ["", "hello", "more", "{}", r#"{"watch":{"id":"x"}}"#, &"x".repeat(1301)] {
        let mut socket = me.events(0).unwrap();
        socket.next();
        socket.say(wrong);
        assert_eq!(socket.end().0, 1008, "{wrong}");
    }

    // The tabs of one browser are limited, and the oldest one ends.
    let mut tabs: Vec<_> = (0..21).map(|_| me.events(0).unwrap()).collect();
    tabs.iter_mut().skip(1).for_each(|t| assert!(t.next().unwrap()["me"].is_object()));
    assert_eq!(tabs.remove(0).end().0, 1008);
    me.send("x");
    assert!(tabs.iter_mut().all(|t| t.next().unwrap()["messages"][0]["data"] == "x"));
}

#[test]
fn signing_in() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let post = |path: &str, body: Value| me.call("POST", path, body);
    assert_eq!(post("/api/setup", json!({ "name": "x", "auth": auth("password1") })).0, 409);

    // The first device creates the account's key. Nobody can replace it without knowing it.
    let login = |password: &str| post("/api/login", json!({ "name": "me", "auth": auth(password), "native": true }));
    assert_eq!(login("password1").1["key"], Value::Null);
    assert_eq!(me.call("PUT", "/api/key", json!({ "key": "k1" })).0, 204);
    assert_eq!(me.call("PUT", "/api/key", json!({ "key": "other" })).0, 409);
    assert_eq!(login("password1").1["key"], "k1");
    assert_eq!(me.call("PUT", "/api/key", json!({ "key": "k2", "replaces": "k1" })).0, 204);

    let code = post("/api/pair", json!({ "key": "for the other device" })).1["code"].clone();
    let claimed = post("/api/pair/claim", json!({ "code": code, "native": true })).1;
    assert!(claimed["token"].is_string() && claimed["key"] == "for the other device");
    assert_eq!(post("/api/pair/claim", json!({ "code": code, "native": true })).0, 410, "a code works once");

    let change = |old: &str| post("/api/password", json!({ "old": auth(old), "new": auth("password2"), "key": "k3" })).0;
    assert_eq!((change("wrong"), change("password1")), (400, 204));
    assert_eq!((login("password1").0, login("password2").1["key"].clone()), (401, json!("k3")));

    assert_eq!(me.call("GET", "/api/status", Value::Null).1["api"], 1);

    let web = ureq::post(&format!("{}/api/login", me.base))
        .set("X-Forwarded-Proto", "https")
        .send_json(json!({ "name": "ME", "auth": auth("password2") }))
        .unwrap();
    let cookie = web.header("set-cookie").unwrap().to_string();
    assert!(cookie.contains("HttpOnly; SameSite=Strict") && cookie.contains("; Secure"));
    assert!(web.into_json::<Value>().unwrap()["token"].is_null());
    let value = cookie.split(';').next().unwrap();
    assert_eq!(ureq::get(&format!("{}/api/me", me.base)).set("Cookie", value).call().unwrap().status(), 200);

    let bad = || post("/api/login", json!({ "name": "me", "auth": auth("wrong") })).0;
    assert_eq!((0..6).map(|_| bad()).collect::<Vec<_>>(), [401, 401, 401, 401, 401, 429]);
}

#[test]
fn a_stolen_session_ends_when_it_is_revoked() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let claim = |code: &Value| me.call("POST", "/api/pair/claim", json!({ "code": code, "native": true })).0;
    let sessions = || me.call("GET", "/api/sessions", Value::Null).1.as_array().unwrap().clone();

    // A code it made before can't bring it back.
    let thief = server.client("/api/login", "me");
    let code = thief.call("POST", "/api/pair", json!({ "key": "k" })).1["code"].clone();
    let id = sessions().iter().find(|s| s["current"] == false).unwrap()["id"].as_i64().unwrap();
    assert_eq!(me.call("DELETE", &format!("/api/sessions/{id}"), Value::Null).0, 204);
    assert_eq!(claim(&code), 410);
    let code = me.call("POST", "/api/pair", json!({ "key": "k" })).1["code"].clone();
    assert_eq!(claim(&code), 200);

    // The next session doesn't get its id, and with it the event stream that is still open.
    server.client("/api/login", "me");
    let ids: Vec<i64> = sessions().iter().map(|s| s["id"].as_i64().unwrap()).collect();
    assert!(ids.len() == 3 && !ids.contains(&id) && ids.iter().all(|i| (1 << 20..1 << 53).contains(i)), "{ids:?}");

    // It can't guess the password either.
    let guess = |n: u32| me.call("POST", "/api/password", json!({ "old": auth(&n.to_string()), "new": auth("x"), "key": "k" })).0;
    assert_eq!((0..6).map(guess).collect::<Vec<_>>(), [400, 400, 400, 400, 400, 429]);
}

#[test]
fn strangers_cannot_fill_the_memory_or_lock_others_out() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let login = |name: &str, password: &str| me.call("POST", "/api/login", json!({ "name": name, "auth": auth(password), "native": true })).0;
    assert_eq!(login(&"x".repeat(65), "password1"), 400);
    // The answer arrives even if the client is still sending long after it.
    for size in [100_000, 10_000_000] {
        assert_eq!(login(&"x".repeat(size), "password1"), 413);
    }
    std::thread::scope(|s| {
        for t in 0..8 {
            s.spawn(move || (0..140).for_each(|i| assert_eq!(login(&format!("{t}-{i}"), "password1"), 401)));
        }
    });
    // Everyone can still sign in, and guessing is still limited.
    assert_eq!(login("me", "password1"), 200);
    assert_eq!((0..6).map(|_| login("me", "wrong")).collect::<Vec<_>>(), [401, 401, 401, 401, 401, 429]);
    // Notes may be larger than what strangers can send.
    me.send(&"x".repeat(1_800_000));
    let file = me.upload(b"x");
    assert_eq!(me.req("PUT", &format!("/api/files/{file}/thumb")).send_bytes(&[1; 500_000]).unwrap().status(), 204);
}

#[test]
fn an_interrupted_upload_resumes() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let data: Vec<u8> = (0..5_000_000u32).map(|i| (i.wrapping_mul(2654435761) >> 24) as u8).collect();
    let id = uuid();
    let meta = json!({ "id": id, "size": data.len() });
    assert_eq!(me.call("POST", "/api/files", meta.clone()).1["received"], 0);

    // Promise 5 MB, send 2 MB, then drop the connection.
    let mut tcp = TcpStream::connect(("127.0.0.1", server.port)).unwrap();
    write!(
        tcp,
        "PATCH /api/files/{id}?offset=0 HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {}\r\nContent-Length: {}\r\n\r\n",
        me.token,
        data.len()
    )
    .unwrap();
    tcp.write_all(&data[..2_000_000]).unwrap();
    drop(tcp);
    sleep(Duration::from_millis(200));

    let note = json!([{ "id": uuid(), "data": "x", "files": [id] }]);
    assert_eq!(me.put(note.clone())[0]["error"], "files_missing", "incomplete files can't be attached");
    let received = me.call("POST", "/api/files", meta).1["received"].as_u64().unwrap() as usize;
    assert!(received > 0 && received <= 2_000_000);
    // Overlap on purpose: a resume may repeat bytes that already arrived.
    let from = received - 1000;
    me.req("PATCH", &format!("/api/files/{id}?offset={from}")).send_bytes(&data[from..]).unwrap();
    assert!(me.put(note)[0]["seq"].is_i64());

    let mut got = Vec::new();
    me.req("GET", &format!("/files/{id}")).call().unwrap().into_reader().read_to_end(&mut got).unwrap();
    assert!(got == data, "the file changed on the way");
    let part = me.req("GET", &format!("/files/{id}")).set("Range", "bytes=100-199").call().unwrap();
    assert_eq!(part.status(), 206);
    let mut got = Vec::new();
    part.into_reader().read_to_end(&mut got).unwrap();
    assert_eq!(got, data[100..200]);

    // One that fits into a single request is announced by it. Repeating it is harmless, and it can't become longer.
    let small = uuid();
    let send = |query: &str, data: &[u8]| match me.req("PATCH", &format!("/api/files/{small}?{query}")).send_bytes(data) {
        Ok(r) | Err(ureq::Error::Status(_, r)) => (r.status(), r.into_json::<Value>().unwrap()),
        Err(e) => panic!("{e}"),
    };
    assert_eq!(send("offset=0", b"small").0, 404);
    assert_eq!(send("offset=0&size=-1", b"small").0, 400);
    for _ in 0..2 {
        assert_eq!(send("offset=0&size=5", b"small"), (200, json!({ "received": 5 })));
    }
    assert_eq!(send("offset=0&size=50", b"longer").0, 400);
    assert!(me.put(json!([{ "id": uuid(), "data": "x", "files": [small] }]))[0]["seq"].is_i64());
    assert_eq!(me.req("GET", &format!("/files/{small}")).call().unwrap().into_string().unwrap(), "small");
}

#[test]
fn a_public_link_works_until_it_is_revoked() {
    let mut server = Server::start();
    let me = server.client("/api/setup", "me");
    me.call("POST", "/api/users", json!({ "name": "eve", "auth": auth("password1") }));
    let eve = server.client("/api/login", "eve");
    let (file, note) = (me.upload(b"0123456789"), uuid());
    let create = |c: &Client| c.link("PUT", &file, "read", json!({ "kind": "file", "data": "sealed" }));
    assert_eq!(create(&me).0, 404, "not in a note yet");
    me.put(json!([{ "id": note, "data": "x", "files": [file] }]));

    let token = |v: Value| v["read"].as_str().unwrap().to_string();
    let first = token(create(&me).1);
    let state = json!({ "data": "sealed", "version": 1, "seq": 0, "read": first, "write": null });
    assert_eq!((create(&me), me.call("GET", &format!("/api/links/{file}"), Value::Null)), ((200, state.clone()), (200, state)), "one link for a file");
    let get = |path: String| ureq::get(&format!("{}/api/shared/{path}", me.base)).call(); // signed out
    let gone = |t: &str| [t.to_string(), format!("{t}/file")].map(|p| matches!(get(p), Err(ureq::Error::Status(404, _)))) == [true; 2];
    assert_eq!(guest(&me, "GET", &first, Value::Null), (200, json!({ "data": "sealed" })));
    let res = get(format!("{first}/file")).unwrap();
    assert_eq!((res.header("cache-control"), res.header("content-type")), (Some("no-store"), Some("application/octet-stream")));
    assert_eq!(res.into_string().unwrap(), "0123456789");
    assert!(gone("x") && gone(&file));
    assert_eq!(visit(&me, &first).end().0, 4404, "nothing to follow");

    // Nobody else sees the link, makes one or revokes it, and nobody changes the file.
    assert_eq!((create(&eve).0, eve.link("DELETE", &file, "read", Value::Null).0, eve.call("GET", &format!("/api/links/{file}"), Value::Null).0), (404, 404, 404));
    assert_eq!(eve.call("GET", "/api/links", Value::Null).1, json!([]));
    assert!(ureq::get(&format!("{}/api/links", me.base)).call().is_err());
    let mine = me.call("GET", "/api/links", Value::Null).1;
    assert_eq!(mine, json!([{ "token": first, "kind": "file", "file_id": file, "message_id": note, "write": false, "created_at": mine[0]["created_at"] }]));
    let new = |target: &str, which: &str, kind: &str, n: usize| me.link("PUT", target, which, json!({ "kind": kind, "data": "x".repeat(n) })).0;
    assert_eq!([new(&file, "write", "file", 1), new(&file, "other", "file", 1), new(&file, "read", "note", 1), new(&note, "read", "file", 1), new(&file, "read", "x", 1)], [400, 404, 404, 404, 400]);
    assert_eq!(guest(&me, "PUT", &first, json!({ "data": "x", "version": 1 })).0, 404);

    server.crash_and_restart();
    assert!(get(first.clone()).is_ok());
    assert_eq!(me.link("DELETE", &file, "read", Value::Null), (200, json!({ "data": "sealed", "version": 1, "seq": 0, "read": null, "write": null })));
    assert!(gone(&first));
    assert_eq!(me.link("DELETE", &file, "read", Value::Null).0, 200, "nothing to do is fine");
    assert_eq!([new(&file, "read", "file", 0), new(&file, "read", "file", 16385)], [400, 413]);
    // Sharing again doesn't bring the old link back. Deleting the note ends the new one too.
    let second = token(create(&me).1);
    assert!(second != first && gone(&first) && get(second.clone()).is_ok());
    assert_eq!(me.call("DELETE", &format!("/api/messages/{note}"), Value::Null).0, 204);
    assert!(gone(&second));
}

#[test]
fn a_checklist_has_a_link_to_look_and_another_one_to_change_it() {
    let mut server = Server::start();
    let me = server.client("/api/setup", "me");
    me.call("POST", "/api/users", json!({ "name": "eve", "auth": auth("password1") }));
    let eve = server.client("/api/login", "eve");
    let (id, other) = (me.send("list"), me.send("another list"));
    let list = format!("/api/links/{id}");
    let link = |c: &Client, method: &str, which: &str| c.link(method, &id, which, if method == "PUT" { json!({ "kind": "note", "data": "one", "seq": 1 }) } else { Value::Null });
    let text = |v: &Value| v.as_str().unwrap().to_string();
    let guest = |method: &str, token: &str, body: Value| guest(&me, method, token, body); // signed out

    let none = json!({ "data": null, "version": null, "seq": null, "read": null, "write": null });
    assert_eq!(me.call("GET", &list, Value::Null), (200, none.clone()));
    assert_eq!((link(&eve, "PUT", "read").0, link(&me, "PUT", "admin").0, me.call("PUT", &list, json!({ "data": "x", "version": 1 })).0), (404, 404, 409));
    let read = text(&link(&me, "PUT", "read").1["read"]);
    let both = link(&me, "PUT", "write").1;
    let write = text(&both["write"]);
    assert_eq!((&both["read"], &both["version"], &both["seq"]), (&json!(read), &json!(1), &json!(1)));
    assert_eq!(link(&me, "PUT", "write").1, both, "asking again returns the same");
    let all = me.call("GET", "/api/links", Value::Null).1;
    let mut all: Vec<_> = all.as_array().unwrap().iter().map(|l| (l["write"] == true, text(&l["token"]), text(&l["message_id"]), text(&l["kind"]), &l["file_id"])).collect();
    all.sort_by_key(|l| l.0);
    assert_eq!(all, [(false, read.clone(), id.clone(), "note".into(), &Value::Null), (true, write.clone(), id.clone(), "note".into(), &Value::Null)]);

    // Everything else of the account stays out of reach.
    for (what, body) in [("GET", Value::Null), ("PUT", json!({ "data": "x", "version": 1 })), ("DELETE", Value::Null)] {
        assert_eq!(eve.call(what, &list, body).0, if what == "DELETE" { 405 } else { 404 });
    }
    assert_eq!((link(&eve, "DELETE", "read").0, eve.call("GET", "/api/links", Value::Null).1), (404, json!([])));
    assert_eq!(ureq::put(&format!("{}{list}", me.base)).set("Authorization", &format!("Bearer {write}")).send_json(json!({ "data": "x", "version": 1 })).unwrap_err().into_response().unwrap().status(), 401);

    // One can only look, and doesn't find out about the other one.
    assert_eq!(guest("GET", &read, Value::Null), (200, json!({ "data": "one", "version": 1, "write": false })));
    assert_eq!(guest("PUT", &read, json!({ "data": "forged", "version": 1 })).0, 403);
    assert_eq!(guest("GET", &write, Value::Null), (200, json!({ "data": "one", "version": 1, "write": true })));
    assert_eq!(guest("PUT", "x", json!({ "data": "forged", "version": 1 })).0, 404);

    // The devices hear about a change, and so does whoever looks. The note itself is only changed by a device.
    let cursor = me.cursor();
    let mut device = me.events(cursor).unwrap();
    let mut on_eve = eve.events(0).unwrap();
    assert_eq!(device.next().unwrap()["lists"], json!([{ "id": id, "version": 1, "seq": 1 }]));
    assert_eq!(on_eve.next().unwrap()["lists"], json!([]));
    let (mut looks, mut writes) = (visit(&me, &read), visit(&me, &write));
    assert_eq!((&looks.next().unwrap()["list"]["data"], &writes.next().unwrap()["list"]["write"]), (&json!("one"), &json!(true)));
    assert_eq!(guest("PUT", &write, json!({ "data": "two", "version": 1 })), (200, json!({ "data": "two", "version": 2, "write": true })));
    assert_eq!(looks.next().unwrap(), json!({ "list": { "data": "two", "version": 2, "write": false } }));
    assert_eq!(writes.next().unwrap()["list"]["data"], "two");
    assert_eq!(device.next().unwrap(), json!({ "lists": [{ "id": id, "version": 2, "seq": 0 }] }));
    // Somebody with another link of the account hears nothing.
    let another = text(&me.link("PUT", &other, "read", json!({ "kind": "note", "data": "x", "seq": 2 })).1["read"]);
    assert_eq!(device.next().unwrap(), json!({ "lists": [{ "id": other, "version": 1, "seq": 2 }] }), "only what has changed");
    let mut on_another = visit(&me, &another);
    on_another.next();
    assert_eq!(me.list("").iter().map(|m| text(&m["data"])).collect::<Vec<_>>(), ["another list", "list"]);

    // Whoever has seen an older version gets the current one instead, guests and devices.
    assert_eq!(guest("PUT", &write, json!({ "data": "late", "version": 1 })), (409, json!({ "data": "two", "version": 2, "write": true })));
    let (status, now) = me.call("PUT", &list, json!({ "data": "late", "version": 1, "seq": 9 }));
    assert_eq!((status, &now["data"], &now["version"], &now["seq"]), (409, &json!("two"), &json!(2), &json!(0)));
    let (status, now) = me.call("PUT", &list, json!({ "data": "three", "version": 2, "seq": 9 }));
    assert_eq!((status, &now["data"], &now["version"], &now["seq"]), (200, &json!("three"), &json!(3), &json!(9)));
    assert_eq!(looks.next().unwrap()["list"]["data"], "three");
    assert!(on_another.quiet() && on_eve.quiet());

    // Too much, for one request and for a minute.
    let long = |n: usize| json!({ "data": "x".repeat(n), "version": 0 });
    assert_eq!((guest("PUT", &write, long(49153)).0, guest("PUT", &write, long(70000)).0, guest("PUT", &write, long(0)).0), (413, 413, 400));
    assert_eq!((guest("PUT", &write, long(49152)).0, me.call("PUT", &list, long(49153)).0), (409, 413));
    let refused = (0..130).filter(|_| guest("PUT", &write, json!({ "data": "again", "version": 0 })).0 == 429).count();
    assert_eq!(refused, 130 - (120 - 3), "three were counted before");
    assert_eq!(guest("GET", &write, Value::Null).1["data"], "three");

    // Each one is revoked by itself, at once. The copy as it was comes back.
    server.crash_and_restart();
    let mut looks = visit(&me, &read);
    looks.next();
    assert_eq!(guest("PUT", &write, json!({ "data": "four", "version": 3 })).0, 200);
    assert_eq!(looks.next().unwrap()["list"]["data"], "four");
    let last = link(&me, "DELETE", "write").1;
    assert_eq!((&last["data"], &last["seq"]), (&json!("four"), &json!(0)));
    assert_eq!((guest("GET", &write, Value::Null).0, guest("PUT", &write, json!({ "data": "five", "version": 4 })).0, guest("GET", &read, Value::Null).0), (404, 404, 200));
    let again = text(&link(&me, "PUT", "write").1["write"]);
    assert_ne!(again, write);
    assert_eq!(guest("GET", &again, Value::Null).1["data"], "four", "a new link doesn't put an old copy there");
    assert_eq!(link(&me, "DELETE", "read").0, 200);
    assert_eq!((looks.next().unwrap(), looks.end().0), (json!({ "over": true }), 1000));
    assert_eq!((guest("GET", &read, Value::Null).0, guest("GET", &again, Value::Null).0), (404, 200));

    // Saving the note can revoke both. Deleting it does too, and leaves nothing behind.
    link(&me, "PUT", "read");
    assert!(me.call("PATCH", &format!("/api/messages/{id}"), json!({ "data": "list", "unlink": true })).1["seq"].is_i64());
    assert_eq!((me.call("GET", &list, Value::Null).1, guest("GET", &again, Value::Null).0), (none, 404));
    let last = text(&link(&me, "PUT", "write").1["write"]);
    let mut device = me.events(me.cursor()).unwrap();
    assert_eq!(device.next().unwrap()["lists"].as_array().unwrap().len(), 2);
    assert_eq!(me.call("DELETE", &format!("/api/messages/{id}"), Value::Null).0, 204);
    let gone = [device.next().unwrap(), device.next().unwrap()].into_iter().find(|m| m.get("lists").is_some());
    assert_eq!(gone, Some(json!({ "lists": [{ "id": id, "version": 0, "seq": 0 }] })));
    assert_eq!((guest("GET", &last, Value::Null).0, link(&me, "PUT", "read").0, me.call("GET", &list, Value::Null).0), (404, 404, 404));
    let left = me.call("GET", "/api/links", Value::Null).1;
    assert_eq!((left.as_array().unwrap().len(), &left[0]["message_id"]), (1, &json!(other)));
    let db = rusqlite::Connection::open(server.dir.join("noteheim.db")).unwrap();
    assert_eq!(db.query_row("SELECT count(*) FROM shared", [], |r| r.get::<_, i64>(0)).unwrap(), 1);
}

#[test]
fn one_request_saves_a_snippet_and_what_is_behind_its_link() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let id = me.send("one");
    let path = format!("/api/messages/{id}");
    let seq = || me.list("")[0]["seq"].clone();
    let save = |data: &str, copy: Value| me.call("PATCH", &path, json!({ "data": data, "copy": copy })).1;
    let link = |kind: &str, data: &str| me.link("PUT", &id, kind, json!({ "kind": "note", "data": data, "seq": seq() }));
    let long = "x".repeat(512 * 1024);
    let read = link("read", &long).1["read"].as_str().unwrap().to_string();
    let open = || guest(&me, "GET", &read, Value::Null).1;
    assert_eq!(open()["data"], json!(long));
    assert_eq!((link("write", "x").0, link("other", "x").0), (413, 404));

    let mut device = me.events(seq().as_i64().unwrap()).unwrap();
    device.next();
    let saved = save("two", json!({ "data": "copy two", "version": 1 }));
    assert_eq!((saved.get("data"), &saved["linked"]), (None, &json!({ "id": id, "version": 2, "seq": saved["seq"] })));
    assert_eq!(open(), json!({ "data": "copy two", "version": 2, "write": false }));
    let lists = device.next().unwrap();
    assert_eq!((&lists["lists"][0]["seq"], &device.next().unwrap()["messages"][0]["data"]), (&saved["seq"], &json!("two")), "the copy first, so nobody asks whether it is old");

    // An old copy, an old note, and one that is too long. The note is always saved, if it isn't the old one.
    assert_eq!((&save("three", json!({ "data": "late", "version": 1 }))["linked"], &open()["data"]), (&Value::Null, &json!("copy two")));
    let stale = me.call("PATCH", &path, json!({ "data": "old", "seq": 1, "copy": { "data": "old", "version": 2 } })).1;
    assert_eq!((&stale["data"], &stale["linked"], &open()["data"]), (&json!("three"), &Value::Null, &json!("copy two")));
    let more = save("four", json!({ "data": format!("{long}x"), "version": 2 }));
    assert_eq!((more.get("data"), &more["linked"], &me.list("")[0]["data"]), (None, &Value::Null, &json!("four")));
    assert_eq!(me.call("PUT", &format!("/api/links/{id}"), json!({ "data": format!("{long}x"), "version": 2 })).0, 413);

    // What a stranger has written isn't overwritten, and copies that strangers can change stay short.
    let write = link("write", "x").1["write"].as_str().unwrap().to_string();
    assert_eq!(save("five", json!({ "data": "x".repeat(48 * 1024 + 1), "version": 2 }))["linked"], Value::Null);
    assert_eq!(guest(&me, "PUT", &write, json!({ "data": "theirs", "version": 2 })).0, 200);
    assert_eq!((&save("six", json!({ "data": "mine", "version": 3 }))["linked"], &open()["data"]), (&Value::Null, &json!("theirs")));
}

/// What somebody with a public link sees come in.
fn visit(me: &Client, link: &str) -> Socket {
    let (token, voter) = link.split_once('?').unwrap_or((link, ""));
    Socket::open(&me.base, &format!("/api/shared/{token}/live?{voter}"), "").unwrap()
}

/// What somebody without an account gets.
fn guest(me: &Client, method: &str, link: &str, body: Value) -> (u16, Value) {
    let req = ureq::request(method, &format!("{}/api/shared/{link}", me.base));
    match if body.is_null() { req.call() } else { req.send_json(body) } {
        Ok(r) | Err(ureq::Error::Status(_, r)) => (r.status(), r.into_json().unwrap_or(Value::Null)),
        Err(e) => panic!("{e}"),
    }
}

struct Poll {
    id: String,
    path: String,
    read: String,
    write: String,
}

fn poll(me: &Client, settings: Value) -> Poll {
    let path = format!("/api/messages/{}/poll", me.send("a poll"));
    let mut body = json!({ "data": "question", "names": "all", "revote": true, "options": ["pizza", "sushi", "soup"] });
    settings.as_object().unwrap().iter().for_each(|(k, v)| body[k] = v.clone());
    assert_eq!(me.call("PUT", &path, body).0, 200);
    let id = path.split('/').nth(3).unwrap().to_string();
    let link = |which: &str| me.link("PUT", &id, which, json!({ "kind": "poll" })).1[which].as_str().unwrap().to_string();
    Poll { read: link("read"), write: link("write"), path, id }
}

impl Poll {
    fn vote(&self, me: &Client, voter: char, data: &str, removed: i64) -> (u16, Value) {
        let vote = json!({ "data": data, "name": format!("name of {voter}"), "removed": removed });
        guest(me, "PUT", &format!("{}?voter={}", self.write, voter.to_string().repeat(32)), vote)
    }
    fn open(&self, me: &Client, voter: char) -> Value {
        guest(me, "GET", &format!("{}?voter={}", self.write, voter.to_string().repeat(32)), Value::Null).1["poll"].clone()
    }
}

#[test]
fn a_poll_has_a_link_to_vote_and_another_one_with_the_results() {
    let mut server = Server::start();
    let me = server.client("/api/setup", "me");
    me.call("POST", "/api/users", json!({ "name": "eve", "auth": auth("password1") }));
    let eve = server.client("/api/login", "eve");
    let p = poll(&me, json!({ "answer": "sushi is right" }));
    let (note, id) = (p.path.trim_end_matches("/poll").to_string(), p.id.as_str());
    let link = |method: &str, which: &str| me.link(method, id, which, if method == "PUT" { json!({ "kind": "poll" }) } else { Value::Null });
    let own = json!({ "poll": {
        "data": "question", "names": "all", "adding": false, "revote": true, "until": null, "over": false, "version": 1, "removed": 0, "votes": 0,
        "options": [{ "id": 0, "data": "pizza" }, { "id": 1, "data": "sushi" }, { "id": 2, "data": "soup" }], "results": true,
        "answer": "sushi is right", "since": 0, "ballots": [], "mine": null, "read": p.read, "write": p.write } });
    assert_eq!(me.call("GET", &p.path, Value::Null), (200, own.clone()));
    // Nothing can be edited, and there is one link of each kind.
    assert_eq!(me.call("PUT", &p.path, json!({ "data": "another", "names": "none", "options": ["x"] })), (200, own.clone()));
    assert_eq!(me.call("GET", &p.path, Value::Null), (200, own));
    assert_eq!(link("PUT", "read"), (200, json!({ "data": null, "version": null, "seq": null, "read": p.read, "write": p.write })));
    let all = me.call("GET", "/api/links", Value::Null).1;
    let mut all: Vec<_> = all.as_array().unwrap().iter().map(|l| (l["write"] == true, l["token"].as_str().unwrap(), l["message_id"].as_str().unwrap(), l["kind"].as_str().unwrap())).collect();
    all.sort_by_key(|l| l.0);
    assert_eq!(all, [(false, p.read.as_str(), id, "poll"), (true, &p.write, id, "poll")]);

    let vote = json!({ "data": "0", "name": "x", "removed": 0 });
    for (method, path, body) in [("GET", "", Value::Null), ("PUT", "", json!({ "data": "x", "names": "none", "options": ["x"] })), 
        ("PUT", "/vote", vote.clone()), ("POST", "/options", json!({ "data": "x" })), ("DELETE", "/options/0", json!({ "version": 1, "ballots": [] }))] {
        assert_eq!(eve.call(method, &format!("{}{path}", p.path), body).0, 404, "{method} {path}");
    }
    assert_eq!((eve.link("PUT", id, "read", json!({ "kind": "poll" })).0, eve.link("DELETE", id, "write", Value::Null).0), (404, 404));

    let mut device = me.events(1).unwrap();
    let mut on_eve = eve.events(0).unwrap();
    assert!(device.next().unwrap().get("polls").is_none() && on_eve.next().unwrap().get("polls").is_none());
    let mut reader = visit(&me, &p.read);
    let mut ann = visit(&me, &format!("{}?voter={}", p.write, "a".repeat(32)));
    let mut bob = visit(&me, &format!("{}?voter={}", p.write, "b".repeat(32)));
    for live in [&mut reader, &mut ann, &mut bob] {
        let first = &live.next().unwrap()["poll"];
        assert_eq!((&first["version"], &first["since"], &first["ballots"]), (&json!(1), &json!(1), &json!([])));
    }

    // The results come after voting.
    let (status, voted) = p.vote(&me, 'a', "0", 0);
    let ballots = json!([{ "id": 1, "data": "0", "name": "name of a" }]);
    let voted = &voted["poll"];
    assert_eq!((status, &voted["votes"], &voted["answer"], &voted["ballots"]), (200, &json!(1), &json!("sushi is right"), &ballots));
    assert_eq!((&voted["mine"], &voted["write"]), (&json!({ "data": "0", "name": "name of a" }), &json!(true)));
    assert_eq!(&p.open(&me, 'a'), voted);
    for voter in ['b', 'X'] {
        let v = p.open(&me, voter);
        assert_eq!((&v["votes"], &v["results"], &v["answer"], &v["ballots"], &v["mine"]), (&json!(1), &json!(false), &Value::Null, &json!([]), &Value::Null));
    }
    let v = guest(&me, "GET", &format!("{}?voter={}", p.read, "a".repeat(32)), Value::Null).1["poll"].clone();
    assert_eq!((&v["results"], &v["ballots"], &v["mine"], &v["write"]), (&json!(true), &ballots, &Value::Null, &json!(false)));
    assert!(!v.to_string().contains(&"a".repeat(32)));
    for live in [&mut reader, &mut ann] {
        let v = &live.next().unwrap()["poll"];
        assert_eq!((&v["version"], &v["since"], &v["ballots"]), (&json!(2), &json!(1), &ballots));
    }
    let v = &bob.next().unwrap()["poll"];
    assert_eq!((&v["votes"], &v["results"], &v["answer"], &v["ballots"]), (&json!(1), &json!(false), &Value::Null, &json!([])));
    let e = device.next().unwrap();
    assert_eq!((&e["polls"][0]["id"], &e["polls"][0]["since"], &e["polls"][0]["ballots"], e.get("messages")), (&json!(id), &json!(1), &ballots, None));
    assert!(on_eve.quiet());

    // Another choice is still one vote. Whoever knows a part gets only the rest.
    p.vote(&me, 'b', "1", 0);
    assert_eq!(p.vote(&me, 'a', "1", 0).1["poll"]["votes"], 2);
    let since = |n: i64| guest(&me, "GET", &format!("{}?since={n}", p.read), Value::Null).1["poll"].clone();
    assert_eq!([3, 2, 99].map(|n| (since(n)["since"].as_i64().unwrap(), since(n)["ballots"].as_array().unwrap().len())), [(3, 1), (2, 2), (0, 2)]);

    // The account votes too, and nobody gets its vote for theirs.
    assert_eq!(me.call("PUT", &format!("{}/vote", p.path), vote.clone()).1["poll"]["mine"], json!({ "data": "0", "name": "x" }));
    let v = guest(&me, "GET", &p.write, Value::Null).1;
    assert_eq!((&v["poll"]["mine"], &v["poll"]["results"]), (&Value::Null, &json!(false)));
    assert_eq!(guest(&me, "PUT", &p.write, vote.clone()).0, 400);

    let as_ann = |token: &str| format!("{token}?voter={}", "a".repeat(32));
    assert_eq!((guest(&me, "PUT", &as_ann(&p.read), vote.clone()).0, guest(&me, "PUT", &as_ann("x"), vote.clone()).0), (403, 404));
    for wrong in [json!({ "data": "" }), json!({ "data": "x".repeat(1025) }), json!({ "name": null }), json!({ "name": "" }), json!({ "name": "x".repeat(1025) }), json!({ "removed": "x" })] {
        let mut body = vote.clone();
        wrong.as_object().unwrap().iter().for_each(|(k, v)| body[k] = v.clone());
        assert_eq!(guest(&me, "PUT", &as_ann(&p.write), body).0, 400, "{wrong}");
    }
    assert_eq!(guest(&me, "POST", &as_ann(&p.write), json!({ "data": "tacos" })).0, 403);
    // A checklist takes 120 changes a minute from a link. A poll has no such limit.
    assert!((0..150).all(|_| p.vote(&me, 'a', "0", 0).0 == 200));

    // Revoking the link to vote keeps the votes, also after a crash.
    server.crash_and_restart();
    assert_eq!(link("DELETE", "write").1["write"], Value::Null);
    let v = me.call("GET", &p.path, Value::Null).1;
    assert_eq!((&v["poll"]["write"], &v["poll"]["read"], &v["poll"]["votes"]), (&Value::Null, &json!(p.read), &json!(3)));
    assert_eq!((guest(&me, "GET", &p.write, Value::Null).0, guest(&me, "GET", &p.read, Value::Null).0), (404, 200));
    let mut reader = visit(&me, &p.read);
    reader.next();
    assert_eq!(link("DELETE", "read").0, 200);
    assert_eq!((reader.next(), reader.end().0), (Some(json!({ "over": true })), 1000));
    assert_eq!(me.call("GET", "/api/links", Value::Null).1, json!([]));
    assert_eq!(me.call("GET", &p.path, Value::Null).1["poll"]["votes"], 3);
    link("PUT", "read");
    assert_eq!(me.call("DELETE", &note, Value::Null).0, 204);
    assert_eq!((me.call("GET", &p.path, Value::Null).0, me.call("GET", "/api/links", Value::Null).1), (404, json!([])));
    let db = rusqlite::Connection::open(server.dir.join("noteheim.db")).unwrap();
    let left: i64 = db.query_row("SELECT (SELECT count(*) FROM poll) + (SELECT count(*) FROM poll_option) + (SELECT count(*) FROM ballot) + (SELECT count(*) FROM link)", [], |r| r.get(0)).unwrap();
    assert_eq!(left, 0);
}

#[test]
fn the_settings_of_a_poll() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let get = |token: &str| guest(&me, "GET", token, Value::Null).1["poll"].clone();
    let add = |token: &str, data: &str| guest(&me, "POST", &format!("{token}?voter={}", "a".repeat(32)), json!({ "data": data }));

    // Names only for the owner
    let p = poll(&me, json!({ "names": "owner" }));
    let mut live = visit(&me, &p.read);
    live.next();
    let voted = p.vote(&me, 'a', "0", 0).1["poll"]["ballots"].clone();
    for ballots in [&voted, &get(&p.read)["ballots"], &live.next().unwrap()["poll"]["ballots"]] {
        assert_eq!(ballots, &json!([{ "id": 1, "data": "0" }]));
    }
    assert_eq!(me.call("GET", &p.path, Value::Null).1["poll"]["ballots"][0]["name"], "name of a");

    let p = poll(&me, json!({ "names": "none", "revote": false }));
    let vote = |body: Value| guest(&me, "PUT", &format!("{}?voter={}", p.write, "a".repeat(32)), body).0;
    assert_eq!(p.vote(&me, 'a', "0", 0).0, 400, "nobody is asked for a name");
    assert_eq!((vote(json!({ "data": "0", "removed": 0 })), vote(json!({ "data": "1", "removed": 0 }))), (200, 403));

    let p = poll(&me, json!({ "adding": true }));
    let v = &add(&p.write, "tacos").1["poll"];
    assert_eq!((&v["version"], &v["results"], &v["options"][3]), (&json!(2), &json!(false), &json!({ "id": 3, "data": "tacos" })));
    assert_eq!([add(&p.read, "x").0, add(&p.write, "").0, add(&p.write, &"x".repeat(1025)).0], [403, 400, 400]);
    assert_eq!(me.call("POST", &format!("{}/options", p.path), json!({ "data": "stew" })).0, 200);
    assert_eq!((0..30).filter(|_| add(&p.write, "more").0 == 200).count(), 25);

    // After the end everybody sees the results and nobody votes.
    let soon = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64 + 1000;
    let p = poll(&me, json!({ "until": soon, "adding": true, "answer": "1" }));
    assert_eq!((p.vote(&me, 'a', "0", 0).0, p.open(&me, 'b')["results"].clone()), (200, json!(false)));
    sleep(Duration::from_millis(1100));
    let v = p.open(&me, 'b');
    assert_eq!((&v["over"], &v["results"], &v["answer"], &v["ballots"][0]["data"]), (&json!(true), &json!(true), &json!("1"), &json!("0")));
    assert_eq!((p.vote(&me, 'b', "0", 0).0, add(&p.write, "x").0), (403, 403));
    assert_eq!(me.call("PUT", &format!("{}/vote", p.path), json!({ "data": "0", "name": "x", "removed": 0 })).0, 403);

    let id = me.send("another");
    let path = format!("/api/messages/{id}/poll");
    for wrong in [json!({ "data": "" }), json!({ "data": "x".repeat(4097) }), json!({ "names": "some" }), json!({ "answer": "x".repeat(1025) }), json!({ "options": [] }), json!({ "options": [""] }),
        json!({ "options": ["x".repeat(1025)] }), json!({ "options": vec!["a"; 13] })] {
        let mut body = json!({ "data": "question", "names": "all", "options": ["a"] });
        wrong.as_object().unwrap().iter().for_each(|(k, v)| body[k] = v.clone());
        assert_eq!(me.call("PUT", &path, body).0, 400);
    }
    assert_eq!(me.call("GET", &path, Value::Null), (200, json!({ "poll": null })));
    assert_eq!(me.link("PUT", &id, "read", json!({ "kind": "poll" })).0, 404, "it hasn't started");
}

#[test]
fn a_deleted_option_takes_its_votes_with_it() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let p = poll(&me, json!({ "revote": false }));
    p.vote(&me, 'a', "0", 0);
    p.vote(&me, 'b', "0 and 1", 0);
    let remove = |n: i64, version: i64, ballots: Value| me.call("DELETE", &format!("{}/options/{n}", p.path), json!({ "version": version, "ballots": ballots, "since": version }));
    let mut ann = visit(&me, &format!("{}?voter={}", p.write, "a".repeat(32)));
    ann.next();
    let (status, v) = remove(0, 2, json!([1]));
    assert_eq!((status, &v["poll"]["version"]), (409, &json!(3)), "a vote came in between");
    let (status, v) = remove(0, 3, json!([1]));
    let v = &v["poll"];
    assert_eq!((status, &v["version"], &v["removed"], &v["votes"], &v["since"], v["ballots"].as_array().unwrap().len()), (200, &json!(4), &json!(4), &json!(1), &json!(0), 1));
    let v = &ann.next().unwrap()["poll"];
    assert_eq!((&v["removed"], &v["results"]), (&json!(4), &json!(false)));

    // Ann votes again, although votes can't be changed. Her page didn't know about it.
    let (status, v) = p.vote(&me, 'a', "0", 0);
    assert_eq!((status, &v["poll"]["removed"], &v["poll"]["mine"]), (409, &json!(4), &Value::Null));
    assert_eq!((p.vote(&me, 'a', "1", 4).0, p.vote(&me, 'b', "1", 4).0), (200, 403));

    let many = json!((1000..11000).collect::<Vec<_>>());
    assert_eq!([remove(0, 5, json!([])).0, remove(2, 5, many).0, remove(1, 6, json!([])).0], [404, 200, 400]);
}

#[test]
fn live_locations_pass_through_and_are_never_stored() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    me.call("POST", "/api/users", json!({ "name": "eve", "auth": auth("password1") }));
    let (phone, laptop, eve) = (&me, server.client("/api/login", "me"), server.client("/api/login", "eve"));
    let id = phone.send("start");
    let live = |data: &str| json!({ "live": { "id": id, "data": data } });
    let watch = |first: bool| json!({ "watch": { "id": id, "first": first } });
    let mut on_phone = phone.events(1).unwrap();
    let mut on_laptop = laptop.events(1).unwrap();
    let mut on_eve = eve.events(0).unwrap();
    (on_phone.next(), on_laptop.next(), on_eve.next());

    // It reaches the other devices of the account and nobody else.
    on_laptop.say(watch(true));
    assert_eq!(on_phone.next().unwrap(), watch(true));
    on_phone.say(live(&"p".repeat(1024)));
    assert_eq!(on_laptop.next().unwrap(), live(&"p".repeat(1024)));
    let mut wrong = phone.events(1).unwrap();
    wrong.next();
    wrong.say(live(&"x".repeat(1025)));
    assert_eq!(wrong.end().0, 1008);

    // A link, first refused to others.
    let now = || std::time::UNIX_EPOCH.elapsed().unwrap().as_millis() as i64;
    let link = |c: &Client, data: &str, until: Value| c.link("PUT", &id, "read", json!({ "kind": "place", "data": data, "until": until }));
    assert_eq!((link(&eve, "x", Value::Null).0, link(phone, "", Value::Null).0, link(phone, &"x".repeat(17000), Value::Null).0), (404, 400, 413));
    let token = link(phone, "sealed", json!(now() + 60_000)).1["read"].as_str().unwrap().to_string();
    assert_eq!(guest(&me, "GET", &token, Value::Null), (200, json!({ "data": "sealed" })));
    assert_eq!(guest(&me, "GET", &format!("{token}/file"), Value::Null).0, 404);
    let all = phone.call("GET", "/api/links", Value::Null).1;
    assert_eq!((&all[0]["file_id"], &all[0]["message_id"], &all[0]["token"], &all[0]["kind"]), (&Value::Null, &json!(id), &json!(token), &json!("place")));
    assert_eq!(eve.call("GET", "/api/links", Value::Null).1, json!([]));

    // Whoever looks says so, gets the positions and nothing else, until the link is revoked.
    let mut visitor = visit(&me, &token);
    visitor.say("watch");
    assert_eq!(on_phone.next().unwrap(), watch(true));
    phone.send("a secret note");
    on_eve.say(live("forged"));
    on_phone.say(live("place-2"));
    assert_eq!(visitor.next().unwrap(), json!({ "live": "place-2" }));
    visitor.say("watch"); // too soon to say it again
    visitor.say("ping");
    assert_eq!(visitor.next().unwrap(), "pong");
    let changed = link(phone, "changed", json!(now() + 50_000)).1;
    assert_eq!((&changed["read"], &guest(&me, "GET", &token, Value::Null).1["data"]), (&json!(token), &json!("changed")), "one link for a note");
    assert_eq!(phone.link("DELETE", &id, "read", Value::Null).0, 200);
    assert_eq!((visitor.next().unwrap(), visitor.end().0), (json!({ "over": true }), 1000));
    assert_eq!((guest(&me, "GET", &token, Value::Null).0, visit(&me, &token).end().0), (404, 4404));

    // Over, even if the device can't say so.
    let token = link(phone, "sealed", json!(now() + 1000)).1["read"].as_str().unwrap().to_string();
    let mut visitor = visit(&me, &token);
    assert_eq!(guest(&me, "GET", &token, Value::Null).0, 200);
    sleep(Duration::from_millis(1100));
    assert_eq!((guest(&me, "GET", &token, Value::Null).0, visit(&me, &token).end().0), (404, 4404));
    visitor.say("watch");
    assert_eq!(visitor.next().unwrap(), json!({ "over": true }));
    assert_eq!(phone.call("GET", "/api/links", Value::Null).1, json!([]));
    // A place that stays has a link without an end, but nothing to follow. It goes away with the note.
    link(phone, "sealed", Value::Null);
    assert_eq!((guest(&me, "GET", &token, Value::Null).0, visit(&me, &token).end().0), (200, 4404));
    phone.call("DELETE", &format!("/api/messages/{id}"), Value::Null);
    assert_eq!(guest(&me, "GET", &token, Value::Null).0, 404);
    let disk: Vec<u8> = ["noteheim.db", "noteheim.db-wal"].iter().flat_map(|f| std::fs::read(server.dir.join(f)).unwrap_or_default()).collect();
    assert!(!disk.windows(6).any(|w| w == b"place-"));
    let hers = eve.send("hers");
    assert_eq!(on_eve.next().unwrap()["messages"][0]["id"], json!(hers), "nothing before it");
}

#[test]
fn a_public_link_has_a_limited_number_of_visitors() {
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let id = me.send("list");
    let link = |which: &str| me.link("PUT", &id, which, json!({ "kind": "note", "data": "x", "seq": 1 })).1[which].as_str().unwrap().to_string();
    let (read, write) = (link("read"), link("write"));
    let mut open: Vec<_> = (0..50).map(|_| visit(&me, &read)).collect();
    assert!(open.iter_mut().all(|v| v.next().is_some()));
    let (code, reason) = visit(&me, &read).end();
    assert!(code == 4429 && reason.contains("Too many"));
    assert!(visit(&me, &write).next().is_some(), "each link has its own");
    open.pop();
    eventually("nobody else can look", || visit(&me, &read).next().is_some());
}

/// Answers one request like a browser maker's push service, and returns its headers and body.
fn push_service(listener: &TcpListener, status: &str) -> (String, Vec<u8>) {
    let (mut tcp, _) = listener.accept().unwrap();
    let mut reader = BufReader::new(tcp.try_clone().unwrap());
    let mut head = String::new();
    while !head.ends_with("\r\n\r\n") {
        reader.read_line(&mut head).unwrap();
    }
    let head = head.to_lowercase();
    let length = head.lines().find_map(|l| l.strip_prefix("content-length: ")).unwrap().parse().unwrap();
    let mut body = vec![0; length];
    reader.read_exact(&mut body).unwrap();
    write!(tcp, "HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
    (head, body)
}

#[test]
fn reminders_wake_up_browsers_that_asked_for_it() {
    use base64ct::{Base64UrlUnpadded as Base64Url, Encoding};
    use ring::{agreement, rand::SystemRandom, signature};
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let now = || std::time::UNIX_EPOCH.elapsed().unwrap().as_millis() as i64;
    let times = || -> Vec<i64> {
        let db = rusqlite::Connection::open(server.dir.join("noteheim.db")).unwrap();
        let mut q = db.prepare("SELECT push_at FROM message WHERE push_at IS NOT NULL ORDER BY push_at").unwrap();
        let rows = q.query_map([], |r| r.get(0)).unwrap();
        rows.map(Result::unwrap).collect()
    };
    let forgotten = || (0..100).any(|_| times().is_empty() || { sleep(Duration::from_millis(20)); false });
    let status = me.call("GET", "/api/push", Value::Null).1;
    let mut events = me.events(0).unwrap();
    assert_eq!(events.next().unwrap()["push"], false);
    // The devices hear about it, among the notes.
    let mut told = |on: bool| assert_eq!(events.find(|e| !e["push"].is_null()).unwrap(), json!({ "push": on }));

    let path = format!("/api/messages/{}", me.send("milk"));
    let seq = me.list("")[0]["seq"].clone();
    // A reminder is not an edit, a changed text is.
    let m = me.call("PATCH", &path, json!({ "data": "milk at 5", "seq": seq })).1;
    assert_eq!(m["edited_at"], Value::Null);
    let m = me.call("PATCH", &path, json!({ "data": "oat milk at 5", "seq": m["seq"], "edited": true })).1;
    assert!(m["edited_at"].is_i64());
    // Nobody asked for a push, so the server doesn't keep a time even if it gets one.
    let m = me.call("PATCH", &path, json!({ "data": "oat milk at 5", "seq": m["seq"], "push_at": now() + 600_000 })).1;
    assert!(forgotten());

    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
    let browser = agreement::EphemeralPrivateKey::generate(&agreement::ECDH_P256, &SystemRandom::new()).unwrap();
    let public = browser.compute_public_key().unwrap();
    let subscribe = |c: &Client, endpoint: &str, reminders: Value| {
        let keys = (Base64Url::encode_string(public.as_ref()), Base64Url::encode_string(&[7; 16]));
        c.call("PUT", "/api/push", json!({ "endpoint": endpoint, "p256dh": keys.0, "auth": keys.1, "reminders": reminders })).0
    };
    assert_eq!(subscribe(&me, "https://192.168.1.1/", json!([])), 400);
    let id = m["id"].clone();
    let at = now() + 1500;
    // The second one is from an old version of the note, and another one isn't ours.
    assert_eq!(subscribe(&me, &format!("{origin}/a"), json!([{ "id": id, "seq": m["seq"], "at": at }, { "id": id, "seq": seq, "at": at + 1 }])), 204);
    assert_eq!(times(), [at]);
    told(true);

    let (head, body) = push_service(&listener, "201 Created");
    assert!((at..at + 1000).contains(&now()), "{} ms late", now() - at);
    assert!(head.starts_with("post /a ") && head.contains("content-encoding: aes128gcm") && head.contains("ttl: 86400"), "{head}");
    assert!(times().is_empty());
    assert!(!String::from_utf8_lossy(&body).contains("milk"));
    assert_eq!(body.len(), 86 + 2821 + 16);

    // What the browser does with it, according to RFC 8291.
    let hmac = |key: &[u8], parts: &[&[u8]]| ring::hmac::sign(&ring::hmac::Key::new(ring::hmac::HMAC_SHA256, key), &parts.concat());
    let text = agreement::agree_ephemeral(browser, &agreement::UnparsedPublicKey::new(&agreement::ECDH_P256, &body[21..86]), |secret| {
        let shared = hmac(hmac(&[7; 16], &[secret]).as_ref(), &[b"WebPush: info\0", public.as_ref(), &body[21..86], &[1]]);
        let root = hmac(&body[..16], &[shared.as_ref()]);
        let key = hmac(root.as_ref(), &[b"Content-Encoding: aes128gcm\0\x01"]);
        let nonce = hmac(root.as_ref(), &[b"Content-Encoding: nonce\0\x01"]);
        let key = ring::aead::LessSafeKey::new(ring::aead::UnboundKey::new(&ring::aead::AES_128_GCM, &key.as_ref()[..16]).unwrap());
        let mut data = body[86..].to_vec();
        let nonce = ring::aead::Nonce::try_assume_unique_for_key(&nonce.as_ref()[..12]).unwrap();
        key.open_in_place(nonce, ring::aead::Aad::empty(), &mut data).unwrap().to_vec()
    })
    .unwrap();
    let end = text.iter().rposition(|b| *b != 0).unwrap();
    assert_eq!(text[end], 2);
    assert_eq!(serde_json::from_slice::<Value>(&text[..end]).unwrap(), json!({ "id": id, "data": "oat milk at 5" }));

    // The key of the server is stable, and it signs the request. Headers were lowercased, so this one is read again.
    assert_eq!(me.call("GET", "/api/push", Value::Null).1["key"], status["key"]);
    let raw = spawn({
        let listener = listener.try_clone().unwrap();
        move || {
            let (tcp, _) = listener.accept().unwrap();
            let lines = BufReader::new(tcp.try_clone().unwrap()).lines().map_while(Result::ok);
            let line = lines.take_while(|l| !l.is_empty()).find(|l| l.to_lowercase().starts_with("authorization")).unwrap();
            write!(&tcp, "HTTP/1.1 410 Gone\r\nContent-Length: 0\r\n\r\n").unwrap();
            line
        }
    });
    let later = me.call("PATCH", &path, json!({ "data": "later", "seq": m["seq"], "push_at": now() + 100_000 })).1;
    assert_eq!(times().len(), 1);
    // The time is over already, for example because the phone was offline when it was set.
    let other = format!("/api/messages/{}", me.send("other"));
    let seq = later["seq"].as_i64().unwrap() + 1;
    me.call("PATCH", &other, json!({ "data": "other", "seq": seq, "push_at": now() - 5 }));
    let line = raw.join().unwrap();
    let (token, key) = line.split_once("vapid t=").unwrap().1.split_once(", k=").unwrap();
    assert_eq!(status["key"], key);
    let (signed, signature) = token.rsplit_once('.').unwrap();
    signature::UnparsedPublicKey::new(&signature::ECDSA_P256_SHA256_FIXED, Base64Url::decode_vec(key).unwrap())
        .verify(signed.as_bytes(), &Base64Url::decode_vec(signature).unwrap())
        .unwrap();
    let claims: Value = serde_json::from_slice(&Base64Url::decode_vec(signed.split_once('.').unwrap().1).unwrap()).unwrap();
    assert_eq!(claims["aud"], origin);

    // The browser is gone, and with it the time of the other reminder.
    assert!(forgotten());
    told(false);

    // The same happens when it is turned off, and when the device is signed out.
    let web = server.client("/api/login", "me");
    for off in ["DELETE /api/push", "POST /api/logout"] {
        assert_eq!(subscribe(&web, &format!("{origin}/b"), json!([])), 204);
        told(true);
        let m = me.list("").into_iter().find(|m| m["data"] == "later").unwrap();
        me.call("PATCH", &path, json!({ "data": "later", "seq": m["seq"], "push_at": now() + 100_000 }));
        assert_eq!(times().len(), 1);
        let (method, path) = off.split_once(' ').unwrap();
        assert_eq!(web.call(method, path, Value::Null).0, 204);
        told(false);
        assert!(forgotten());
    }
}

/// What app.noteheim.com and GitHub answer, and what they were asked.
struct Releases {
    env: Vec<(&'static str, String)>,
    asked: Arc<Mutex<Vec<String>>>,
}

/// Offers `program` as version 0.9.0. The signature is the one of `signed`.
fn releases(program: &str, signed: &str) -> Releases {
    use base64ct::{Base64, Encoding};
    use ring::signature::{Ed25519KeyPair, KeyPair};
    // The format of minisign, once more in base64, as Tauri has it.
    let key = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
    let line = |secret: &[u8]| Base64::encode_string(&[b"Ed12345678", secret].concat());
    let signature = key.sign(signed.as_bytes());
    let whole = key.sign(&[signature.as_ref(), b"test"].concat());
    let signature = format!("untrusted comment: x\n{}\ntrusted comment: test\n{}\n", line(signature.as_ref()), Base64::encode_string(whole.as_ref()));
    let key = format!("untrusted comment: x\n{}\n", line(key.public_key().as_ref()));

    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let offer = json!({ "version": "0.9.0", "url": format!("{url}/file"), "signature": Base64::encode_string(signature.as_bytes()) }).to_string();
    let env = vec![("NOTEHEIM_UPDATE_URL", format!("{url}/update")), ("NOTEHEIM_UPDATE_KEY", Base64::encode_string(key.as_bytes()))];
    let (asked, program) = (Arc::new(Mutex::new(vec![])), program.to_string());
    let list = asked.clone();
    spawn(move || {
        for tcp in listener.incoming().map_while(Result::ok) {
            let request: Vec<_> = BufReader::new(&tcp).lines().map_while(Result::ok).take_while(|l| !l.is_empty()).collect();
            let body = if request[0].contains("/file") { &program } else { &offer };
            list.lock().unwrap().push(request.join("\n"));
            let _ = write!(&tcp, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
        }
    });
    Releases { env, asked }
}

fn eventually(what: &str, mut f: impl FnMut() -> bool) {
    let t = Instant::now();
    while !f() {
        assert!(t.elapsed() < Duration::from_secs(10), "{what}");
        sleep(Duration::from_millis(20));
    }
}

#[test]
fn updates_itself_and_keeps_everything() {
    // Stands in for the new version: leaves a trace, then does the same as the old one.
    let program = format!("#!/bin/sh\necho ran >> \"$NOTEHEIM_DATA/ran\"\nexec '{}' \"$@\"\n", env!("CARGO_BIN_EXE_noteheim"));
    let releases = releases(&program, &program);
    let mut server = Server::start_with(releases.env.clone());
    let pid = server.child.id();
    let ran = |dir: &PathBuf| std::fs::read_to_string(dir.join("ran")).map_or(0, |s| s.lines().count());
    eventually("the new version didn't start", || ran(&server.dir) == 1);
    eventually("the new version doesn't listen", || TcpStream::connect(("127.0.0.1", server.port)).is_ok());
    assert!(server.child.try_wait().unwrap().is_none(), "Docker would see that the server has stopped");
    assert_eq!(server.child.id(), pid);
    let me = server.client("/api/setup", "me");
    me.send("oat milk");

    // Only what is needed, and always the same id.
    let first = releases.asked.lock().unwrap()[0].clone();
    assert!(first.starts_with(&format!("GET /update/server-{}/{} ", std::env::consts::ARCH, env!("CARGO_PKG_VERSION"))), "{first}");
    let id = std::fs::read_to_string(server.dir.join("update/id")).unwrap();
    assert!(id.len() == 36 && first.contains(&id));
    assert!(releases.asked.lock().unwrap().iter().filter(|r| r.contains("/update/")).all(|r| r.contains(&id)));

    // After a restart it goes on as the new version, without downloading it again.
    server.crash_and_restart();
    assert_eq!(ran(&server.dir), 2);
    assert_eq!(me.list("").len(), 1);
    assert_eq!(releases.asked.lock().unwrap().iter().filter(|r| r.contains("/file")).count(), 1);

    // The commands for people do too.
    let out = Command::new(env!("CARGO_BIN_EXE_noteheim")).args(["erase", "me"]).env("NOTEHEIM_DATA", &server.dir).envs(server.env.clone())
        .stdin(Stdio::null()).output().unwrap();
    assert!(String::from_utf8_lossy(&out.stderr).contains("Nothing was deleted"));
    assert_eq!(ran(&server.dir), 3);
}

#[test]
fn a_changed_update_is_never_run() {
    let releases = releases("#!/bin/sh\ntouch \"$NOTEHEIM_DATA/ran\"\n", "#!/bin/sh\n");
    let mut server = Server::start_with(releases.env.clone());
    let asked = || releases.asked.lock().unwrap().iter().any(|r| r.contains("/file"));
    eventually("nothing was downloaded", || asked() && !server.dir.join("update/noteheim-0.9.0").exists());
    sleep(Duration::from_millis(300));
    server.client("/api/setup", "me").send("still here");
    server.crash_and_restart();
    server.client("/api/login", "me").send("still here");
    assert!(!server.dir.join("ran").exists());
}

/// A server that runs on another version's data would lose it. It must not even tidy up, the previous version goes on with it.
#[test]
fn goes_back_when_an_update_does_not_start() {
    let program = format!("#!/bin/sh\necho ran >> \"$NOTEHEIM_DATA/ran\"\nNOTEHEIM_DATA=\"$NOTEHEIM_DATA/old\" exec '{}'\n", env!("CARGO_BIN_EXE_noteheim"));
    let releases = releases(&program, &program);
    let mut server = Server::start();
    server.child.kill().unwrap();
    server.env = releases.env.clone();

    // As 0.2 leaves it when it's killed, with a note that is only in the log.
    let old = server.dir.join("old");
    let file = |name: &str| std::fs::read(old.join(name)).unwrap();
    std::fs::create_dir_all(old.join("files")).unwrap();
    let db = rusqlite::Connection::open(server.dir.join("before.db")).unwrap();
    db.execute_batch("PRAGMA journal_mode = WAL; CREATE TABLE message (data TEXT); PRAGMA user_version = 10; PRAGMA wal_checkpoint; INSERT INTO message VALUES ('oat milk')").unwrap();
    for end in ["", "-wal"] {
        std::fs::copy(server.dir.join(format!("before.db{end}")), old.join(format!("noteheim.db{end}"))).unwrap();
    }
    let before = (file("noteheim.db"), file("noteheim.db-wal"));
    assert!(!before.1.is_empty());
    let out = Command::new(env!("CARGO_BIN_EXE_noteheim")).env("NOTEHEIM_DATA", &old).env("NOTEHEIM_UPDATES", "off").output().unwrap();
    assert!(!out.status.success() && String::from_utf8_lossy(&out.stderr).contains("another version"));
    assert!((file("noteheim.db"), file("noteheim.db-wal")) == before);

    // Docker starts it again every time. The broken version may be gone before anybody can connect.
    for _ in 0..4 {
        eventually("the broken version didn't stop", || server.child.try_wait().unwrap().is_some());
        server.child = Server::launch(&server.dir, server.port, &server.env);
    }
    eventually("the previous version doesn't go on", || TcpStream::connect(("127.0.0.1", server.port)).is_ok());
    sleep(Duration::from_millis(300)); // it has asked again, and leaves the broken one alone
    server.client("/api/setup", "me").send("still here");
    assert_eq!(std::fs::read_to_string(server.dir.join("ran")).unwrap().lines().count(), 3);
    assert!((file("noteheim.db"), file("noteheim.db-wal")) == before);
}

#[test]
fn asks_nobody_when_updates_are_off() {
    for off in ["off", "false", "OFF"] {
        let mut releases = releases("", "");
        releases.env.push(("NOTEHEIM_UPDATES", off.into()));
        let server = Server::start_with(releases.env.clone());
        sleep(Duration::from_millis(300));
        assert!(releases.asked.lock().unwrap().is_empty());
        assert!(!server.dir.join("update").exists());
    }
}

/// Our app rings by itself, so it gets a changed reminder right away and the server never needs the time.
#[test]
fn closed_apps_get_changed_reminders_right_away() {
    use base64ct::{Base64UrlUnpadded as Base64Url, Encoding};
    use ring::{agreement, rand::SystemRandom};
    let server = Server::start();
    let me = server.client("/api/setup", "me");
    let phone = server.client("/api/login", "me");
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
    let key = agreement::EphemeralPrivateKey::generate(&agreement::ECDH_P256, &SystemRandom::new()).unwrap();
    let public = Base64Url::encode_string(key.compute_public_key().unwrap().as_ref());
    for (c, name) in [(&me, "mine"), (&phone, "phone")] {
        let s = json!({ "endpoint": format!("{origin}/{name}"), "p256dh": public, "auth": Base64Url::encode_string(&[7; 16]), "reminders": [], "app": true });
        assert_eq!(c.call("PUT", "/api/push", s).0, 204);
    }
    assert_eq!(me.events(0).unwrap().next().unwrap()["push"], false);

    let path = format!("/api/messages/{}", me.send("milk"));
    let seq = me.list("")[0]["seq"].clone();
    let m = me.call("PATCH", &path, json!({ "data": "no reminder", "seq": seq })).1;
    // Only the other device gets it, and only when the reminder has changed.
    for (method, path, body) in [
        ("PATCH", path.clone(), json!({ "data": "milk at 5", "seq": m["seq"], "wake": true })),
        ("DELETE", format!("{path}?wake=1"), Value::Null),
    ] {
        assert!(me.call(method, &path, body).0 < 300);
        let (head, body) = push_service(&listener, "201 Created");
        assert!(head.starts_with("post /phone ") && head.contains("ttl: 2419200"), "{head}");
        assert_eq!(body.len(), 86 + 2821 + 16);
    }
    listener.set_nonblocking(true).unwrap();
    sleep(Duration::from_millis(200));
    assert!(listener.accept().is_err());
}
