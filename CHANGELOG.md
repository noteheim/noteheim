# Changelog

## [Unreleased]

### Added
- The Android app is now [on Google Play](https://play.google.com/store/apps/details?id=com.noteheim.app)

### Fixed
- In the Linux app, the mouse wheel scrolls as in other apps for Linux: straight to the new place, without lagging behind the wheel or moving on after it has stopped. Touchpads keep their glide

## [0.6.0] - 2027-01-01

### Added
- Messages can be archived. "Archive" in the menu of a message, or for several selected ones, takes them out of the chat on all your devices without deleting them. The archive opens from search, with a button that is there once something is archived. Everything works there like in the chat, "Unarchive" brings a message back to its old place, search always finds archived messages too and marks them, reminders still ring, and a pinned message leaves the bar above the chat until it is back. Older versions of the apps don't know the archive and still show these messages in the chat, so update all your devices
- Pin messages from their menu. The one you pinned last stays above the chat, and a click on it takes you to the message; when there are several, it opens a list of them. It makes room while you scroll up and comes back when you scroll down. Pins are encrypted and the same on all your devices
- "Check now" in Settings of the desktop and Android apps looks for a new version right away and says what it has found. It works also when automatic checks are turned off. In the app from Google Play it opens Google Play, and in Flatpak it tells you about a new version, which Flatpak then installs

### Changed
- In the Android app from Google Play, reminders can ring late on Android 14 and newer until you allow alarms for Noteheim. The app asks when you set your first reminder, and it's in Settings too. The APK rings on time as before

### Fixed
- In browsers and apps built on WebKitGTK, Settings and the dialogs for plans, polls and checklists could show only their header

## [0.5.0] - 2026-12-31

### Added
- **Videos, on your terms.** Pick a quality from 144p to 1080p or keep the original before sending: preview exactly how it will look, see the size, and the app remembers your choice. Turn "Compress videos" off to send files instead. Videos up to 20 MB now play right in the chat; tap for sound, and on Android they play by themselves on Wi-Fi or when already on your phone
- **Old videos, new life.** The Linux app turns WMV, AVI and other old formats into MP4 while sending and plays videos that aren't on a server, even long ones. Where a video can't be read, it says so and sends it as a file
- **Noteheim on Google Play.** A clean Google Play edition of the Android app with no prices or payments, updated by Google Play. Your existing plans work there too, and the APK stays as it is

### Changed
- **At home on Linux.** On KDE Plasma, including Flatpak, Noteheim takes Plasma's title bar, Breeze buttons, menus and dialogs, your system colors and fonts, and KDE's own file picker. On GNOME 51, settings, buttons, messages and the first page match GNOME's sizes, spacing and colors; the logo is gone, the header casts a shadow over scrolled notes and darkens behind questions, and the date stays readable over your notes
- **Polish you'll notice.** Space and language-download bars are flat yellow like on Android everywhere, and the space bar turns red past 90% full. On Android, locations show their time beside the title and two evenly sized buttons: "Stop" and "Open in maps"

### Fixed
- **Nothing you write gets lost.** Simultaneous or offline edits to the same note now both survive instead of one replacing the other; opening "Edit" on another note saves what you were writing; and checklist undo brings back deleted items with their ticks
- **The small stuff, sorted.** Android checklists get a cursor the height of the text, and locations plus their chat cards get room to breathe without squeezed text or buttons. Items with line breaks from apps like Pages stay items with their boxes, "Turn into a snippet" keeps leading spaces so lists and code stay intact, polls end on time even when never shared, search results show your word inside long links, bold and italic work across lines and list items, and a bare "https://…" is no longer a link

## [0.4.0] - 2026-12-29

### Added
- Power in Noteheim Cloud can be paid by the year, €100 instead of €120. If you already pay by the month, you can switch in Settings, Plan
- "About" in Settings of the web, Windows, macOS and Android apps, with the version, the license and links to the website, the source code and reporting a problem. The Linux app has it in the menu of its window

### Changed
- the Windows app looks like a Windows 11 app, in light and dark. The window has the Mica background, its buttons are in the bar with the logo and the search, and fields, menus, dialogs and scrollbars look like the system's own
- the app for macOS has the look of macOS 26: the buttons at the top, the search and the text field are glass that floats over your notes, and menus, switches and dialogs have the new shapes. Older versions of macOS get it too, only the frame of the window stays as the system draws it
- the Linux app keeps running when you close its window, like on Windows and macOS, so it opens again at once and reminders ring. To end it, choose "Quit" in its menu or press Ctrl+Q
- a photo or video you open in the desktop apps covers the whole screen, and closing it gives the window its size back
- things don't jump or blink anymore when they change. A deleted note folds away and the others slide into its place, and bars, photos you are adding, errors and rows in Settings come and go smoothly
- menus and dialogs also close with a short animation, and pages in Settings and steps of signing in follow each other without a blank moment
- the bars of a poll grow with every vote, and an item of a checklist shows its tick being made
- the button that goes to the newest note has a dot when there is a note you haven't seen yet
- with animations turned off in the system, everything changes at once
- the server is on port 6683 in the new `compose.yaml`, NOTE on a phone keypad, because 8080 is often taken. Servers you already have stay on 8080, also after an update. If you download the file again, change the port in your proxy and apps, or put `"8080:8080"` back

### Fixed
- the app for macOS doesn't freeze for a moment when you open a big photo
- F5, Ctrl+P and a right click outside of a note in the Windows app don't do what they do in a browser anymore, like reloading or printing the page
- Escape closes the emoji picker
- the round button and other raised things on Android don't have a purple tint anymore
- Enter in a checklist on Android makes another item also when the keyboard corrects the last word. Before, nothing happened
- On a Mac, the Home key in a list item goes to the start of its text, not in front of its bullet or checkbox
- in Safari and the app for macOS, recordings longer than 15 minutes that another app made in M4A show how loud they are. Before, their waveform could be flat
- text you are writing in a note on Android isn't lost when the system closes the app, when you share something into it, or when the note is deleted on another device
- when you set a reminder on Android and notifications are turned off, the app tells you and opens the settings. In the web and desktop apps, a reminder in another year shows the year
- search on Android finds emoji, letters like ł, ø and đ, and words inside a Chinese, Japanese or Thai sentence
- links don't include the quote, bracket or "…" after them, "Https://" works too, and "Awww..." isn't a link on Android anymore
- "Today" changes to "Yesterday" on Android also when the app stays open overnight
- polls - an empty option can't be the correct answer, two people can add an option at the same time, and copying a selected poll leaves out its settings
- notes deleted on another device disappear from the selection and from search results
- a photo's small version is sent again if the server didn't take it, and you can delete a new item in a shared checklist also without a connection

## [0.3.0] - 2026-12-28

### Added
- snippets - longer texts in Markdown with a title. Press the plus and choose "Snippet", or the button that shows up next to a longer note in the text field. They have headings, lists, tasks you can tick, tables, quotes and code, open on a page of their own and save by themselves. While you write, the text already looks formatted, and the marks of Markdown show only where the cursor is. When more devices change one at the same time, or offline, it's merged line by line
- "Turn into a snippet" in the menu of a longer note, and a "Snippets" button in the search that lists all of them
- public links to snippets, only to read. Whoever has the link always sees the current text, and can copy it or save it as a file. In Noteheim Cloud they're free
- checklists - press the plus, choose "Checklist" and write. Enter makes another item, a pasted list becomes items, and you can drag them. Tick them right in the chat. When more people or devices change one at the same time, or offline, it's merged item by item
- public links to checklists, one to look and one that lets anyone tick, add, edit and delete items without an account. Each can be revoked by itself. In Noteheim Cloud the read-only one is free
- polls - press the plus and choose "Poll". Anyone with the voting link can vote without an account, and a second link only shows the results, live. Names can be shown to everyone, only to you, or not asked at all. You can allow more answers, options added by voters and changing a vote, shuffle the options, set a correct answer and a time when the poll ends. You can delete options later, but not edit them. Free in Noteheim Cloud
- voice memos - hold the microphone next to the text field and let go to save. Slide left to throw it away, slide up to record without holding, or just tap it. An interrupted recording waits in the text field. They are recorded in Opus, about 14 MB for an hour, and an iPhone needs iOS 18.4 to play all of them
- voice memos are about as loud from every microphone, also a quiet one, and never distorted. Rumble is filtered out, and background noise too where the browser or the phone can do it
- a player for all audio files, with a waveform you can seek in and a speed of 1.5× or 2×. Files from older versions get their waveform when you play them for the first time
- transcripts of memos, made on your device. Turn them on in Settings and choose languages, about 40 MB is downloaded for the first one. "Transcribe" in the menu does it with any audio file
- locations - send where you are, or share it live for 15 minutes, 1 hour or 8 hours (up to 1 hour in the free plan of Noteheim Cloud). A live location is encrypted, and leaves your device only while somebody looks at it
- the pin can be put anywhere before you send it: drag the map, tap it or use the arrow keys, and zoom in or out. In the web and desktop apps it also works when your device can't find where you are. A live location always shares where you really are
- public links to locations, also live ones
- maps come from OpenFreeMap and have the colors of Noteheim, also dark ones. To load them only after a tap, turn off "Show maps right away" in Settings
- a photo can be changed before you send it. Press it in the text field to crop, turn or straighten it, paint on it or write on it. You can open it again and go on, until the note is saved
- "Compress images" under the photos you are adding. It's on, so a photo is at most 2560 pixels wide or high and usually several times smaller, and what the camera wrote into it is gone, also where it was taken. Turn it off to send the originals, they show up as files. The next note has it on again

### Changed
- update the server and all apps together, 0.3 doesn't understand 0.2. A server of your own doesn't start with the data of 0.2 until you convert it, the steps are at the top of [scripts/convert.sql](scripts/convert.sql). Notes, files, votes and signed-in devices stay. Notes on devices without an account are converted by the app itself
- public links made in older versions don't work anymore, create new ones
- your own server needs WebSockets now. Caddy, Tailscale and Cloudflare Tunnel do that by themselves, for nginx there is an example in the README
- the web app downloads about a quarter less when it opens, and the page of a public link about half
- up to 200 notes are saved with one request, and a small photo needs one instead of two. So notes written offline, or before you had an account, get to the server faster
- your own server wakes up only the devices that a change is for
- the Linux app has a GTK 4 and libadwaita window, with a header bar and menu like other GNOME apps. The `.deb` and `.rpm` need libadwaita 1.5 (Ubuntu 24.04, Debian 13, Fedora 40 or newer), on an older system use Flatpak. Your notes stay
- a plus replaces the paper clip next to the text field, with files and location under it
- GIFs are sent as videos without sound, which are usually several times smaller. Transparent ones stay GIFs, and so do all of them where the app or browser can't make a video. To send the original, turn off "Compress images"
- videos without sound play by themselves in the chat, up to 20 MB and only while you see them. The system's setting for less motion turns it off. Videos you have already saved keep the play button
- saving a WebP picture gives you a JPEG, or a PNG if it's transparent. It stays a WebP when it moves, when it was sent as a file, or when it's transparent and has already lost quality, because the PNG would only be bigger
- signing in to Noteheim Cloud shows a check for robots after 5 wrong passwords a day from the same network. Guesses of others can't lock you out anymore
- the page of a public link shows the file as a note, with a blurred preview while it loads. A picture at the bottom shows what Noteheim is, in Noteheim Cloud there is more about it and about how the server sees the file
- macOS shows Noteheim with its name and icon under "Open at Login" in System Settings, instead of an "Item from unidentified developer" in the background items. If you have turned it off, it stays off
- new notes slide in, and menus, dialogs, Settings and pictures open with a short animation. The system's setting for less motion turns it off
- buttons and rows react to a press, also on a phone. On and off in Settings is a switch
- the note whose menu is open, or which is being edited, is highlighted
- in the web app on a phone, pictures follow the finger when you swipe between them
- 100,000 notes in one account work well, on the server and in the apps. Going to an old note or a search result takes a second or two instead of half a minute, searching on Android is several times faster, and a new device gets the whole history sooner
- when you set up sync on a device with a lot of notes, they move much faster, and what you write meanwhile is saved first
- "Loading…" shows only when it takes a while, and a spinner is on the button while you sign in or change the password
- a reminder set on another device gets to a closed Android app right away with a push, instead of within 15 minutes. The push goes through Google, which can't read it, and the server still doesn't know the time. Phones without Google Play services keep checking, with Noteheim Cloud every 4 hours if you had no reminder in the last 30 days
- reminders on Android show the Noteheim name, icon and colour instead of a bell
- the apps send fewer requests to Noteheim Cloud, and keep the connection when you come back to the window

### Fixed
- very long notes don't slow down search and sync on Android anymore
- transparent pictures don't have their blurred preview behind them anymore, and black or white ones can be seen when you open them
- transparent pictures added in Safari don't get a black background in the chat
- plans in a small window of the macOS and Linux apps don't cover the window buttons anymore
- the text field grows with a longer note also in older browsers, where it stayed one line high
- a page in Settings opens at its top, and not where the previous one was scrolled to
- a note that is too long for your own server is refused also in Safari, with "Try again" under it. Before, it was sent again and again, and the notes after it waited

## [0.2.0] - 2026-12-25

### Added
- Noteheim Cloud - an account at app.noteheim.com for people without their own server, 1 GB is free. "Create free account" is on the first screen of the apps, "Use my own server" is below it
- when the space in the cloud is full, new files wait on the device until you choose what to do. Settings, Plan shows how much is left
- "Forgot password" and "Delete account" for accounts in the cloud
- the desktop and Android apps and app.noteheim.com work without an account. Press "Use without an account" on the first screen, and when you want your notes on more devices, use "Set up sync" in Settings. Everything you have written moves to your account with its original date. Your own server has to be updated first
- public links to files. Anyone with the link can open the file without an account, until you revoke it in the file's menu or in Settings. The key is only in the link, so the server still can't read the file
- reminders - set a time on any note with "Remind me" in its menu. The time is encrypted like the rest of the note
- the Android app rings even when it's closed, the Windows and macOS apps while they run hidden
- "Reminders when Noteheim is closed" in the Settings of a browser or an iPhone web app wakes it up with Web Push. It's off by default, because the server has to know the times of your reminders for it, but never what the notes say
- the Android app syncs in the background a few times an hour
- the server updates itself once a day, the desktop and Android apps show an "Update" button. Update this one by hand, the next ones come by themselves
- repositories for apt, dnf and Flatpak. The `.deb`, `.rpm` and `.flatpak` add them by themselves, so on Linux the app updates together with the system
- update checks send anonymous stats. To stop them, turn off update checks: "Check for updates" in Settings of the apps, `NOTEHEIM_UPDATES=off` on servers and computers

### Changed
- the project moved to github.com/noteheim/noteheim. Servers have to change `image` in `compose.yaml` to `ghcr.io/noteheim/noteheim:latest`, the old image gets no more updates
- the apps have a new id, `com.noteheim.app` on Android and `com.noteheim.desktop` on computers. Android and Flatpak install them next to 0.1.0, so sign in to the new one and uninstall the old one. The other desktop apps update normally, but you have to sign in again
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
- on Android, taps on an empty part of Settings reached the notes behind it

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

[Unreleased]: https://github.com/noteheim/noteheim/compare/v0.6.0...HEAD
[0.6.0]: https://github.com/noteheim/noteheim/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/noteheim/noteheim/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/noteheim/noteheim/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/noteheim/noteheim/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/noteheim/noteheim/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/noteheim/noteheim/releases/tag/v0.1.0
