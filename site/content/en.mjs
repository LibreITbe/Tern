// English content of the website. nl.mjs has the same shape.
import { home, features } from "./en-tour.mjs";

export default {
  lang: "en",
  dir: "",
  name: "English",
  meta: {
    description:
      "Tern is a fast, private mail client for Linux, Windows and Android, built for Stalwart and JMAP: mail, calendar, contacts and files in one app.",
  },
  android: {
    title: "Tern for Android: your mail, calendar and contacts on your phone",
  },
  nav: {
    features: "Features",
    android: "Android",
    stalwart: "Stalwart",
    privacy: "Privacy",
    faq: "FAQ",
    about: "About",
    download: "Download",
    language: "Nederlands",
    skip: "Skip to content",
    github: "Tern on GitHub",
    menu: "Menu",
    zoom: "Enlarged screenshot",
    close: "Close",
    prev: "Previous",
    next: "Next",
  },
  footer: {
    tagline: "A mail client for Stalwart, on your computer and your phone. Free software, GPL-3.0-or-later.",
    source: "Source code",
    releases: "Releases",
    issues: "Report a problem",
    made: "Made in Belgium by LibreIT.",
    shots: "Screenshots show demo data on a test server.",
  },
  home,
  features,
  download: {
    get: "Download",
    title: "Download — Tern",
    heading: "Download Tern",
    lead: "Tern is free. Pick the package for your system; every release is on GitHub with its notes.",
    latest: "Latest release on GitHub",
    linux: {
      title: "Linux",
      items: [
        ["AppImage", "Runs on most distributions without installing. Tern offers to add itself to your menu."],
        [".deb", "For Debian, Ubuntu and derivatives."],
        [".rpm", "For Fedora, openSUSE and derivatives."],
        ["Flatpak", "A sandboxed bundle, for systems that prefer Flatpak."],
      ],
    },
    windows: {
      title: "Windows 10 and 11",
      items: [
        ["Setup (.exe)", "Installs for your user only, no administrator rights needed."],
        ["MSI", "Installs for all users; for companies and deployment tools."],
      ],
    },
    android: {
      title: "Android",
      items: [["APK", "For phones and tablets with Android 8 or newer (64-bit). Your browser or file manager asks once whether it may install apps."]],
      note: 'Updates: install a new APK over the old one, or let <a href="https://github.com/ImranR98/Obtainium">Obtainium</a> (a free app) follow Tern\'s releases on GitHub and offer each update. Tern for Android is new: tell us on GitHub what works and what doesn\'t.',
    },
    updates: {
      title: "Updates",
      text: "Tern checks for updates every few hours and installs them when you restart. Updates are signed; Tern refuses an update that isn't. You can switch this off in Settings › System.",
    },
    need: {
      title: "What you need",
      text: "An account on a Stalwart mail server (version 1.2 or newer). Sign in with your address and password, an app password, or through your browser (OAuth, also with two-factor authentication).",
    },
    source: {
      title: "Build it yourself",
      text: "Tern is written in Rust and Svelte. The README explains how to build it from source.",
      link: "Building from source",
    },
  },
  stalwart: {
    title: "Stalwart and JMAP — Tern",
    heading: "Made for Stalwart",
    lead: "Tern doesn't try to support every mail server. It does one thing well: be the best app for Stalwart.",
    blocks: [
      {
        title: "What is Stalwart?",
        text: "Stalwart is a modern, open-source mail server written in Rust. One program handles mail (SMTP, IMAP, JMAP), calendars, contacts, files, spam filtering and more. You can run it yourself or have it hosted.",
      },
      {
        title: "Why JMAP?",
        text: "JMAP is the modern standard for mail, calendars and contacts. Instead of the decades-old IMAP and SMTP, one efficient protocol over HTTPS does it all: syncing only what changed, pushing updates instantly, and batching many actions into one request. That's what makes Tern fast.",
      },
      {
        title: "Everything on your server",
        text: "Signatures, filters, out-of-office, labels, templates, notes and even Tern's settings are stored on your Stalwart server with standard JMAP and Sieve. Webmail and other apps see the same thing, and a new computer is set up in a minute.",
      },
      {
        title: "Works with Bulwark Webmail",
        text: "Bulwark is a webmail for Stalwart that also speaks JMAP. Use Tern on your computer and Bulwark in the browser: they share the same folders, sender addresses and signatures, contacts and calendars, because both keep them on your server. A signature changed in Bulwark shows up in Tern's composer within seconds, and the other way round.",
      },
    ],
    uses: {
      title: "What Tern uses",
      items: [
        ["Mail", "folders, threads, search, sending, undo send and send later, read receipts"],
        ["Calendars", "events, invitations, free/busy, shared calendars, tasks"],
        ["Contacts", "address books, groups, vCard import"],
        ["Files", "browsing, uploading, settings sync, notes, invoices"],
        ["Sieve", "filters, out of office, the Screener, masked addresses"],
        ["Sharing", "shared folders and calendars, team inbox"],
        ["Push", "instant updates over EventSource"],
        ["Quota", "storage use per account"],
      ],
    },
    admin: {
      title: "Tips for administrators",
      items: [
        "Accounts with two-factor authentication sign in through Stalwart's own sign-in page (OAuth), or with an app password.",
        "To share folders by address, allow directory queries in Stalwart's sharing settings; otherwise people can't be looked up.",
        "Set a disk quota per account and Tern shows a storage bar.",
        "Administrators see their server's health in Tern: certificate, DNS records, queue and reports.",
      ],
    },
    other: "Other JMAP servers may work, but they aren't tested. Tern doesn't support IMAP or POP.",
  },
  privacy: {
    title: "Privacy — Tern",
    heading: "Privacy",
    lead: "Tern is made by people who run their own mail server. Short version: your mail stays between you and your server.",
    blocks: [
      {
        title: "No telemetry, no account with us",
        text: "Tern doesn't collect usage data, crash reports or statistics, and has no account or cloud service of its own. We don't know who uses Tern.",
      },
      {
        title: "What Tern connects to",
        list: [
          "<strong>Your mail server.</strong> That's where your mail, calendar, contacts and files are.",
          "<strong>GitHub</strong>, to check for updates (switch off in Settings › System).",
          "<strong>Images in mail</strong>, only when you allow them for a message or a sender. Known trackers are never loaded.",
          "<strong>Gravatar</strong>, only if you switch it on, and only for people you've written to or have as a contact.",
          "<strong>A DNS service you choose</strong>, only when you click \"Check DNS\" on the server page.",
          "<strong>Key directories (WKD)</strong>, only when you look up someone's OpenPGP key.",
        ],
      },
      {
        title: "On your computer",
        text: "Tern keeps a copy of your mail in a local database so it works offline. Passwords and tokens go to your system's keyring (Secret Service on Linux, Credential Manager on Windows), never to a file. Decrypted OpenPGP and S/MIME messages are only kept in memory.",
      },
      {
        title: "Safe with untrusted mail",
        text: "Every message is cleaned before it's shown, scripts never run, and the message frame has no access to the app. Links open in your browser; attachments are saved, never run.",
      },
      {
        title: "This website",
        text: "This site has no cookies, no analytics and no external fonts or scripts; one small script of its own enlarges the screenshots, switches the looks and adds gentle motion (off when your system asks for reduced motion). It's hosted on GitHub Pages, which keeps standard server logs.",
      },
    ],
  },
  faq: {
    title: "FAQ — Tern",
    heading: "Questions and answers",
    items: [
      ["Does Tern work with Gmail, Outlook or my provider?", "No. Tern only speaks JMAP and is made for Stalwart. If your provider runs Stalwart, it works. IMAP and POP aren't supported, on purpose."],
      ["Can I use Tern together with Bulwark Webmail?", "Yes. Tern and Bulwark both keep everything on your Stalwart server with JMAP, so folders, sender addresses, signatures, contacts and calendars are the same in both. A change in one shows up in the other right away."],
      ["Is Tern free?", "Yes. Tern is free software under the GPL-3.0-or-later licence. You can use it, read the code and change it."],
      ["Does it work on macOS or iPhone?", "Not yet. Tern is built for Linux, Windows and Android. Versions for macOS and iPhone may come later."],
      ["My account uses two-factor authentication. Can I sign in?", "Yes: choose the browser sign-in. You enter your code on your server's own page. You can also create an app password in Stalwart (or in Tern, Settings › Accounts) and use that."],
      ["Does Tern work offline?", "Yes. Everything you've opened is kept on your computer. You can read, search, archive, delete and write; Tern sends your changes when you're back online. Sending itself needs a connection."],
      ["Where are my settings stored?", "On your own server, in a hidden .tern folder in your Files, so your other computers pick them up. You can switch this off in Settings › Accounts."],
      ["Can I use several accounts?", "Yes, as many as you like, also on different servers. They appear side by side, and All inboxes combines them."],
      ["Is my mail encrypted?", "The connection to your server always is. For end-to-end encryption Tern supports OpenPGP and S/MIME. Stalwart can also encrypt your stored mail with your own key; Tern can switch that on for you."],
      ["Can I import my old mail?", "Yes. Tern imports mbox files, the format Thunderbird and many other programs export, and can export folders as mbox or a full backup."],
      ["How do I report a problem or ask for a feature?", "Open an issue on GitHub. Please include your Tern version and system, and never send passwords or private mail."],
    ],
  },
  about: {
    title: "About — Tern",
    heading: "About Tern",
    blocks: [
      {
        title: "Why Tern?",
        text: "We run our own mail on Stalwart and wanted a desktop app that uses everything it can do: fast like a native app, calm like a good paper notebook, and private without effort. Tern is the result.",
      },
      {
        title: "The name",
        text: "A tern is a sea bird that flies further than almost any other: the Arctic tern flies from pole to pole every year. Light, fast and at home everywhere, which is what we want for your mail.",
      },
      {
        title: "Who makes it",
        text: "Tern is made by LibreIT in Belgium.",
      },
      {
        title: "Open source",
        text: "Tern is free software under the GNU General Public License, version 3 or later. The source code, issues and releases are on GitHub. Contributions are welcome.",
      },
    ],
    contact: "Questions? Open an issue on GitHub or visit libreit.be.",
  },
};
