// Tern's PDF viewer (pdf.html). Served from the tern-pdf scheme, not the app
// origin, so Tauri refuses every command from it (src-tauri/src/pdf.rs); the PDF
// comes from `/doc/<n>`, which Rust serves only to this window while it is open. pdf.js (v6) has no
// eval left and the CSP forbids it anyway; the PDF's own scripts and XFA forms
// are not run (no scripting sandbox is loaded, enableXfa off).
//
// Fill in and sign: form fields are pdf.js's own (AnnotationLayer, values in the
// document's annotationStorage); typed text and a drawn signature are ours,
// shown as an overlay and stored as new FreeText / Ink annotations
// (`pdfjs_internal_editor_*` entries, the format pdf.js's editors use), so
// `saveDocument()` writes them all into the PDF as standard annotations. The
// result goes back with `POST /save/<n>?action=save|reply` (Rust: save dialog,
// or a reply to the message with the signed copy attached).
import * as pdfjs from "pdfjs-dist";
import "pdfjs-dist/web/pdf_viewer.css";
import workerUrl from "pdfjs-dist/build/pdf.worker.min.mjs?url";

pdfjs.GlobalWorkerOptions.workerSrc = workerUrl;

const params = new URLSearchParams(location.hash.slice(1));
const n = params.get("n") ?? "";
const dark = params.get("dark") === "1";
const canEdit = params.get("edit") === "1";
const canReply = canEdit && params.get("reply") === "1";
// No access to Tern here (no commands), so the texts are translated in place.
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
  textTool: nl ? "Tekst" : "Text",
  dateTool: nl ? "Datum" : "Date",
  dateHint: nl ? "Klik op de pagina waar de datum van vandaag moet komen." : "Click on the page where today's date should go.",
  lock: nl ? "Vergrendelen" : "Lock",
  lockTitle: nl
    ? "Velden, tekst en handtekening worden deel van de pagina: de kopie kan niet meer aangepast worden."
    : "Fields, text and signature become part of the page: the copy can't be changed any more.",
  notLocked: nl
    ? "Deze pdf kon niet vergrendeld worden: de kopie is nog aanpasbaar."
    : "This PDF couldn't be locked: the copy can still be edited.",
  textHint: nl ? "Klik op de pagina waar de tekst moet komen." : "Click on the page where the text should go.",
  signTool: nl ? "Ondertekenen" : "Sign",
  signHint: nl ? "Klik op de pagina waar je handtekening moet komen. Sleep om te verplaatsen." : "Click on the page where your signature should go. Drag to move it.",
  save: nl ? "Kopie bewaren…" : "Save copy…",
  reply: nl ? "Ondertekend antwoorden" : "Reply with signed copy",
  saved: nl ? "Bewaard." : "Saved.",
  replied: nl ? "Je antwoord met de ondertekende kopie staat klaar in Tern." : "Your reply with the signed copy is ready in Tern.",
  failedSave: nl ? "Bewaren lukte niet." : "Couldn't save.",
  working: nl ? "Bezig…" : "Working…",
  padTitle: nl ? "Teken je handtekening" : "Draw your signature",
  padKeep: nl ? "Onthouden op dit apparaat" : "Remember on this device",
  padClear: nl ? "Wissen" : "Clear",
  padCancel: nl ? "Annuleren" : "Cancel",
  padUse: nl ? "Gebruiken" : "Use",
  newSignature: nl ? "Nieuwe handtekening tekenen" : "Draw a new signature",
  remove: nl ? "Verwijderen" : "Remove",
  fillMe: nl ? "Mijn gegevens" : "My details",
  fillMeTitle: nl ? "Vul je naam, e-mail, bedrijf en de datum in de passende lege velden in" : "Fill your name, email, company and the date into the matching empty fields",
  filled: nl ? "{n} velden ingevuld. Kijk ze even na." : "{n} fields filled in. Please check them.",
  filledOne: nl ? "1 veld ingevuld. Kijk het even na." : "1 field filled in. Please check it.",
  filledNone: nl ? "Geen lege velden gevonden om in te vullen." : "No empty fields found to fill in.",
  move: nl ? "Slepen om te verplaatsen" : "Drag to move",
  resize: nl ? "Slepen om groter of kleiner te maken" : "Drag to make it bigger or smaller",
  padDraw: nl ? "Tekenen" : "Draw",
  padType: nl ? "Naam typen" : "Type your name",
  padName: nl ? "Je naam" : "Your name",
  latin: nl
    ? "Let op: tekens buiten het Latijnse alfabet kunnen niet in getypte tekst."
    : "Note: characters outside the Latin alphabet can't be used in typed text.",
};
document.documentElement.lang = nl ? "nl" : "en";
const name = params.get("name") ?? "PDF";
document.documentElement.dataset.theme = dark ? "dark" : "light";
document.title = `${name} – Tern`;
const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
$("name").textContent = name;

// Same origin as this page (the tern-pdf scheme), served only to this window.
const docUrl = `/doc/${encodeURIComponent(n)}`;
const main = $("doc");
const pagesLabel = $("pages");
const statusLine = $("status");

let scale = 0; // 0 = fit width
let pdf: pdfjs.PDFDocumentProxy | null = null;
const rendered = new Map<number, number>(); // page → scale it was drawn at
const viewports = new Map<number, pdfjs.PageViewport>(); // page (1-based) → CSS-pixel viewport

// --- what the user added ---------------------------------------------------------
type Stroke = number[]; // x0, y0, x1, y1… in 0..1 of the signature's box (y down)
type Added =
  | { id: number; kind: "text"; page: number; x: number; y: number; text: string; size: number }
  | { id: number; kind: "sign"; page: number; x: number; y: number; w: number; h: number; sig: Signature };
const added: Added[] = [];
let nextId = 1;
let tool: "none" | "text" | "date" | "sign" = "none";
const SIGN_COLOR = [16, 38, 110];
const storageKey = (a: Added) => `pdfjs_internal_editor_tern${a.id}`;

/** Write one added item into the document's annotation storage (what saveDocument saves). */
function store(a: Added) {
  if (!pdf) return;
  const storage = pdf.annotationStorage;
  if (a.kind === "text") {
    if (!a.text.trim()) return storage.remove(storageKey(a));
    const el = main.querySelector<HTMLElement>(`[data-added="${a.id}"] .edit`);
    const vp = viewports.get(a.page);
    const s = vp ? vp.scale : 1;
    const w = el ? el.offsetWidth / s : a.text.length * a.size * 0.6;
    const h = el ? el.offsetHeight / s : a.size * 1.35;
    storage.setValue(storageKey(a), {
      annotationType: pdfjs.AnnotationEditorType.FREETEXT,
      color: [0, 0, 0],
      fontSize: a.size,
      value: a.text,
      pageIndex: a.page - 1,
      rect: [a.x, a.y - h, a.x + w, a.y],
      rotation: 0,
      structTreeParentId: null,
    });
  } else if (a.sig.kind === "typed") {
    // A typed signature is an image (a stamp annotation); a fresh bitmap each
    // time, because saving hands the bitmap to the worker.
    void createImageBitmap(typedCanvas(a.sig, 1200)).then((bitmap) => {
      if (!added.includes(a)) return;
      storage.setValue(storageKey(a), {
        annotationType: pdfjs.AnnotationEditorType.STAMP,
        bitmapId: `tern_signature_${a.id}_${Date.now()}`,
        bitmap,
        isSvg: false,
        pageIndex: a.page - 1,
        rect: [a.x, a.y - a.h, a.x + a.w, a.y],
        rotation: 0,
        structTreeParentId: null,
      });
    });
  } else {
    const strokes = a.sig.strokes;
    const line = (st: Stroke) => {
      const out: number[] = [];
      const points: number[] = [];
      for (let i = 0; i + 1 < st.length; i += 2) {
        const X = a.x + st[i] * a.w;
        const Y = a.y - st[i + 1] * a.h;
        out.push(NaN, NaN, NaN, NaN, X, Y);
        points.push(X, Y);
      }
      return { out, points };
    };
    const lines = strokes.map(line);
    storage.setValue(storageKey(a), {
      annotationType: pdfjs.AnnotationEditorType.INK,
      color: SIGN_COLOR,
      thickness: 1.6,
      opacity: 1,
      paths: { lines: lines.map((l) => l.out), points: lines.map((l) => l.points) },
      pageIndex: a.page - 1,
      rect: [a.x, a.y - a.h, a.x + a.w, a.y],
      rotation: 0,
      structTreeParentId: null,
    });
  }
}

function forget(a: Added, remember = true) {
  if (remember) snapshot();
  added.splice(added.indexOf(a), 1);
  pdf?.annotationStorage.remove(storageKey(a));
  main.querySelector(`[data-added="${a.id}"]`)?.remove();
}

// --- undo (Ctrl+Z): the added items as they were before each change ---------
const history: string[] = [];
function snapshot() {
  // Empty text items are left out (a new text field undoes to nothing).
  history.push(JSON.stringify(added.filter((a) => a.kind !== "text" || a.text.trim())));
  if (history.length > 100) history.shift();
}
function undo() {
  const last = history.pop();
  if (last === undefined) return;
  for (const a of [...added]) forget(a, false);
  for (const a of JSON.parse(last) as Added[]) {
    added.push(a);
    place(a);
    store(a);
  }
}

function removeButton(a: Added): HTMLButtonElement {
  const x = document.createElement("button");
  x.className = "remove";
  x.textContent = "×";
  x.title = text.remove;
  x.setAttribute("aria-label", text.remove);
  x.addEventListener("pointerdown", (e) => e.stopPropagation());
  x.addEventListener("click", (e) => {
    e.stopPropagation();
    forget(a);
  });
  return x;
}

/** Show an added item on its page's overlay (after drawing or zooming). */
function place(a: Added) {
  const vp = viewports.get(a.page);
  const overlay = main.querySelector<HTMLElement>(`.page[data-page="${a.page}"] .overlay`);
  if (!vp || !overlay) return;
  let el = overlay.querySelector<HTMLElement>(`[data-added="${a.id}"]`);
  const [left, top] = vp.convertToViewportPoint(a.x, a.y);
  if (a.kind === "text") {
    if (!el) {
      el = document.createElement("div");
      el.className = "added text";
      el.dataset.added = String(a.id);
      const edit = document.createElement("span");
      edit.className = "edit";
      edit.contentEditable = "plaintext-only";
      edit.spellcheck = false;
      edit.textContent = a.text;
      let before = a.text;
      edit.addEventListener("focus", () => (before = a.text));
      edit.addEventListener("input", () => {
        a.text = edit.innerText.replace(/\n$/, "");
        if (/[^\u0000-\u024f\s€‘’“”–—…•]/.test(a.text)) flash(text.latin);
      });
      edit.addEventListener("blur", () => {
        if (a.text !== before) {
          // Undo goes back to the text as it was before this edit.
          const now = a.text;
          a.text = before;
          snapshot();
          a.text = now;
        }
        if (!a.text.trim()) forget(a, false);
        else store(a);
      });
      edit.addEventListener("keydown", (e) => {
        if (e.key === "Escape") edit.blur();
        e.stopPropagation();
      });
      // A grip to move it (the text itself is for typing).
      const grip = document.createElement("span");
      grip.className = "grip";
      grip.textContent = "⠿";
      grip.title = text.move;
      el.append(grip, edit, removeButton(a));
      draggable(el, grip, a, "move");
      overlay.append(el);
    }
    el.style.left = `${left}px`;
    el.style.top = `${top}px`;
    el.style.fontSize = `${a.size * vp.scale}px`;
  } else {
    if (!el) {
      el = document.createElement("div");
      el.className = "added sign";
      el.dataset.added = String(a.id);
      el.tabIndex = 0;
      el.title = text.signHint;
      let picture: Element;
      if (a.sig.kind === "typed") {
        const img = document.createElement("img");
        img.src = typedCanvas(a.sig, 600).toDataURL("image/png");
        img.alt = a.sig.name;
        img.draggable = false;
        picture = img;
      } else {
        const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
        svg.setAttribute("viewBox", "0 0 1000 1000");
        svg.setAttribute("preserveAspectRatio", "none");
        for (const st of a.sig.strokes) {
          const path = document.createElementNS("http://www.w3.org/2000/svg", "polyline");
          const pts: string[] = [];
          for (let i = 0; i + 1 < st.length; i += 2) pts.push(`${st[i] * 1000},${st[i + 1] * 1000}`);
          path.setAttribute("points", pts.join(" "));
          svg.append(path);
        }
        picture = svg;
      }
      const handle = document.createElement("span");
      handle.className = "resize";
      handle.title = text.resize;
      el.append(picture, removeButton(a), handle);
      draggable(el, el, a, "move");
      draggable(el, handle, a, "resize");
      el.addEventListener("keydown", (e) => {
        if (e.key === "Delete" || e.key === "Backspace") forget(a);
      });
      overlay.append(el);
    }
    el.style.left = `${left}px`;
    el.style.top = `${top}px`;
    el.style.width = `${a.w * vp.scale}px`;
    el.style.height = `${a.h * vp.scale}px`;
    // The same line width as saved (1.6 pt), growing with the signature.
    el.style.setProperty("--sw", `${1.6 * vp.scale * Math.max(0.6, a.w / 150)}px`);
  }
}

/** Drag `handle` to move the item, or (signatures) to resize it keeping its shape. */
function draggable(el: HTMLElement, handle: HTMLElement, a: Added, mode: "move" | "resize") {
  handle.addEventListener("pointerdown", (e) => {
    if ((e.target as HTMLElement).closest(".remove")) return;
    if (mode === "move" && handle === el && (e.target as HTMLElement).closest(".resize")) return;
    e.preventDefault();
    e.stopPropagation();
    handle.setPointerCapture(e.pointerId);
    const vp = viewports.get(a.page)!;
    const start = { x: e.clientX, y: e.clientY, ax: a.x, ay: a.y, w: a.kind === "sign" ? a.w : 0, h: a.kind === "sign" ? a.h : 0 };
    let moved = false;
    const move = (m: PointerEvent) => {
      if (!moved) {
        snapshot();
        moved = true;
      }
      const dx = (m.clientX - start.x) / vp.scale;
      const dy = (m.clientY - start.y) / vp.scale;
      if (mode === "resize" && a.kind === "sign") {
        // The top-left corner stays; the shape is kept.
        const w = Math.max(30, start.w + dx);
        a.w = w;
        a.h = w * (start.h / start.w);
      } else {
        a.x = start.ax + dx;
        a.y = start.ay - dy;
      }
      place(a);
    };
    const up = () => {
      handle.removeEventListener("pointermove", move);
      handle.removeEventListener("pointerup", up);
      if (moved) store(a);
    };
    handle.addEventListener("pointermove", move);
    handle.addEventListener("pointerup", up);
  });
}

/** A click on a page in the Text or Sign tool. */
function onPageClick(e: MouseEvent, pageNo: number) {
  if (tool === "none" || (e.target as HTMLElement).closest(".added")) return;
  const vp = viewports.get(pageNo);
  if (!vp) return;
  const box = (e.currentTarget as HTMLElement).getBoundingClientRect();
  const [px, py] = vp.convertToPdfPoint(e.clientX - box.left, e.clientY - box.top);
  if (tool === "text" || tool === "date") {
    // Today's date as it's usually written ("1/12/2026", "01/12/2026"); still editable.
    const today = tool === "date" ? new Date().toLocaleDateString(nl ? "nl-BE" : "en-GB") : "";
    const a: Added = { id: nextId++, kind: "text", page: pageNo, x: px, y: py + 6, text: today, size: 11 };
    if (tool === "date") snapshot();
    added.push(a);
    place(a);
    if (tool === "date") store(a);
    else main.querySelector<HTMLElement>(`[data-added="${a.id}"] .edit`)?.focus();
    // One item per click of the tool: clicking elsewhere afterwards just deselects.
    setTool("none");
  } else if (signature) {
    const w = signature.kind === "typed" ? 170 : 150;
    const h = w * signature.ratio;
    const a: Added = { id: nextId++, kind: "sign", page: pageNo, x: px - w / 2, y: py + h / 2, w, h, sig: signature };
    snapshot();
    added.push(a);
    place(a);
    store(a);
    setTool("none");
  }
}

// --- tools -----------------------------------------------------------------------
const textButton = $<HTMLButtonElement>("tool-text");
const dateButton = $<HTMLButtonElement>("tool-date");
dateButton.textContent = `📅  ${text.dateTool}`;
dateButton.title = text.dateHint;
dateButton.addEventListener("click", () => setTool(tool === "date" ? "none" : "date"));
// Lock the copy (flatten it): remembered on this device, on by default.
const lockBox = $<HTMLInputElement>("lock");
lockBox.checked = localStorage.getItem("tern.pdfLock") !== "0";
lockBox.addEventListener("change", () => localStorage.setItem("tern.pdfLock", lockBox.checked ? "1" : "0"));
$("lock-text").textContent = text.lock;
$("lock-label").title = text.lockTitle;
const signButton = $<HTMLButtonElement>("tool-sign");
textButton.textContent = `T  ${text.textTool}`;
signButton.textContent = `✍  ${text.signTool}`;
$("save").textContent = text.save;
const replyButton = $<HTMLButtonElement>("reply");
replyButton.textContent = text.reply;
replyButton.hidden = !canReply;
if (!canEdit) for (const id of ["tool-text", "tool-date", "tool-sign", "lock-label", "save"]) $(id).hidden = true;

function setTool(next: typeof tool) {
  tool = next;
  showNewSign();
  textButton.setAttribute("aria-pressed", String(tool === "text"));
  dateButton.setAttribute("aria-pressed", String(tool === "date"));
  signButton.setAttribute("aria-pressed", String(tool === "sign"));
  document.documentElement.dataset.tool = tool;
  if (tool === "text") flash(text.textHint, 4000);
  else if (tool === "date") flash(text.dateHint, 4000);
  else if (tool === "sign") flash(text.signHint, 4000);
}
textButton.addEventListener("click", () => setTool(tool === "text" ? "none" : "text"));
signButton.addEventListener("click", () => {
  if (tool === "sign") return setTool("none");
  if (signature) setTool("sign");
  else openPad();
});
signButton.addEventListener("contextmenu", (e) => {
  e.preventDefault();
  openPad();
});
// With a remembered signature, Sign places it; this makes a new one.
const newSignButton = $<HTMLButtonElement>("sign-new");
newSignButton.textContent = "✎";
newSignButton.title = text.newSignature;
newSignButton.setAttribute("aria-label", text.newSignature);
newSignButton.addEventListener("click", () => openPad());
const showNewSign = () => (newSignButton.hidden = !signature);

let flashTimer: ReturnType<typeof setTimeout> | undefined;
function flash(message: string, ms = 3000) {
  statusLine.textContent = message;
  statusLine.hidden = false;
  clearTimeout(flashTimer);
  flashTimer = setTimeout(() => (statusLine.hidden = true), ms);
}

// --- the signature pad --------------------------------------------------------------
type Signature = { kind: "ink"; strokes: Stroke[]; ratio: number } | { kind: "typed"; name: string; font: string; ratio: number };
const KEY = "tern.signature";
let signature: Signature | null = (() => {
  try {
    const s = JSON.parse(localStorage.getItem(KEY) ?? "null");
    if (!s) return null;
    return (s.kind ? s : { ...s, kind: "ink" }) as Signature;
  } catch {
    return null;
  }
})();

// Typed signatures: the name in a handwriting font installed on this computer
// (checked by measuring: an absent font falls back to the generic one).
const SCRIPT_FONTS = [
  "Segoe Script", "Lucida Handwriting", "Brush Script MT", "Mistral", "Freestyle Script", "Bradley Hand",
  "Snell Roundhand", "Apple Chancery", "Z003", "URW Chancery L", "Dancing Script", "Great Vibes", "Caveat",
  "Sacramento", "Allura", "Satisfy", "Kaushan Script", "Pacifico",
];
function installed(font: string): boolean {
  const c = document.createElement("canvas").getContext("2d")!;
  const sample = "Signature Wwmlli 12";
  return ["monospace", "serif"].some((fallback) => {
    c.font = `40px ${fallback}`;
    const base = c.measureText(sample).width;
    c.font = `40px "${font}", ${fallback}`;
    return c.measureText(sample).width !== base;
  });
}
const scriptFonts = (() => {
  const found = SCRIPT_FONTS.filter(installed).slice(0, 4);
  return found.length ? found : ["cursive"];
})();
const fontCss = (font: string) => (font === "cursive" ? "cursive" : `"${font}", cursive`);

/** The typed signature drawn on a canvas `width` px wide (transparent, cropped). */
function typedCanvas(sig: { name: string; font: string }, width: number): HTMLCanvasElement {
  const probe = document.createElement("canvas").getContext("2d")!;
  const size = 100;
  probe.font = `${size}px ${fontCss(sig.font)}`;
  const m = probe.measureText(sig.name);
  const textW = Math.max(1, m.width);
  const ascent = m.actualBoundingBoxAscent || size * 0.8;
  const descent = m.actualBoundingBoxDescent || size * 0.25;
  const pad = size * 0.08;
  const k = width / (textW + 2 * pad);
  const c = document.createElement("canvas");
  c.width = Math.ceil(width);
  c.height = Math.ceil((ascent + descent + 2 * pad) * k);
  const ctx = c.getContext("2d")!;
  ctx.scale(k, k);
  ctx.font = `${size}px ${fontCss(sig.font)}`;
  ctx.fillStyle = `rgb(${SIGN_COLOR.join(",")})`;
  ctx.fillText(sig.name, pad, pad + ascent);
  return c;
}
const pad = $("pad");
const canvas = $<HTMLCanvasElement>("pad-canvas");
const ctx = canvas.getContext("2d")!;
$("pad-title").textContent = signature ? text.newSignature : text.padTitle;
$("pad-keep-label").textContent = text.padKeep;
$("pad-clear").textContent = text.padClear;
$("pad-cancel").textContent = text.padCancel;
$("pad-use").textContent = text.padUse;
let drawn: { x: number; y: number }[][] = [];
$("pad-tab-draw").textContent = text.padDraw;
$("pad-tab-type").textContent = text.padType;
const nameInput = $<HTMLInputElement>("pad-name");
nameInput.placeholder = text.padName;
nameInput.setAttribute("aria-label", text.padName);
const styles = $("pad-styles");
let padMode: "draw" | "type" = "draw";
let chosenFont = scriptFonts[0];

function setPadMode(mode: typeof padMode) {
  padMode = mode;
  $("pad-tab-draw").setAttribute("aria-selected", String(mode === "draw"));
  $("pad-tab-type").setAttribute("aria-selected", String(mode === "type"));
  canvas.hidden = mode !== "draw";
  $("pad-type").hidden = mode !== "type";
  $("pad-clear").hidden = mode !== "draw";
  if (mode === "type") {
    renderStyles();
    nameInput.focus();
  }
}
$("pad-tab-draw").addEventListener("click", () => setPadMode("draw"));
$("pad-tab-type").addEventListener("click", () => setPadMode("type"));

/** One choice per installed handwriting font, showing the typed name. */
function renderStyles() {
  styles.replaceChildren(
    ...scriptFonts.map((font) => {
      const b = document.createElement("button");
      b.className = "style";
      b.setAttribute("role", "radio");
      b.setAttribute("aria-checked", String(font === chosenFont));
      b.style.fontFamily = fontCss(font);
      b.textContent = nameInput.value.trim() || text.padName;
      b.title = font === "cursive" ? "" : font;
      b.addEventListener("click", () => {
        chosenFont = font;
        renderStyles();
      });
      return b;
    }),
  );
}
nameInput.addEventListener("input", renderStyles);
showNewSign();
nameInput.addEventListener("keydown", (e) => {
  if (e.key === "Enter") $("pad-use").click();
});

function openPad() {
  drawn = [];
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  pad.hidden = false;
  if (signature?.kind === "typed") {
    nameInput.value = signature.name;
    chosenFont = scriptFonts.includes(signature.font) ? signature.font : scriptFonts[0];
  }
  setPadMode(signature?.kind === "typed" ? "type" : "draw");
  if (padMode === "draw") $("pad-use").focus();
}
function closePad() {
  pad.hidden = true;
}
canvas.addEventListener("pointerdown", (e) => {
  canvas.setPointerCapture(e.pointerId);
  const r = canvas.getBoundingClientRect();
  const at = (p: PointerEvent) => ({ x: ((p.clientX - r.left) / r.width) * canvas.width, y: ((p.clientY - r.top) / r.height) * canvas.height });
  const stroke = [at(e)];
  drawn.push(stroke);
  ctx.lineWidth = 5;
  ctx.lineCap = "round";
  ctx.lineJoin = "round";
  ctx.strokeStyle = `rgb(${SIGN_COLOR.join(",")})`;
  const move = (m: PointerEvent) => {
    const p = at(m);
    const last = stroke[stroke.length - 1];
    stroke.push(p);
    ctx.beginPath();
    ctx.moveTo(last.x, last.y);
    ctx.lineTo(p.x, p.y);
    ctx.stroke();
  };
  const up = () => {
    canvas.removeEventListener("pointermove", move);
    canvas.removeEventListener("pointerup", up);
  };
  canvas.addEventListener("pointermove", move);
  canvas.addEventListener("pointerup", up);
});
$("pad-clear").addEventListener("click", () => {
  drawn = [];
  ctx.clearRect(0, 0, canvas.width, canvas.height);
});
$("pad-cancel").addEventListener("click", closePad);
pad.addEventListener("keydown", (e) => e.key === "Escape" && closePad());
$("pad-use").addEventListener("click", () => {
  if (padMode === "type") {
    const name = nameInput.value.trim();
    if (!name) return nameInput.focus();
    const c = typedCanvas({ name, font: chosenFont }, 600);
    signature = { kind: "typed", name, font: chosenFont, ratio: c.height / c.width };
    if (($("pad-keep") as HTMLInputElement).checked) localStorage.setItem(KEY, JSON.stringify(signature));
    else localStorage.removeItem(KEY);
    closePad();
    setTool("sign");
    return;
  }
  const pts = drawn.flat();
  if (!pts.length) return closePad();
  // Crop to what was drawn, keep the shape: strokes in 0..1 of that box.
  const minX = Math.min(...pts.map((p) => p.x));
  const maxX = Math.max(...pts.map((p) => p.x));
  const minY = Math.min(...pts.map((p) => p.y));
  const maxY = Math.max(...pts.map((p) => p.y));
  const w = Math.max(1, maxX - minX);
  const h = Math.max(1, maxY - minY);
  const strokes = drawn.map((st) => st.flatMap((p) => [+((p.x - minX) / w).toFixed(4), +((p.y - minY) / h).toFixed(4)]));
  signature = { kind: "ink", strokes, ratio: h / w };
  if (($("pad-keep") as HTMLInputElement).checked) localStorage.setItem(KEY, JSON.stringify(signature));
  else localStorage.removeItem(KEY);
  closePad();
  setTool("sign");
});

// --- saving -------------------------------------------------------------------------
let sending = false;
async function send(action: "save" | "reply") {
  if (!pdf || sending) return;
  sending = true;
  try {
    await sendNow(action);
  } finally {
    sending = false;
  }
}
async function sendNow(action: "save" | "reply") {
  if (!pdf) return;
  (document.activeElement as HTMLElement | null)?.blur();
  for (const a of added) store(a);
  // Typed signatures become bitmaps asynchronously.
  await new Promise((r) => setTimeout(r, 60));
  flash(text.working, 60_000);
  try {
    const bytes = await pdf.saveDocument();
    const lock = lockBox.checked ? "&lock=1" : "";
    const r = await fetch(`/save/${encodeURIComponent(n)}?action=${action}${lock}`, { method: "POST", body: bytes });
    const answer = r.ok ? ((await r.json()) as { ok?: boolean; locked?: boolean }) : {};
    const ok = answer.ok === true;
    if (ok && lockBox.checked && !answer.locked) flash(text.notLocked, 8000);
    else if (ok) flash(action === "reply" ? text.replied : text.saved, 4000);
    else if (action === "reply") flash(text.failedSave);
    else statusLine.hidden = true; // the save dialog was cancelled
  } catch {
    flash(text.failedSave);
  }
}
$("save").addEventListener("click", () => void send("save"));
replyButton.addEventListener("click", () => void send("reply"));

// --- fill in my details ---------------------------------------------------------
// The user's details come from Tern (`/me/<n>`, only for this window); fields are
// matched by their name or tooltip ("Voornaam", "E-mail", "Datum handtekening").
type Me = { given: string; surname: string; full: string; email: string; phone: string; company: string; title: string };
type FormField = { id: string; key: string };
let me: Me | null = null;
let formFields: FormField[] = [];
const plainKey = (s: string) =>
  s.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase().replace(/[^a-z0-9]+/g, " ").trim();
const RULES: [keyof Me | "date", RegExp][] = [
  ["email", /\b(e ?mail|email adres|emailadres|courriel)\b/],
  ["phone", /\b(tel|telefoon|telefoonnummer|telephone|phone|gsm|mobiel|mobile|portable|handy)\b/],
  ["company", /\b(bedrijf|bedrijfsnaam|onderneming|naam onderneming|firma|firmanaam|company|company name|organisation|organization|organisatie|societe|entreprise|firmenname)\b/],
  ["title", /\b(functie|function|job title|titel|fonction|position)\b/],
  ["given", /\b(voornaam|voornamen|first ?name|given ?name|prenom|vorname|forename)\b/],
  ["surname", /\b(achternaam|familienaam|last ?name|surname|family ?name|nachname)\b/],
  ["date", /^(datum|date|dated|datum (van )?(de )?(handtekening|ondertekening)|date (of )?signature|date de signature)$/],
  ["full", /^(naam|name|nom|volledige naam|full ?name|naam en voornaam|nom et prenom|ondergetekende|undersigned|le soussigne|naam ondertekenaar|signatory)$/],
];
/** What a field asks for (a bare "naam"/"name" is the surname when there's a first-name field). */
function wantOf(key: string, hasGiven: boolean): keyof Me | "date" | null {
  if (hasGiven && /^(naam|name|nom)$/.test(key)) return "surname";
  // Not a birth date, due date, start date…
  if (/geboorte|birth|naissance|geburt|verval|start|eind|due/.test(key)) return null;
  for (const [want, re] of RULES) if (re.test(key)) return want;
  return null;
}
const fillButton = $<HTMLButtonElement>("fill-me");
fillButton.textContent = `👤  ${text.fillMe}`;
fillButton.title = text.fillMeTitle;
async function findFields() {
  if (!pdf || !canEdit) return;
  me = await fetch(`/me/${encodeURIComponent(n)}`)
    .then((r) => (r.ok ? (r.json() as Promise<Me>) : null))
    .catch(() => null);
  const found: FormField[] = [];
  for (let i = 1; i <= pdf.numPages; i++) {
    const annots = await (await pdf.getPage(i)).getAnnotations({ intent: "display" });
    for (const a of annots as { fieldType?: string; id: string; fieldName?: string; alternativeText?: string; readOnly?: boolean }[]) {
      if (a.fieldType !== "Tx" || a.readOnly) continue;
      found.push({ id: a.id, key: plainKey(`${a.alternativeText ?? ""}`) || plainKey(a.fieldName ?? "") });
      // The name and the tooltip both count.
      if (a.alternativeText && a.fieldName) found.push({ id: a.id, key: plainKey(a.fieldName) });
    }
  }
  formFields = found;
  const hasGiven = found.some((f) => wantOf(f.key, false) === "given");
  fillButton.hidden = !me || !found.some((f) => wantOf(f.key, hasGiven));
}
function fillMine() {
  if (!pdf || !me) return;
  const storage = pdf.annotationStorage;
  const hasGiven = formFields.some((f) => wantOf(f.key, false) === "given");
  const done = new Set<string>();
  for (const f of formFields) {
    if (done.has(f.id)) continue;
    const want = wantOf(f.key, hasGiven);
    if (!want) continue;
    const value = want === "date" ? new Date().toLocaleDateString(nl ? "nl-BE" : "en-GB") : me[want];
    if (!value) continue;
    // pdf.js marks the input itself.
    const input = document.querySelector<HTMLInputElement | HTMLTextAreaElement>(
      `input[data-element-id="${f.id}"], textarea[data-element-id="${f.id}"]`,
    );
    const current = (storage.getValue(f.id, { value: "" }) as { value?: string }).value ?? input?.value ?? "";
    if (String(current).trim()) continue; // never overwrite
    storage.setValue(f.id, { value });
    if (input) input.value = value;
    done.add(f.id);
  }
  flash(done.size === 1 ? text.filledOne : done.size ? text.filled.replace("{n}", String(done.size)) : text.filledNone, 5000);
}
fillButton.addEventListener("click", fillMine);

// --- showing the document ---------------------------------------------------------
// Links in forms and annotations: plain links (the window hands them to the
// system browser); nothing else in the document is acted on.
const linkService = {
  externalLinkEnabled: true,
  eventBus: null,
  isInPresentationMode: false,
  addLinkAttributes(link: HTMLAnchorElement, url: string) {
    link.href = url;
    link.target = "_blank";
    link.rel = "noopener noreferrer nofollow";
  },
  getDestinationHash: () => "#",
  getAnchorUrl: () => "#",
  goToDestination: async () => {},
  executeNamedAction: () => {},
  executeSetOCGState: async () => {},
  getAttachmentContent: async () => null,
};

async function load() {
  const response = await fetch(docUrl);
  if (!response.ok) throw new Error(`could not load the PDF (${response.status})`);
  const data = new Uint8Array(await response.arrayBuffer());
  pdf = await pdfjs.getDocument({
    data,
    enableXfa: false,
    useSystemFonts: true,
    disableFontFace: false,
    isOffscreenCanvasSupported: typeof OffscreenCanvas !== "undefined",
  }).promise;
  pagesLabel.textContent = `${pdf.numPages} ${pdf.numPages === 1 ? text.page : text.pages}`;
  await layout();
  void findFields();
}

function fitScale(width: number): number {
  return Math.max(0.3, (main.clientWidth - 48) / width);
}

/** Placeholders for every page (sized), drawn when they scroll into view. */
async function layout() {
  if (!pdf) return;
  (document.activeElement as HTMLElement | null)?.blur();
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
  const cssViewport = page.getViewport({ scale: s });
  viewports.set(i, cssViewport);
  const viewport = page.getViewport({ scale: s * ratio });
  const canvas = document.createElement("canvas");
  canvas.width = Math.floor(viewport.width);
  canvas.height = Math.floor(viewport.height);
  canvas.style.width = `${cssViewport.width}px`;
  canvas.style.height = `${cssViewport.height}px`;
  holder.style.width = canvas.style.width;
  holder.style.height = canvas.style.height;
  holder.style.setProperty("--scale-factor", String(s));
  holder.style.setProperty("--user-unit", "1");
  holder.style.setProperty("--total-scale-factor", String(s));
  // Form fields are drawn as inputs by the annotation layer, not on the canvas.
  // Checkboxes and radio buttons show their checked / unchecked look on canvases
  // pdf.js draws into this map (without it a click changes nothing you can see).
  const annotationCanvasMap = new Map();
  await page.render({
    canvas,
    viewport,
    annotationMode: pdfjs.AnnotationMode.ENABLE_FORMS,
    annotationStorage: pdf.annotationStorage,
    annotationCanvasMap,
  } as never).promise;
  const forms = document.createElement("div");
  forms.className = "annotationLayer";
  const overlay = document.createElement("div");
  overlay.className = "overlay";
  overlay.addEventListener("click", (e) => onPageClick(e, i));
  holder.replaceChildren(canvas, forms, overlay);
  try {
    const annotations = await page.getAnnotations({ intent: "display" });
    const layer = new pdfjs.AnnotationLayer({
      div: forms,
      accessibilityManager: null,
      annotationCanvasMap,
      annotationEditorUIManager: null,
      page,
      viewport: cssViewport.clone({ dontFlip: true }),
      structTreeLayer: null,
      commentManager: null,
      linkService,
      annotationStorage: pdf.annotationStorage,
    } as never);
    await layer.render({
      annotations,
      viewport: cssViewport.clone({ dontFlip: true }),
      div: forms,
      page,
      linkService,
      renderForms: true,
      enableScripting: false,
      hasJSActions: false,
      fieldObjects: null,
      annotationStorage: pdf.annotationStorage,
    } as never);
  } catch {
    // Forms couldn't be shown: the page still is.
  }
  for (const a of added) if (a.page === i) place(a);
}

function zoom(next: number) {
  scale = next;
  void layout();
}
$("in").addEventListener("click", () => zoom(Math.min(4, (scale || currentFit()) * 1.2)));
$("out").addEventListener("click", () => zoom(Math.max(0.3, (scale || currentFit()) / 1.2)));
$("fit").addEventListener("click", () => zoom(0));
addEventListener("keydown", (e) => {
  const typing = (e.target as HTMLElement).closest("input, textarea, select, [contenteditable]");
  if (typing || !pad.hidden) return;
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === "z") {
    e.preventDefault();
    return undo();
  }
  if (e.key === "+" || e.key === "=") zoom(Math.min(4, (scale || currentFit()) * 1.2));
  else if (e.key === "-") zoom(Math.max(0.3, (scale || currentFit()) / 1.2));
  else if (e.key === "0") zoom(0);
  else if (e.key === "Escape") setTool("none");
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
  for (const id of ["tool-text", "tool-date", "tool-sign", "lock-label", "save", "reply"]) $(id).hidden = true;
});

const style = document.createElement("style");
style.textContent = `
  :root { color-scheme: light; --bg: #e9ebef; --bar: #ffffff; --fg: #1f2329; --border: #d8dbe0; --accent: #4f46e5; }
  :root[data-theme="dark"] { color-scheme: dark; --bg: #16181d; --bar: #1f2228; --fg: #e6e8ec; --border: #2c3038; --accent: #818cf8; }
  html, body { height: 100%; margin: 0; overflow: hidden; background: var(--bg); color: var(--fg);
    font: 14px system-ui, -apple-system, "Segoe UI", sans-serif; }
  body { display: flex; flex-direction: column; }
  #bar { display: flex; align-items: center; gap: 0.4rem; padding: 0.45rem 0.8rem; background: var(--bar);
    border-bottom: 1px solid var(--border); overflow-x: auto; scrollbar-width: none; }
  #bar > * { flex: none; }
  #name { flex: 1 1 auto; min-width: 3rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600; }
  @media (max-width: 1100px) { #pages, #bar .sep { display: none; } }
  #pages { opacity: 0.7; }
  .sep { width: 1px; height: 1.4rem; background: var(--border); }
  button { min-width: 2rem; height: 1.9rem; padding: 0 0.5rem; white-space: nowrap; border: 1px solid var(--border); border-radius: 6px;
    background: transparent; color: var(--fg); font: inherit; cursor: pointer; }
  button[aria-pressed="true"] { border-color: var(--accent); background: color-mix(in srgb, var(--accent) 18%, transparent); }
  button.primary { border-color: var(--accent); background: var(--accent); color: #fff; }
  #status { padding: 0.35rem 0.9rem; background: color-mix(in srgb, var(--accent) 14%, var(--bar)); border-bottom: 1px solid var(--border); }
  #doc { flex: 1; overflow: auto; display: flex; flex-direction: column; align-items: center; gap: 14px; padding: 20px 24px; }
  .page { position: relative; background: #fff; box-shadow: 0 1px 4px rgba(0,0,0,0.25); flex-shrink: 0; }
  .page canvas { display: block; }
  .page .annotationLayer { position: absolute; inset: 0; }
  .overlay { position: absolute; inset: 0; pointer-events: none; }
  :root[data-tool="text"] .overlay, :root[data-tool="date"] .overlay, :root[data-tool="sign"] .overlay { pointer-events: auto; cursor: crosshair; }
  :root[data-tool="text"] .overlay { cursor: text; }
  .added { position: absolute; pointer-events: auto; }
  .added.text { color: #000; font-family: Helvetica, Arial, sans-serif; line-height: 1.35; white-space: pre; }
  .added.text .edit { display: block; min-width: 1ch; outline: 1px dashed color-mix(in srgb, var(--accent) 70%, transparent); cursor: text; }
  .added.text .edit:focus { outline: 2px solid var(--accent); background: rgba(255,255,255,0.6); }
  .added.text .grip { position: absolute; top: 50%; left: -1.25rem; display: none; width: 1.1rem; transform: translateY(-50%);
    color: var(--accent); font: 14px/1 system-ui, sans-serif; text-align: center; cursor: move; touch-action: none; }
  .added.text .remove { position: absolute; top: -0.9rem; right: -0.9rem; display: none; min-width: 1.4rem; height: 1.4rem; padding: 0;
    border-radius: 50%; background: var(--bar); font: 13px/1 system-ui, sans-serif; }
  .added.text:hover :is(.grip, .remove), .added.text:focus-within :is(.grip, .remove) { display: block; }
  .added.sign .resize { position: absolute; right: -6px; bottom: -6px; display: none; width: 12px; height: 12px;
    border: 2px solid var(--accent); border-radius: 3px; background: #fff; cursor: nwse-resize; touch-action: none; }
  .added.sign:hover .resize, .added.sign:focus .resize, .added.sign:focus-within .resize { display: block; }
  .added.sign { cursor: move; outline: 1px dashed transparent; }
  .added.sign:hover, .added.sign:focus { outline-color: color-mix(in srgb, var(--accent) 70%, transparent); }
  .added.sign svg { width: 100%; height: 100%; overflow: visible; }
  .added.sign polyline { fill: none; stroke: rgb(${SIGN_COLOR.join(",")}); stroke-width: var(--sw, 2px); stroke-linecap: round; stroke-linejoin: round;
    vector-effect: non-scaling-stroke; }
  .added.sign .remove { position: absolute; top: -0.9rem; right: -0.9rem; display: none; min-width: 1.6rem; height: 1.6rem; padding: 0;
    border-radius: 50%; background: var(--bar); }
  .added.sign:hover .remove, .added.sign:focus-within .remove, .added.sign:focus .remove { display: block; }
  #pad { position: fixed; inset: 0; z-index: 1000; display: grid; place-items: center; background: rgba(0,0,0,0.5); }
  #pad[hidden] { display: none; }
  .pad-box { display: grid; gap: 0.6rem; width: min(560px, 92vw); padding: 1rem; border-radius: 12px; background: var(--bar); }
  .pad-box p { margin: 0; font-weight: 600; }
  #pad-canvas { width: 100%; aspect-ratio: 3 / 1; border: 1px dashed var(--border); border-radius: 8px; background: #fff;
    touch-action: none; cursor: crosshair; }
  .lock { display: inline-flex; align-items: center; gap: 0.3rem; opacity: 0.9; cursor: pointer; }
  .lock[hidden] { display: none; }
  .pad-tabs { display: flex; gap: 0.3rem; }
  .pad-tabs button[aria-selected="true"] { border-color: var(--accent); background: color-mix(in srgb, var(--accent) 18%, transparent); }
  #pad-type { display: grid; gap: 0.5rem; }
  #pad-type[hidden], #pad-canvas[hidden], #pad-clear[hidden] { display: none; }
  #pad-name { height: 2rem; padding: 0 0.6rem; border: 1px solid var(--border); border-radius: 6px; background: transparent; color: var(--fg); font: inherit; }
  #pad-styles { display: grid; grid-template-columns: 1fr 1fr; gap: 0.4rem; }
  #pad-styles .style { height: 4.2rem; padding: 0 0.8rem; overflow: hidden; background: #fff; color: rgb(${SIGN_COLOR.join(",")});
    font-size: 2rem; white-space: nowrap; text-overflow: ellipsis; }
  #pad-styles .style[aria-checked="true"] { outline: 2px solid var(--accent); outline-offset: 1px; }
  .added.sign img { display: block; width: 100%; height: 100%; }
  .pad-keep { display: flex; align-items: center; gap: 0.4rem; opacity: 0.85; }
  .pad-actions { display: flex; gap: 0.5rem; }
  .pad-actions .sep { flex: 1; background: none; }
  #doc.failed { justify-content: center; }
  #doc.failed p { max-width: 28rem; margin: 0; line-height: 1.5; text-align: center; opacity: 0.85; }
`;
document.head.append(style);
