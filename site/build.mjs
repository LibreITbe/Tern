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
const V = { css: stamp("style.css"), js: stamp("site.js"), chrome: stamp("chrome.css"), homeCss: stamp("home.css"), homeJs: stamp("home.js") };
const OUT = join(ROOT, "dist");
const SITE = "https://tern.libreit.be";
const REPO = "https://github.com/LibreITbe/Tern";
const LANGS = [en, nl];
const PAGES = ["index", "android", "features", "download", "stalwart", "privacy", "faq", "about"];
// Pages built from a template in site/home/ (the home page look) instead of the shared layout.
const TEMPLATED = { index: (c) => `${c.lang}.html`, android: (c) => `android.${c.lang}.html` };
// The latest published release (version, files and sizes) for the download links. Asked
// from GitHub at build time; without an answer the page links to the releases page only.
// Cargo.toml's version is only a fallback for the version shown (it may be ahead of a release).
// Android can be released on its own (tag android-v…, never marked "latest"): the APK
// link then comes from the newest published release that has one.
const APK = /^Tern_(.+)_android-arm64\.apk$/;
const versionParts = (v) => v.split("-")[0].split(".").map((n) => Number(n) || 0);
const newerVersion = (a, b) => {
  const [x, y] = [versionParts(a), versionParts(b)];
  for (let i = 0; i < Math.max(x.length, y.length); i++) if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) > (y[i] ?? 0);
  return false;
};
async function latestRelease() {
  try {
    const headers = { accept: "application/vnd.github+json", "user-agent": "tern-site-build" };
    if (process.env.GITHUB_TOKEN) headers.authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
    const get = async (path) => {
      const r = await fetch(`https://api.github.com/repos/LibreITbe/Tern/${path}`, { headers, signal: AbortSignal.timeout(10000) });
      if (!r.ok) throw new Error(`HTTP ${r.status}`);
      return r.json();
    };
    const files = (rel) => rel.assets.map((a) => ({ name: a.name, url: a.browser_download_url, size: a.size }));
    const j = await get("releases/latest");
    const assets = files(j);
    let newest = null;
    for (const rel of await get("releases?per_page=30").catch(() => [])) {
      if (rel.draft || rel.prerelease) continue;
      for (const a of files(rel)) {
        const m = APK.exec(a.name);
        if (m && (!newest || newerVersion(m[1], newest.version))) newest = { version: m[1], asset: a };
      }
    }
    if (newest) assets.splice(0, assets.length, ...assets.filter((a) => !APK.test(a.name)), newest.asset);
    return {
      version: String(j.tag_name).replace(/^v/, ""),
      assets,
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

const GITHUB_ICON = `<svg viewBox="0 0 16 16" aria-hidden="true"><path fill="currentColor" d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0 0 16 8c0-4.42-3.58-8-8-8z"/></svg>`;
// The tern mark as a symbol (the home template has its own, with the icons).
const TERN_SYMBOL = `<svg xmlns="http://www.w3.org/2000/svg" style="display:none" aria-hidden="true"><symbol id="tern" viewBox="0 0 24 24"><path fill="currentColor" d="M12 4 C12.28 4.7 12.5 5.35 12.63 6.05 C12.73 6.6 12.78 7.15 12.8 7.7 C14.2 6.5 16 5.95 17.9 6.15 C19.9 6.4 21.6 7.6 23.2 9.9 C21.3 8.95 19.3 8.75 17.4 9.05 C15.7 9.35 14.2 10.05 13.35 11.2 L13.3 12.9 L15.35 19.6 L14.55 19.75 L12 15.4 L9.45 19.75 L8.65 19.6 L10.7 12.9 L10.65 11.2 C9.8 10.05 8.3 9.35 6.6 9.05 C4.7 8.75 2.7 8.95 0.8 9.9 C2.4 7.6 4.1 6.4 6.1 6.15 C8 5.95 9.8 6.5 11.2 7.7 C11.22 7.15 11.27 6.6 11.37 6.05 C11.5 5.35 11.72 4.7 12 4 Z"/></symbol></svg>`;
const MARK = `<span class="logo"><svg viewBox="0 0 24 24" aria-hidden="true"><use href="#tern"/></svg></span>`;
const NAV_PAGES = ["features", "android", "stalwart", "privacy", "faq", "about"];
/** A templated page exists only when its template does (a language may not have it yet). */
const available = (c, p) => !TEMPLATED[p] || existsSync(join(ROOT, "home", TEMPLATED[p](c)));

/** The menu bar of every page (links fold into a menu on phones). */
function menuBar(c, page) {
  const other = LANGS.find((l) => l !== c);
  const home = page === "index";
  return `<header class="nav">
  <div class="nav-pill">
    <a class="brand" href="${home ? "#top" : pageHref("index")}" aria-label="Tern">${MARK}<span>Tern</span></a>
    <input type="checkbox" id="menu" class="menu-toggle" aria-label="${esc(c.nav.menu)}">
    <label for="menu" class="menu-button" aria-hidden="true"><span></span></label>
    <nav aria-label="${esc(c.nav.menu)}">
      ${NAV_PAGES.filter((p) => available(c, p)).map((p) => `<a href="${pageHref(p)}"${p === page ? ' aria-current="page"' : ""}>${esc(c.nav[p])}</a>`).join("\n      ")}
    </nav>
    <a class="lang" href="${up(c)}${other.dir}${home || page === "404" || !available(other, page) ? "" : pageFile(page)}" hreflang="${other.lang}" lang="${other.lang}">${esc(c.nav.language)}</a>
    <a class="gh" href="${REPO}" aria-label="${esc(c.nav.github)}" title="${esc(c.nav.github)}">${GITHUB_ICON}</a>
    <a class="btn btn-sm" href="${home ? "#download" : pageHref("download")}"${page === "download" ? ' aria-current="page"' : ""}>${esc(c.nav.download)}</a>
  </div>
</header>`;
}

/** The footer of every page. */
function footer(c, page) {
  const other = LANGS.find((l) => l !== c);
  const links = [
    ...["features", "android", "download", "stalwart", "privacy", "faq", "about"].filter((p) => available(c, p)).map((p) => [pageHref(p), c.nav[p]]),
    [REPO, c.footer.source],
    [`${REPO}/releases`, c.footer.releases],
    [`${REPO}/issues`, c.footer.issues],
  ];
  return `<footer class="foot">
  <div class="foot-inner">
    <a class="brand" href="${page === "index" ? "#top" : pageHref("index")}">${MARK}<span>Tern</span></a>
    <ul class="foot-links">
      ${links.map(([href, label]) => `<li><a href="${href}">${esc(label)}</a></li>`).join("\n      ")}
      <li><a href="${up(c)}${other.dir}${page === "index" || page === "404" || !available(other, page) ? "" : pageFile(page)}" hreflang="${other.lang}" lang="${other.lang}">${esc(c.nav.language)}</a></li>
    </ul>
    <p class="foot-note">${esc(c.footer.tagline)} ${esc(c.footer.made)} ${esc(c.footer.shots)}</p>
  </div>
</footer>`;
}

function head(c, page, title, extra) {
  const alt = LANGS.map((l) => `<link rel="alternate" hreflang="${l.lang}" href="${SITE}/${l.dir}${page === "index" ? "" : pageFile(page)}">`).join("\n  ");
  return `<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>${esc(title)}</title>
  <meta name="description" content="${esc(c.meta.description)}">
  <meta name="author" content="LibreIT">
  <meta property="article:author" content="LibreIT">
  <meta name="color-scheme" content="dark">
  <meta name="theme-color" content="#06070d">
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
  <link rel="preload" href="${up(c)}assets/fonts/InterVariable.woff2" as="font" type="font/woff2" crossorigin>
  ${extra}
</head>`;
}

/** Every page but the home page: the old page bodies in the shared chrome. */
function layout(c, page, title, body) {
  return `<!doctype html>
<html lang="${c.lang}">
${head(c, page, title, `<link rel="stylesheet" href="${up(c)}assets/style.css?v=${V.css}">
  <link rel="stylesheet" href="${up(c)}assets/chrome.css?v=${V.chrome}">
  <script src="${up(c)}assets/site.js?v=${V.js}" defer></script>`)}
<body class="page-${page}">
${TERN_SYMBOL}
<div class="page-bg" aria-hidden="true"><i></i><i></i><i></i></div>
<a class="skip" href="#main">${esc(c.nav.skip)}</a>
${menuBar(c, page)}
<main id="main">
${body}
</main>
<dialog class="lightbox" aria-label="${esc(c.nav.zoom)}">
  <figure><img alt=""><figcaption></figcaption></figure>
  <button class="lb-close" aria-label="${esc(c.nav.close)}">×</button>
  <button class="lb-prev" aria-label="${esc(c.nav.prev)}">‹</button>
  <button class="lb-next" aria-label="${esc(c.nav.next)}">›</button>
</dialog>
${footer(c, page)}
</body>
</html>
`;
}

/** The icons of the home template (its first <svg>), shared with the other templated pages. */
const SYMBOLS = readFileSync(join(ROOT, "home", "en.html"), "utf8").match(/<svg xmlns[\s\S]*?<\/svg>/)[0];

/** A page in the home page's look: site/home/<template>, with the release files and the tour inlined. */
function templatePage(c, page) {
  const tpl = readFileSync(join(ROOT, "home", TEMPLATED[page](c)), "utf8").replace(/^<!--[\s\S]*?-->\n/, "");
  const groups = c.features.groups.map((g) => ({ id: g.id, title: g.title, intro: g.intro, shots: g.shots.filter(([n]) => shotPath(c, n)) }));
  const shots = groups.reduce((n, g) => n + g.shots.length, 0);
  const data = { version: VERSION, assets: RELEASE?.assets ?? [] };
  const json = (v) => JSON.stringify(v).replace(/</g, "\\u003c");
  const body = tpl
    .replace("{{symbols}}", SYMBOLS)
    .replace("{{nav}}", menuBar(c, page))
    .replace("{{footer}}", footer(c, page))
    .replaceAll("{{img}}", `${up(c)}img/${c.lang}/`)
    .replaceAll("{{version}}", esc(VERSION))
    .replaceAll("{{shots}}", String(shots));
  const left = body.match(/\{\{\w+\}\}/);
  if (left) throw new Error(`home/${TEMPLATED[page](c)}: ${left[0]} not filled`);
  return `<!doctype html>
<html lang="${c.lang}" data-img="${up(c)}img/${c.lang}/">
${head(c, page, TITLE(c, page), `<link rel="stylesheet" href="${up(c)}assets/home.css?v=${V.homeCss}">
  <link rel="stylesheet" href="${up(c)}assets/chrome.css?v=${V.chrome}">
  <script>document.documentElement.classList.add("js");window.TERN_RELEASE=${json(data)};window.TERN_GALLERY=${json(groups)};</script>
  <script src="${up(c)}assets/home.js?v=${V.homeJs}" defer></script>`)}
<body class="page-${page}">
<a class="skip" href="#top">${esc(c.nav.skip)}</a>
${body}
</body>
</html>
`;
}


/** The features page's order: the essentials in the order of use, then the rest A–Z by
 * their title in the page's language; "Insight and settings" closes the tour. */
const ESSENTIALS = ["mail", "writing", "calendar", "contacts", "organise", "privacy", "teams", "looks"];
const CLOSING = ["settings"];
function featureOrder(c) {
  const all = c.features.groups;
  const byId = new Map(all.map((g) => [g.id, g]));
  const pick = (ids) => ids.map((id) => byId.get(id) ?? fail(id));
  const fail = (id) => {
    throw new Error(`features: no group "${id}"`);
  };
  const more = all
    .filter((g) => !ESSENTIALS.includes(g.id) && !CLOSING.includes(g.id))
    .sort((a, b) => a.title.localeCompare(b.title, c.lang));
  return { essentials: pick(ESSENTIALS), more, closing: pick(CLOSING) };
}

function features(c) {
  const f = c.features;
  const order = featureOrder(c);
  const link = (g) => `<a href="#${g.id}">${esc(g.title)}</a>`;
  const groups = [...order.essentials, ...order.more, ...order.closing];
  return `<section class="page-head">
  <div class="wrap">
    <h1>${esc(f.heading)}</h1>
    <p class="lead">${esc(f.lead)}</p>
  </div>
</section>
<div class="wrap tour">
  <nav class="toc" aria-label="${esc(f.toc)}">
    <p class="toc-title">${esc(f.toc)}</p>
    <p class="toc-group">${esc(f.tocEssentials)}</p>
    ${order.essentials.map(link).join("\n    ")}
    <p class="toc-group">${esc(f.tocMore)}</p>
    ${order.more.map(link).join("\n    ")}
    <p class="toc-group">${esc(f.tocEnd)}</p>
    ${[...order.closing, f.compare, f.everything].map(link).join("\n    ")}
  </nav>
  <div class="tour-body">
${groups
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
    <div class="card" data-os="linux"><h2>${esc(d.linux.title)}</h2>${list(d.linux.items, PACKAGES.linux)}</div>
    <div class="card" data-os="windows"><h2>${esc(d.windows.title)}</h2>${list(d.windows.items, PACKAGES.windows)}</div>
    ${
      // Only once a release has an APK.
      asset(PACKAGES.android[0])
        ? `<div class="card wide" id="android" data-os="android"><h2>${esc(d.android.title)}</h2>${list(d.android.items, PACKAGES.android)}<p class="note">${d.android.note}</p></div>`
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

const RENDER = { features, download, stalwart, privacy, faq, about };
const TITLE = (c, p) => (p === "index" ? c.home.title : c[p].title);

rmSync(OUT, { recursive: true, force: true });
mkdirSync(OUT, { recursive: true });
for (const c of LANGS) {
  mkdirSync(join(OUT, c.dir), { recursive: true });
  for (const p of PAGES) {
    if (!available(c, p)) {
      warnings.push(`${c.lang}: no home/${TEMPLATED[p](c)}, page left out`);
      continue;
    }
    writeFileSync(join(OUT, c.dir, pageFile(p)), TEMPLATED[p] ? templatePage(c, p) : layout(c, p, TITLE(c, p), RENDER[p](c)));
  }
}
cpSync(join(ROOT, "img"), join(OUT, "img"), { recursive: true });
cpSync(join(ROOT, "assets"), join(OUT, "assets"), { recursive: true });
// The home page's close-ups and the like are in img/<lang>/; site/home/ holds templates only.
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
