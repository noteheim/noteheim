//! Everybody who is connected. A change reaches the devices of its account and whoever has one of its links open, and
//! wakes nobody else.
use crate::socket::{text, Event};
use axum::body::Bytes;
use serde_json::json;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex, PoisonError},
};
use tokio::sync::mpsc::{channel, Receiver, Sender};

/// Events that wait for a slow connection. After that it's closed, and the device gets everything when it's back.
const QUEUE: usize = 64;
/// Sockets of one session, which are the tabs of a browser.
const TABS: usize = 20;

pub struct Peer {
    /// Of a device.
    pub session: i64,
    /// What a visitor came with: the link that may change something, and who they are in a poll.
    pub write: bool,
    pub voter: String,
    /// They have voted or may only look, so they see the results of the poll.
    pub results: bool,
    events: Sender<Event>,
}

/// By account and target of the link, which is empty for the account's own devices.
#[derive(Default)]
pub struct Hub(Mutex<HashMap<(i64, String), Vec<Peer>>>);

impl Hub {
    /// What each of them gets, if anything. Whoever is gone or too slow is forgotten.
    pub fn each(&self, user: i64, target: &str, mut f: impl FnMut(&mut Peer) -> Option<Event>) {
        let mut hub = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        let key = (user, target.to_string());
        let Some(peers) = hub.get_mut(&key) else { return };
        peers.retain_mut(|p| match f(p) {
            Some(e) => {
                let last = matches!(e, Event::Close(..));
                p.events.try_send(e).is_ok() && !last
            }
            None => !p.events.is_closed(),
        });
        if peers.is_empty() {
            hub.remove(&key);
        }
    }

    pub fn tell(&self, user: i64, target: &str, message: &Bytes) {
        self.each(user, target, |_| Some(Event::Text(message.clone())));
    }

    /// There are new notes with the numbers after `before` up to `last`.
    pub fn notes(&self, user: i64, before: i64, last: i64, from: Option<String>) {
        let from: Option<Arc<str>> = from.map(Into::into);
        self.each(user, "", |_| Some(Event::Notes { before, last, from: from.clone() }));
    }

    pub fn anybody(&self, user: i64, target: &str) -> bool {
        let mut n = 0;
        self.each(user, target, |_| {
            n += 1;
            None
        });
        n > 0
    }

    pub fn device(&self, user: i64, session: i64) -> Receiver<Event> {
        let mut open = 1;
        self.each(user, "", |p| {
            open += (p.session == session) as usize;
            None
        });
        self.each(user, "", |p| {
            let close = p.session == session && open > TABS;
            open -= close as usize;
            close.then_some(Event::Close(1008, "Too many tabs"))
        });
        self.join(user, "", |events| Peer { session, write: false, voter: String::new(), results: false, events })
    }

    /// None if there are too many already.
    pub fn visitor(&self, user: i64, target: &str, write: bool, voter: String, results: bool, max: usize) -> Option<Receiver<Event>> {
        let mut open = 0;
        self.each(user, target, |p| {
            open += (p.write == write) as usize;
            None
        });
        (open < max).then(|| self.join(user, target, |events| Peer { session: 0, write, voter, results, events }))
    }

    fn join(&self, user: i64, target: &str, peer: impl FnOnce(Sender<Event>) -> Peer) -> Receiver<Event> {
        let (events, queue) = channel(QUEUE);
        let mut hub = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        hub.entry((user, target.to_string())).or_default().push(peer(events));
        queue
    }

    /// Of these sessions of an account.
    pub fn sign_out(&self, user: i64, which: impl Fn(i64) -> bool) {
        self.each(user, "", |p| which(p.session).then_some(Event::Close(4401, "Please sign in")));
    }

    /// One of the links to something doesn't work anymore.
    pub fn over(&self, user: i64, target: &str, write: bool) {
        let over = text(&json!({ "over": true }));
        self.each(user, target, |p| (p.write == write).then(|| Event::Text(over.clone())));
        self.each(user, target, |p| (p.write == write).then_some(Event::Close(1000, "Over")));
    }

    /// An account and all its links are gone.
    pub fn forget(&self, user: i64) {
        let open: Vec<String> = self.0.lock().unwrap_or_else(PoisonError::into_inner).keys().filter(|k| k.0 == user).map(|k| k.1.clone()).collect();
        self.sign_out(user, |_| true);
        for target in open.iter().filter(|t| !t.is_empty()) {
            [true, false].iter().for_each(|write| self.over(user, target, *write));
        }
    }

    /// Everybody connects again, and is asked again who they are.
    pub fn restart(&self) {
        for (_, peers) in self.0.lock().unwrap_or_else(PoisonError::into_inner).drain() {
            peers.iter().for_each(|p| drop(p.events.try_send(Event::Close(1012, "Connect again"))));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_change_wakes_only_those_it_is_for() {
        let hub = Hub::default();
        let mut mine = hub.device(1, 10);
        let mut others = [
            hub.device(2, 20),
            hub.visitor(1, "a", false, String::new(), false, 9).unwrap(),
            hub.visitor(2, "b", false, String::new(), false, 9).unwrap(),
        ];
        hub.notes(1, 0, 1, None);
        assert!(mine.try_recv().is_ok() && others.iter_mut().all(|o| o.try_recv().is_err()));
        hub.over(1, "b", false);
        assert!(mine.try_recv().is_err() && others.iter_mut().all(|o| o.try_recv().is_err() && !o.is_closed()));
        hub.over(1, "a", false);
        hub.sign_out(1, |s| s == 10);
        assert_eq!((mine.is_closed(), others.each_ref().map(|o| o.is_closed())), (true, [false, true, false]));
        // Nothing is left of whoever has gone.
        drop((mine, others));
        hub.notes(2, 0, 1, None);
        hub.tell(2, "b", &Bytes::new());
        assert!(hub.0.lock().unwrap().is_empty());
    }

    #[test]
    fn whoever_is_too_slow_is_dropped() {
        let hub = Hub::default();
        let _slow = hub.device(1, 10);
        (0..QUEUE + 1).for_each(|_| hub.notes(1, 0, 1, None));
        assert!(!hub.anybody(1, ""));
    }
}
