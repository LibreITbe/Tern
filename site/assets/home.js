// Tern website, home page: small, dependency-free interactions. Without JavaScript
// or with reduced motion, all content is still there. English and Dutch: the page's
// lang picks the texts (T), data-img on <html> the screenshots' folder.
"use strict";

const reduce = matchMedia("(prefers-reduced-motion: reduce)").matches;
const fine = matchMedia("(pointer: fine)").matches;
const NL = document.documentElement.lang === "nl";
const T = (en, nl) => (NL ? nl : en);
const IMG = document.documentElement.dataset.img || "img/en/";
const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const wait = (ms) => new Promise((r) => setTimeout(r, reduce ? 0 : ms));
const icon = (name, cls = "i") => `<svg class="${cls}" aria-hidden="true"><use href="#i-${name}"/></svg>`;
const h = (html) => {
  const t = document.createElement("template");
  t.innerHTML = html.trim();
  return t.content.firstElementChild;
};

// ---------------------------------------------------------------- nav
const nav = $(".nav");
const onScroll = () => nav.classList.toggle("scrolled", scrollY > 12);
addEventListener("scroll", onScroll, { passive: true });
onScroll();

// ---------------------------------------------------------------- reveal + counters
const reveal = new IntersectionObserver(
  (entries) => {
    for (const e of entries) {
      if (!e.isIntersecting) continue;
      e.target.classList.add("in");
      reveal.unobserve(e.target);
      $$("[data-count]", e.target).forEach(countUp);
      if (e.target.matches("[data-scan]")) scan(e.target);
    }
  },
  { threshold: 0.15, rootMargin: "0px 0px -8% 0px" },
);
$$(".reveal").forEach((el) => {
  const sibs = [...el.parentElement.children].filter((c) => c.classList.contains("reveal"));
  el.style.transitionDelay = `${Math.min(sibs.indexOf(el), 4) * 80}ms`;
  reveal.observe(el);
});

function countUp(el) {
  const to = Number(el.dataset.count);
  if (reduce) return void (el.textContent = String(to));
  const t0 = performance.now();
  const step = (t) => {
    const p = Math.min(1, (t - t0) / 1400);
    el.textContent = String(Math.round(to * (1 - Math.pow(1 - p, 4))));
    if (p < 1) requestAnimationFrame(step);
  };
  requestAnimationFrame(step);
}

// Everything up to the birds belongs to the home page only (other pages in its look,
// such as the Android page, share the birds, reveal, downloads and take-off).
if (document.body.classList.contains("page-index")) {
// ---------------------------------------------------------------- hero window: settles as you scroll, leans to the pointer
const showcase = $("[data-tilt]");
const frame = $(".frame", showcase);
if (!reduce) {
  let ry = 0;
  const apply = () => {
    const p = Math.min(1, scrollY / 420);
    frame.style.setProperty("--rx", `${16 * (1 - p)}deg`);
    frame.style.setProperty("--s", String(0.94 + 0.06 * p));
    frame.style.transform = `rotateX(${16 * (1 - p)}deg) rotateY(${ry}deg) scale(${0.94 + 0.06 * p})`;
  };
  addEventListener("scroll", apply, { passive: true });
  if (fine) {
    showcase.addEventListener("pointermove", (e) => {
      const r = showcase.getBoundingClientRect();
      ry = ((e.clientX - r.left) / r.width - 0.5) * 5;
      apply();
    });
    showcase.addEventListener("pointerleave", () => ((ry = 0), apply()));
  }
  apply();
}
$$(".looks button").forEach((b) =>
  b.addEventListener("click", () => {
    $$(".looks button").forEach((x) => x.classList.toggle("on", x === b));
    $$(".screen").forEach((s) => s.classList.toggle("on", s.dataset.look === b.dataset.look));
  }),
);

// ---------------------------------------------------------------- a day with Tern: the screen follows the text
const steps = $$(".step");
const shots = $$(".dshot");
const bars = $$(".progress i");
function showStep(step) {
  const name = step.dataset.shot;
  steps.forEach((s) => s.classList.toggle("on", s === step));
  shots.forEach((s) => s.classList.toggle("on", s.dataset.shot === name));
  bars.forEach((b, i) => b.classList.toggle("on", steps[i] === step));
}
const dayObserver = new IntersectionObserver(
  (entries) => {
    for (const e of entries) if (e.isIntersecting) showStep(e.target);
  },
  { rootMargin: "-45% 0px -45% 0px" },
);
steps.forEach((s) => dayObserver.observe(s));

// ---------------------------------------------------------------- the inbox demo
const MAIL = [
  { who: "Carol de Boer", ini: "CB", h: 170, subj: T("Launch checklist for Monday", "Lanceringschecklist voor maandag"), chip: T("Work", "Werk"), time: "09:41" },
  { who: "CloudHost", ini: "C", h: 255, subj: T("Your sign-in code", "Je inlogcode"), chip: "482913", code: true, time: "09:38" },
  { who: "Grace Lee", ini: "GL", h: 140, subj: T("Please confirm you received the NDA", "Kun je bevestigen dat je de NDA ontving?"), time: "09:12" },
  { who: "Northwind Air", ini: "NA", h: 200, subj: T("Lisbon, Fri 12 Dec: check in now", "Lissabon, vr 12 dec: nu inchecken"), chip: T("Trip", "Reis"), time: "08:55" },
  { who: "Eva Smit", ini: "ES", h: 350, subj: T("Proposal: next steps", "Voorstel: volgende stappen"), time: "08:20" },
  { who: "Bob Jansen", ini: "BJ", h: 280, subj: T("Lunch on Friday?", "Lunch op vrijdag?"), time: "08:02" },
  { who: "Tom Peeters", ini: "TP", h: 215, subj: T("Slides for Thursday", "Slides voor donderdag"), chip: T("Work", "Werk"), time: "07:48" },
];
const list = $("[data-rows]");
const unread = $("[data-unread]");
let queue = [...MAIL];
let sel = null;
let undoStack = [];

function row(m, fresh) {
  const li = h(`<li class="row unread${fresh ? " new" : ""}">
    <span class="av" style="--h:${m.h}">${m.ini}</span>
    <div class="meta"><div class="who"><span></span>${m.chip ? `<span class="tagchip${m.code ? " code" : ""}"></span>` : ""}</div><div class="subj"></div></div>
    <span class="time">${m.time}</span>
    <div class="acts">
      <button data-act="archive" aria-label="${T("Archive (E)", "Archiveren (E)")}" title="${T("Archive · E", "Archiveren · E")}">${icon("archive")}</button>
      <button data-act="snooze" aria-label="${T("Snooze (B)", "Uitstellen (B)")}" title="${T("Snooze · B", "Uitstellen · B")}">${icon("snooze")}</button>
      <button data-act="read" aria-label="${T("Read or unread (U)", "Gelezen of ongelezen (U)")}" title="${T("Read / unread · U", "Gelezen / ongelezen · U")}">${icon("mail")}</button>
      <button data-act="trash" aria-label="${T("Delete", "Verwijderen")}" title="${T("Delete · #", "Verwijderen · #")}">${icon("trash")}</button>
    </div></li>`);
  li.querySelector(".who span").textContent = m.who;
  if (m.chip) li.querySelector(".tagchip").textContent = m.chip;
  li.querySelector(".subj").textContent = m.subj;
  li._m = m;
  return li;
}
const rows = () => $$(".row", list).filter((r) => !r.classList.contains("leaving"));
function update() {
  const n = rows().filter((r) => r.classList.contains("unread")).length;
  if (unread.textContent !== String(n)) {
    unread.textContent = String(n);
    unread.classList.add("bump");
    setTimeout(() => unread.classList.remove("bump"), 240);
  }
  $("[data-done]").hidden = rows().length > 0;
}
function select(r) {
  sel = r || null;
  rows().forEach((x) => x.classList.toggle("sel", x === sel));
}
function deliver() {
  if (!queue.length || rows().length >= 6) return;
  list.prepend(row(queue.shift(), true));
  update();
}

async function act(r, what) {
  if (!r) return;
  if (what === "read") {
    r.classList.toggle("unread");
    return update();
  }
  const next = rows()[rows().indexOf(r) + 1] || rows()[rows().indexOf(r) - 1];
  r.classList.add("leaving", what === "snooze" ? "go-up" : "go-left");
  update();
  if (sel === r) select(next);
  undoStack.push({ m: r._m, before: r.nextElementSibling, what });
  await wait(350);
  r.classList.add("fold");
  await wait(420);
  r.remove();
  snack(
    what === "snooze"
      ? T("Snoozed until tomorrow 08:00", "Uitgesteld tot morgen 08:00")
      : what === "trash"
        ? T("Moved to Trash", "Naar de prullenbak")
        : T("Archived", "Gearchiveerd"),
  );
  setTimeout(deliver, 1800);
}

let snackTimer;
function snack(text) {
  $("[data-undo-text]").textContent = text;
  $("[data-undo]").hidden = false;
  clearTimeout(snackTimer);
  snackTimer = setTimeout(() => ($("[data-undo]").hidden = true), 5000);
}
function undo() {
  const last = undoStack.pop();
  if (!last) return;
  const r = row(last.m, true);
  r.classList.remove("unread");
  list.insertBefore(r, last.before && last.before.isConnected ? last.before : null);
  $("[data-undo]").hidden = true;
  select(r);
  update();
}

list.addEventListener("click", (e) => {
  const b = e.target.closest("button[data-act]");
  const r = e.target.closest(".row");
  if (b) return void act(r, b.dataset.act);
  if (r) {
    select(r);
    list.focus({ preventScroll: true });
  }
});
list.addEventListener("keydown", (e) => {
  if (e.ctrlKey || e.metaKey || e.altKey) return;
  const all = rows();
  const k = e.key.toLowerCase();
  const i = sel ? all.indexOf(sel) : -1;
  if (k === "arrowdown" || k === "j") select(all[Math.min(all.length - 1, i + 1)]);
  else if (k === "arrowup" || k === "k") select(all[Math.max(0, i - 1)]);
  else if (k === "e") act(sel, "archive");
  else if (k === "b") act(sel, "snooze");
  else if (k === "u") act(sel, "read");
  else if (k === "#" || k === "delete") act(sel, "trash");
  else if (k === "z") undo();
  else return;
  e.preventDefault();
});
list.addEventListener("focus", () => !sel && select(rows()[0]));
$("[data-undo-btn]").addEventListener("click", undo);
$("[data-refill]").addEventListener("click", () => {
  queue = [...MAIL];
  for (let n = 0; n < 4; n++) deliver();
});

for (let n = 0; n < 4; n++) list.append(row(queue.shift(), false));
update();
let inboxSeen = false;
new IntersectionObserver(([e]) => (inboxSeen = e.isIntersecting)).observe($("[data-inbox]"));
setInterval(() => inboxSeen && deliver(), 5200);

// ---------------------------------------------------------------- the screener demo
const SENDERS = [
  { who: T("Mila from Studio Nord", "Mila van Studio Nord"), ini: "MN", h: 300, subj: T("Quick question about your website", "Korte vraag over je website") },
  { who: "win@megadeals.example", ini: "W", h: 5, subj: T("Congratulations! You have WON a free iPhone", "Proficiat! Je hebt een gratis iPhone GEWONNEN") },
  { who: "Tom Peeters", ini: "TP", h: 215, subj: T("Introduction via Carol", "Kennismaking via Carol") },
];
const senders = $("[data-senders]");
const tally = { in: 0, out: 0 };
function fillSenders() {
  senders.replaceChildren(
    ...SENDERS.map((s) => {
      const li = h(`<li class="sender"><span class="av" style="--h:${s.h}">${s.ini}</span>
        <div class="meta"><div class="who"></div><div class="subj"></div></div>
        <div class="btns"><button class="let">${icon("check")}${T("Let in", "Toelaten")}</button><button class="deny">${icon("junk")}${T("Block", "Blokkeren")}</button></div></li>`);
      li.querySelector(".who").textContent = s.who;
      li.querySelector(".subj").textContent = s.subj;
      return li;
    }),
  );
}
fillSenders();
senders.addEventListener("click", async (e) => {
  const b = e.target.closest("button");
  if (!b) return;
  const li = b.closest(".sender");
  const where = b.classList.contains("let") ? "in" : "out";
  li.classList.add(where === "in" ? "to-in" : "to-out");
  await wait(560);
  li.remove();
  tally[where]++;
  const box = $(`[data-bucket="${where}"]`);
  box.querySelector("b").textContent = String(tally[where]);
  box.classList.add("hit");
  setTimeout(() => box.classList.remove("hit"), 320);
  if (!senders.children.length) setTimeout(fillSenders, 1600);
});

// ---------------------------------------------------------------- command palette
const QUERIES_EN = [
  { q: "snooze tom", sec: "Actions", res: [["snooze", "Snooze until tomorrow", "B"], ["snooze", "Snooze until next week", ""], ["folder", "Go to Snoozed", ""]] },
  { q: "carol", sec: "People and mail", res: [["compose", "Write to Carol de Boer", ""], ["mail", "Launch checklist for Monday", ""], ["calendar", "1:1 with Carol · Thu 14:00", ""]] },
  { q: "invoice", sec: "Everything", res: [["search", "Saved search: Invoices", ""], ["cloud", "Invoices/2026/11/Northwind.pdf", ""], ["mail", "Your invoice INV2026-041", ""]] },
  { q: "dark", sec: "Settings", res: [["palette", "Theme: dark", ""], ["palette", "Look: Aurora", ""], ["palette", "Settings: Appearance", ","]] },
];
const QUERIES_NL = [
  { q: "uitstellen tom", sec: "Acties", res: [["snooze", "Uitstellen tot morgen", "B"], ["snooze", "Uitstellen tot volgende week", ""], ["folder", "Ga naar Uitgesteld", ""]] },
  { q: "carol", sec: "Personen en mail", res: [["compose", "Schrijven aan Carol de Boer", ""], ["mail", "Lanceringschecklist voor maandag", ""], ["calendar", "1-op-1 met Carol · do 14:00", ""]] },
  { q: "factuur", sec: "Alles", res: [["search", "Bewaarde zoekopdracht: Facturen", ""], ["cloud", "Facturen/2026/11/Northwind.pdf", ""], ["mail", "Je factuur INV2026-041", ""]] },
  { q: "donker", sec: "Instellingen", res: [["palette", "Thema: donker", ""], ["palette", "Uiterlijk: Aurora", ""], ["palette", "Instellingen: Weergave", ","]] },
];
const QUERIES = NL ? QUERIES_NL : QUERIES_EN;
const typed = $("[data-typed]");
const results = $("[data-results]");
function showResults({ sec, res }) {
  const items = [h(`<li class="sec"></li>`)];
  items[0].textContent = sec;
  res.forEach(([ic, text, key], i) => {
    const li = h(`<li class="res${i === 0 ? " first" : ""}"><span class="ic">${icon(ic)}</span><span></span>${key ? "<kbd></kbd>" : ""}</li>`);
    li.children[1].textContent = text;
    if (key) li.querySelector("kbd").textContent = key;
    items.push(li);
  });
  results.replaceChildren(...items);
}
// What you can find when you type yourself (a small slice of the real palette).
const INDEX_EN = [
  ["Actions", "archive", "Archive", "E"], ["Actions", "snooze", "Snooze until tomorrow", "B"], ["Actions", "snooze", "Snooze until next week", ""],
  ["Actions", "compose", "New message", "C"], ["Actions", "reply", "Reply all", "A"], ["Actions", "star", "Flag", "S"],
  ["Actions", "undo", "Undo the last action", "Ctrl Z"], ["Actions", "refresh", "Sync now", ""], ["Actions", "calendar", "New event", ""],
  ["Go to", "inbox", "All inboxes", ""], ["Go to", "folder", "Snoozed", ""], ["Go to", "folder", "Archive", ""], ["Go to", "calendar", "Calendar", "Ctrl 3"],
  ["Go to", "contacts", "Contacts", "Ctrl 4"], ["Go to", "cloud", "Files", "Ctrl 5"], ["Go to", "chart", "Statistics", "Ctrl 6"], ["Go to", "sparkle", "Today", "Ctrl 1"],
  ["People", "compose", "Write to Carol de Boer", ""], ["People", "compose", "Write to Grace Lee", ""], ["People", "compose", "Write to Tom Peeters", ""],
  ["Mail", "mail", "Launch checklist for Monday", ""], ["Mail", "mail", "Your invoice INV2026-041", ""], ["Mail", "mail", "Lisbon, Fri 12 Dec: check in now", ""],
  ["Events", "calendar", "1:1 with Carol · Thu 14:00", ""], ["Events", "calendar", "Quarterly review · Fri 16:00", ""],
  ["Files", "cloud", "Invoices/2026/11/Northwind.pdf", ""], ["Files", "cloud", "Holiday photos/Lisbon.jpg", ""],
  ["Settings", "palette", "Theme: dark", ""], ["Settings", "palette", "Look: Aurora", ""], ["Settings", "palette", "Settings: Appearance", ","],
  ["Settings", "filter", "Settings: Filters", ""], ["Settings", "lock", "Settings: Security", ""], ["Settings", "bell", "Do not disturb", ""],
];
const INDEX_NL = [
  ["Acties", "archive", "Archiveren", "E"], ["Acties", "snooze", "Uitstellen tot morgen", "B"], ["Acties", "snooze", "Uitstellen tot volgende week", ""],
  ["Acties", "compose", "Nieuw bericht", "C"], ["Acties", "reply", "Allen beantwoorden", "A"], ["Acties", "star", "Markeren met ster", "S"],
  ["Acties", "undo", "Laatste actie ongedaan maken", "Ctrl Z"], ["Acties", "refresh", "Nu synchroniseren", ""], ["Acties", "calendar", "Nieuwe afspraak", ""],
  ["Ga naar", "inbox", "Alle inboxen", ""], ["Ga naar", "folder", "Uitgesteld", ""], ["Ga naar", "folder", "Archief", ""], ["Ga naar", "calendar", "Agenda", "Ctrl 3"],
  ["Ga naar", "contacts", "Contacten", "Ctrl 4"], ["Ga naar", "cloud", "Bestanden", "Ctrl 5"], ["Ga naar", "chart", "Statistieken", "Ctrl 6"], ["Ga naar", "sparkle", "Vandaag", "Ctrl 1"],
  ["Personen", "compose", "Schrijven aan Carol de Boer", ""], ["Personen", "compose", "Schrijven aan Grace Lee", ""], ["Personen", "compose", "Schrijven aan Tom Peeters", ""],
  ["Mail", "mail", "Lanceringschecklist voor maandag", ""], ["Mail", "mail", "Je factuur INV2026-041", ""], ["Mail", "mail", "Lissabon, vr 12 dec: nu inchecken", ""],
  ["Afspraken", "calendar", "1-op-1 met Carol · do 14:00", ""], ["Afspraken", "calendar", "Kwartaalbespreking · vr 16:00", ""],
  ["Bestanden", "cloud", "Facturen/2026/11/Northwind.pdf", ""], ["Bestanden", "cloud", "Vakantiefoto's/Lissabon.jpg", ""],
  ["Instellingen", "palette", "Thema: donker", ""], ["Instellingen", "palette", "Uiterlijk: Aurora", ""], ["Instellingen", "palette", "Instellingen: Weergave", ","],
  ["Instellingen", "filter", "Instellingen: Filters", ""], ["Instellingen", "lock", "Instellingen: Beveiliging", ""], ["Instellingen", "bell", "Niet storen", ""],
];
const INDEX = NL ? INDEX_NL : INDEX_EN;
function score(text, q) {
  // Subsequence match, words starting with the letters score higher.
  text = text.toLowerCase();
  let i = 0;
  let s = 0;
  for (const ch of q.toLowerCase()) {
    const j = text.indexOf(ch, i);
    if (j < 0) return -1;
    s += j === i ? 3 : j === 0 || text[j - 1] === " " ? 2 : 1;
    i = j + 1;
  }
  return s + (text.includes(q.toLowerCase()) ? 10 : 0);
}
let paletteUser = false;
function searchPalette(q) {
  if (!q.trim()) return void results.replaceChildren(h(`<li class="sec">${T("Type to search actions, places, people, mail, events, files", "Typ om acties, plaatsen, personen, mail, afspraken en bestanden te zoeken")}</li>`));
  const hits = INDEX.map((e) => [score(e[2], q.trim()), e]).filter(([s]) => s > 0).sort((a, b) => b[0] - a[0]).slice(0, 5);
  if (!hits.length) return void results.replaceChildren(h(`<li class="sec">${T("Nothing here. Try “snooze”, “carol” or “dark”", "Niets gevonden. Probeer “uitstellen”, “carol” of “donker”")}</li>`));
  const items = [];
  let lastSec = "";
  hits.forEach(([, [sec, ic, text, key]], i) => {
    if (sec !== lastSec) {
      const s = h(`<li class="sec"></li>`);
      s.textContent = sec;
      items.push(s);
      lastSec = sec;
    }
    const li = h(`<li class="res${i === 0 ? " first" : ""}"><span class="ic">${icon(ic)}</span><span></span>${key ? "<kbd></kbd>" : ""}</li>`);
    li.children[1].textContent = text;
    if (key) li.querySelector("kbd").textContent = key;
    items.push(li);
  });
  results.replaceChildren(...items);
}
// Click the palette to type yourself; the demo stops.
const paletteEl = $(".palette");
paletteEl.addEventListener("click", () => {
  if (paletteUser) return;
  paletteUser = true;
  const input = h(`<input class="palette-input" aria-label="${T("Search the command palette", "Zoeken in het opdrachtenpalet")}" placeholder="${T("Search…", "Zoeken…")}" spellcheck="false" autocomplete="off">`);
  typed.replaceWith(input);
  $(".caret", paletteEl)?.remove();
  input.addEventListener("input", () => searchPalette(input.value));
  input.focus();
  searchPalette("");
});

async function palette() {
  if (reduce) {
    typed.textContent = QUERIES[0].q;
    return showResults(QUERIES[0]);
  }
  for (let n = 0; ; n = (n + 1) % QUERIES.length) {
    const item = QUERIES[n];
    for (let i = 1; i <= item.q.length; i++) {
      if (paletteUser) return;
      typed.textContent = item.q.slice(0, i);
      await wait(70 + Math.random() * 90);
    }
    if (paletteUser) return;
    showResults(item);
    await wait(2800);
    for (let i = item.q.length; i >= 0; i--) {
      if (paletteUser) return;
      typed.textContent = item.q.slice(0, i);
      await wait(28);
    }
    if (paletteUser) return;
    results.replaceChildren();
    await wait(350);
  }
}
let paletteOn = false;
new IntersectionObserver(([e]) => {
  if (e.isIntersecting && !paletteOn) {
    paletteOn = true;
    palette();
  }
}).observe(paletteEl);

// ---------------------------------------------------------------- privacy: the scan
async function scan(reader) {
  await wait(300);
  reader.classList.add("scanning");
  for (const el of $$("[data-hit]", reader)) {
    await wait(480);
    el.classList.add("hit");
  }
  await wait(700);
  $("[data-cut]", reader)?.classList.add("cut");
}

// ---------------------------------------------------------------- bento: light follows the pointer
if (fine)
  $$("[data-glow]").forEach((t) =>
    t.addEventListener("pointermove", (e) => {
      const r = t.getBoundingClientRect();
      t.style.setProperty("--mx", `${e.clientX - r.left}px`);
      t.style.setProperty("--my", `${e.clientY - r.top}px`);
    }),
  );

// ---------------------------------------------------------------- phones

// ---------------------------------------------------------------- lightbox (full-size screenshots)
const lb = $("[data-lightbox]");
let lbList = [];
let lbAt = 0;
function lbShow(i) {
  lbAt = (i + lbList.length) % lbList.length;
  const [name, caption] = lbList[lbAt];
  $("[data-lb-img]").src = `${IMG}${name}.webp`;
  $("[data-lb-img]").alt = caption;
  $("[data-lb-caption]").textContent = caption;
  $("[data-lb-prev]").hidden = $("[data-lb-next]").hidden = lbList.length < 2;
}
function openLightbox(list, i) {
  lbList = list;
  lbShow(i);
  if (!lb.open) lb.showModal();
}
$("[data-lb-close]").addEventListener("click", () => lb.close());
$("[data-lb-prev]").addEventListener("click", () => lbShow(lbAt - 1));
$("[data-lb-next]").addEventListener("click", () => lbShow(lbAt + 1));
lb.addEventListener("click", (e) => e.target === lb && lb.close());
lb.addEventListener("keydown", (e) => {
  if (e.key === "ArrowLeft") lbShow(lbAt - 1);
  else if (e.key === "ArrowRight") lbShow(lbAt + 1);
});

// "See the whole screen" in A day with Tern
const DAY = [
  ["today", "today", T("Today: meetings, tasks, unread mail from people, waiting for a reply", "Vandaag: afspraken, taken, ongelezen mail van mensen, wachten op antwoord")],
  ["inbox", "allinboxes", T("All inboxes, with an invitation open", "Alle inboxen, met een uitnodiging open")],
  ["compose", "compose-later", T("Send later: pick a time, it waits on your server", "Later versturen: kies een moment, het wacht op je server")],
  ["week", "week", T("The week, with quick add in plain words", "De week, met snel toevoegen in gewone woorden")],
  ["phishing", "phishing", T("A misleading link, flagged before you click", "Een misleidende link, gemarkeerd voor je klikt")],
];
$("[data-day-zoom]").addEventListener("click", () => {
  const on = $(".dshot.on")?.dataset.shot ?? "today";
  openLightbox(DAY.map(([, file, cap]) => [file, cap]), DAY.findIndex(([k]) => k === on));
});

// Tiles and close-ups open their screenshot full size.
function zoomable(selector) {
  const items = $$(selector);
  const list = items.map((b) => [b.dataset.zoom, b.dataset.caption || b.closest(".tile, .closeup")?.querySelector("h3")?.textContent || ""]);
  items.forEach((b, i) => b.addEventListener("click", () => openLightbox(list, i)));
}
zoomable(".bento [data-zoom]");
zoomable(".closeups [data-zoom]");

// ---------------------------------------------------------------- the full tour
const groups = window.TERN_GALLERY || [];
const tabsEl = $("[data-tour-tabs]");
const tourImg = $("[data-tour-img]");
let group = 0;
let shot = 0;
function tourTabs() {
  tabsEl.replaceChildren(
    ...groups.map((g, i) => {
      const b = h(`<button role="tab" aria-selected="${i === group}"><span></span><span class="n">${g.shots.length}</span></button>`);
      b.firstElementChild.textContent = g.title;
      b.addEventListener("click", () => showGroup(i));
      return b;
    }),
  );
}
function showGroup(i) {
  group = i;
  $$("button", tabsEl).forEach((b, j) => b.setAttribute("aria-selected", String(j === i)));
  const g = groups[i];
  $("[data-tour-title]").textContent = g.title;
  $("[data-tour-intro]").textContent = g.intro;
  $("[data-tour-thumbs]").replaceChildren(
    ...g.shots.map(([name, caption], j) => {
      const b = h(`<button aria-current="${j === 0}"><img src="${IMG}t/${name}.webp" alt="" loading="lazy" width="960" height="592"><span></span></button>`);
      b.lastElementChild.textContent = caption;
      b.addEventListener("click", () => showShot(j));
      return b;
    }),
  );
  showShot(0, true);
}
async function showShot(j, instant) {
  const g = groups[group];
  shot = (j + g.shots.length) % g.shots.length;
  const [name, caption] = g.shots[shot];
  const thumbs = $$("[data-tour-thumbs] button");
  thumbs.forEach((b, k) => b.setAttribute("aria-current", String(k === shot)));
  const strip = $("[data-tour-thumbs]");
  const t = thumbs[shot];
  if (t) strip.scrollTo({ left: t.offsetLeft - strip.clientWidth / 2 + t.clientWidth / 2, behavior: reduce || instant ? "auto" : "smooth" });
  $("[data-tour-caption]").textContent = caption;
  if (!instant && !reduce) {
    tourImg.classList.add("fading");
    await wait(180);
  }
  tourImg.onload = () => tourImg.classList.remove("fading");
  tourImg.src = `${IMG}${name}.webp`;
  tourImg.alt = caption;
  if (instant) tourImg.classList.remove("fading");
}
if (groups.length) {
  tourTabs();
  showGroup(0);
  $("[data-tour-prev]").addEventListener("click", () => showShot(shot - 1));
  $("[data-tour-next]").addEventListener("click", () => showShot(shot + 1));
  $("[data-tour-open]").addEventListener("click", () => openLightbox(groups[group].shots, shot));
  $("[data-tour]").addEventListener("keydown", (e) => {
    if (e.key === "ArrowLeft") showShot(shot - 1);
    else if (e.key === "ArrowRight") showShot(shot + 1);
    else return;
    e.preventDefault();
  });
}

// ---------------------------------------------------------------- close-ups lean towards the pointer
if (fine && !reduce)
  $$(".closeup > button").forEach((b) => {
    b.addEventListener("pointermove", (e) => {
      const r = b.getBoundingClientRect();
      b.style.setProperty("--ty", `${((e.clientX - r.left) / r.width - 0.5) * 10}deg`);
      b.style.setProperty("--tx", `${-((e.clientY - r.top) / r.height - 0.5) * 8}deg`);
    });
    b.addEventListener("pointerleave", () => {
      b.style.setProperty("--tx", "0deg");
      b.style.setProperty("--ty", "0deg");
    });
  });

// ---------------------------------------------------------------- playground: quick add
const DAYS = NL
  ? ["zondag", "maandag", "dinsdag", "woensdag", "donderdag", "vrijdag", "zaterdag"]
  : ["sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"];
const dayFmt = new Intl.DateTimeFormat(NL ? "nl-BE" : "en-GB", { weekday: "long", day: "numeric", month: "long" });
const pad = (n) => String(n).padStart(2, "0");
// The words quick add understands (a small slice of the app's English + Dutch parser).
const W = NL
  ? { at: "om", today: "vandaag|vanavond", plus1: "morgen", plus2: "overmorgen", next: "volgende", days: "over (\\d{1,2}) dagen?", place: "in|bij|@", none: "nieuwe afspraak", allDay: "hele dag" }
  : { at: "at", today: "today|tonight", plus1: "tomorrow", plus2: "day after tomorrow", next: "next", days: "in (\\d{1,2}) days?", place: "at|in|@", none: "new event", allDay: "all day" };
function parseQuick(text) {
  let t = ` ${text.trim()} `;
  let hour = null;
  let min = 0;
  // time: "12:30", "3pm", "at 9", "om 9u"
  const ampm = t.match(new RegExp(`\\s(?:${W.at}\\s)?(\\d{1,2})(?:[:.](\\d{2}))?\\s?(am|pm)\\b`, "i"));
  const clock = t.match(new RegExp(`\\s(?:${W.at}\\s)?(\\d{1,2})(?:[:.](\\d{2})|u(\\d{2})?)(?=\\s)`, "i"));
  if (ampm) {
    hour = (Number(ampm[1]) % 12) + (ampm[3].toLowerCase() === "pm" ? 12 : 0);
    min = Number(ampm[2] || 0);
    t = t.replace(ampm[0], " ");
  } else if (clock) {
    hour = Number(clock[1]);
    min = Number(clock[2] || clock[3] || 0);
    t = t.replace(clock[0], " ");
  }
  // day
  const date = new Date();
  let dayWords = "";
  const rel = t.match(new RegExp(`\\s(${W.plus2}|${W.plus1}|${W.today})\\b`, "i"));
  const wk = t.match(new RegExp(`\\s(${W.next}\\s)?(${DAYS.join("|")})\\b`, "i"));
  const inDays = t.match(new RegExp(`\\s${W.days}\\b`, "i"));
  if (rel) {
    const w = rel[1].toLowerCase();
    date.setDate(date.getDate() + (w === W.plus2 ? 2 : w === W.plus1 ? 1 : 0));
    dayWords = rel[0];
  } else if (wk) {
    const target = DAYS.indexOf(wk[2].toLowerCase());
    let add = (target - date.getDay() + 7) % 7 || 7;
    if (wk[1] && add < 7) add += 7;
    date.setDate(date.getDate() + add);
    dayWords = wk[0];
  } else if (inDays) {
    date.setDate(date.getDate() + Number(inDays[1]));
    dayWords = inDays[0];
  }
  if (dayWords) t = t.replace(dayWords, " ");
  // place: " at X" (after the time is gone)
  let where = "";
  const at = t.match(new RegExp(`\\s(?:${W.place})\\s([^,]+?)\\s*$`, "i"));
  if (at) {
    where = at[1].trim();
    t = t.replace(at[0], " ");
  }
  const raw = t.replace(/\s+/g, " ").trim() || W.none;
  const title = raw[0].toUpperCase() + raw.slice(1);
  let when = dayFmt.format(date);
  if (hour !== null && hour < 24) {
    const end = new Date(date);
    end.setHours(hour + 1, min);
    when += ` · ${pad(hour)}:${pad(min)} – ${pad(end.getHours())}:${pad(end.getMinutes())}`;
  } else when += ` · ${W.allDay}`;
  return { title, when, where };
}
const qa = $("[data-quickadd]");
if (qa) {
  const input = $("[data-qa-input]", qa);
  const event = $("[data-qa-event]", qa);
  const render = () => {
    const e = parseQuick(input.value);
    $("[data-qa-title]", qa).textContent = e.title;
    $("[data-qa-when]", qa).textContent = e.when;
    $("[data-qa-where]", qa).textContent = e.where;
    $("[data-qa-whereline]", qa).hidden = !e.where;
    event.classList.remove("pop");
    void event.offsetWidth;
    event.classList.add("pop");
  };
  input.addEventListener("input", render);
  $$("[data-qa-suggest] button", qa).forEach((b) =>
    b.addEventListener("click", () => {
      input.value = b.textContent;
      render();
      input.focus();
    }),
  );
  render();
}

// ---------------------------------------------------------------- playground: undo send
const us = $("[data-undosend]");
if (us) {
  const send = $("[data-send]", us);
  const ring = $("[data-ring]", us);
  const unsend = $("[data-unsend]", us);
  const status = $("[data-send-status]", us);
  const arc = $(".arc", ring);
  let timer = null;
  const reset = (text, ok) => {
    clearInterval(timer);
    timer = null;
    ring.hidden = unsend.hidden = true;
    status.textContent = text;
    status.classList.toggle("ok", !!ok);
    setTimeout(() => {
      if (timer) return;
      send.hidden = false;
      status.textContent = "";
    }, 2600);
  };
  send.addEventListener("click", () => {
    let left = 10;
    send.hidden = true;
    ring.hidden = unsend.hidden = false;
    status.textContent = T("Held on your server…", "Wacht op je server…");
    status.classList.remove("ok");
    $("[data-ring-n]", ring).textContent = String(left);
    arc.style.transition = "none";
    arc.style.strokeDashoffset = "0";
    requestAnimationFrame(() => (arc.style.transition = ""));
    timer = setInterval(() => {
      left--;
      $("[data-ring-n]", ring).textContent = String(left);
      arc.style.strokeDashoffset = String((97.4 * (10 - left)) / 10);
      if (left <= 0) reset(T("Sent. It's on its way.", "Verstuurd. Het is onderweg."), true);
    }, 1000);
  });
  unsend.addEventListener("click", () => reset(T("Back in your drafts, nothing was sent.", "Terug bij je concepten, er is niets verstuurd.")));
}

// ---------------------------------------------------------------- playground: masked address
const mg = $("[data-maskgen]");
if (mg) {
  const input = $("[data-mask-input]", mg);
  const out = $("[data-mask-out]", mg);
  const copyBtn = $("[data-mask-copy]", mg);
  let rand = "";
  const newRand = () => {
    const a = "abcdefghijkmnpqrstuvwxyz23456789";
    const bytes = crypto.getRandomValues(new Uint8Array(14));
    rand = [...bytes].map((b) => a[b % a.length]).join("");
  };
  const render = () => {
    const prefix = input.value.toLowerCase().replace(/[^a-z0-9]/g, "").slice(0, 16) || "site";
    out.innerHTML = "";
    out.append(`${prefix}.`, Object.assign(document.createElement("span"), { className: "r", textContent: rand }), "@yourdomain.example");
    $("span", copyBtn).textContent = T("Copy", "Kopiëren");
  };
  input.addEventListener("input", render);
  $("[data-mask-new]", mg).addEventListener("click", () => (newRand(), render()));
  copyBtn.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(out.textContent);
      $("span", copyBtn).textContent = T("Copied", "Gekopieerd");
    } catch {
      $("span", copyBtn).textContent = T("Select it", "Selecteer het");
    }
  });
  newRand();
  render();
}

// ---------------------------------------------------------------- playground: accent colour
$$("[data-swatches] button").forEach((b) =>
  b.addEventListener("click", () => {
    $$("[data-swatches] button").forEach((x) => x.setAttribute("aria-checked", String(x === b)));
    document.documentElement.style.setProperty("--accent", getComputedStyle(b).getPropertyValue("--c").trim());
  }),
);

}

// ---------------------------------------------------------------- birds
// Dotted flight routes with a tern on each (the hero's and more down the page).
// Routes are written for a 1200-wide box and scaled to the section's real width,
// so the bird (offset-path is in pixels) follows its dotted line exactly.
const SVGNS = "http://www.w3.org/2000/svg";
const scalePath = (d, sx, sy) => {
  let i = 0;
  return d.replace(/-?\d+(\.\d+)?/g, (n) => (i++ % 2 ? +n * sy : +n * sx).toFixed(1));
};
const flights = [...document.querySelectorAll("[data-flight]")].map((sec) => {
  const hero = sec.hasAttribute("data-flight-hero");
  let svg = hero ? sec.querySelector(".flight") : null;
  let bird = hero ? sec.querySelector(".bird") : null;
  if (!hero) {
    svg = document.createElementNS(SVGNS, "svg");
    svg.setAttribute("class", "route");
    svg.setAttribute("aria-hidden", "true");
    svg.append(document.createElementNS(SVGNS, "path"));
    bird = h(`<span class="flyer" aria-hidden="true"><svg viewBox="0 0 24 24"><use href="#tern"/></svg></span>`);
    sec.prepend(svg, bird);
    const d = sec.dataset;
    bird.style.setProperty("--dur", d.flightDur);
    bird.style.setProperty("--delay", d.flightDelay);
    bird.style.setProperty("--size", `${d.flightSize}px`);
  }
  // data-flock="n": n more terns on the same route, a moment apart and fanned out a little.
  const birds = [bird];
  for (let i = 1; i <= (+sec.dataset.flock || 0); i++) {
    const b = bird.cloneNode(true);
    const lag = `${(i * 0.32).toFixed(2)}s`;
    b.style.animationDelay = hero ? lag : `calc(${sec.dataset.flightDelay || "0s"} + ${lag})`;
    b.style.translate = `${-i * 6}px ${(i % 2 ? -1 : 1) * (8 + i * 5)}px`;
    b.style.scale = String(1 - i * 0.1);
    birds[birds.length - 1].after(b);
    birds.push(b);
  }
  return { sec, svg, birds, hero, d: sec.dataset.flight, h: +sec.dataset.flightH, top: +(sec.dataset.flightTop || 0) };
});
function layFlights() {
  for (const f of flights) {
    const w = f.sec.clientWidth;
    if (!w) continue;
    // Narrow screens: a flatter route, so the bird keeps some sky.
    // Down the page the routes stay in the heading band (open sky beside the title).
    const tall = f.hero || f.sec.hasAttribute("data-flight-tall");
    const hgt = tall ? Math.min(f.h, Math.max(260, w * 0.75)) : Math.min(320, Math.max(200, w * 0.4));
    const top = f.hero ? f.top : 0;
    const path = scalePath(f.d, w / 1200, hgt / f.h);
    f.svg.setAttribute("viewBox", `0 0 ${w} ${hgt}`);
    f.svg.setAttribute("preserveAspectRatio", "none");
    f.svg.style.top = `${top}px`;
    f.svg.style.height = `${hgt}px`;
    f.svg.querySelector("path").setAttribute("d", path);
    for (const b of f.birds) {
      b.style.offsetPath = `path("${path}")`;
      b.style.top = `${top}px`;
    }
  }
}
layFlights();
addEventListener("resize", layFlights);
addEventListener("load", layFlights);
// Down the page, birds fly only while their section is on screen.
const flightSeen = new IntersectionObserver((es) =>
  es.forEach((e) => e.target.querySelectorAll(":scope > .flyer").forEach((b) => b.classList.toggle("on", e.isIntersecting))),
);
flights.filter((f) => !f.hero).forEach((f) => flightSeen.observe(f.sec));

// "Ready for take-off?": terns leave the logo when it comes into view (and on a tap).
const takeoffEl = $("[data-takeoff]");
function takeOff() {
  if (reduce || !takeoffEl) return;
  for (let i = 0; i < 9; i++) {
    const x = (Math.random() - 0.5) * 640;
    const y = -140 - Math.random() * 220;
    const b = h(`<span class="takeoff"><svg viewBox="0 0 24 24"><use href="#tern"/></svg></span>`);
    b.style.setProperty("--x", `${x.toFixed(0)}px`);
    b.style.setProperty("--y", `${y.toFixed(0)}px`);
    b.style.setProperty("--r", `${((Math.atan2(x, -y) * 180) / Math.PI).toFixed(0)}deg`);
    b.style.setProperty("--s", (0.7 + Math.random() * 0.6).toFixed(2));
    b.style.setProperty("--d", `${(i * 0.07 + Math.random() * 0.15).toFixed(2)}s`);
    takeoffEl.append(b);
    setTimeout(() => b.remove(), 3600);
  }
}
if (takeoffEl) {
  let flown = false;
  new IntersectionObserver(([e]) => {
    if (e.isIntersecting && !flown) {
      flown = true;
      setTimeout(takeOff, 400);
    }
  }, { threshold: 0.6 }).observe(takeoffEl);
  takeoffEl.addEventListener("click", takeOff);
  takeoffEl.style.cursor = "pointer";
  takeoffEl.title = T("Take off", "Opstijgen");
}

// ---------------------------------------------------------------- downloads: the release's files themselves
const FILES = {
  linux: [
    [/\.AppImage$/, "AppImage", T("Any distribution, runs as it is", "Elke distributie, draait zoals het is")],
    [/\.deb$/, ".deb", "Debian, Ubuntu, Mint"],
    [/\.rpm$/, ".rpm", "Fedora, openSUSE"],
    [/\.flatpak$/, "Flatpak", T("Sandboxed, any distribution", "Afgeschermd, elke distributie")],
  ],
  windows: [
    [/-setup\.exe$/, T("Installer", "Installatieprogramma"), T("Signed, no admin rights needed", "Ondertekend, geen beheerdersrechten nodig")],
    [/\.msi$/, "MSI", T("Signed, for companies and Intune", "Ondertekend, voor bedrijven en Intune")],
  ],
  android: [[/_android-arm64\.apk$/, "APK", T("Android 8 and newer, 64-bit", "Android 8 en nieuwer, 64-bit")]],
};
const release = window.TERN_RELEASE;
const mb = (n) => `${Math.max(1, Math.round(n / 1048576))} MB`;
const fileFor = (re) => release?.assets.find((a) => re.test(a.name));
for (const [osName, kinds] of Object.entries(FILES)) {
  const ul = $(`[data-files="${osName}"]`);
  if (!ul) continue;
  const items = kinds
    .map(([re, label, note]) => [fileFor(re), label, note])
    .filter(([f]) => f)
    .map(([f, label, note]) => {
      const li = h(`<li><a class="file" download><svg class="i"><use href="#i-download"/></svg><span class="fl"><b></b><small></small></span><span class="size"></span></a></li>`);
      const a = li.firstElementChild;
      a.href = f.url;
      a.title = f.name;
      a.querySelector("b").textContent = label;
      a.querySelector("small").textContent = note;
      a.querySelector(".size").textContent = mb(f.size);
      return li;
    });
  if (items.length) ul.replaceChildren(...items);
  else ul.replaceChildren(h(`<li><a class="file" href="https://github.com/LibreITbe/Tern/releases/latest"><span class="fl"><b>${T("See the release page", "Bekijk de versiepagina")}</b></span></a></li>`));
}
if (release?.version && $("[data-version]")) $("[data-version]").textContent = `${T("Version", "Versie")} ${release.version}.`;

// ---------------------------------------------------------------- the Android page's button and version line
const apk = fileFor(FILES.android[0][0]);
const apkLink = $("[data-apk-link]");
if (apk && apkLink) {
  const v = /_([\d.]+)_android/.exec(apk.name)?.[1];
  const meta = $("[data-apk-meta]");
  if (meta && v) meta.textContent = `${T("Version", "Versie")} ${v} · ${mb(apk.size)} · ${meta.textContent}`;
  // On a phone the button fetches the APK at once; elsewhere it goes to the install notes.
  if (/Android/i.test(navigator.userAgent)) {
    apkLink.href = apk.url;
    apkLink.setAttribute("download", "");
    apkLink.title = `${apk.name} · ${mb(apk.size)}`;
  }
}

// ---------------------------------------------------------------- your system
const ua = navigator.userAgent;
const os = /Android/i.test(ua) ? "android" : /Windows/i.test(ua) ? "windows" : /Linux|X11/i.test(ua) ? "linux" : null;
if (os) {
  const card = $(`.dl-card[data-os="${os}"]`);
  card?.classList.add("mine");
  if (card) card.dataset.mine = T("Your system", "Jouw systeem");
  const cta = $("[data-os-cta]");
  const label = $("span", cta);
  if (label) label.textContent = `${T("Download for", "Download voor")} ${os[0].toUpperCase()}${os.slice(1)}`;
  // The hero button fetches the usual file for this system straight away.
  const first = fileFor(FILES[os][0][0]);
  if (cta && first) {
    cta.href = first.url;
    cta.setAttribute("download", "");
    cta.title = `${first.name} · ${mb(first.size)}`;
  }
}

// For screenshots of a local build (never on the published site): ?to=<section id>
// starts the page there, ?y=<px> at that offset; lazy images load at once.
const testParams = location.hostname.endsWith("libreit.be") ? new URLSearchParams() : new URLSearchParams(location.search);
const startY = Number(testParams.get("y")) || (testParams.get("to") ? document.getElementById(testParams.get("to"))?.getBoundingClientRect().top + scrollY - 80 : 0);
if (startY) document.body.style.marginTop = `${-startY}px`;
if (testParams.has("y") || testParams.has("to")) $$('img[loading="lazy"]').forEach((i) => (i.loading = "eager"));
