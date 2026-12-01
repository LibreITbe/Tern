# Tern — all features in detail

Tern is a mail client for **Linux, Windows and Android**, built on **JMAP** for the
**Stalwart** mail server. Mail, calendar, contacts, files and tasks are in one app. Everything Tern
stores on the server uses standard JMAP and Sieve, so it works side by side with webmail and
other Stalwart clients.

This document describes every feature: what it does, where you find it, and how it works
behind the scenes where that matters (what is stored where, what works offline, what the
server sees).

> Tern targets Stalwart v1.2. Other JMAP servers may work but aren't a goal. Tern has no
> IMAP, POP or SMTP; JMAP is the only protocol.

---

## Contents

1. [Accounts and signing in](#1-accounts-and-signing-in)
2. [The app at a glance](#2-the-app-at-a-glance)
3. [Today](#3-today)
   - [Spaces](#3b-spaces)
   - [Meeting companion](#3c-meeting-companion)
   - [Week in review](#3d-week-in-review)
   - [Welcome back](#3e-welcome-back)
4. [Reading mail](#4-reading-mail)
5. [Organising mail](#5-organising-mail)
6. [Search](#6-search)
7. [Smart features in mail](#7-smart-features-in-mail)
8. [Writing mail](#8-writing-mail)
9. [Filters, rules and out of office](#9-filters-rules-and-out-of-office)
10. [Privacy and security](#10-privacy-and-security)
11. [OpenPGP and S/MIME encryption](#11-openpgp-and-smime-encryption)
12. [Notifications and the tray](#12-notifications-and-the-tray)
13. [Calendar](#13-calendar)
14. [Tasks and the side panel](#14-tasks-and-the-side-panel)
15. [Contacts](#15-contacts)
16. [Files](#16-files)
17. [Sharing and team inbox](#17-sharing-and-team-inbox)
18. [Statistics](#18-statistics)
19. [My server (health page)](#19-my-server-health-page)
20. [Import, export and backup](#20-import-export-and-backup)
21. [Looks, layout and comfort](#21-looks-layout-and-comfort)
22. [Command palette and keyboard](#22-command-palette-and-keyboard)
23. [Settings and settings sync](#23-settings-and-settings-sync)
24. [System integration](#24-system-integration)
25. [Offline and sync behaviour](#25-offline-and-sync-behaviour)
26. [Languages and accessibility](#26-languages-and-accessibility)
27. [Install and updates](#27-install-and-updates)
28. [Tern on Android](#28-tern-on-android)

---

## 1. Accounts and signing in

### Ways to sign in
- **Just your email address:** Tern finds your mail server itself and shows it ("Mail server:
  mail.example.com · Change") before your password goes anywhere. In this order:
  - **PACC** (`ua-auto-config.<domain>`), which names the JMAP server and the sign-in methods
    (a server that only allows browser sign-in switches the screen to Browser);
  - the domain itself, **autoconfig** (Thunderbird) and **autodiscover** (Outlook);
  - `mail.<domain>` and `jmap.<domain>`.

  Only https, only your own domain and the hosts it names, and a server only counts when it
  really answers as JMAP. Not found: the Server field appears, as it does on "Change".
- **Address + password** (basic auth). Use an app password if your account has two-factor
  authentication: Stalwart refuses the main password with 2FA on, and Tern explains this.
- **Sign in with the browser** using Stalwart's own OAuth server. This is the way to sign in
  with **two-factor authentication (TOTP)**: you type the code on Stalwart's sign-in page. It
  works like this:
  - Tern opens your system browser and listens on a random local port (`127.0.0.1`).
  - It uses PKCE, a random `state` and an issuer check.
  - Refresh tokens rotate automatically, so you don't have to sign in again.
- **OpenID providers** such as **Authentik**: issuer + client id from your admin (Stalwart must
  be configured to accept those tokens).
- Server discovery through `/.well-known/jmap`. Only `https` is accepted (plain http only for a
  local test server).

### Secrets
- Passwords and refresh tokens live **only in the system keyring** (Secret Service on Linux,
  Credential Manager on Windows), never in files or logs.
- Signing out revokes the refresh token on the server (best effort).

### Several accounts
- Add as many accounts as you like. Each gets a colour, and you can reorder them.
- The server's logo is shown as the account icon when the server has one (Stalwart Enterprise
  branding).
- Each account has its own connection and status. If one needs a new password, only that
  account shows **Sign in again**; the others keep working.
- **Unified views** across all accounts:
  - **All inboxes**, **Unread** and **Flagged**;
  - **VIP**, **Reply later**, **Attachments** and **Assigned to me** (team inbox).

### Account menu
At the bottom of the sidebar:
- **Account cards** with status, storage use and "Sign in again".
- **Health chips:** certificate expiring, storage nearly full, outgoing mail failing.
- **Add account**, **Settings**, **Keyboard shortcuts** and **Welcome tour**.

### Storage
- Storage use per account under its name, with a bar when the admin set a quota.
- Without a quota, Tern estimates the use (mail + files).

### App passwords
Settings › Accounts. List, create and delete your Stalwart **app passwords** (for phones and
other mail apps). A new password is shown once with a copy button and never stored by Tern.

### Sign-in and security
Settings › Accounts › **Sign-in and security** (Stalwart accounts):
- **Change your password** (current one + new one twice). When Tern signs in with that password,
  it keeps the new one and stays connected.
- **Two-step verification:** whether it's on, and a button to your server's own account page to
  switch it (done there on purpose: a mistake there can't lock you out through Tern).
- **Apps signed in through the browser:** name, when, last used, from which address, and whether
  your administrator checked the app. **Sign out** any of them; Tern's own is marked.
- **Passkeys:** see and delete them (new ones are added on your server's page).

---

## 2. The app at a glance

- **Rail** on the far left: Today · Mail · Spaces · Calendar · Contacts · Files · Statistics
  (Ctrl+1 … Ctrl+6 in that order without Spaces; Spaces is Ctrl+7).
  - Modules without a server capability are hidden.
  - The Tern mark at the top shows the overall connection state.
- **Mail:** sidebar (accounts, folders, views, labels, saved searches) · message list · reader ·
  optional side panel (agenda and tasks).
  - The views (All inboxes, Unread, Flagged, VIP, Reply later, Notes, Orders & trips,
    Attachments, Newsletters, Clean up, …) are compact tiles at the top. Pin the ones you use;
    the rest are under **More**. Right-click a tile to remove it.
- Every module stays loaded in the background, so switching keeps your place.
- **Windows:** messages and drafts can open in their own window (Shift+Enter or "Open in new
  window"). One draft is never open in two windows at once.

---

## 3. Today

The first module in the rail: your day on one page, read from the local cache (works offline).

- **Inbox radar** (at the top, when anything needs you): everything waiting on you on one round
  screen. The closer to the centre (rings "Now", "Soon", "Later"), the sooner it needs you; each
  kind has its own sector:
  - **Questions** to you that nobody answered (last 21 days);
  - **For you:** mail to you alone, waiting for your answer, from people you've written to or
    have as a contact (so shops and services don't flood it);
  - **Invitations** in the next two weeks you haven't answered (sooner = closer);
  - **Your promises** due within a week or overdue, and **Promised to you** that are overdue
    (not when the promiser wrote again, or you ticked it as kept);
  - **No reply:** your mail that came back with nobody answering (follow-up reminders).
  Older questions and waiting mail drift inward; VIPs get a gold ring and come closer; "Reply
  later" mail is faded and further out. People show with their photo or initials, urgent ones
  with a soft halo; the centre counts what's in "Now". Hover a dot for who, what and why
  ("Asked you: "Can you take the release notes?""), click to open the conversation, the
  promise's mail or the meeting page. Beside it the same items as a list, most urgent first
  (the keyboard way in), with × to take one off the radar (until something new arrives).

- **Meetings** today, with a **Join** button for video calls from 10 minutes before.
- **Tasks** due today or overdue.
- **Unread mail from people** (not newsletters or notifications).
- **Waiting for your answer:** conversations from people whose newest message is theirs, 2 to
  30 days old ("Lars Hendriks · 24 days"), and people who wrote three or more times this week
  ("3× this week"). Mail from your own addresses, muted mail and "Reply later" mail is left
  out; × hides a nudge until they write again.
- **Waiting for a reply:** sent mail with a follow-up reminder that nobody answered.
- **Flagged** mail.
- **Promises** (the promise keeper): promises in your mail of the last 60 days (English and
  Dutch, see Spaces › Promises) that are slipping:
  - **yours** due today, tomorrow or overdue ("You promised · 2 days late"), with "Make it a
    task";
  - **theirs** that are overdue with nothing from them since ("Eva promised · by Thursday ·
    nothing since"), with **Nudge**: a reply that opens with a friendly reminder quoting their
    own sentence.
  A promise counts as kept when the one who made it wrote again in that conversation, or when
  you tick it (remembered on this device, shared with the spaces' Promises).
- **Keep in touch:** spaces and people you want to hear from every so often (a rhythm from
  every week to every six months: in the space's editor, or on a person in Flock), when the
  last mail is older than that: "No mail for 24 days (you wanted every 3 weeks)". **Write**
  starts a new message with an opener about the last topic; **Later** hides it for a week.
  The rhythms are synced settings.
- **Week in review:** a link at the top, and on Friday afternoon and the weekend a banner
  "Your week in review is ready".

Opening something switches to the module where it lives.

---

## 3b. Spaces

A page per client or project (rail: **Spaces**, Ctrl+7; Dutch "Dossiers"). You tell Tern who
belongs to it: their **email domains** (subdomains count too) and/or **single addresses** (for
people at gmail.com and the like). Everything else is gathered from the mail, calendar and files
already on your device:

- **Facts:** last contact, number of conversations (and this year), the next meeting.
- **Timeline:** every conversation with them, newest first, by month, with your private notes on
  the row, and past meetings.
- **Waiting for your answer** and **Coming up** (meetings with them in the next 90 days).
- **People:** their contacts and everyone else seen in the conversations.
- **Tasks:** open tasks that mention them, plus "New task" (marked with the space).
- **Folder in Files** (optional): its files, with Open in Files.
- **Attachments** they sent.
- **Write** to one of them, edit or delete the space (only the space goes).
- **Plan a meeting:** first tick who to invite (the people of the space, the three you mail
  most already ticked), then the calendar opens with them invited.
- **Suggested spaces:** the domains you mail with most (not free-mail providers, your own
  domains, newsletters or no-reply senders), one click to create.

A space page has four tabs:
- **Overview:** everything above, plus:
  - **Since you were last here** (after two hours away): conversations with new mail, what
    waits for your answer, new documents, meetings this week. "Got it" hides it.
  - **Promises:** sentences in your mail with them where you or they commit to something
    ("I'll send the quote by Friday", "ik stuur je morgen de offerte"), English and Dutch,
    with the date when one is mentioned; overdue ones stand out. Tick one off when it's kept
    (remembered on this device), or make your own a task (due on that date). Read from the
    mail text on this device (opened or kept offline), last four months.
- **Flock:** the space's own sky. Its people grouped by where they work (one colour per
  domain when the space has several), **bridges** in grey (others in their conversations:
  colleagues, advisers; "Add to space" on the person card), a dashed ring around the person
  you mail most, and **new faces** (no mail in the three months before). Same time slider.
- **Pulse:** a year of mail with them per week (theirs above the line, yours below, meetings
  marked), how fast you answer them and they answer you (median, last three months, and
  whether that changed), conversations now vs. the three months before, and plain sentences
  when something is unusual ("Quiet for 4 weeks — unusual for them", "Cooling down",
  "They usually wait longer for you than you wait for them").
- **Documents:** their attachments with the versions of one document stacked ("Offerte v1",
  "Offerte v2 (1)", "offerte_final", "Offerte 2026-11-03" are one document), the newest on
  top, older versions folded out. Save one, open its conversation, or **save the newest
  versions to the space's folder** in Files (no upload: the same file on the server).

More (the "…" menu):
- **All mail with them:** a search `space:"Name"` (mail from, to or cc any of its people;
  also typed by hand in the search box).
- **Handover pack…** (desktop): a new folder with `Summary.md` (people, what's waiting,
  promises, coming up, tasks, notes, recent conversations, documents), `Contacts.vcf`, the
  conversations as `.eml` files and the newest version of each document. Online (the mail and
  documents are downloaded).

Spaces outside the Spaces page:
- **Mail:** a chip with the space's name on list rows (sender, or recipient for your own mail)
  and in the reader under the subject (click: opens the space).
- **Composer:** when a recipient belongs to a space, a quiet line under the subject: "Acme:
  2 waiting for your answer · meeting Thu 14:00 · last contact 3 days ago" (the name opens
  the space).
- **Command palette:** every space, and "Mail with <space>".

Spaces are a synced setting, so all your devices have the same ones. Works offline (except
the handover pack).

---

### Flock
The first entry in Spaces (Dutch "Zwerm"): everyone you mail with, as a sky.
- **You in the middle**; the more (and more recently) you mail with someone, the closer they
  are. Bigger stars = more conversations.
- **Constellations:** each space gets a sector with a coloured arc; its people in its colour.
  Everyone else is a calm colour. Click a constellation's name to open the space.
- **Lines** join people who are in the same conversations (small ones, ≤ 8 people).
- A **halo** marks who's waiting for your answer, a gold **ring** a VIP.
- **Time slider:** three months at a time, back up to a year; the stars glide to their new
  places (not with reduced motion).
- **Drifting away:** people you mailed a lot in the three months before, but not in this
  period; they sit at the edge.
- Click a person: conversations in this period (and before, in amber when it went down), who
  wrote how much, last contact, their space, what's waiting, **Write** and **Their mail**.
  Hover or focus highlights their connections. Esc or a click on the sky lets go.
- Only people mail counts (no newsletters, notifications or no-reply senders), from your own
  accounts, from the mail on this device.

## 3c. Meeting companion

A page per meeting with other people (Dutch "Afspraakpagina"). Open it from the meeting's title
in Today, the **Meeting page** button in the calendar's event details, a meeting in a space's
timeline, or the card that appears **10 minutes before** a meeting starts (until 5 minutes after;
dismissible).

- **Before:** who's coming and their answer; for each person the last contact, number of
  conversations, what's **waiting for your answer** and their **spaces**; recent mail with them;
  their attachments; the agenda (the event's description) and the **Join** button.
- **During:** a notes pad, saved as a private note (synced like conversation notes).
  `[ ] text` is an action item for you, `[ ] text @Eva` one for Eva (first name, full name or the
  start of the address), `[x]` is done.
- **After:**
  - **Send the summary:** a mail to everyone else, already written from your notes (notes and
    action items per person), from the meeting's account, ready to check and send;
  - **Add my tasks:** your own action items become tasks (once; a second click adds only new ones);
  - **Plan the next one:** the event editor with the same title, agenda and people.
- A space's timeline shows the first line of a meeting's notes.

---

## 3d. Week in review

A look back at one week (from Today's link or banner, or the command palette), cache only:
- **Tiles:** mail from people (and in all), what you sent against your usual week, your
  median reply time against the twelve weeks before ("faster than usual (16 hours)"), and
  promises due that week that were kept.
- **Your spaces this week:** a bar per space with mail in and out (click: the space).
- **Promises not kept yet**, **Still waiting for your answer** (since the week began, at least
  a day), and **Meetings** with others that got no mail with them afterwards (click: the
  meeting page, to send a summary).
- **‹ ›** go back up to a year; **Mail it to me** puts the summary in a new message to
  yourself.

---

## 3e. Welcome back

Catching up after a holiday or a few days off, without reading 300 mails.
- **When:** Today shows "Welcome back!" when Tern wasn't open on this device for three days or
  more, or when an out-of-office on the server ended in the last two weeks (its dates, checked
  once a day). Also any time from the command palette ("Catch up"), and the start date can be
  changed on the page.
- **Sorted** (every Inbox conversation with mail since then, from the mail on this device):
  - **Needs you:** a question to you that nobody answered (shown with the question), or mail
    to you alone. Questions first.
  - **Solved without you:** someone else answered the question ("Bob answered"), the one who
    asked says it's sorted ("never mind", "found it", "laat maar", "al opgelost"…), or you
    already replied from another device.
  - **For your information:** newsletters, notifications, mail where you were in Cc (not in
    To), and group mail without a question; grouped, folded.
- **One click:** "Archive the solved and FYI ones" (with Undo; **Keep** leaves a conversation
  in the Inbox), then "Go through them one by one" opens Triage on what's left.
- **What changed:** promises made to you while you were away, meetings you're invited to that
  were planned or moved (still ahead), and new documents.

---

## 4. Reading mail

### Message list
- **Conversations or separate messages** (Settings › Reading). In conversation mode, actions
  apply to the whole conversation in that folder.
- Preview lines (0–3), density, sender avatars:
  - initials in a colour hashed from the address;
  - contact photos, or Gravatar if you opted in.
- **Chips** in rows: labels, attachments, follow-up, one-time code, assigned person, private
  note marker.
- **Quick actions** on hover: archive, delete, read/unread, flag, snooze, reply later. A recent
  one-time code shows a "copy" button first.
- **Swipe** on a touchpad: swipe left far enough to archive (a short swipe deletes), swipe right
  to snooze. You can switch this off.
- Smooth animations when rows leave or arrive (off with reduced motion).
- **Infinite scroll:** older pages are fetched from the server as you scroll.
- **Inbox zero:** an empty inbox shows one of seven calm skies, depending on the time of day.

### Conversation view
- **Newest first.** Replies are drawn as a tree: a straight column for back-and-forth, and an
  indented branch with connector lines when someone replies to an earlier message.
- The open message fills the visible height. Older messages are collapsed.
- **Drafts** in a conversation are offered as "Continue writing" instead of being shown as
  messages.
- **Thread map** (conversations of 3 or more messages; the branch button in the toolbar,
  remembered on this device): the conversation drawn as a map. One lane per person (you on
  top), time from left to right; each message is a dot in its writer's lane with a curve from
  the message it answers. A dashed curve is a **fork**: someone went back to a message that was
  already answered. Small marks show who was addressed (filled: To, hollow: Cc). Open
  questions to you are amber rings, promises flags (green once the one who promised wrote
  again, red when late), attachments clips (with a "v" for a new version of a document sent
  earlier), mentioned dates pins. Lanes say who joined later, who went quiet and who never
  wrote, with a bar for how much each person wrote. Hover a dot for a preview, click to open
  the message; long conversations scroll with a mini-map, and "Bigger" opens it window-wide.
- **Where it stands** (conversations of 6 or more messages): a folded line on top ("2 open
  questions · 1 open promise · 1 date · 3 documents"); opened, it lists questions they asked
  after your last message, promises on both sides (with "wrote again" when the promiser did),
  dates still ahead (one click: a new event), who joined along the way, and the newest version
  of each attachment (save it, or jump to its message). Read from the text on this device;
  messages that aren't there yet are counted. Open or closed is remembered on this device.

### Message rendering
- Every message is **sanitized in Rust** (ammonia) and shown in a **sandboxed frame** where no
  script can run, with a strict content security policy.
- Embedded (`cid:`) images are shown. **Remote images are blocked** until you allow them for this
  message or always for this sender.
- **Dark mode for messages:** plain messages follow the dark theme, with a sun/moon switch per
  message. Designed mail (with its own colours) keeps its white background.
- **Message zoom** follows the app's text size.
- **Find in message** (Ctrl+F): every hit is highlighted; jump between hits.
- **Show original:** headers and raw source in a dialog.

### Reader notices
Under the reply buttons, in a fixed order of importance:
1. **Warnings:** failed sender check, misleading links, OpenPGP status, check details.
2. **Things to decide:**
   - scheduled send;
   - calendar invitation;
   - read receipt request or report;
   - one-time code;
   - follow-up;
   - unsubscribe in progress;
   - blocked remote images.
3. **Content:** smart cards and date chips.
4. **Quiet lines:**
   - mailing list + Unsubscribe;
   - trackers removed;
   - masked address used;
   - contact details found in the signature.

### Attachments
- Chips with size and type. **Risky attachments** (programs, scripts, macros, and disguised
  names like `invoice.pdf.exe`) are red, and saving them asks first.
- **Save** (a dialog chosen by you; Tern never opens files with another program) and **Save to
  Files**.
- **PDF viewer** inside Tern (pdf.js in an isolated window that can't call the app).
- **Fill in and sign PDFs** in the viewer: form fields are typed into directly; **Text** puts
  typed text anywhere on a page (a place and date, a name on a scanned form); **Sign** places
  your signature, drawn with the mouse, touchpad or finger, or **typed**: your name in a
  handwriting font of your choice (remembered on this device if you like; ✎ makes a new one;
  drag to move, the corner handle to resize, × to remove); **Date** puts today's date where
  you click; typed text moves by its ⠿ grip; **Ctrl+Z** undoes adding, moving, resizing,
  editing and removing. **My details** fills empty fields named like "Voornaam", "Naam",
  "E-mail", "Telefoon", "Bedrijf", "Functie" or "Datum" (also French, German, English) with
  your name, address, phone, company and today's date, from your sending address and your
  own contact card; it never overwrites what's there. **Save copy…** writes
  "name (signed).pdf"; **Reply with signed copy** opens a reply to the message with it attached
  and closes the PDF window. **Lock** (on by default, remembered) flattens the copy: fields,
  text and signature become part of the pages, so it can't be changed in any PDF reader any
  more; if a PDF can't be locked, Tern says so and the copy stays editable. The original
  stays as it was. This is a visual signature (like a signed scan), not a digital certificate signature.
  Desktop only for now.
- **Image gallery** for image attachments, with ←/→, Esc and save.

### Person card
Click a sender's name or avatar to see:
- their contact details;
- recent mail from them;
- the attachments they sent;
- meetings with them in the next 30 days.

From the card you can **mark them as VIP**, **write** to them or show **all their mail**.

### More actions (the "…" menu)
- **Print…** and **Print conversation…** (Ctrl+Shift+P). On Linux, "Print to File" saves a PDF.
  The printout uses the same safe rendering as the reader.
- **Save as .eml**, **Show original**, **Open in new window**.

---

## 5. Organising mail

### Basic actions
- Archive, delete, move, flag, read/unread, report spam / not spam.
- Archive creates the Archive folder when it doesn't exist yet.
- In Trash, delete is permanent (asked first).
- **Report spam** sets `$junk` and moves the mail to Junk, which trains Stalwart's spam filter.
  "Not spam" moves it back.
- **Undo** (toast, or Ctrl+Z) for archive, delete to Trash, move, snooze and spam. Undo works
  even while the original action is still waiting to reach the server.

### Several messages at once
- Ctrl+click, Shift+click, Shift+arrows, Ctrl+A. Esc clears the selection.
- With two or more selected, the reader shows bulk actions: archive, delete, move, label, read,
  flag. One Undo undoes all of it.
- **Drag** a message or a selection onto a folder in the sidebar.

### Folders
Right-click a folder (or press Shift+F10 / the menu key) to:
- create a subfolder, rename or delete it (with everything in it, asked first);
- **Mark all as read**, also for mail not cached yet;
- **Import into this folder…** or **Export folder as mbox…**.

Special folders (Inbox, Sent, …) can't be renamed or deleted.

### Smart inbox
Inbox and All inboxes are split into tabs: **People · Newsletters · Notifications**.
- The tab comes from the mail's headers: mailing-list headers, auto-submitted, robot senders
  such as `noreply@`, and feedback IDs.
- **People you know always count as people:** contacts, people you wrote to, and your own
  addresses.
- Each tab has its own unread count. You can switch the split off in Settings › Reading.

### Newsletters as a reading list
The book button in the Newsletters tab opens newsletters one by one in a centred reading
column:
- **Next**, **Archive and next**, **Mark all as read**;
- keys j/k/n/e;
- a newsletter is marked read after a moment.

### Triage
The sparkle button in the Inbox header (or "Triage" in the sidebar's More, or the command
palette) goes through the inbox **one conversation at a time**:
- **Archive** (e), **Reply later** (h), **Snooze** (b), **Reply** (r), **Delete** (#),
  **Skip** (j / →), back to a skipped one (k / ←);
- the whole inbox, only People, or only unread;
- a counter and progress bar; at the end, a summary and "Go through the skipped ones";
- on a phone, swipe the message left to archive, right to skip;
- undo works as everywhere. Replying returns to the same place afterwards.

### Labels
- Coloured labels, stored as **JMAP keywords** on the server: Thunderbird's `$label1…5` plus
  your own tags. Other devices and clients see them.
- Names and colours are in Settings › Reading and are synced.
- Add labels with the reader button, the `l` key or the context menu.
- The sidebar's **Labels** section lists them. Search with `label:Work`.

### Saved searches
Press "+" next to a search's results to keep it as a smart folder in the sidebar (synced).

### Snooze
- `b` or the clock button: later today, tomorrow, next week, or a date and time.
- The mail goes to a **Snoozed** folder and comes back to the Inbox **unread** when it's time.
- It is stored as a server keyword, so any Tern that is online wakes it (also on another
  computer). It works offline: the action is queued.

### Reply later
`h` or the button: puts the conversation on a "Reply later" stack (a server keyword) with its
own view in the sidebar.

### VIPs
- Mark people as VIP from the person card or Settings › Notifications.
- VIPs get a badge, a **VIP** view and `is:vip` search, and can be the only ones who notify you.

### Mute
Mutes a conversation for good:
- it is archived, and **new replies skip your inbox** (marked read and archived automatically,
  within seconds of arriving);
- the mute is a server keyword (`$muted`), so it holds on every device.

### Follow-up reminders
"Remind me if nobody replies" in the composer: after 1, 3 or 7 days, or on a date you pick.
- If nobody outside your own addresses answered by then, the sent message comes back to your
  Inbox, unread, with a **"No reply yet"** banner and a **Done** button.
- Stored as a server keyword, so any of your devices does it.

### Clean up
The broom button in the Inbox header. Tern counts who fills your inbox (the newest 3000
messages per account) and offers, per sender:
- archive all;
- delete all;
- unsubscribe;
- make a rule ("always …").

A second tab, **Biggest messages**, lists the messages that take the most room on the server
(every folder, biggest first, asked from the server) with their attachments, folder and size,
and your storage use on top. Tick some to see how much they free, then move them to Trash;
those already in Trash are deleted for good (asked first). Clicking the storage bar under an
account in the sidebar opens this tab.

### Unsubscribe
- **One-click unsubscribe** when the sender supports the standard one-click method.
- Otherwise an unsubscribe mail is sent for you, or the sender's page opens in your browser
  (Tern never loads it itself).
- Always asked first, never automatic. Afterwards Tern offers to archive or delete that
  sender's mail in your Inbox.

### Batched delivery
Settings › Notifications › **Delivery times** (e.g. 09:00, 13:00, 17:00).
- New mail shows in the inbox only at those times, with one notification per slot.
- VIPs always come through.
- A "Show now" banner reveals what's waiting.

### Attachments view
Sidebar › **Attachments**: every attachment across all your mail.
- Thumbnails for images.
- Type chips (documents, images, spreadsheets, …).
- Search by name, sender or subject, or with `from:`, `before:` and `after:`; words also match
  the text **inside** attachments Tern has read (see Search).
- **View** PDFs (Tern's PDF window) and images (full size, ←/→ through the list, Esc) without
  leaving the view; click the thumbnail or the eye button.
- Open the conversation it came from.

### Bills & renewals
Sidebar › **Bills & renewals** (and a card on Today, and the Due calendar): Tern reads your
invoices and contracts, including their PDF, Word and other attachments, on this device.
- **Bills to pay:** the amount ("te betalen", "amount due" beats a plain total; sub-totals and VAT
  count less), the due date (or the invoice date plus "within 30 days"), the IBAN and the Belgian
  structured reference (both checked with their checksums, so a misread number isn't offered),
  the invoice number. Copy buttons for IBAN, amount and reference; **Paid** marks the
  conversation on the server (every device sees it); "check the invoice" when Tern isn't sure.
  Dutch, English, French, German.
- **Renewals:** contracts and subscriptions that renew or end ("wordt stilzwijgend verlengd tot",
  "renews automatically on"), with the notice period ("opzegtermijn van drie maanden", "at least
  30 days notice") and so the **last day to cancel**; **Add task** puts it in your tasks.
- Not a bill or contract? Hide it (this device).
- Today shows bills due within a week and renewals to act on within 30 days; the Due calendar
  shows both on their day.

### Orders & trips
Sidebar › **Orders & trips**: every booking, order and parcel found in your mail (flights,
trains, hotels, restaurants, events, rental cars, parcels with tracking links).
- Sections: **Coming up**, **Recent** (45 days), **Earlier**.
- The first scan looks back 6 months, then keeps up in the background.
- Cards offer **Add to calendar** and **Track parcel**.

### Private notes
A private note on any conversation ("called back, offer comes Monday"):
- shown above the conversation, marked in the list, and all together under **Notes** in the
  sidebar;
- stored in your own Files (`.tern/notes.json`), so every device has them. Notes are merged per
  conversation, and the newest edit wins.

### Invoice collector
See [Filters, rules and out of office](#9-filters-rules-and-out-of-office).

---

## 6. Search

- **Scope:** this folder, or all mail (and across all accounts in unified views).
- **Query syntax:**
  - words and `"phrases"`;
  - `from:`, `to:`, `subject:`;
  - `has:attachment`, `is:unread` / `is:read` / `is:flagged` / `is:vip`;
  - `label:` / `tag:`;
  - `space:Name` (or `space:"Two words"`): mail from, to or cc anyone in that space;
  - `before:YYYY-MM-DD`, `after:YYYY-MM-DD`.
  - Unknown operators are searched as plain text.
- **Plain words**, English and Dutch: "from bob last week with pdf", "van carol vorige maand",
  "unread from lars", "invoice in december", "since friday", "met bijlage". Tern shows how it
  read them ("Searching for `from:bob after:… has:attachment pdf`") with **Search the words
  instead**. A query with operators or quotes is taken literally.
- **Online**, the server searches everything. Stalwart matches whole words; when all its results
  fit on one page, Tern adds cached mail where your word is **part of a longer word**
  ("contact" finds "Contactformulier"). **Offline**, or when the server fails, Tern
  searches its local full-text index:
  - subject, sender, recipients and preview of all cached mail;
  - plus the text of every message you've opened.
  - Accents are ignored, and the last word matches as a prefix.
- Results found online are cached, so they're findable offline later.
- **Inside attachments:** words in PDFs, Word, Excel, PowerPoint, OpenDocument and text files
  count too ("the contract with the notice period", "the PDF with the IBAN"). Results show
  where: "📎 contract.pdf …the **notice period** is three months…". Stalwart already finds
  mail by words in PDF, Word and OpenDocument files; Tern reads those attachments to quote the
  sentence. Offline it searches its own index: Tern reads the attachments of the mail it keeps
  offline (and of messages you open or find) on your device and keeps only their text, never
  the files. Excel is only found this way (the server doesn't read it). PDFs are read in a
  separate helper process with a time limit, so a broken file can't take Tern down; Tern for
  Android reads Office and text files, not PDFs. Encrypted mail's attachments are never read.
- **Search everything** (Ctrl+K): besides messages and people, also calendar events, tasks,
  files and your private notes. Each opens where it lives.

---

## 7. Smart features in mail

### Smart cards
Mail that describes a reservation in machine-readable form (JSON-LD) gets a card:
- flight, train, bus;
- hotel, restaurant;
- event, rental car;
- parcel.

Cards show times, places, confirmation numbers and tracking. Buttons: **Add to calendar**
(prefilled event), **Track parcel** (opens the carrier's https link in your browser).

Amazon sends no such data, so its order mail is read from the text instead (Amazon's own domains
only): one **Order** card per order with the first item, the order number, the expected delivery
(day or window) and the status (ordered, shipped, delivered). **View order** / **Track parcel**
opens the order on Amazon's own site. Orders & trips lists them too.

### Dates in mail
"Thursday at 3 pm", "8 December from 10:00 to 11:30", "morgen om 10u" appear as **date chips**
above the message. One click opens a new event at that time. English and Dutch.
- Only clear mentions count: written-out weekdays, today/tomorrow, "next Friday", day + month,
  and numeric dates with a year.
- Ignored: quoted text, dates in the past, forwarded parts, and mail with a one-time code.
- At most three chips per message.

### One-time codes
Login and verification codes are spotted in new mail:
- a **Copy code** bar in the reader, with **Delete message** after copying;
- a chip and copy button in the list (for mail under 24 hours old);
- the code in the notification.

Tern tells codes from order numbers, postcodes, amounts, phone numbers and years.

### Contact details from signatures
When a sender's signature has phone numbers, a job title or a company that their contact lacks,
a quiet line offers **Add to contact** (or creates one). Nothing is saved on its own.

### Bounces
- When the server returns a message ("Failed to deliver"), the reader says in plain words who
  wasn't reached and why: the address doesn't exist, the domain has no mail server, their
  mailbox is full, too big, refused, or not delivered yet. A likely typo comes with
  "Did you mean …?". **Send again** (or **Fix and send again**) opens the original as a new
  draft to just those people; **Open the original** shows it in Sent. The server's own words
  are one click away.

### Read receipts
- Requests for a read receipt: **ask / always / never** (Settings › Reading). "Always" never
  answers for mail in Junk, so spammers don't learn your address works.
- Request one yourself in the composer. Incoming receipts say "X opened your message".

### Calendar invitations
An invitation shows a bar with the event, your calendar's conflicts and **Accept / Maybe /
Decline**. The organiser is notified, and the event is updated in your calendar. Video call
links get a **Join** button.

---

## 8. Writing mail

### The composer
- Rich text: bold, italic, underline, lists, quotes, links, tables, text colour and size.
- **Inline images** (paste or drop) and **attachments** (from disk, drag and drop, or **from
  Files**).
- Pasting from other apps keeps the structure but drops foreign styles.
- **Reply, reply all, forward.** Write above or below the quote, with or without the quote.
- The send bar is at the top. **Ctrl+Enter** sends.
- **Pop out** into its own window.
- **Drafts** are saved continuously to the local database and synced to the server's Drafts
  folder. Offline drafts wait under "Not yet synced".

### Recipients
- Suggestions from contacts, people you've written to and your sent mail, offline too.
- **Contact groups** expand into their members.

### From and identities
- Send from any identity of any account. Changing the sender swaps the signature.
- Settings › Writing › **Sender addresses**: create identities for your aliases, set name,
  **Reply-To** and an automatic **BCC**. Stored on the server.

### Signatures
- Stored **on the server** (the JMAP identity), so webmail and other clients use the same
  signature.
- Rich editor, **HTML import** (e.g. from a signature generator), your own logo (https image
  links are kept, as other mail programs do).
- If another app changes your signature, an open composer picks up the change within seconds.

### Sending
- **Send and archive** (replies, Ctrl+Shift+Enter): sends and archives the conversation in one
  go. Undo of the send brings the conversation back too.
- **Spell check** while writing (Settings › Writing): typos are underlined, right-click for
  suggestions. On Linux it uses your computer's language, Tern's language and English (the
  dictionaries installed on the system).
- **Undo send** (0–30 s, default 10): the message is held on the server and Undo brings it back
  as a draft.
- **Send later** at a chosen time: it waits in a **Scheduled** folder (on the server, so your
  computer may be off) and can be cancelled from any device.
- **Their morning:** when the recipient lives in another time zone, "their morning" sends at
  09:00 their time.
- **Check before sending:**
  - "see attached" with no attachment (English, Dutch, German, French);
  - "Hi Carol" when no Carol is among the recipients;
  - a question or request from the message you're answering that your reply doesn't cover
    (see Reply coach);
  - an address with a likely typo in a well-known mail domain or a top-level domain that
    doesn't exist ("gmial.com", "outlook.con"), with the fix in one click; people you wrote to
    before or who are in your contacts are never questioned;
  - Reply all to 10 or more people, with "Reply to {sender} only";
  - someone outside your organisation (the domains of your own addresses) in a reply or
    forward of a conversation that was internal so far.
  - You get **Send anyway** / **Go back**.
- **Reply coach** (new replies): a card above the text lists what the message you're answering
  asks of you: questions (sentences ending in "?", the subject too: "Can you review my PR before
  3pm?") and requests ("Please send me the budget for Q3.", "Kun je de offerte nakijken."),
  English and Dutch, from the writer's own text only (no quotes, signature or older messages;
  small talk like "How are you?" and courtesies like "let me know if you have any questions"
  are left out; the same thing asked in subject and text counts once). Each one ticks itself
  off while you type when your reply uses its telling words ("budget", "Q3"), when you answer
  it right under a quote of it (**Answer here** quotes it at the cursor), or, for a single
  question, when you start with yes / no / sure / ja / prima… You can also tick one by hand.
  "Carol asked 3 things · 2 answered", with a small meter; the card turns green when all is
  answered and can be folded away (remembered). Not for forwards, or for drafts reopened later.
- **Read receipt** request, **OpenPGP** sign/encrypt (see below), **follow-up reminder**.

### Templates and text shortcuts
- Save the current text as a **template** (stored as mail in a "Templates" folder on your
  server, so every device has them).
- Insert one from the menu (Ctrl+Shift+T), or type `;name` + space to insert it inline.

### Send individually (mail merge)
- With two or more addresses in To, **Send individually** gives everyone their own copy.
- Placeholders are filled per person: `{first name}`, `{name}`, `{email}` (Dutch: `{voornaam}`,
  `{naam}`, `{e-mail}`). The first name comes from the contact, else from the name in the
  address.
- Attachments are uploaded once. Undo stops all copies at once. At most 500 recipients.

### Video call link
The composer's camera button inserts a link to a new **Jitsi Meet** room (meet.jit.si or your own
Jitsi server).

### Propose times
The composer's calendar button opens **Propose times**:
- free slots from all your calendars;
- working hours, from an hour from now, spread over the next three weeks (at most one per
  morning and afternoon).

Pick the ones you want; they are inserted as a list with your time zone.

### Quick compose and mailto
- **Quick compose from anywhere:** a global keyboard shortcut of your choice (Settings › System)
  opens a new message window, even when Tern is in the background. Also from the tray.
- **Default mail app:** `mailto:` links open a new message in Tern (with to, cc, bcc, subject,
  body).

---

## 9. Filters, rules and out of office

Everything here is stored **on the server** as a Sieve script, so it works on every device and
even when Tern is closed.

### Filters (Settings › Filters)
- Conditions: from, to/cc, subject, body × contains / is / doesn't contain / isn't.
- Actions: move to a folder, mark read, flag, forward (keeping a copy), delete, stop.
- Enable/disable rules, reorder them, and add **your own Sieve** for anything else.
- Invalid Sieve is reported with the server's explanation.

### Rules from a message
The filter button by the sender (or right-click a message): **always move / mark as read /
delete mail from this sender**, optionally applied to the mail already there.

### Out of office (Settings › Out of office)
- Subject, message, start and end date.
- It doesn't reply to mailing lists, bulk mail or other autoreplies.
- Without filters it uses Stalwart's own vacation response (other clients see it). With
  filters it lives in Tern's script.

### Blocked and trusted senders
Settings › Filters › **Blocked and trusted senders**: your Stalwart server's own lists, so they
apply everywhere (other apps and webmail see them too). Changes are saved at once.
- **Blocked:** an address or a whole domain (`@example.org`, subdomains included). Their mail goes
  to **Junk**, also when the Screener is on.
- **Trusted:** never moved to Junk.
- Senders blocked earlier through Tern's own filter script are moved to these lists
  automatically.

### Screener
Off by default. When on, mail from **first-time senders** waits in a **Screener** folder:
- One row per sender, with **Let in** or **Block**.
- Known people (contacts, people you wrote to) go straight to the inbox.
- **Block** puts the sender on the server's block list and moves their waiting mail to Junk.
- Spam still goes to Junk as before.
- The allow list can hold whole domains.

### Masked addresses
Settings › Filters › **Masked addresses**: give each website or newsletter its own address,
**made by your Stalwart server** (e.g. `webshop.a5hh…@yourdomain`).
- Say what it's for ("Webshop") and the address is copied for you.
- Mail to it shows "sent to your masked address for Webshop", so you see who passed it on.
- **Switch one off** when it gets spam: mail to it is then not delivered at all. Or delete it.
- Older `you+tag@yourdomain` addresses made by earlier versions keep working (switched off,
  their mail goes to Trash) and are listed below the new ones.

### Invoice collector
Settings › Filters › **Invoice collector**. Incoming invoices are recognised by a PDF
attachment plus a word like invoice, factuur, facture, Rechnung, receipt, creditnota, or INV123
in the subject or file name. Each one is:
- **filed in Files** under `Invoices/<year>/<month>/` as "YYYY-MM-DD name.pdf" (the folder name
  is yours to choose);
- optionally **forwarded** to your accountant or bookkeeping tool;
- marked on the server, so no other device files or forwards it again.

"Collect earlier invoices" goes back 3 months or a year. Mail from yourself is skipped.

---

## 10. Privacy and security

### Mail content
- **Remote images blocked** by default. Allow them per message or per sender. Allowed images are
  fetched by Tern itself (no cookies, no referrer, size limits, type checked) and embedded, so
  the message frame never contacts the internet.
- **Tracking pixels** are recognised, named in a quiet line and **never loaded**, even when
  images are allowed.
- **Links are cleaned** of tracking parameters (`utm_*`, `fbclid`, `gclid`, `mc_*`, …).
- **Misleading links:**
  - a link whose text shows one domain but goes to another gets a ⚠ → real host marker;
  - so do links to bare IP addresses or look-alike (IDN) domains;
  - the message gets a warning banner.
- **Dangerous attachments** are marked red, and saving asks first.
- No script in mail ever runs. Mail can never call the app.

### Sender checks
- **SPF, DKIM and DMARC** results from your Stalwart server give a **Verified** badge, or a
  warning banner for forged senders. Details are in a panel.
- Only the header your own server added is trusted. Copies further down could be forged.
- **Spam score:** Stalwart's verdict, score and the rules that fired are shown per message.

### Your data
- **No telemetry.** Tern only talks to your mail server, plus a few things you trigger:
  - Gravatar (opt-in);
  - DNS checks (on request);
  - calendar subscriptions;
  - update checks (can be switched off).
- **Gravatar** is off by default. When on, only people you write to or have as contacts are
  looked up, never random senders.
- Passwords, tokens and private keys stay in the system keyring. Message bodies and secrets are
  never logged.

### Recover deleted items
Stalwart Enterprise only. The **undo button in the Trash folder's header** lists what your server
still keeps after you deleted it for good: mail, files, calendar events and contacts, with when it
was deleted and until when it's kept. **Restore** puts it back (in its folder, or the Inbox).
Your administrator sets how long under Data retention › "Archive deleted items for" (Stalwart
needs a restart after changing it).

### Encryption at rest
Settings › Security: switch on Stalwart's **encryption at rest** with your OpenPGP key. New
mail is stored encrypted on the server, and Tern shows "Encrypted on your server".

---

## 11. OpenPGP and S/MIME encryption

Settings › Security explains both standards (they don't work together: use the one the people
you write to use) and switches between an **OpenPGP** and an **S/MIME** panel; each shows whether
it's set up. "Sign new messages by default" sits above both and applies to either.

### Keys
- Generate keys (Ed25519/Cv25519 or RSA 4096), or import existing ones.
- Private keys live **only in the system keyring**. Your passphrase is remembered for 60
  seconds, or for the session if you tick the box.

### Reading
- Decrypts and verifies PGP/MIME, signed messages and inline PGP.
- Decrypted content stays **in memory only**; the cache keeps the encrypted version.

### Writing
- **Sign** and/or **encrypt** per message (to every recipient and yourself).
- Encrypted drafts are never stored on the server in plain text. Undo send and send later
  still work.

### Finding keys
- **Autocrypt:** your key is attached to outgoing mail (optional), and correspondents' keys are
  picked up from their mail.
- **WKD lookup** on request.
- **Fingerprint verification:** mark a key as verified after comparing. You are warned when a
  verified person's key changes.

Old mail stays readable after removing and re-adding an account (keys are kept until you delete
them).

### S/MIME
The same with a certificate from a certificate provider, as many companies and governments use
(Settings › Security, the S/MIME panel).
- **Import** your certificate from the .p12 / .pfx file your provider gave you. Its private key
  goes **only to the system keyring**.
- **Reading:** signed and encrypted S/MIME mail (also from Outlook) is checked and decrypted;
  the badge says who issued the signer's certificate and whether it comes from an authority
  your computer knows. Decrypted content stays in memory only.
- **Writing:** the same **Sign** / **Encrypt** switches; with both an OpenPGP key and a
  certificate you choose per message. Encrypted mail is always signed too.
- **Other people's certificates** are kept from their signed mail (or imported from a file), so
  you can encrypt to them. Renewed certificates replace old ones.
- RSA certificates (what providers issue by default).

---

## 12. Notifications and the tray

### New mail
- Sender and subject, or "{n} new messages" per account.
- Optional **sound**. Optionally **only for VIPs**.
- Never for mail you sent yourself or for the backlog when Tern starts.
- Nothing while Tern's window is focused.
- **Buttons** on a notification about one message: **Archive**, **Mark as read** and **Reply**.
  Archive and Mark as read are done without opening Tern (on Android Tern stays in the
  background; offline they are queued). Reply opens Tern with the reply started.
- **Clicking** a notification opens that message (several messages: the inbox).
- A notification disappears once its mail is read elsewhere (Android, Linux).

### Do not disturb
- Quiet hours (may pass midnight) and weekends.
- VIPs can be let through. Calendar reminders still show.

### Morning briefing
One notification at a time you choose, with:
- today's remaining meetings (the first by name);
- tasks due or overdue;
- unread mail from people.

Shown once per day, on one computer, and not if it's more than 3 hours late.

### Other notifications
- **Calendar reminders** as desktop notifications (from the event or the calendar's defaults).
- **Shared with you:** when someone shares a mail folder, calendar or address book with you (or
  stops), and when someone adds, changes or removes an event in a calendar you share. Checked
  every 2 minutes; the new shared folder appears right away.
- **Invoices filed** (a toast in the app).

### Tray
- Unread count in the tooltip.
- Menu: **Open**, **New message**, **Quit**.
- **Close to tray** (optional): closing the window keeps Tern running.

---

## 13. Calendar

### Views
- **Month, week, day, agenda.** Keys: t (today), j/k, m/w/d/a, c (new).
- Several calendars, each with its own colour, and each can be hidden.
- **World clock** in the sidebar (up to six places), and the event's time in those places while
  you plan it.

### Events
- Title, location, description, all-day or timed, **time zones** (with DST handled),
  **repeats** (daily, weekly, monthly, yearly; repeat rules made by other apps are kept; also
  "only this one" changes and deletions), **reminders**, attendees, and "show as busy".
- **Quick add** in plain English or Dutch: "lunch with Carol friday 12:30 at De Kas",
  "tandarts morgen 9u".
- **Drag** an event to another time or day, or drag its bottom edge to change how long it lasts
  (week/day view; repeating events: that occurrence only).

- **Due** (a calendar of its own, can be hidden): promises found in your mail that aren't kept
  yet (yours and theirs), follow-up reminders of sent mail ("Reply from Maria due") and tasks
  with a date, as all-day items. A promise or reminder opens its mail.

### Invitations
- Add **attendees**. Stalwart sends the invitations and updates.
- You see who accepted. Invitees answer from their mail.
- **Free/busy:** see when attendees are busy, and get the **first time everyone is free**
  (working hours, next two weeks).

### Video calls
- **Add video call** gives an event a Jitsi Meet room (meet.jit.si by default, or your own server
  in Settings › Calendar).
- The link is stored as a proper conference link, also copied to invitees, plus a line in the
  description for apps that don't show it.
- A **Join** button from 10 minutes before until the end: in Today, the side panel, the event
  details and the invitation bar.
- Join also works for **Zoom, Teams, Google Meet, Webex and Whereby** links in invitations.
- The call opens in your browser, never inside Tern.

### More
- **Import .ics:**
  - pick a calendar; re-importing updates instead of duplicating;
  - repeats, exceptions, reminders and attendees are kept.
- **Export .ics** of any calendar (works offline).
- **Subscribe** to web calendars (https / webcal):
  - refreshed every 12 hours or with **Refresh now**;
  - read-only, and visible on every device.
- **Shared calendars:** yours with others (see only, or add and change), and theirs with you.
- **Birthdays** from contacts as a calendar you can switch on or off.
- From mail:
  - drag a message onto the side panel → new event;
  - date chips and smart cards → new event.
- The whole calendar is cached, so it works **offline** for viewing. Changes need a connection.

---

## 14. Tasks and the side panel

- **Tasks** with due dates, stored in your calendars (standard JSCalendar tasks, visible to other
  JMAP clients).
- **Side panel** next to your mail (the calendar button in the list header):
  - the coming 7 days above, tasks below;
  - add, complete and delete tasks.
- **Mail → task or event:** drag a message onto the panel (or use the context menu). The task or
  event links back to the mail.

---

## 15. Contacts

### Address book
- Names, photos, emails and phones (work/home/mobile/other), organisation, job title, birthday,
  notes.
- Search, and edit **offline** (changes sync when online).
- Edits only touch the fields Tern shows. Anything other apps stored (nicknames, logos, …) stays.
- Contact photos appear as avatars in your mail.

### Groups
Create groups and add contacts. A group can be typed as a recipient and expands into its
members.

### Duplicates
Contacts › **Duplicates** (shown when there are any): cards that are probably the same person,
because of the same address, the same phone number (any format) or the same full name.
- **Merge** keeps one card with every address, number and detail, notes joined and group
  memberships moved.
- **Not the same person** hides a pair for good.

### Import and export
- **vCard import** (3.0 and 4.0, many cards per file), with a preview and duplicate handling:
  skip, merge, or import anyway.
- **vCard export** (4.0).

### Add from mail
- **Add to contacts** from the reader or person card.
- **Details from signatures**: see [Smart features](#7-smart-features-in-mail).

---

## 16. Files

Your Stalwart **Files** (the JMAP file storage):
- Browse folders, **upload** (drag and drop up to 25 MB, bigger via Upload), **download**,
  rename, move, delete, create folders.
- **Previews** of images and text files inside Tern. Other files are downloaded; Tern never runs
  them.
- **Attach from Files** in the composer, and **Save to Files** from a message (no re-upload: the
  server reuses the data).
- The folder tree is cached (browse offline). Contents are fetched on demand.

Tern keeps its own data in a hidden `.tern` folder: synced settings and private notes.

---

## 17. Sharing and team inbox

### Sharing
Settings › Sharing:
- **Share a mail folder** with another user (read, or read and organise) and **a calendar** (see,
  or add and change events).
- Change or stop sharing, and see what's shared with you.
- Folders and calendars shared with you appear as an extra section in the sidebar or calendar
  list, and are picked up automatically (checked every 2 minutes).
- In shared folders, replies are written from your own account, and delete is permanent (asked
  first).

### Team inbox
For shared folders, e.g. a common `info@` or support mailbox:
- **Assign** a conversation to yourself or a colleague. Everyone with access sees who it's
  assigned to, also as a chip in the list.
- **Assigned to me** in the sidebar, across all shared folders.
- **Team notes:** internal notes inside the conversation ("I called them, waiting for the
  contract"), visible to the whole team. They are never sent to the customer and never show up
  as the newest message.
- **Who's replying:** starting a reply in a shared folder tells your colleagues ("✎ Bob is
  replying" in the list, a line in the conversation); someone who starts a reply too gets a
  warning in the composer. The mark goes away when you send or close the reply (and is ignored
  after 30 minutes, if Tern was closed meanwhile).

---

## 18. Statistics

A module in the rail. All of it is computed on your computer from cached mail, and nothing is
sent anywhere:
- mail received and sent per week (last 12 weeks);
- your busiest hours and weekdays;
- who writes to you most;
- your **median reply time**.

---

## 19. My server (health page)

Settings › Server. It only reads; Tern never changes anything on the server.

### For every user
- the **TLS certificate** (issuer, expiry, warning under 21 days);
- your storage;
- the last sync.

### DNS checks (on request)
**SPF, DKIM, DMARC and MX** of your mail domain, through a public resolver you pick
(Cloudflare, Google, Quad9).

### Administrators
- The **outgoing queue** (waiting / failing messages, by recipient domain).
- **DMARC / TLS / abuse reports**.
- Storage across all accounts.
- Each domain's **expected DNS records compared with the live ones**.

Problems also appear as a chip in the account menu.

---

## 20. Import, export and backup

### Backup
Settings › Accounts › **Back up everything…** puts a whole account into one dated folder:
- every mail folder as **mbox**;
- contacts as **vCard**;
- each calendar as **.ics**;
- your **Files**;
- a README.

### Mail import
- **mbox** files and whole Thunderbird / Apple Mail folder trees.
- **.eml** files.
- Read, flagged, answered and forwarded states are kept.
- Each imported tree becomes a new folder (never merged into existing ones).
- Progress cards that you can cancel.
- Stalwart limits uploads (by default ~50 MB per hour per account). Tern waits and continues on
  its own.

### Mail export
- A folder as **mbox** (with read/flag states, so re-importing keeps them).
- A single message as **.eml**.

### Calendars and contacts
- Calendars as **.ics** (import and export).
- Contacts as **vCard** (import and export).

---

## 21. Looks, layout and comfort

### Looks (Settings › Appearance)
Each look comes in **light and dark** (or follows the system):
- **Glass** (default): frosted panes over a soft gradient.
- **Aurora:** one joined glass sheet, a floating dock and glowing accents. Optional
  **background picture** or preset (northern lights, sunset, deep sea), blurred and tinted.
- **Business:** a dark ink side column next to one white work sheet.
- **Classic:** joined list and reader.
- **Minimal:** quiet and flat.

### Personal touches
- **Accent colour:** presets, your own colour, or the system's (Windows, KDE, GNOME).
- **Density:** comfortable or compact. **Preview lines** 0–3. **Text size** 80–150 %
  (Ctrl + / − / 0).
- **Integrated title bar:**
  - window buttons in the app, rounded corners;
  - on Linux, buttons follow your desktop's layout (KDE / GNOME);
  - default on Windows, optional on Linux.
- **Mica** on Windows 11.

### Layout
- **Reading pane:** right, bottom, or off (full-width list, open a message on top of it).
- Draggable sidebar width and reading split (double-click resets).
- **Focus mode** (`z`): only the list and reader, or only the reader while reading or writing.

### Welcome tour
A short guided tour on first start (again from Settings › Help or the palette).

---

## 22. Command palette and keyboard

### Command palette (Ctrl+K or Ctrl+P)
Finds and runs anything:
- actions (archive, new event, sync now, …);
- places (every folder, view and module);
- settings pages;
- **people** (write to them);
- **messages**;
- **events, tasks, files and notes**.

Recently used actions come first.

### Keyboard shortcuts (`?` shows them)

| Key | Action |
|---|---|
| c | New message |
| r / a / f | Reply / Reply all / Forward |
| j / k | Next / previous conversation |
| Shift+Enter | Open in new window |
| e | Archive |
| b | Snooze |
| # or Delete | Delete |
| s | Flag / unflag |
| l | Labels |
| h | Reply later |
| u | Mark unread |
| Ctrl+Z | Undo the last action |
| Ctrl+click / Shift+click, Ctrl+A | Select several messages |
| / | Search |
| Ctrl+F | Find in message |
| Ctrl+Enter | Send (while writing) |
| Ctrl+Shift+T | Templates (while writing) |
| Ctrl+Shift+P | Print conversation |
| Esc | Close / clear search |
| Ctrl+1 … 6 | Today / Mail / Calendar / Contacts / Files / Statistics |
| Ctrl+7 | Spaces |
| Ctrl + / − / 0 | Text size |
| , | Settings |
| z | Focus mode |
| ? | Shortcuts list |

Calendar: t, j/k, m/w/d/a, c. Newsletters: j/k/n/e. Lists move with ↑/↓/Home/End.

---

## 23. Settings and settings sync

### Settings pages
- **Appearance**
- **Reading:** list, conversations, read marking, split inbox, swipe, Gravatar, remote images,
  labels, saved searches.
- **Writing:** sender, replies, undo send, sender addresses, signatures.
- **Calendar:** video server, side panel, world clocks.
- **Notifications:** new mail, sound, delivery times, do not disturb, VIPs, morning briefing.
- **Out of office**
- **Filters:** rules, screener, masked addresses, invoice collector.
- **Sharing**
- **Security:** the phone lock (Android); signing and encrypting with a switch between OpenPGP
  and S/MIME; a pointer to the Accounts page for password, two-step verification and app
  passwords.
- **Server**
- **Accounts:** accounts, sign-in and security, app passwords, import, backup.
- **System:** mail links, quick compose, updates, AppImage menu entry, close to tray.
- **Help**

### Settings sync
Your preferences are stored as a file in **your own Files on the server** (`.tern/settings.json`),
so every computer gets the same:
- look and accent;
- labels, saved searches and spaces;
- VIPs, quiet hours and delivery times;
- the video server, invoice collector and morning briefing.

The newest change wins. Some things stay per computer: window layout, close to tray, title bar,
background picture, quick compose shortcut. You can switch sync off or pick the account.
- **Own look and layout on this device** (Settings › Appearance): look, theme, accent, density,
  text size, "show mail as", preview lines, reading pane and side panel stay this device's own
  (e.g. Aurora on the desktop, Business on the phone).
- **Own notifications on this device** (Settings › Notifications) does the same for
  notifications.

---

## 24. System integration

- **Default mail app** for `mailto:` links:
  - Settings › System checks and sets it;
  - Linux uses `xdg-mime`;
  - Windows offers Tern in Default apps without overriding your choice.
- **AppImage menu entry:** the AppImage offers to add itself (and its icon) to your application
  menu, and follows if you move the file.
- **Single instance:** opening Tern again (or a `mailto:` link) brings the running window
  forward.
- **Quick compose** global shortcut.
- **Tray icon** and close to tray.
- **System accent colour.**
- **Native context menu** in messages limited to copy/edit actions.
- **AI assistants (MCP)**, off by default (Settings › System, desktop only): AI apps on this
  computer (Claude Desktop, GitHub Copilot in VS Code, local models through an MCP-capable chat
  app) can use Tern through the Model Context Protocol:
  - tools: search mail, the inbox, read a conversation (with text Tern read from PDF and Office
    attachments), the agenda and open tasks, contacts; and, only if allowed, **save a draft**
    (a reply threads under the original; the user checks and sends it). Nothing is ever sent,
    moved or deleted;
  - the app starts `tern --mcp`, which talks to the running Tern on this computer only
    (127.0.0.1, a random port and a secret in a file only the user can read). No account,
    cloud service or key is needed;
  - Tern asks the first time an app connects ("Claude Desktop wants to use Tern"); allowed apps
    can be removed again. You choose which accounts they may see. Encrypted messages are never
    handed over. An activity list shows what each app did (never the contents);
  - Settings shows the setup to copy for Claude Desktop and VS Code, and the command for other
    apps. What an app reads goes to the AI it uses (a cloud AI's company, or nowhere with a
    local model).

---

## 25. Offline and sync behaviour

- **Local cache** (SQLite) of folders, message lists, opened messages, contacts, calendars, the
  file tree, identities and templates. Everything you've seen opens instantly, also offline.
- **Mail kept offline** (Settings › Reading, per device): conversations with mail from the last
  week, month (default), 3 months or year are downloaded in full in the background, inline
  images included, so they open and can be searched by their contents without a connection.
  Images from the internet are never downloaded for this. Phones download only on Wi-Fi
  (switchable). Settings shows how many messages are kept and how much space they take.
- **Push updates:** changes from webmail, phones or other computers appear within seconds.
  There is also a periodic check every 5 minutes.
- **Offline actions are queued:** read, flag, move, archive, delete, labels, snooze, mute,
  drafts and contact edits.
  - Changes show at once and are sent when you're back online.
  - If the server refuses a change, it is rolled back and you are told.
- **Needs a connection:**
  - sending;
  - filters and out of office;
  - calendar and file changes;
  - sharing;
  - imports and exports from the server.

  Tern says so when you're offline.
- Reconnects automatically with backoff. Rate limits from the server are treated as "try again
  later".

---

## 26. Languages and accessibility

### Languages
- **English and Dutch**, or the system's language.
- Special folder names, notifications, reminders and the morning briefing follow the language.
- Quick add, dates in mail and send checks understand both.

### Accessibility
- Full keyboard navigation. Lists are one Tab stop, moved with the arrow keys.
- Dialogs trap focus and return it on close.
- Screen-reader labels on every icon button and field.
- Text colours meet **WCAG AA** contrast in every look.
- Reduced motion is honoured. Text size from 80 to 150 %.

---

## 27. Install and updates

### Installers

| System | File |
|---|---|
| Linux (any distribution) | `.AppImage` |
| Debian / Ubuntu | `.deb` |
| Fedora / openSUSE | `.rpm` |
| Linux (Flatpak) | `.flatpak` |
| Windows 10/11 | `_x64-setup.exe`: for the current user, no admin rights (signed) |
| Windows (companies) | `.msi`: per machine, for Intune / Group Policy / silent installs (signed) |
| Android 7+ (64-bit) | `_android-arm64.apk` |

### Updates
- **Automatic updates** (signed, no downgrades): checked 30 s after start and every 6 hours.
- Downloaded in the background; then **Restart to update**.
- You can switch checking off, or "Check now", in Settings › System.
- Flatpak is updated by Flatpak.
- Android: Tern announces a new version ("Version … is available"); **Download the update**
  opens the new APK in the browser and Android installs it over the old one. Or let
  **Obtainium** follow Tern's releases.

---

## 28. Tern on Android

The same Tern on phones and tablets, with a layout made for touch.

### Phone layout
- A **bottom bar** with the modules, **drawers** for folders and lists, a round **New message**
  button, full-screen Settings.
- Works upright and **sideways**; Android's **back gesture** closes the newest drawer, message or
  composer first. Closing a new message asks to keep or delete the draft.
- **Swipe a message** with your finger: left archives it, right snoozes it (a short swipe slides
  back and does nothing). Settings › Reading can switch it off.
- Calendar: **tap** for a new event, **long press and drag** for a time range, **swipe** to the
  next or previous day, week or month.

### New mail in the background
- **Stay connected** (Settings › Notifications, on by default): keeps the connection to your
  server open while Tern isn't on screen, so new mail is announced at once. Android shows a small
  "Tern is connected" notification for this, which you can hide.
- Tern asks for permission to notify, and to keep running (battery) when needed.
- A mail notification **disappears once the mail is read** (also when read on another device),
  and the number on Tern's icon follows.
- Coming back to Tern reconnects at once.

### Files and sharing
- **Attach** photos and files from the phone (the system picker), and **save** attachments to it.
- **Share to Tern** from any app (photos, files, links, text): a new message opens with them.
- **Mail links** (`mailto:`) open in Tern; Android offers Tern as a mail app.

### Lock
Settings › Security › **Lock**: ask for your **fingerprint, face or screen lock** when Tern opens,
and again after leaving it (at once, after 1 minute or after 5 minutes). While it's on, Tern's
content is hidden in recent apps and screenshots are blocked.

### Left out on purpose
Desktop-only things are hidden on the phone: print, pop-out windows, the title bar, the tray,
quick compose, mbox import/export and the full backup.

---

*Tern is free software (GPL-3.0-or-later), made by [LibreIT](https://libreit.be).*
