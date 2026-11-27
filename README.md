<p align="center">
  <img src="src-tauri/icons/128x128@2x.png" width="96" height="96" alt="">
</p>

<h1 align="center">Tern</h1>

<p align="center">
  A fast, private desktop mail client for <a href="https://stalw.art">Stalwart</a> — mail,
  calendar, contacts and files in one app, built on JMAP.<br>
  Linux and Windows · English and Dutch · GPL-3.0-or-later
</p>

<p align="center">
  <a href="https://github.com/LibreITbe/Tern/releases/latest"><b>Download</b></a> ·
  <a href="#features">Features</a> ·
  <a href="#building-from-source">Build from source</a> ·
  <a href="docs/RELEASING.md">Releasing</a>
</p>

---

Tern speaks **JMAP only** (no IMAP/SMTP) and is built and tested against **Stalwart**, the
all-in-one mail server. Everything it stores on the server uses standard JMAP and Sieve, so
it works side by side with other Stalwart clients such as webmail: signatures, filters,
calendars, contacts and settings stay in sync.

> Tern targets Stalwart v1.2. Other JMAP servers may work, but aren't a goal.

## Features

**Mail**
- Unified inboxes across accounts, conversations or separate messages, a fast offline cache
  with instant push updates
- **Today**: your day at a glance — meetings, tasks due, unread mail from people, sent mail
  nobody answered yet, flagged mail
- Smart inbox: People · Newsletters · Notifications, and one-click unsubscribe
- **Newsletters** as a calm reading list: next issue, archive and next, mark all as read
- **Smart cards**: flights, trains, hotels, restaurant bookings, events and parcels described in
  the mail itself become a card with *Add to calendar* or *Track parcel* (read locally)
- **One-time codes** spotted in new mail, with a *Copy code* button (and in the notification)
- **Labels** in colour, stored on the server as standard keywords (Thunderbird-compatible), and
  **saved searches** as smart folders in the sidebar
- **Quick actions** on hover (archive, delete, read, flag, snooze) and touchpad swipe (archive /
  snooze)
- **Clean up**: who fills your inbox, with archive-all, delete-all, unsubscribe or a rule per sender
- Screener for first-time senders (server-side Sieve, so it works with Tern closed)
- Undo for archive/delete/move, send later, undo send, snooze, follow-up reminders
- **Report spam / Not spam**, which also trains Stalwart's spam filter
- **Reply later** stack, **VIPs**, and **delivery times** (new mail only at set times; VIPs
  always come through); **do not disturb** hours and weekends for notifications
- **Mute** a noisy conversation: new replies skip your inbox (on every device)
- **Person card**: click a sender for recent mail, attachments and meetings together
- View **PDF attachments** in Tern and **image attachments** as a gallery
- A check before sending: a mentioned attachment that isn't there, or a greeting to someone
  who isn't a recipient
- Templates (also as `;shortcuts` while typing), rich-text composer, signatures shared with your
  server (designed HTML signatures with your own logo included), send later at the recipient's
  morning
- Rules from a message ("always move mail from …"), full filter editor, out of office
- Read receipts, shared folders, attachments view across all mail, print / save as PDF
- Drag a message onto the side panel to turn it into a **task or calendar event**
- Import mbox/.eml (Thunderbird and Apple Mail folders), export folders as mbox
- **Quick compose** from anywhere with a keyboard shortcut of your choice (also from the tray)
- Command palette (Ctrl+K), keyboard-first, focus mode, default mail app (mailto:), new-mail
  notifications (optionally with a sound), tray icon

**Privacy and security**
- Remote images blocked by default; mail is sanitized in Rust and shown in a sandboxed,
  script-free frame; tracking pixels are named and never loaded, links lose their tracking
  parameters
- Sender verification (SPF / DKIM / DMARC) and phishing warnings for deceptive links and
  dangerous attachments
- OpenPGP: sign, encrypt, decrypt and verify (Autocrypt, WKD), plus Stalwart's encryption at
  rest; private keys only in the system keyring
- No telemetry. Passwords and tokens live in the system keyring. Sign in with a password,
  Stalwart's own OAuth (works with 2FA) or an OpenID provider such as Authentik
- Manage your Stalwart **app passwords** (for phones and other mail apps) from Tern
- Gravatar pictures only if you switch them on, and only for people you write to

**Calendar, contacts, files**
- Calendar with month/week/day/agenda, quick add in plain English or Dutch ("lunch with Carol
  friday 12:30"), invitations, reminders, tasks, shared calendars, .ics import/export,
  subscriptions and free/busy; contacts' **birthdays** as a calendar; a **world clock**
- A side panel next to your mail with the coming week and your tasks
- Contacts with groups, birthdays and vCard import/export; Files with upload, preview and
  save-to-Files from mail

**Statistics**
- How much mail comes and goes, your busiest hours and days, who writes most and how fast you
  usually reply: computed on your own computer, nothing is sent anywhere

**Your server at a glance**
- A server page for every user: the TLS certificate, your storage, and SPF / DKIM / DMARC /
  MX checks of your mail domain (public DNS only; Tern never changes anything); Stalwart's
  spam score and rules for each message
- Signed in as a Stalwart administrator, it also shows the outgoing queue, DMARC/TLS reports,
  storage across all accounts, and your domains' expected DNS records compared with the live ones

**Looks**
- Five looks — Aurora, Glass, Business, Classic and Minimal — in light and dark, with your
  accent colour or the system's
- Integrated title bar with rounded corners (optional), Mica on Windows 11, Aurora
  backgrounds, text size, reading pane right/bottom/off
- Settings sync between your devices (stored in your own Files on the server)
- English and Dutch

## Install

Get the latest version from the [releases page](https://github.com/LibreITbe/Tern/releases/latest):

| System | File |
|---|---|
| Linux (any distribution) | `.AppImage` — make it executable and run it |
| Debian / Ubuntu | `.deb` |
| Fedora / openSUSE | `.rpm` |
| Linux (Flatpak) | `.flatpak` |
| Windows 10/11 | `_x64-setup.exe` — installs for you, no admin rights needed (signed) |
| Windows (companies) | `.msi` — per machine, for Intune / Group Policy / silent installs (signed) |

Tern checks for updates itself (Settings › Help) and installs them on restart. Flatpak
installs are updated by Flatpak.

Then sign in with your Stalwart address and password, or with the browser (needed when your
account uses two-factor authentication).

### Stalwart tips

- **Big imports:** Stalwart limits uploads per account (by default 1000 files or 50 MB per
  hour). Tern waits and continues on its own; raise the limit on your server for large
  migrations.
- **Sharing and free/busy by email address** need directory lookups enabled by the admin.
- **Encryption at rest** can be switched on from Tern (Settings › Encryption).

## Building from source

Requirements: Rust (stable), Node.js 22, and on Linux:

```sh
sudo apt install libwebkit2gtk-4.1-dev libxdo-dev libssl-dev \
  libayatana-appindicator3-dev librsvg2-dev build-essential pkg-config
cargo install tauri-cli --locked
```

Run it:

```sh
cd ui && npm ci && cd ..
cargo tauri dev
```

Build installers: `cargo tauri build --bundles deb,rpm,appimage` (Linux) or
`cargo tauri build --bundles msi` (Windows).

### Development

- `scripts/ci.sh` runs the full check locally (frontend check, translations, build, rustfmt,
  clippy, tests). Run it before every commit.
- `scripts/integration.sh` runs the integration tests against a throwaway Stalwart in
  Podman/Docker; `scripts/demo.sh` starts one filled with demo mail, calendars and contacts.
  Never point tests at a production server.
- Releasing is described in [docs/RELEASING.md](docs/RELEASING.md).

```
crates/   core · jmap · store · render · sync · auth · calendar · pgp
src-tauri/  the app (commands, windows, notifications, updates)
ui/         Svelte 5 interface
tests/      integration tests against Stalwart
```

## License

Tern is free software: GPL-3.0-or-later. See [LICENSE](LICENSE).

Made by [LibreIT](https://libreit.be).
