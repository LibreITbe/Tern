// Tern's PDF viewer (pdf.html). Served from the tern-pdf scheme, not the app
// origin, so Tauri refuses every command from it (src-tauri/src/pdf.rs); the PDF
// comes from `/doc/<n>`, which Rust serves only to this window while it is open. pdf.js (v6) has no
// eval left and the CSP forbids it anyway; the PDF's own scripts and XFA forms
// are not run (no scripting sandbox is loaded, enableXfa off).
import * as pdfjs from "pdfjs-dist";
import workerUrl from "pdfjs-dist/build/pdf.worker.min.mjs?url";

pdfjs.GlobalWorkerOptions.workerSrc = workerUrl;

const params = new URLSearchParams(location.hash.slice(1));
const n = params.get("n") ?? "";
const dark = params.get("dark") === "1";
// No access to Tern here (no commands), so the few texts are translated in place.
const nl = params.get("lang") === "nl";
const text = {
  page: nl ? "pagina" : "page",
  pages: nl ? "pagina's" : "pages",
  failed: nl
    ? "Deze PDF kan niet getoond worden: het bestand is beschadigd of onvolledig. Bewaar het in Tern en open het met een ander programma."
    : "This PDF can't be shown: the file is damaged or incomplete. Save it from Tern and open it with another program.",
  locked: nl
    ? "Deze PDF is beveiligd met een wachtwoord. Bewaar het in Tern en open het met een ander programma."
    : "This PDF is protected with a password. Save it from Tern and open it with another program.",
};
document.documentElement.lang = nl ? "nl" : "en";
const name = params.get("name") ?? "PDF";
document.documentElement.dataset.theme = dark ? "dark" : "light";
document.title = `${name} – Tern`;
(document.getElementById("name") as HTMLElement).textContent = name;

// Same origin as this page (the tern-pdf scheme), served only to this window.
const docUrl = `/doc/${encodeURIComponent(n)}`;
const main = document.getElementById("doc") as HTMLElement;
const pagesLabel = document.getElementById("pages") as HTMLElement;

let scale = 0; // 0 = fit width
let pdf: pdfjs.PDFDocumentProxy | null = null;
const rendered = new Map<number, number>(); // page → scale it was drawn at

async function load() {
  const response = await fetch(docUrl);
  if (!response.ok) throw new Error(`could not load the PDF (${response.status})`);
  const data = new Uint8Array(await response.arrayBuffer());
  pdf = await pdfjs.getDocument({
    data,
    enableXfa: false,
    useSystemFonts: true,
    disableFontFace: false,
  }).promise;
  pagesLabel.textContent = `${pdf.numPages} ${pdf.numPages === 1 ? text.page : text.pages}`;
  await layout();
}

function fitScale(width: number): number {
  return Math.max(0.3, (main.clientWidth - 48) / width);
}

/** Placeholders for every page (sized), drawn when they scroll into view. */
async function layout() {
  if (!pdf) return;
  main.replaceChildren();
  rendered.clear();
  const first = await pdf.getPage(1);
  const base = first.getViewport({ scale: 1 });
  const s = scale || fitScale(base.width);
  for (let i = 1; i <= pdf.numPages; i++) {
    const holder = document.createElement("div");
    holder.className = "page";
    holder.dataset.page = String(i);
    holder.style.width = `${base.width * s}px`;
    holder.style.height = `${base.height * s}px`;
    main.append(holder);
    observer.observe(holder);
  }
}

const observer = new IntersectionObserver(
  (entries) => {
    for (const e of entries) if (e.isIntersecting) void draw(e.target as HTMLElement);
  },
  { root: main, rootMargin: "600px 0px" },
);

async function draw(holder: HTMLElement) {
  if (!pdf) return;
  const i = Number(holder.dataset.page);
  const page = await pdf.getPage(i);
  const s = scale || fitScale(page.getViewport({ scale: 1 }).width);
  if (rendered.get(i) === s) return;
  rendered.set(i, s);
  const ratio = window.devicePixelRatio || 1;
  const viewport = page.getViewport({ scale: s * ratio });
  const canvas = document.createElement("canvas");
  canvas.width = Math.floor(viewport.width);
  canvas.height = Math.floor(viewport.height);
  canvas.style.width = `${viewport.width / ratio}px`;
  canvas.style.height = `${viewport.height / ratio}px`;
  holder.style.width = canvas.style.width;
  holder.style.height = canvas.style.height;
  await page.render({ canvas, viewport }).promise;
  holder.replaceChildren(canvas);
}

function zoom(next: number) {
  scale = next;
  void layout();
}
document.getElementById("in")!.addEventListener("click", () => zoom(Math.min(4, (scale || currentFit()) * 1.2)));
document.getElementById("out")!.addEventListener("click", () => zoom(Math.max(0.3, (scale || currentFit()) / 1.2)));
document.getElementById("fit")!.addEventListener("click", () => zoom(0));
addEventListener("keydown", (e) => {
  if (e.key === "+" || e.key === "=") zoom(Math.min(4, (scale || currentFit()) * 1.2));
  else if (e.key === "-") zoom(Math.max(0.3, (scale || currentFit()) / 1.2));
  else if (e.key === "0") zoom(0);
});
let resizeTimer: ReturnType<typeof setTimeout> | undefined;
addEventListener("resize", () => {
  if (scale) return;
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => void layout(), 150);
});
function currentFit(): number {
  const first = main.querySelector<HTMLElement>(".page");
  return first ? first.clientWidth / 600 : 1;
}

load().catch((e) => {
  const name = e instanceof Error ? e.name : "";
  const message = document.createElement("p");
  message.textContent = name === "PasswordException" ? text.locked : text.failed;
  main.replaceChildren(message);
  main.classList.add("failed");
});

const style = document.createElement("style");
style.textContent = `
  :root { color-scheme: light; --bg: #e9ebef; --bar: #ffffff; --fg: #1f2329; --border: #d8dbe0; }
  :root[data-theme="dark"] { color-scheme: dark; --bg: #16181d; --bar: #1f2228; --fg: #e6e8ec; --border: #2c3038; }
  html, body { height: 100%; margin: 0; overflow: hidden; background: var(--bg); color: var(--fg);
    font: 14px system-ui, -apple-system, "Segoe UI", sans-serif; }
  body { display: flex; flex-direction: column; }
  #bar { display: flex; align-items: center; gap: 0.5rem; padding: 0.45rem 0.8rem; background: var(--bar);
    border-bottom: 1px solid var(--border); }
  #name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600; }
  #pages { opacity: 0.7; }
  #bar button { min-width: 2rem; height: 1.9rem; border: 1px solid var(--border); border-radius: 6px;
    background: transparent; color: var(--fg); font-size: 1rem; cursor: pointer; }
  #doc { flex: 1; overflow: auto; display: flex; flex-direction: column; align-items: center; gap: 14px; padding: 20px 24px; }
  .page { background: #fff; box-shadow: 0 1px 4px rgba(0,0,0,0.25); flex-shrink: 0; }
  .page canvas { display: block; }
  #doc.failed { justify-content: center; }
  #doc.failed p { max-width: 28rem; margin: 0; line-height: 1.5; text-align: center; opacity: 0.85; }
`;
document.head.append(style);
