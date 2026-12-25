<p align="center"><img src="assets/hero.webp" width="100%" alt="Noteheim, an end-to-end encrypted notes app. The same chat with notes, photos and files is open on a laptop and on an Android phone"></p>

<h1 align="center">End-to-end encrypted notes that work like a chat with yourself</h1>

<p align="center">
  <a href="https://github.com/noteheim/noteheim/releases/latest"><img src="https://img.shields.io/github/v/release/noteheim/noteheim?label=release&color=F6B21B&labelColor=1C2326" alt="Latest release"></a>&nbsp;
  <a href="#your-server-cant-read-your-notes"><img src="https://img.shields.io/badge/encryption-end--to--end,_post--quantum-F6B21B?labelColor=1C2326" alt="Encryption: end-to-end, post-quantum"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/pkgs/container/noteheim"><img src="https://img.shields.io/badge/docker_image-4.5_MB-F6B21B?labelColor=1C2326" alt="Docker image: 4.5 MB"></a>&nbsp;
  <a href="#how-small-and-fast-is-it"><img src="https://img.shields.io/badge/server_RAM-~3_MB-F6B21B?labelColor=1C2326" alt="Server RAM: about 3 MB"></a>&nbsp;
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F6B21B?labelColor=1C2326" alt="License: GPL-3.0"></a>
</p>

<p align="center">
  <a href="https://app.noteheim.com">Create free account</a> ·
  <a href="#download-the-apps">Download the apps</a> ·
  <a href="#your-server-cant-read-your-notes">Encryption</a> ·
  <a href="#install-the-server-with-docker">Self-hosting</a> ·
  <a href="#questions">Questions</a>
</p>

Noteheim is for the things you'd otherwise send to yourself: a link, a photo, a shopping list, a PDF you need on the other computer. Write a note on one device and it shows up on the others. In between, nobody can read it, not even the server.

- **Your notes never leave your device unencrypted.** Text, photos, files and even their names are locked before they're sent. The server stores and passes on data it can't open. The encryption is post-quantum, so a future quantum computer shouldn't open it either.
- **Reminds you.** Put a time on any note, also encrypted, and your devices ring.
- **Native Android app, no HTML inside.** Written in Kotlin, with your notes on screen in 0.3 s.
- **Extremely fast desktop apps, open in under 0.5 s.** For Windows, macOS and Linux, up to 7 MB each and no Electron.
- **Runs on your own server too.** A single Rust binary with SQLite that uses about 3 MB of RAM.

If you use Saved Messages in Telegram as a notebook, this is the same idea with encryption. Telegram can read what you save there, because Saved Messages aren't end-to-end encrypted. Here only your devices can. It's a separate app, it doesn't connect to Telegram and you don't need an account there.

## Where your notes are

Choose on the first screen of the app:

| | What you need | Price |
|---|---|---|
| Noteheim Cloud | an e-mail address | 1 GB is free, [20 GB for €10 a year](https://noteheim.com/#plans) |
| Your own server | [Docker](#install-the-server-with-docker), a Raspberry Pi is more than enough | free |
| Only on one device | [nothing](#can-i-use-it-without-an-account) | free |

The encryption is the same in the cloud and on your own server. The apps and the server for self-hosting are open source. On your own server you get every feature.

## Download the apps

<p align="center">
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim.apk"><img src="https://img.shields.io/badge/Android-.apk-F6B21B?style=for-the-badge&logo=android&logoColor=F6B21B&labelColor=1C2326" width="244" alt="Download Noteheim for Android, .apk"></a>&nbsp;
  <a href="#iphone"><img src="https://img.shields.io/badge/iPhone-web_app-F6B21B?style=for-the-badge&logo=apple&logoColor=F6B21B&labelColor=1C2326" width="274" alt="Noteheim for iPhone, install the web app"></a><br>
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_x64-setup.exe"><img src="https://img.shields.io/badge/Windows-.exe-F6B21B?style=for-the-badge&logo=data:image/svg%2bxml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCAyNCAyNCIgZmlsbD0iI0Y2QjIxQiI%2BPHBhdGggZD0iTTAgMGgxMXYxMUgwek0xMyAwaDExdjExSDEzek0wIDEzaDExdjExSDB6TTEzIDEzaDExdjExSDEzeiIvPjwvc3ZnPg%3D%3D&labelColor=1C2326" width="249" alt="Download Noteheim for Windows, .exe"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_universal.dmg"><img src="https://img.shields.io/badge/macOS-.dmg-F6B21B?style=for-the-badge&logo=apple&logoColor=F6B21B&labelColor=1C2326" width="226" alt="Download Noteheim for macOS, .dmg"></a>
</p>

<p align="center">
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_amd64.deb"><img src="https://img.shields.io/badge/Debian,_Ubuntu-.deb_amd64-F6B21B?style=for-the-badge&logo=debian&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for Debian and Ubuntu, .deb for amd64"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_arm64.deb"><img src="https://img.shields.io/badge/Debian,_Ubuntu-.deb_arm64-F6B21B?style=for-the-badge&logo=debian&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for Debian and Ubuntu, .deb for arm64"></a><br>
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim.x86_64.rpm"><img src="https://img.shields.io/badge/Fedora-.rpm_x86__64-F6B21B?style=for-the-badge&logo=fedora&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for Fedora, .rpm for x86_64"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim.aarch64.rpm"><img src="https://img.shields.io/badge/Fedora-.rpm_aarch64-F6B21B?style=for-the-badge&logo=fedora&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for Fedora, .rpm for aarch64"></a><br>
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_x86_64.flatpak"><img src="https://img.shields.io/badge/Other_Linux-.flatpak_x86__64-F6B21B?style=for-the-badge&logo=flatpak&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for other Linux distributions, .flatpak for x86_64"></a>&nbsp;
  <a href="https://github.com/noteheim/noteheim/releases/latest/download/Noteheim_aarch64.flatpak"><img src="https://img.shields.io/badge/Other_Linux-.flatpak_aarch64-F6B21B?style=for-the-badge&logo=flatpak&logoColor=F6B21B&labelColor=1C2326" alt="Download Noteheim for other Linux distributions, .flatpak for aarch64"></a>
</p>

The buttons download the latest version, on iPhone you [install it from Safari](#iphone). Then press "Create free account", or "Use my own server" if you [have one](#install-the-server-with-docker).

- Windows: the app isn't signed, so SmartScreen asks. Click "More info", then "Run anyway".
- macOS 13.3+: the app isn't notarized, so the first start is blocked. Allow it in System Settings, Privacy & Security, "Open Anyway".

Android has to be 10 or newer. Anywhere else, open [app.noteheim.com](https://app.noteheim.com) or your server in a browser.

To sign in on a phone, open Settings, Devices on the computer, press "Show code" and scan it with the phone's camera.

When there is a new version, the desktop and Android apps show an "Update" button. On Linux the app also updates together with your system, because the `.deb`, `.rpm` and `.flatpak` add our repository. The Flatpak updates only that way. All versions are in [Releases](https://github.com/noteheim/noteheim/releases).

Update checks send anonymous stats. To stop them, turn off update checks: "Check for updates" in Settings, or the environment variable `NOTEHEIM_UPDATES=off` on a computer.

### iPhone

Noteheim runs on iPhone as a web app, with its own icon on the Home Screen. It works offline too. Open [app.noteheim.com](https://app.noteheim.com) or your server in Safari, tap Share, then Add to Home Screen. Your own server needs [HTTPS](#set-up-https) for it.

## Your server can't read your notes

Whoever gets into a server usually gets everything. Here they get this, in Noteheim Cloud and on your own server:

| | On your devices | On the server |
|---|---|---|
| A note | oat milk, eggs, coffee beans, AA batteries | `plKWG7hkl/ucdeALvxh8HlYieZmMeGAqOIv0...` |
| A file | Boarding pass CRL.pdf | `a25d8497-37fb-4d76-b741-b04a47742b17`, encrypted inside |
| The key to it all | kept, so you don't type the password again | only a copy locked with your password |

So a stolen disk, a leaked backup or a copy of your rented VPS doesn't give away your notes. We can't read what is in Noteheim Cloud either.

You don't have to set anything up. Encryption is always on, there is no switch for it and no extra passphrase to remember. Search still goes through all your notes, and a new phone gets the key from a QR code.

Notes and files are encrypted with AES-256-GCM. The key is random and locked with your password through Argon2id, the details are in [crypto.ts](web/src/lib/crypto.ts).

The encryption is also post-quantum. Quantum computers are expected to break public-key cryptography, and the encryption of notes doesn't use any, only symmetric ciphers with 256-bit keys. Someone who copies your data today and waits for a quantum computer still has to guess your password. HTTPS is separate and depends on your proxy and browser, but the notes it carries are already encrypted.

### What it doesn't protect

- The server still sees account and device names, when notes were written, and how many notes and files there are and how big. It also sees which files have a public link and when someone opens it. Noteheim Cloud knows your e-mail address too, all of it is in the [privacy policy](https://noteheim.com/privacy).
- Whoever has a public link can read that one file, so send it only to people who should have it.
- The web app comes from the server, so someone who controls the server (or the network, if you don't use HTTPS) could change it to steal your password. This is true for app.noteheim.com as well. The Android and desktop apps don't have this problem.
- Whoever has the server's data can try to guess the password on their own computer, so choose a long one.
- A password set in `compose.yaml` or with `noteheim passwd` was typed on the server. Change it in Settings after you sign in. The same goes for a password someone else chose for you.
- If you forget the password and have no signed-in device left, the notes are gone. Nobody can recover them, that's the point.

## Features

- Send text, photos, videos, GIFs and any other file. Paste a screenshot or drop in a whole pile.
- Write without a connection. Notes are sent once you're back online, and an interrupted upload continues where it stopped.
- Search, edit and delete notes, also offline. The search runs on your device. `Inline code` and code blocks work too.
- A note with nothing but a link shows the page's title and description. [The server never sees the link](#does-it-open-the-links-i-save).
- Share to Noteheim from any Android app.
- Send a file to someone without an account with a [public link](#can-i-share-a-file-with-someone-else), and revoke it when you want.
- Sign in on your phone by scanning a QR code, the encryption key comes with it.
- Add more people to your own server, each has their own notes and their own key.

## Install the server with Docker

You need a computer that stays on and has Docker, amd64 or arm64.

```sh
curl -O https://raw.githubusercontent.com/noteheim/noteheim/main/compose.yaml
docker compose up -d
```

Then open `http://<your server>:8080` and choose a name and password. That's the whole setup.

> [!IMPORTANT]
> If the server is reachable from the internet, set `NOTEHEIM_USER` and `NOTEHEIM_PASSWORD` in `compose.yaml` before the first start. Otherwise whoever opens it first can create the account. Then change the password in Settings, so the server doesn't know the one you use.

## Set up HTTPS

Plain HTTP is fine for trying it on your home network. You need HTTPS to install the web app, open it offline or copy images in the browser, and you should have it on anything reachable from the internet.

With [Caddy](https://caddyserver.com):

```
notes.example.com {
    reverse_proxy localhost:8080
}
```

With Tailscale: `tailscale serve --bg 8080`

With Cloudflare Tunnel, point the hostname to `http://localhost:8080`. Files over 100 MB work too, they are uploaded in smaller pieces.

## Update and back up the server

The server checks for a new version once a day and installs it by itself. The new version is in `/data/update`, so it's still there after a restart. Only versions signed with the release key are started, and one that doesn't start is skipped.

Update checks send anonymous stats. To stop them, turn off update checks with `NOTEHEIM_UPDATES: "off"` in `compose.yaml`. Then you update it yourself:

```sh
docker compose pull && docker compose up -d
```

To back it up, stop it and copy the whole `/data` volume. It has the database (`noteheim.db`) and all the files. The notes and files in it are encrypted.

To reset a forgotten password:

```sh
docker exec -it noteheim /noteheim passwd <name>
```

Then sign in first on a device where you already used Noteheim. It still has the key to your notes and locks it with the new password. If there is no such device, nobody can read the notes anymore. `docker exec -it noteheim /noteheim erase <name>` deletes them, so the account can start again.

If you mount your own folder instead of the named volume, user 1000 has to be able to write to it: `chown 1000:1000 ./data`

## Questions

### Does it open the links I save?

Only when a note is a single link. The desktop or Android app opens the page, reads its title and description and stores them encrypted in the note. Browsers don't allow that, so a link sent from a browser or an iPhone stays plain until one of those apps is opened.

The server never sees the link. The website sees the IP address of your device, the same as when you open the page yourself. The apps never do this with addresses in your home network.

### Can I use it without an account?

Yes. Press "Use without an account" on the first screen of the desktop and Android apps or at [app.noteheim.com](https://app.noteheim.com). Your notes are then only on that one device, so if you lose it, they are gone. In a browser they are also gone when you clear its data, and Safari does that by itself after a week without opening Noteheim, unless you use it from the Home Screen or the Dock.

When you want them on more devices, open Settings and press "Set up sync". It works with Noteheim Cloud and with your own server. All your notes and files move to your account and keep their dates, also if the account already has some notes. From a browser they can move only to Noteheim Cloud.

### What happens when my space in Noteheim Cloud is full?

You can still write notes and nothing is deleted without asking. A new file that doesn't fit waits on your device until you choose: delete the oldest files, delete them always, or get a bigger plan. Notes with deleted files stay, with small previews of the pictures.

If a paid plan ends and you have more than 1 GB, you have 30 days to download it. Then the oldest files are deleted until the rest fits.

### I forgot the password, what now?

In Noteheim Cloud, press "Forgot password" and set a new one with a code from the e-mail. On your own server, [reset it there](#update-and-back-up-the-server). In both cases you have to sign in first on a device where you already used Noteheim, because only your devices have the key. Without one, the notes are gone.

### Does it work offline?

Yes, you can read the notes saved on the device and write new ones. Search works too. In a browser or on an iPhone this needs HTTPS.

### Can I share a file with someone else?

Yes. Choose "Public link" in the menu of a photo, video or any other file and send the link. It opens in a browser, without an account. The key to the file is in the link after the `#`, which browsers never send, so the server still can't read the file.

To revoke it, use the same menu, or Settings, Public links, where you see all of them. The link stops working right away, but a copy that someone already saved stays with them. Deleting the note revokes its links too.

In Noteheim Cloud, public links are part of the paid plans. On your own server they're free, but the link has the address your app uses for the server. If that only works in your home network or over a VPN, so does the link.

### Does it sync in the background?

The Android app does, a few times an hour, so it also rings for reminders you set elsewhere. The Windows and macOS apps sync while they are hidden. Browsers and iPhones sync while Noteheim is open.

### Can I share to it from other apps on an iPhone?

No, Apple doesn't allow that for web apps. On Android it works from the share menu, on a computer you can drag and drop.

### Why does it start with my computer?

On Windows and macOS it starts hidden when you log in, so it opens instantly. You can turn it off in Settings, Apps, Startup on Windows, or System Settings, General, Login Items on macOS.

### How small and fast is it?

| What | Measured |
|---|---|
| Server RAM with nobody connected | 3.5 MB |
| Server RAM with 10 devices connected | under 5 MB |
| From sending a note to another device having it | 10 ms, plus your network |
| Opening the Android app with 1000 notes | 0.3 s |
| Opening the desktop apps | 0.2 to 0.45 s |
| Size of the apps | 2 to 7 MB, no Electron |

RAM with 10 devices is [measured in CI](scripts/memory.sh) on amd64 and arm64, and the build fails if it goes over 10 MB. The Android time is a cold start on an emulator with Android 15 or newer, 250 of the 1000 notes were photos. The very first start of a desktop app after installing can take longer.

## Development

The server is in Rust, the web app in Svelte, the desktop apps use Tauri and the Android app is Kotlin with Jetpack Compose.

```sh
(cd web && npm ci && npm run build)          # the server embeds web/dist
(cd server && NOTEHEIM_DATA=../data cargo run)   # http://localhost:8080
(cd server && cargo test)
(cd web && npm test)                         # needs a debug build of the server
(cd desktop && npm ci && npx tauri dev)
(cd android && ./gradlew :app:assembleRelease)
scripts/memory.sh noteheim                  # fails over 10 MB
```

## License

[GPL-3.0](LICENSE). The photos in the picture at the top are by Linh Nguyen and Matthew Skinner, from Unsplash.
