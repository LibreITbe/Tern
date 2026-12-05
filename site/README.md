# Tern website

The site at <https://tern.libreit.be>: plain HTML and CSS, built by a small Node script
without dependencies. English is at the root, Dutch under `/nl/`.

- `content/en.mjs`, `content/nl.mjs`: all text, same shape in both languages.
- `build.mjs`: renders the pages into `dist/` (git-ignored), copies `img/` and `assets/`,
  writes `CNAME`, and fails on a broken local link. A screenshot missing in one language is
  left out with a warning.
- `content/<lang>-tour.mjs`: the home page and the feature tour (screenshot names + captions).
- `img/en`, `img/nl`: screenshots as WebP (1720×1060, quality 80), with 960 px thumbnails in
  `img/<lang>/t/` (same names). Pages show the thumbnail; `assets/site.js` opens the full picture
  in a lightbox (arrows browse the section, Esc closes; without JavaScript it's a plain link).
  Home page tiles use close-up crops from `img/<lang>/c/` (cut from the full image with
  ImageMagick `-crop`, ≤ 960 px wide); the lightbox still opens the whole screenshot.
- Home page: `home/en.html` and `home/nl.html` are the body of the page (keep them in step);
  `build.mjs` adds the head, the menu bar and footer every page shares, the latest release's
  files (`window.TERN_RELEASE`, direct download links) and the tour (`window.TERN_GALLERY`, from
  `content/<lang>-tour.mjs`). Styles `assets/home.css`, script `assets/home.js` (texts in both
  languages via `T(en, nl)`; screenshots from `data-img` on `<html>`). Close-ups are cut from the
  full screenshots into `img/<lang>/close/` (same crop per language; see the git log for the
  geometry). The "New in" badge names its release by hand. Birds, take-off and every other
  motion stop with `prefers-reduced-motion`; without JavaScript all content is still there.
  A local build accepts `?to=<section id>` to start there (for screenshots).
- The Android page (`android.html`): `home/android.<lang>.html`, built like the home page
  (`TEMPLATED` in `build.mjs`; `{{symbols}}` = the home template's icons), same `home.css`/`home.js`
  (home-only code in `home.js` runs only on `body.page-index`). Phones are drawn in CSS (`.device`);
  screenshots `img/<lang>/phone-*.webp` (720×1600, from the emulator in dark mode with a clean status
  bar: `adb shell cmd uimode night yes` and SystemUI demo mode). A templated page missing in one
  language is left out of that language's menu.
- Birds: `data-flight` draws a route with a tern; `data-flock="n"` adds n more, a moment apart;
  `data-flight-tall` gives a non-hero section the hero's tall route.
- Font: Inter (variable, `assets/fonts/InterVariable.woff2`, SIL OFL in `Inter-LICENSE.txt`),
  served from the site itself and preloaded; no font service.
- Menu bar, buttons and footer: `assets/chrome.css` (all pages); the other pages keep
  `assets/style.css` and `assets/site.js` (lightbox, "on this page").
- Share card for LinkedIn, Mastodon, Slack… (`og:image`, also the GitHub social preview):
  `img/share-<lang>.png`, 1280×640, rendered from `share/card.html` (see the comment there).
  Re-render it when the hero screenshot changes. `share/` is not published.
- `style.css` and `site.js` are linked with a content hash (`?v=`), so a changed file is fetched
  at once.
  They show demo data from `scripts/demo.sh` (with `tests/seed_showcase.py`) in the dark
  Business look with the side panel on.

```sh
node site/build.mjs
cd site/dist && python3 -m http.server 8000
```

`.github/workflows/site.yml` publishes `dist/` to GitHub Pages on changes to `site/`, on every
published release (the version shown comes from `Cargo.toml`) and by hand. The domain needs a
DNS `CNAME` record `tern.libreit.be → libreitbe.github.io` and "Custom domain" set in the
repository's Pages settings.
