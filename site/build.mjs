#!/usr/bin/env node
// Builds the Tern website into site/dist: plain HTML + CSS, no dependencies.
// English lives at the root, Dutch under /nl/. Run: node site/build.mjs
import { cpSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { createHash } from "node:crypto";
import en from "./content/en.mjs";
import nl from "./content/nl.mjs";

const ROOT = dirname(fileURLToPath(import.meta.url));
// Version stamp per asset, so browsers fetch a changed stylesheet or script at once.
const stamp = (f) => createHash("sha256").update(readFileSync(join(ROOT, "assets", f))).digest("hex").slice(0, 10);
const V = { css: stamp("style.css"), js: stamp("site.js") };
const OUT = join(ROOT, "dist");
const SITE = "https://tern.libreit.be";
const REPO = "https://github.com/LibreITbe/Tern";
const LANGS = [en, nl];
const PAGES = ["index", "features", "download", "stalwart", "privacy", "faq", "about"];
// The latest published release (version, files and sizes) for the download links. Asked
// from GitHub at build time; without an answer the page links to the releases page only.
// Cargo.toml's version is only a fallback for the version shown (it may be ahead of a release).
async function latestRelease() {
  try {
    const headers = { accept: "application/vnd.github+json", "user-agent": "tern-site-build" };
    if (process.env.GITHUB_TOKEN) headers.authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
    const r = await fetch("https://api.github.com/repos/LibreITbe/Tern/releases/latest", { headers, signal: AbortSignal.timeout(10000) });
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    const j = await r.json();
    return {
      version: String(j.tag_name).replace(/^v/, ""),
      assets: j.assets.map((a) => ({ name: a.name, url: a.browser_download_url, size: a.size })),
    };
  } catch (e) {
    console.warn(`latest release unknown (${e.message}): download page without direct links`);
    return null;
  }
}
const RELEASE = await latestRelease();
const VERSION =
  RELEASE?.version ?? (readFileSync(join(ROOT, "..", "Cargo.toml"), "utf8").match(/^version\s*=\s*"([^"]+)"/m) || [])[1] ?? "";
// Release file per download item, in the order of content download.linux / .windows items.
const PACKAGES = {
  linux: [/\.AppImage$/, /\.deb$/, /\.rpm$/, /\.flatpak$/],
  windows: [/-setup\.exe$/, /\.msi$/],
  android: [/_android-arm64\.apk$/],
};
const asset = (re) => RELEASE?.assets.find((a) => re.test(a.name));
const mb = (n) => `${Math.max(1, Math.round(n / 1048576))} MB`;

const esc = (s) => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
const warnings = [];

/** Path from a page in `c` to the site root ("" or "../"). */
const up = (c) => (c.dir ? "../" : "");
const pageFile = (p) => (p === "index" ? "index.html" : `${p}.html`);
const pageHref = (p) => (p === "index" ? "./" : `${p}.html`);

function shotPath(c, name) {
  if (existsSync(join(ROOT, "img", c.lang, `${name}.webp`))) return `${up(c)}img/${c.lang}/${name}.webp`;
  warnings.push(`${c.lang}: no screenshot "${name}", left out`);
  return null;
}

/** A screenshot: the small version in the page, the full one in the lightbox
 *  (or as a plain link without JavaScript). `group` lets the lightbox browse. */
function figure(c, name, caption, { eager = false, cls = "", group = "", alt = "", crop = false } = {}) {
  const src = shotPath(c, name);
  if (!src) return "";
  // Tiles show a close-up (img/<lang>/c/), the rest a 960 px thumbnail (img/<lang>/t/).
  const thumb = src.replace(/\/([^/]+)$/, crop ? "/c/$1" : "/t/$1");
  return `<figure class="shot ${cls}">
  <a href="${src}" class="frame" data-lightbox${group ? ` data-group="${group}"` : ""} data-caption="${esc(caption || alt)}"><img src="${thumb}"${eager ? ` srcset="${thumb} 960w, ${src} 1720w" sizes="(max-width: 1140px) 100vw, 1100px"` : ""} alt="${esc(alt || caption)}" width="960" height="592"${eager ? ' fetchpriority="high"' : ' loading="lazy"'} decoding="async"></a>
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
  <meta name="author" content="LibreIT">
  <meta property="article:author" content="LibreIT">
  <meta name="color-scheme" content="dark">
  <meta name="theme-color" content="#0f1020">
  <meta property="og:title" content="${esc(title)}">
  <meta property="og:description" content="${esc(c.meta.description)}">
  <meta property="og:type" content="website">
  <meta property="og:site_name" content="Tern">
  <meta property="og:url" content="${SITE}/${c.dir}${page === "index" ? "" : pageFile(page)}">
  <meta property="og:locale" content="${c.lang === "nl" ? "nl_BE" : "en_GB"}">
  ${LANGS.filter((l) => l !== c).map((l) => `<meta property="og:locale:alternate" content="${l.lang === "nl" ? "nl_BE" : "en_GB"}">`).join("\n  ")}
  <meta property="og:image" content="${SITE}/img/share-${c.lang}.png">
  <meta property="og:image:type" content="image/png">
  <meta property="og:image:width" content="1280">
  <meta property="og:image:height" content="640">
  <meta property="og:image:alt" content="${esc(`Tern: ${c.home.heading} ${c.home.headingAccent}`)}">
  <meta name="twitter:card" content="summary_large_image">
  <link rel="canonical" href="${SITE}/${c.dir}${page === "index" ? "" : pageFile(page)}">
  ${alt}
  <link rel="icon" href="${up(c)}img/tern.svg" type="image/svg+xml">
  <link rel="stylesheet" href="${up(c)}assets/style.css?v=${V.css}">
  <script src="${up(c)}assets/site.js?v=${V.js}" defer></script>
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
      <a class="gh" href="${REPO}" aria-label="${esc(c.nav.github)}" title="${esc(c.nav.github)}"><svg viewBox="0 0 16 16" width="20" height="20" fill="currentColor" aria-hidden="true"><path d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0 0 16 8c0-4.42-3.58-8-8-8z"/></svg><span>GitHub</span></a>
      <a class="lang" href="${up(c)}${other.dir}${page === "index" ? "" : pageFile(page)}" hreflang="${other.lang}" lang="${other.lang}">${esc(c.nav.language)}</a>
      <a class="button small" href="${pageHref("download")}"${page === "download" ? ' aria-current="page"' : ""}>${esc(c.nav.download)}</a>
    </nav>
  </div>
</header>
<main id="main">
${body}
</main>
<dialog class="lightbox" aria-label="${esc(c.nav.zoom)}">
  <figure><img alt=""><figcaption></figcaption></figure>
  <button class="lb-close" aria-label="${esc(c.nav.close)}">×</button>
  <button class="lb-prev" aria-label="${esc(c.nav.prev)}">‹</button>
  <button class="lb-next" aria-label="${esc(c.nav.next)}">›</button>
</dialog>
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

const ICONS = {
  bolt: '<path d="M13 2 4 14h7l-1 8 9-12h-7l1-8z"/>',
  shield: '<path d="M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6l-8-3z"/><path d="m9 12 2 2 4-4"/>',
  grid: '<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
  key: '<circle cx="7.5" cy="15.5" r="4.5"/><path d="m10.7 12.3 9.3-9.3M16 7l3 3M14 9l2 2"/>',
  eyeoff: '<path d="M3 3l18 18"/><path d="M10.6 5.1A10 10 0 0 1 12 5c6 0 9.5 7 9.5 7a17 17 0 0 1-2.6 3.4M6.6 6.6C4 8.4 2.5 12 2.5 12S6 19 12 19c1.8 0 3.4-.5 4.7-1.3"/><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2"/>',
  server: '<rect x="3" y="4" width="18" height="7" rx="2"/><rect x="3" y="13" width="18" height="7" rx="2"/><path d="M7 7.5h.01M7 16.5h.01"/>',
};
const LOOKS = ["Business", "Aurora", "Glass", "Classic", "Minimal"];
const icon = (n) => `<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${ICONS[n]}</svg>`;

function home(c) {
  const h = c.home;
  return `<section class="hero">
  <div class="glow" aria-hidden="true"></div>
  <div class="wrap">
    <p class="eyebrow"><span class="dot"></span>${esc(h.eyebrow)}</p>
    <h1>${esc(h.heading)}<br><span class="grad">${esc(h.headingAccent)}</span></h1>
    <p class="lead">${esc(h.lead)}</p>
    <p class="actions"><a class="button" href="download.html">${esc(h.ctaDownload)}</a> <a class="button ghost" href="features.html">${esc(h.ctaFeatures)} →</a></p>
    <p class="muted small">${VERSION ? `v${esc(VERSION)} · ` : ""}${esc(h.version)}</p>
    <div class="stage">
      <div class="switcher" hidden data-base="${up(c)}img/${c.lang}/" data-light="${esc(h.switcher.light)}" data-dark="${esc(h.switcher.dark)}">
        <span class="switcher-label">${esc(h.switcher.label)}</span>
        <div class="seg" role="group" aria-label="${esc(h.switcher.label)}">
          ${LOOKS.map((l, i) => `<button type="button" data-look="${l.toLowerCase()}" aria-pressed="${i === 0}">${l}</button>`).join("")}
        </div>
        <button type="button" class="mode" data-mode="dark" aria-label="${esc(h.switcher.light)}"><svg class="sun" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/></svg><svg class="moon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 14.5A8 8 0 0 1 9.5 4 8 8 0 1 0 20 14.5z"/></svg></button>
      </div>
      <div class="window">
        <div class="window-bar" aria-hidden="true"><i></i><i></i><i></i></div>
        ${figure(c, "hero", "", { eager: true, cls: "hero-shot", group: "home", alt: h.heroAlt })}
      </div>
      ${h.floats.map((f, i) => `<div class="float f${i + 1}" aria-hidden="true"><span class="ic">${icon(f.icon)}</span><span><strong>${esc(f.title)}</strong><small>${esc(f.text)}</small></span></div>`).join("\n      ")}
    </div>
  </div>
</section>
<section class="stats">
  <div class="wrap stats-row">
    ${h.stats.map(([n, t]) => `<div><strong>${esc(n)}</strong><span>${esc(t)}</span></div>`).join("\n    ")}
  </div>
</section>
<section class="pillars">
  <div class="wrap grid4">
    ${h.pillars.map((p) => `<div class="pillar"><span class="ic">${icon(p.icon)}</span><h3>${esc(p.title)}</h3><p>${esc(p.text)}</p></div>`).join("\n    ")}
  </div>
</section>
<section class="bento-section">
  <div class="wrap">
    <h2 class="center">${esc(h.bento.title)}</h2>
    <p class="lead center">${esc(h.bento.lead)}</p>
    <div class="bento">
      ${h.bento.items
        .map(
          (b) => `<article class="tile ${b.size ?? ""}">
        <div class="tile-copy"><p class="kicker">${esc(b.kicker)}</p><h3>${esc(b.title)}</h3><p>${esc(b.text)}</p></div>
        ${figure(c, b.img, "", { group: "home", alt: `${b.kicker}: ${b.title}`, crop: true })}
      </article>`,
        )
        .join("\n      ")}
    </div>
    <p class="center"><a class="button ghost" href="features.html">${esc(h.ctaFeatures)} →</a></p>
  </div>
</section>
<section class="looks">
  <div class="wrap">
    <h2 class="center">${esc(h.looks.title)}</h2>
    <p class="lead center">${esc(h.looks.text)}</p>
    <div class="looks-strip">
      ${h.looks.items.map(([img, name]) => figure(c, img, name, { group: "looks" })).join("\n      ")}
    </div>
  </div>
</section>
<section class="phone">
  <div class="wrap split">
    <div class="copy">
      <p class="kicker">Android</p>
      <h2>${esc(h.android.title)}</h2>
      <p>${esc(h.android.text)}</p>
      <p><a class="more" href="download.html#android">${esc(h.android.link)} →</a></p>
    </div>
    <div class="phones">
      ${h.android.shots
        .map(
          ([img, alt]) =>
            `<a class="phone-shot" href="${up(c)}img/${c.lang}/${img}.webp" data-lightbox data-group="android" data-caption="${esc(alt)}"><img src="${up(c)}img/${c.lang}/${img}.webp" alt="${esc(alt)}" width="720" height="1600" loading="lazy" decoding="async"></a>`,
        )
        .join("\n      ")}
    </div>
  </div>
</section>
<section class="feature">
  <div class="wrap split">
    <div class="copy">
      <p class="kicker">${esc(c.nav.privacy)}</p>
      <h2>${esc(h.privacy.title)}</h2>
      <p>${esc(h.privacy.text)}</p>
      <p><a class="more" href="privacy.html">${esc(h.privacy.link)} →</a></p>
    </div>
    ${figure(c, h.privacy.img, "", { group: "home", alt: h.privacy.title })}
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
  <div class="glow" aria-hidden="true"></div>
  <div class="wrap center">
    <img src="${up(c)}img/tern.svg" alt="" width="72" height="72" class="final-mark">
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
  </div>
</section>
<div class="wrap tour">
  <nav class="toc" aria-label="${esc(f.toc)}">
    <p class="toc-title">${esc(f.toc)}</p>
    ${[...f.groups, f.compare, f.everything].map((g) => `<a href="#${g.id}">${esc(g.title)}</a>`).join("\n    ")}
  </nav>
  <div class="tour-body">
${f.groups
  .map(
    (g) => `  <section class="group" id="${g.id}">
    <h2>${esc(g.title)}</h2>
    <p class="lead">${esc(g.intro)}</p>
    ${g.points.length ? `<ul class="points">${g.points.map((p) => `<li>${esc(p)}</li>`).join("")}</ul>` : ""}
    <div class="shots">
      ${g.shots.map(([img, cap], i) => figure(c, img, cap, { group: g.id, cls: i === 0 && g.shots.length % 2 ? "lead-shot" : "" })).join("\n      ")}
    </div>
  </section>`,
  )
  .join("\n")}
${compareTable(f.compare)}
${everyFeature(f.everything)}
    <p class="muted center more-docs">${esc(f.more)} <a href="${REPO}/blob/main/docs/FEATURES.md">${esc(f.moreLink)}</a>.</p>
  </div>
</div>`;
}

/** "How Tern compares": rows of [feature, Tern, typical IMAP app, webmail];
 * "yes" / "no" cells become a mark (with a text for screen readers). */
function compareTable(t) {
  const cell = (v, first) => {
    const body =
      v === "yes"
        ? `<span class="mark yes" aria-label="${esc(t.yes)}">✓</span>`
        : v === "no"
          ? `<span class="mark no" aria-label="${esc(t.no)}">–</span>`
          : v.startsWith("no: ")
            ? `<span class="mark no" aria-hidden="true">–</span> ${esc(v.slice(4))}`
            : esc(v);
    return `<td${first ? ' class="tern"' : ""}>${body}</td>`;
  };
  return `  <section class="group" id="${t.id}">
    <h2>${esc(t.title)}</h2>
    <p class="lead">${esc(t.intro)}</p>
    <div class="compare-wrap">
      <table class="compare">
        <thead><tr><th scope="col"></th>${t.cols.map((c, i) => `<th scope="col"${i === 0 ? ' class="tern"' : ""}>${esc(c)}</th>`).join("")}</tr></thead>
        <tbody>
          ${t.rows.map(([label, ...cells]) => `<tr><th scope="row">${esc(label)}</th>${cells.map((v, i) => cell(v, i === 0)).join("")}</tr>`).join("\n          ")}
        </tbody>
      </table>
    </div>
    <p class="muted small">${esc(t.note)}</p>
  </section>`;
}

/** "Every feature": the complete list by theme, linking to docs/FEATURES.md. */
function everyFeature(e) {
  return `  <section class="group" id="${e.id}">
    <h2>${esc(e.title)}</h2>
    <p class="lead">${esc(e.intro)} <a href="${REPO}/blob/main/docs/FEATURES.md">${esc(e.linkText)}</a>.</p>
    <div class="every">
      ${e.groups.map((g) => `<div class="every-group"><h3>${esc(g.title)}</h3><ul>${g.items.map((i) => `<li>${esc(i)}</li>`).join("")}</ul></div>`).join("\n      ")}
    </div>
  </section>`;
}

function download(c) {
  const d = c.download;
  const list = (items, kinds) =>
    `<ul class="pkgs">${items
      .map(([n, t], i) => {
        const a = asset(kinds[i]);
        const get = a ? `<a class="button get" href="${esc(a.url)}" download aria-label="${esc(`${d.get} ${n} (${mb(a.size)})`)}">${esc(d.get)} <small>${mb(a.size)}</small></a>` : "";
        return `<li><div><strong>${esc(n)}</strong><span>${esc(t)}</span></div>${get}</li>`;
      })
      .join("")}</ul>`;
  return `<section class="page-head">
  <div class="wrap narrow">
    <h1>${esc(d.heading)}</h1>
    <p class="lead">${esc(d.lead)}</p>
    <p class="actions"><a class="button${RELEASE ? " ghost" : ""}" href="${REPO}/releases/latest">${esc(d.latest)}${VERSION ? ` (v${esc(VERSION)})` : ""}</a></p>
  </div>
</section>
<section>
  <div class="wrap narrow cards2">
    <div class="card"><h2>${esc(d.linux.title)}</h2>${list(d.linux.items, PACKAGES.linux)}</div>
    <div class="card"><h2>${esc(d.windows.title)}</h2>${list(d.windows.items, PACKAGES.windows)}</div>
    ${
      // Only once a release has an APK.
      asset(PACKAGES.android[0])
        ? `<div class="card wide" id="android"><h2>${esc(d.android.title)}</h2>${list(d.android.items, PACKAGES.android)}<p class="note">${d.android.note}</p></div>`
        : ""
    }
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
    ${figure(c, "set-server", "", { alt: c.stalwart.admin.title })}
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
    let target = join(dirname(file), url.split("?")[0]);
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
