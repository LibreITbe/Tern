# Tern website

The site at <https://tern.libreit.be>: plain HTML and CSS, built by a small Node script
without dependencies. English is at the root, Dutch under `/nl/`.

- `content/en.mjs`, `content/nl.mjs`: all text, same shape in both languages.
- `build.mjs`: renders the pages into `dist/` (git-ignored), copies `img/` and `assets/`,
  writes `CNAME`, and fails on a broken local link. A screenshot missing in one language is
  left out with a warning.
- `img/en`, `img/nl`: screenshots as WebP (1600×1000, quality 82). They show demo data from
  `scripts/demo.sh` (with `tests/seed_showcase.py`) in the dark Business look.

```sh
node site/build.mjs
cd site/dist && python3 -m http.server 8000
```

`.github/workflows/site.yml` publishes `dist/` to GitHub Pages on changes to `site/`, on every
published release (the version shown comes from `Cargo.toml`) and by hand. The domain needs a
DNS `CNAME` record `tern.libreit.be → libreitbe.github.io` and "Custom domain" set in the
repository's Pages settings.
