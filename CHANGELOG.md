# Changelog

## [Unreleased]

### Added
- the desktop and Android apps work without a server. Press "Start without a server" on the first screen, and when you want your notes on more devices, use "Set up sync" in Settings. Everything you have written moves to your account with its original date. The server has to be updated first
- public links to files. Anyone with the link can open the file without an account, until you revoke it in the file's menu or in Settings. The key is only in the link, so the server still can't read the file
- reminders - set a time on any note with "Remind me" in its menu. The time is encrypted like the rest of the note
- the Android app rings even when it's closed, the Windows and macOS apps while they run hidden
- "Reminders when Noteheim is closed" in the Settings of a browser or an iPhone web app wakes it up with Web Push. It's off by default, because the server has to know the times of your reminders for it, but never what the notes say
- the Android app syncs in the background a few times an hour

### Changed
- the macOS app looks like a Mac app, with the window buttons and the logo in its own toolbar and the system's font sizes, menus and dialogs
- the Linux app looks like a GNOME app (libadwaita 1.10), with the logo in its own header bar, rounded corners and the window buttons where your desktop has them
- `compose.yaml` runs the container read-only and without privileges, copy `read_only`, `cap_drop` and `security_opt` to yours

### Security
Updating the server and the apps is recommended.
- stricter limits on requests and sign-ins, also for the current password in "Change password"
- signing out a device cancels its sign-in codes too, and `noteheim passwd` closes its open connections
- desktop apps open PDFs, text, web pages, pictures, video and sound, other files are saved
- signing in to a different server always starts clean

### Fixed
- the desktop and web app could show an empty page when a note was still waiting to be sent and another device had already written on a later day

## [0.1.0] - 2026-12-24

### Added
- server as a Docker image for amd64 and arm64, with SQLite and more accounts
- end-to-end encryption of notes, file names and files in all apps, only with algorithms that are safe against quantum computers
- web app, also installable on iPhone and Android
- desktop apps for Windows, macOS and Linux (deb, rpm and Flatpak, also for ARM computers)
- Windows and macOS apps start hidden at login, can be turned off in the system settings
- native Android app
- live sync between devices, offline writing, uploads that continue after an interruption
- signing in on another device with a QR code, the encryption key comes with it
- search works offline and goes through all your notes, finds words without accents, steps through the matches in the chat and jumps to a date
- a note with nothing but a link shows the title and description of the page, search finds them too. The desktop or Android app opens the page, not the server
- Settings with separate pages for devices, people and the password
- `noteheim passwd <name>` - sets a new password, the first sign-in after it has to be on a device that already has the notes
- `noteheim erase <name>` - deletes an account's notes, so it can start again when the password is lost
