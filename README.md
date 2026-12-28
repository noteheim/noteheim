<p align="center"><a href="https://noteheim.com/download"><img src="assets/hero.webp" width="100%" alt="Noteheim, an end-to-end encrypted notes app. The same chat with notes, photos and files is open on a laptop and on an Android phone"></a></p>

<h1 align="center">End-to-end encrypted notes, like a chat with yourself</h1>

<p align="center"><a href="https://noteheim.com/download"><img src="assets/download.svg" alt="Download Noteheim for Android, iPhone, Windows, macOS and Linux"></a></p>

<p align="center">
  <a href="https://github.com/noteheim/noteheim/releases/latest"><img src="https://img.shields.io/github/v/release/noteheim/noteheim?label=release&color=F6B21B&labelColor=1C2326" alt="Latest release"></a>&nbsp;
  <a href="#your-server-cant-read-your-notes"><img src="https://img.shields.io/badge/encryption-end--to--end,_post--quantum-F6B21B?labelColor=1C2326" alt="Encryption: end-to-end, post-quantum"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/pkgs/container/noteheim"><img src="https://img.shields.io/badge/docker_image-4.5_MB-F6B21B?labelColor=1C2326" alt="Docker image: 4.5 MB"></a>&nbsp;
  <a href="scripts/memory.sh"><img src="https://img.shields.io/badge/server_RAM-~5_MB-F6B21B?labelColor=1C2326" alt="Server RAM: about 5 MB with 10 devices"></a>&nbsp;
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F6B21B?labelColor=1C2326" alt="License: GPL-3.0"></a>
</p>

<p align="center">
  <a href="https://app.noteheim.com">Create free account</a> ·
  <a href="#your-server-cant-read-your-notes">Encryption</a> ·
  <a href="#install-the-server-with-docker">Self-hosting</a> ·
  <a href="https://noteheim.com">Website</a>
</p>

Noteheim syncs links, photos, files and lists between your devices. Run the server yourself, or use [Noteheim Cloud](https://noteheim.com/#plans) with 1 GB for free. Neither can read your notes.

- **Encrypted on your device, always.** Text, files, their names and reminders. There's no switch to forget and no extra passphrase.
- **Voice memos and locations** are encrypted too. Your device can turn memos into text by itself, and a live location is sent only while somebody looks at it.
- **Snippets** for longer texts in Markdown, with a page of their own to read and write them. A link lets anyone read one.
- **Checklists** you can share with a link, only to look or to change together. Nobody else needs an account.
- **Polls** anyone can vote in with a link, with names or anonymous. The server counts who has voted, but can't see for what.
- **A tiny server.** One Rust binary with SQLite, about 5 MB of RAM with 10 devices connected. A Raspberry Pi is more than enough.
- **Fast apps without Electron.** Native Android in Kotlin, and Windows, macOS and Linux apps up to 7 MB. They open in under 0.5 s.
- **Works offline**, search too. On one device you don't even need an account.
- **Open source.** On your own server you get every feature for free, for as many people as you want.

It's a self-hosted alternative to [Telegram Saved Messages](https://noteheim.com/telegram-saved-messages-alternative), [WhatsApp messages to yourself](https://noteheim.com/whatsapp-message-yourself-alternative), [Signal Note to Self](https://noteheim.com/signal-note-to-self-alternative) and [Google Keep](https://noteheim.com/google-keep-alternative).

## Your server can't read your notes

| | On your devices | On the server |
|---|---|---|
| A note | oat milk, eggs, coffee beans, AA batteries | `plKWG7hkl/ucdeALvxh8HlYieZmMeGAqOIv0...` |
| A file | Boarding pass CRL.pdf | `a25d8497-37fb-4d76-b741-b04a47742b17`, encrypted inside |
| The key to it all | kept, so you don't type the password again | encrypted with your password, the server never knows it |

So a stolen disk, a leaked backup or a copy of your rented VPS doesn't give away your notes.

Notes and files are encrypted with AES-256-GCM. The key is random and locked with your password through Argon2id. None of that is public-key cryptography, which quantum computers are expected to break. All of it is in [crypto.ts](web/src/lib/crypto.ts).

What to know before you trust it:

- The server sees account and device names, when notes were written, how many notes and files there are and how big, and which files and notes have a public link.
- The web app comes from the server, so whoever controls the server could change it to steal your password. The Android and desktop apps don't have this problem.
- Whoever has the server's data can try to guess the password, so choose a long one.
- If you forget the password and have no signed-in device left, nobody can recover the notes.
- Maps come from [OpenFreeMap](https://openfreemap.org), which sees your IP address and roughly what area you look at. Turn off "Show maps right away" in Settings to load them only after a tap.
- While you share a live location, the server can tell when somebody looks at it and whether you move, but not where you are.
- Whoever has the link that can change a checklist can also empty it. The server sees when they change it, but not what.
- Whoever has the voting link of a poll can vote again from another browser. The server sees when somebody votes, but not their name or choice.
- Transcripts are made on your device. Turning them on downloads the languages you choose from GitHub.
- Update checks send anonymous stats. To stop them, turn off "Check for updates" in Settings of the apps, and set `NOTEHEIM_UPDATES=off` on the server.

More about [the encryption](https://noteheim.com/encrypted-notes) and [privacy in Noteheim Cloud](https://noteheim.com/privacy).

## Install the server with Docker

You need a computer that stays on and has Docker, amd64 or arm64.

```sh
curl -O https://raw.githubusercontent.com/noteheim/noteheim/main/compose.yaml
docker compose up -d
```

Open `http://<your server>:8080` and choose a name and password. Then [download the apps](https://noteheim.com/download) and press "Use my own server".

> [!IMPORTANT]
> If the server is reachable from the internet, set `NOTEHEIM_USER` and `NOTEHEIM_PASSWORD` in `compose.yaml` before the first start. Otherwise whoever opens it first can create the account. Then change the password in Settings, so the server doesn't know the one you use.

### HTTPS

You need it for anything on the internet, and to install the web app (also on iPhone) or open it offline.

- Caddy: `reverse_proxy localhost:8080`
- Tailscale: `tailscale serve --bg 8080`
- Cloudflare Tunnel: point the hostname to `http://localhost:8080`
- nginx needs to know about WebSockets:

  ```nginx
  location / {
    proxy_pass http://localhost:8080;
    proxy_http_version 1.1;
    proxy_set_header Host $http_host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 5m;
    client_max_body_size 0;
  }
  ```

### Updates

The server installs new versions by itself once a day, only those signed with the release key. With `NOTEHEIM_UPDATES: "off"` you update it yourself:

```sh
docker compose pull && docker compose up -d
```

### Backup

Stop the server and copy the whole `/data` volume. The notes and files in it are encrypted. If you mount your own folder instead, user 1000 has to be able to write to it: `chown 1000:1000 ./data`

### Forgotten password

```sh
docker exec -it noteheim /noteheim passwd <name>
```

Then sign in first on a device where you already used Noteheim, because it still has the key. Without one the notes can't be read anymore, and `docker exec -it noteheim /noteheim erase <name>` deletes them so the account can start again.

## License

[GPL-3.0](LICENSE). To build it yourself, see [CONTRIBUTING.md](CONTRIBUTING.md). The photos in the picture at the top are by Linh Nguyen and Matthew Skinner, from Unsplash.
