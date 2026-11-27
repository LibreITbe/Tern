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
  <a href="docs/FEATURES.md">All features in detail</a> ·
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

### Reading and organising mail
- Several accounts side by side, each with its own colour and order; **All inboxes**, **Unread**
  and **Flagged** across all of them
- A fast offline cache: everything you've seen opens instantly, also without a connection;
  changes made offline are queued and sent when you're back online
- Instant updates through push (new mail, changes from webmail or your phone)
- Conversations or separate messages, newest first, with replies drawn as a tree
- Reading pane on the right, at the bottom or off; resizable sidebar and panes; focus mode (`z`)
- **Smart inbox**: tabs for People · Newsletters · Notifications (known senders always count as
  people)
- **Newsletters as a reading list**: next issue, archive and next, mark all as read
- **Screener** for first-time senders: their mail waits in a Screener folder until you let them
  in or block them (stored as a server-side Sieve script, so it works even with Tern closed)
- **Labels** in colour (server keywords, compatible with Thunderbird) and **saved searches** as
  smart folders
- **Reply later** stack, **VIPs** with their own view and badge, **snooze** until a chosen time
- **Mute** a conversation: new replies skip your inbox, on every device
- **Follow-up reminders**: "remind me if nobody replies" brings a sent message back
- **Quick actions** on hover (archive, delete, read, flag, snooze, reply later) and touchpad
  swipe (archive / snooze)
- Undo for archive, delete, move and snooze (Ctrl+Z)
- **Select several messages** (Ctrl+click, Shift+click, Ctrl+A) and archive, delete, move,
  label or mark them all at once; **drag** one or a selection onto a folder
- Right-click menus for messages and folders; create, rename and delete folders;
  mark a whole folder as read
- **Find in a message** (Ctrl+F) with every hit highlighted, and **Show original** (headers and
  raw source)
- **Attachments view**: every attachment across your mail, with thumbnails, type filters and search
- **Clean up**: who fills your inbox, with archive-all, delete-all, unsubscribe or a rule per sender
- One-click **unsubscribe** (the standard one-click method when the sender offers it)
- **Search** across a folder, an account or everything, with `from:` `to:` `subject:`
  `has:attachment` `is:unread` `label:` `is:vip` `before:` `after:`; works offline too
- **Person card**: click a sender for their contact details, recent mail, attachments and
  meetings together
- **Smart cards**: flights, trains, buses, hotels, restaurant bookings, events, rental cars and
  parcels described in the mail itself become a card with *Add to calendar* or *Track parcel*
- **Orders & trips**: every booking, order and parcel found in your mail (flights, hotels,
  tracking links) in one view, what's coming up first
- **One-time codes** spotted in new mail, with *Copy code* (and the code in the notification)
- View **PDF attachments** in Tern and **image attachments** as a gallery
- Messages in their own window; print a message or a whole conversation (or save as PDF);
  save as .eml
- Dark mode for plain messages (designed mail keeps its own look); message zoom with the text size
- Read receipts: answer requests (ask / always / never) and request them yourself
- **Delivery times**: new mail only shows at set times (VIPs always come through)
- **Report spam / Not spam**, which also trains Stalwart's spam filter

- **Private notes** on conversations ("called back, offer comes Monday"): shown above the
  conversation, marked in the list, all together under Notes; kept in your Files, so every
  device has them

### Writing mail
- Rich-text composer with formatting, tables, inline images and attachments (also from Files)
- Reply, reply all, forward; write above or below the quote
- **Signatures** stored on your server (shared with webmail), with HTML import and your own
  logo; the signature follows the sender you pick
- **Sender addresses** (identities) managed from Tern: name, alias, Reply-To and an automatic
  BCC, stored on the server; send from any account
- **Undo send** (5–30 s), **send later**, and *their morning*: send at 09:00 in the recipient's
  time zone
- **Templates**, also typed as `;shortcuts`
- **A check before sending**: a mentioned attachment that isn't there, or a greeting to someone
  who isn't among the recipients
- Recipient suggestions from contacts and people you've written to; contact groups expand
- Drafts saved continuously and synced to the server; offline drafts wait until you're online
- **Send individually** (mail merge): everyone in To gets their own copy, with `{first name}`,
  `{name}` and `{email}` filled in; undo stops all copies at once
- **Insert a video call link** (a new Jitsi Meet room) into a message
- **Propose times**: pick free slots from your calendar (working hours, spread over days) and
  insert them as a list
- **Quick compose** from anywhere with a keyboard shortcut of your choice (also from the tray)
- Default mail app for `mailto:` links

### Rules and out of office
- **Invoice collector**: incoming invoices (a PDF and a word like invoice, factuur or facture)
  are filed in Files under Invoices/year/month and, if you like, forwarded to your accountant
  or bookkeeping tool; earlier invoices can be collected too
- **Filters**: from / to / subject / body rules that move, mark read, flag, forward or delete,
  plus your own Sieve; all on the server
- "Always move / mark as read / delete mail from …" straight from a message, optionally applied
  to existing mail too
- **Out of office** with dates, kept on the server

### Privacy and security
- **Masked addresses**: give every website or newsletter its own `you+tag@` address (Stalwart
  sub-addressing); see who passed it on, and switch one off when it gets spam (a filter on
  your server sends its mail to Trash)
- Remote images blocked by default (allow per message or per sender); mail is sanitized in
  Rust and shown in a sandboxed frame where no script can run
- Tracking pixels are named and never loaded; links lose their tracking parameters
- Sender verification (SPF / DKIM / DMARC) with a *Verified* badge, warnings for forged senders,
  deceptive links and dangerous attachments; Stalwart's spam score and rules per message
- **OpenPGP**: sign, encrypt, decrypt and verify; keys generated or imported, Autocrypt and WKD,
  fingerprint verification; private keys only in the system keyring
- Stalwart's **encryption at rest** switched on from Tern
- No telemetry. Passwords and tokens live in the system keyring. Sign in with a password,
  Stalwart's own OAuth (works with 2FA) or an OpenID provider such as Authentik
- Manage your Stalwart **app passwords** (for phones and other mail apps) from Tern
- Gravatar pictures only if you switch them on, and only for people you write to

### Notifications
- **Morning briefing**: one notification at a time you choose with today's meetings (the
  first one by name), tasks due and unread mail from people
- New-mail notifications per account (optionally with a sound), only for VIPs if you like
- **Do not disturb**: quiet hours and weekends, with VIPs optionally let through
- Calendar reminders as desktop notifications
- Tray icon with the unread count; close to the tray if you want

### Today
- Your day at a glance, first in the rail: meetings, tasks due, unread mail from people, sent
  mail nobody answered yet, and flagged mail

### Calendar
- Month, week, day and agenda views; several calendars with their own colours
- **Quick add** in plain English or Dutch ("lunch with Carol friday 12:30 at De Kas")
- Events with repeats (also exceptions), reminders, locations, time zones and attendees;
  **drag events** to another time or day, or drag their edge to change how long they last
- **Invitations**: send them, and answer Accept / Maybe / Decline from the message itself
- **Video calls**: "Add video call" gives an event a Jitsi Meet room (meet.jit.si, or your
  own Jitsi server); a **Join** button appears in Today, the side panel and the calendar from
  10 minutes before, also for Zoom, Teams, Google Meet, Webex and Whereby links in invitations
- **Free/busy** and a suggested time when everyone is free
- **Tasks** with due dates, and a side panel next to your mail with the coming week and tasks
- Drag a message onto the side panel to turn it into a **task or event**
- **Dates in mail**: "Thursday at 3 pm", "8 December from 10:00 to 11:30", "morgen om 10u"
  show as chips above the message; one click opens a new event at that time
- Import and export .ics; subscribe to calendars on the web (refreshed every 12 hours)
- Shared calendars (yours with others, theirs with you)
- Contacts' **birthdays** as a calendar you can switch on and off
- A **world clock** in the calendar, and an event's time in those places while you plan it

### Contacts
- **Duplicates**: contacts that are probably the same person (same address, number or full
  name) side by side; merging keeps one card with every detail and its group memberships
- **Details from signatures**: phone numbers, job title and company in a sender's signature
  are offered for their contact (or a new one) with one click; nothing is saved on its own
- Address books with photos, emails, phones, organisation, birthday and notes
- **Groups**, usable as recipients
- vCard import (with duplicate handling) and export
- Photos and contacts appear as avatars in your mail

### Files
- Your Stalwart Files: browse, upload (drag and drop), download, rename, move and delete
- Previews of images and text; attach files to mail and save attachments to Files

### Sharing
- **Team inbox** on shared folders: assign a conversation to yourself or a colleague (everyone
  with access sees it, also in the list), an "Assigned to me" view, and internal team notes in
  the conversation
- Share mail folders and calendars with other users (read, or read and change), and see what's
  shared with you, all from Settings

### Statistics
- How much mail comes and goes, your busiest hours and days, who writes most and how fast you
  usually reply: computed on your own computer, nothing is sent anywhere

### Your server at a glance
- A server page for every user: the TLS certificate, your storage, and SPF / DKIM / DMARC /
  MX checks of your mail domain (public DNS only; Tern never changes anything)
- Signed in as a Stalwart administrator, it also shows the outgoing queue, DMARC/TLS reports,
  storage across all accounts, and your domains' expected DNS records compared with the live ones
- Storage use per account in the sidebar

### Import and export
- **Back up everything** of an account in one go (Settings › Accounts): every mail folder as
  mbox, contacts as vCard, calendars as .ics and your Files, into a dated folder with a README
- Import mbox and .eml (Thunderbird and Apple Mail folders, with read/flag states); export
  folders as mbox
- Calendars as .ics, contacts as vCard

### Looks and comfort
- **Search everything** with Ctrl+K: actions, places, people and messages, plus events, tasks,
  files and your notes, each opening where it lives
- Five looks — Aurora, Glass, Business, Classic and Minimal — in light and dark, with your
  accent colour or the system's
- Integrated title bar with rounded corners (optional), Mica on Windows 11, Aurora backgrounds,
  density, message preview lines and text size
- **Command palette** (Ctrl+K) for every action, place, person and message; keyboard shortcuts
  for everything (`?` shows them)
- Accessible: keyboard navigation, screen-reader labels, contrast checked, reduced motion
- Settings sync between your devices (stored in your own Files on the server)
- A welcome tour; automatic updates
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

Tern checks for updates itself (Settings › System) and installs them on restart. Flatpak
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
