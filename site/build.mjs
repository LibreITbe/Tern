#!/usr/bin/env node
// Builds the Tern website into site/dist: plain HTML + CSS, no dependencies.
// English lives at the root, Dutch under /nl/. Run: node site/build.mjs
import { cpSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import en from "./content/en.mjs";
import nl from "./content/nl.mjs";

const ROOT = dirname(fileURLToPath(import.meta.url));
const OUT = join(ROOT, "dist");
const SITE = "https://tern.libreit.be";
const REPO = "https://github.com/LibreITbe/Tern";
const LANGS = [en, nl];
const PAGES = ["index", "features", "download", "stalwart", "privacy", "faq", "about"];
const VERSION = (readFileSync(join(ROOT, "..", "Cargo.toml"), "utf8").match(/^version\s*=\s*"([^"]+)"/m) || [])[1] ?? "";

const esc = (s) => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
const warnings = [];

/** Path from a page in `c` to the site root ("" or "../"). */
const up = (c) => (c.dir ? "../" : "");
const pageFile = (p) => (p === "index" ? "index.html" : `${p}.html`);
const pageHref = (p) => (p === "index" ? "./" : `${p}.html`);

function shotPath(c, name) {
  for (const l of [c.lang]) {
    if (existsSync(join(ROOT, "img", l, `${name}.webp`))) return `${up(c)}img/${l}/${name}.webp`;
  }
  warnings.push(`${c.lang}: no screenshot "${name}", left out`);
  return null;
}

function figure(c, name, caption, { eager = false, cls = "" } = {}) {
  const src = shotPath(c, name);
  if (!src) return "";
  return `<figure class="shot ${cls}">
  <a href="${src}" class="frame"><img src="${src}" alt="${esc(caption)}" width="1600" height="1000"${eager ? ' fetchpriority="high"' : ' loading="lazy"'} decoding="async"></a>
  ${caption ? `<figcaption>${esc(caption)}</figcaption>` : ""}
</figure>`;
}

function layout(c, page, title, body) {
  const other = LANGS.find((l) => l !== c);
  const nav = [
    ["features", c.nav.features],
    ["stalwart", c.nav.stalwart],
    ["privacy", c.nav.privacy],
    ["faq", c.nav.faq],
    ["about", c.nav.about],
  ];
  const alt = LANGS.map((l) => `<link rel="alternate" hreflang="${l.lang}" href="${SITE}/${l.dir}${page === "index" ? "" : pageFile(page)}">`).join("\n  ");
  return `<!doctype html>
<html lang="${c.lang}">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>${esc(title)}</title>
  <meta name="description" content="${esc(c.meta.description)}">
  <meta name="color-scheme" content="dark">
  <meta name="theme-color" content="#0f1020">
  <meta property="og:title" content="${esc(title)}">
  <meta property="og:description" content="${esc(c.meta.description)}">
  <meta property="og:image" content="${SITE}/img/${c.lang}/reader-pr.webp">
  <meta property="og:type" content="website">
  <link rel="canonical" href="${SITE}/${c.dir}${page === "index" ? "" : pageFile(page)}">
  ${alt}
  <link rel="icon" href="${up(c)}img/tern.svg" type="image/svg+xml">
  <link rel="stylesheet" href="${up(c)}assets/style.css">
</head>
<body class="page-${page}">
<a class="skip" href="#main">${esc(c.nav.skip)}</a>
<header class="top">
  <div class="wrap bar">
    <a class="brand" href="${pageHref("index")}"><img src="${up(c)}img/tern.svg" alt="" width="32" height="32"><span>Tern</span></a>
    <input type="checkbox" id="menu" class="menu-toggle" aria-label="${esc(c.nav.menu)}">
    <label for="menu" class="menu-button" aria-hidden="true"><span></span></label>
    <nav aria-label="${esc(c.nav.menu)}">
      ${nav.map(([p, label]) => `<a href="${pageHref(p)}"${p === page ? ' aria-current="page"' : ""}>${esc(label)}</a>`).join("\n      ")}
      <a class="lang" href="${up(c)}${other.dir}${page === "index" ? "" : pageFile(page)}" hreflang="${other.lang}" lang="${other.lang}">${esc(c.nav.language)}</a>
      <a class="button small" href="${pageHref("download")}"${page === "download" ? ' aria-current="page"' : ""}>${esc(c.nav.download)}</a>
    </nav>
  </div>
</header>
<main id="main">
${body}
</main>
<footer class="bottom">
  <div class="wrap foot">
    <div>
      <a class="brand" href="${pageHref("index")}"><img src="${up(c)}img/tern.svg" alt="" width="28" height="28"><span>Tern</span></a>
      <p>${esc(c.footer.tagline)}</p>
      <p class="muted">${esc(c.footer.made)} ${esc(c.footer.shots)}</p>
    </div>
    <ul>
      <li><a href="${REPO}">${esc(c.footer.source)}</a></li>
      <li><a href="${REPO}/releases">${esc(c.footer.releases)}</a></li>
      <li><a href="${REPO}/issues">${esc(c.footer.issues)}</a></li>
      <li><a href="${up(c)}${other.dir}${page === "index" ? "" : pageFile(page)}" hreflang="${other.lang}" lang="${other.lang}">${esc(c.nav.language)}</a></li>
    </ul>
  </div>
</footer>
</body>
</html>
`;
}

function home(c) {
  const h = c.home;
  const sections = h.sections
    .map(
      (s, i) => `<section class="feature ${i % 2 ? "flip" : ""}">
  <div class="wrap split">
    <div class="copy">
      <p class="kicker">${esc(s.kicker)}</p>
      <h2>${esc(s.title)}</h2>
      <p>${esc(s.text)}</p>
      ${s.link ? `<p><a class="more" href="${s.link[1]}">${esc(s.link[0])} →</a></p>` : ""}
    </div>
    ${figure(c, s.img, "")}
  </div>
</section>`,
    )
    .join("\n");
  return `<section class="hero">
  <div class="wrap">
    <p class="eyebrow">${esc(h.eyebrow)}</p>
    <h1>${h.heading}</h1>
    <p class="lead">${esc(h.lead)}</p>
    <p class="actions"><a class="button" href="download.html">${esc(h.ctaDownload)}</a> <a class="button ghost" href="features.html">${esc(h.ctaFeatures)}</a></p>
    <p class="muted small">${VERSION ? `v${esc(VERSION)} · ` : ""}${esc(h.version)}</p>
    ${figure(c, "reader-pr", "", { eager: true, cls: "hero-shot" }).replace(/alt=""/, `alt="${esc(h.heroAlt)}"`)}
  </div>
</section>
<section class="pillars">
  <div class="wrap grid4">
    ${h.pillars.map((p) => `<div><h3>${esc(p.title)}</h3><p>${esc(p.text)}</p></div>`).join("\n    ")}
  </div>
</section>
${sections}
<section class="looks">
  <div class="wrap">
    <h2>${esc(h.looks.title)}</h2>
    <p class="lead">${esc(h.looks.text)}</p>
    <div class="gallery">
      ${h.looks.items.map(([img, name]) => figure(c, img, name)).join("\n      ")}
    </div>
  </div>
</section>
<section class="band">
  <div class="wrap narrow center">
    <h2>${esc(h.stalwart.title)}</h2>
    <p>${esc(h.stalwart.text)}</p>
    <p><a class="more" href="stalwart.html">${esc(h.stalwart.link)} →</a></p>
  </div>
</section>
<section class="final">
  <div class="wrap center">
    <h2>${esc(h.final.title)}</h2>
    <p class="lead">${esc(h.final.text)}</p>
    <p class="actions"><a class="button" href="download.html">${esc(h.ctaDownload)}</a></p>
  </div>
</section>`;
}

function features(c) {
  const f = c.features;
  return `<section class="page-head">
  <div class="wrap">
    <h1>${esc(f.heading)}</h1>
    <p class="lead">${esc(f.lead)}</p>
    <nav class="toc" aria-label="${esc(f.toc)}">
      ${f.groups.map((g) => `<a href="#${g.id}">${esc(g.title)}</a>`).join("\n      ")}
    </nav>
  </div>
</section>
${f.groups
  .map(
    (g) => `<section class="group" id="${g.id}">
  <div class="wrap">
    <h2>${esc(g.title)}</h2>
    <p class="lead">${esc(g.intro)}</p>
    <div class="group-body">
      <ul class="points">
        ${g.points.map((p) => `<li>${esc(p)}</li>`).join("\n        ")}
      </ul>
      <div class="shots">
        ${g.shots.map(([img, cap]) => figure(c, img, cap)).join("\n        ")}
      </div>
    </div>
  </div>
</section>`,
  )
  .join("\n")}
<section class="band">
  <div class="wrap narrow center">
    <p>${esc(f.more)} <a href="${REPO}/blob/main/docs/FEATURES.md">${esc(f.moreLink)}</a>.</p>
  </div>
</section>`;
}

function download(c) {
  const d = c.download;
  const list = (items) => `<ul class="pkgs">${items.map(([n, t]) => `<li><strong>${esc(n)}</strong><span>${esc(t)}</span></li>`).join("")}</ul>`;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(d.heading)}</h1>
    <p class="lead">${esc(d.lead)}</p>
    <p class="actions"><a class="button" href="${REPO}/releases/latest">${esc(d.latest)}${VERSION ? ` (v${esc(VERSION)})` : ""}</a></p>
  </div>
</section>
<section>
  <div class="wrap narrow cards2">
    <div class="card"><h2>${esc(d.linux.title)}</h2>${list(d.linux.items)}</div>
    <div class="card"><h2>${esc(d.windows.title)}</h2>${list(d.windows.items)}</div>
  </div>
</section>
<section>
  <div class="wrap narrow prose">
    <h2>${esc(d.need.title)}</h2><p>${esc(d.need.text)}</p>
    <h2>${esc(d.updates.title)}</h2><p>${esc(d.updates.text)}</p>
    <h2>${esc(d.source.title)}</h2><p>${esc(d.source.text)} <a href="${REPO}#building-from-source">${esc(d.source.link)} →</a></p>
  </div>
</section>`;
}

function blocks(list) {
  return list
    .map((b) => `<h2>${esc(b.title)}</h2>${b.text ? `<p>${esc(b.text)}</p>` : ""}${b.list ? `<ul>${b.list.map((li) => `<li>${li}</li>`).join("")}</ul>` : ""}`)
    .join("\n    ");
}

function stalwart(c) {
  const s = c.stalwart;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(s.heading)}</h1>
    <p class="lead">${esc(s.lead)}</p>
  </div>
</section>
<section>
  <div class="wrap narrow prose">
    ${blocks(s.blocks)}
    <h2>${esc(s.uses.title)}</h2>
    <dl class="uses">${s.uses.items.map(([k, v]) => `<div><dt>${esc(k)}</dt><dd>${esc(v)}</dd></div>`).join("")}</dl>
    <h2>${esc(s.admin.title)}</h2>
    <ul>${s.admin.items.map((i) => `<li>${esc(i)}</li>`).join("")}</ul>
    <p class="muted">${esc(s.other)}</p>
    ${figure(c, "settings-server", "")}
  </div>
</section>`;
}

function privacy(c) {
  const p = c.privacy;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(p.heading)}</h1>
    <p class="lead">${esc(p.lead)}</p>
  </div>
</section>
<section>
  <div class="wrap narrow prose">
    ${blocks(p.blocks)}
  </div>
</section>`;
}

function faq(c) {
  const f = c.faq;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(f.heading)}</h1>
  </div>
</section>
<section>
  <div class="wrap narrow faq">
    ${f.items.map(([q, a]) => `<details><summary>${esc(q)}</summary><p>${esc(a)}</p></details>`).join("\n    ")}
  </div>
</section>`;
}

function about(c) {
  const a = c.about;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(a.heading)}</h1>
  </div>
</section>
<section>
  <div class="wrap narrow prose">
    ${blocks(a.blocks)}
    <p><a href="${REPO}/issues">GitHub</a> · <a href="https://libreit.be">libreit.be</a></p>
    <p class="muted">${esc(a.contact)}</p>
  </div>
</section>`;
}

const RENDER = { index: home, features, download, stalwart, privacy, faq, about };
const TITLE = (c, p) => (p === "index" ? c.home.title : c[p].title);

rmSync(OUT, { recursive: true, force: true });
mkdirSync(OUT, { recursive: true });
for (const c of LANGS) {
  mkdirSync(join(OUT, c.dir), { recursive: true });
  for (const p of PAGES) writeFileSync(join(OUT, c.dir, pageFile(p)), layout(c, p, TITLE(c, p), RENDER[p](c)));
}
cpSync(join(ROOT, "img"), join(OUT, "img"), { recursive: true });
cpSync(join(ROOT, "assets"), join(OUT, "assets"), { recursive: true });
writeFileSync(join(OUT, "CNAME"), "tern.libreit.be\n");
writeFileSync(join(OUT, ".nojekyll"), "");
writeFileSync(
  join(OUT, "404.html"),
  layout(en, "404", "Not found — Tern", `<section class="page-head"><div class="wrap narrow center"><h1>Page not found</h1><p class="lead">This page doesn't exist (any more). · Deze pagina bestaat niet (meer).</p><p class="actions"><a class="button" href="/">Tern</a> <a class="button ghost" href="/nl/">Nederlands</a></p></div></section>`)
    // Served for any missing path: resolve every relative link from the root.
    .replace("<head>", '<head>\n  <base href="/">'),
);

// Every local link and image must exist.
let broken = 0;
const walk = (dir) => readdirSync(dir, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? walk(join(dir, e.name)) : [join(dir, e.name)]));
for (const file of walk(OUT).filter((f) => f.endsWith(".html") && !f.endsWith("404.html"))) {
  const html = readFileSync(file, "utf8");
  for (const [, url] of html.matchAll(/(?:href|src)="([^"#]+)/g)) {
    if (/^(https?:|mailto:)/.test(url)) continue;
    let target = join(dirname(file), url);
    if (url.endsWith("/") || url === "./") target = join(target, "index.html");
    if (!existsSync(target)) {
      console.error(`broken link in ${file.slice(OUT.length + 1)}: ${url}`);
      broken++;
    }
  }
}
for (const w of new Set(warnings)) console.warn(`warning: ${w}`);
if (broken) process.exit(1);
console.log(`built ${LANGS.length * PAGES.length} pages into ${OUT}`);
