// Phone layout ("compact"): the screen is narrower than any desktop window may get
// (the app's minimum window width is 720 px), or it is a touch screen too low for
// the wide layout (a phone held sideways; tablets are taller). Desktop never
// switches to it.
// One thing at a time: the list fills the screen, a message opens over it, folders
// slide in as a drawer, and the module rail becomes a bar at the bottom.

const query =
  typeof window !== "undefined"
    ? window.matchMedia("(max-width: 699px), (max-height: 499px) and (pointer: coarse)")
    : null;

export const compact = $state({ on: query?.matches ?? false });

/** Android (the app runs there only as Tern for Android). */
export const isAndroid = typeof navigator !== "undefined" && /Android/i.test(navigator.userAgent);
// Android in any layout (tablets use the wide one): app.css keeps the app clear of
// the system bars.
if (isAndroid) document.documentElement.dataset.android = "";

function mark() {
  if (compact.on) document.documentElement.dataset.compact = "";
  else delete document.documentElement.dataset.compact;
}
if (query) {
  mark();
  query.addEventListener("change", (e) => {
    compact.on = e.matches;
    mark();
  });
}

// Android: the system bars and keyboard around the app (MainActivity.kt passes
// them in CSS pixels; the WebView reports only part of them to env()).
type AndroidInsets = { top(): number; bottom(): number; left(): number; right(): number };
function applyInsets() {
  const bridge = (window as unknown as { TernInsets?: AndroidInsets }).TernInsets;
  if (!bridge) return;
  const style = document.documentElement.style;
  style.setProperty("--safe-top", `${bridge.top()}px`);
  style.setProperty("--safe-bottom", `${bridge.bottom()}px`);
  // Sideways, the navigation bar or the camera cut-out can be on a side.
  style.setProperty("--safe-left", `${bridge.left()}px`);
  style.setProperty("--safe-right", `${bridge.right()}px`);
  // The on-screen keyboard is open (far more than a navigation bar).
  if (bridge.bottom() > 120) document.documentElement.dataset.keyboard = "";
  else delete document.documentElement.dataset.keyboard;
}
if (typeof window !== "undefined") {
  applyInsets();
  window.addEventListener("tern-insets", applyInsets);
  window.addEventListener("resize", applyInsets);
}

// Android's back gesture: MainActivity.kt asks `window.ternBack()` first. Every
// layer opened in the phone layout (the folder drawer, a message, the composer)
// is remembered here; going back closes the newest. Nothing open: Android's usual
// back (Tern goes to the background).
/** `close` may return "stay": the layer stays open (e.g. it asked a question first). */
type Layer = { close: () => unknown };
const layers: Layer[] = [];

if (typeof window !== "undefined") {
  (window as unknown as { ternBack: () => boolean }).ternBack = () => {
    const layer = layers.pop();
    if (!layer) return false;
    if (layer.close() === "stay") layers.push(layer);
    return true;
  };
}

/** A layer opened: `close` runs when the user goes back. Call the returned
 * function when the layer closes another way. */
export function openLayer(close: () => unknown): () => void {
  const layer = { close };
  layers.push(layer);
  return () => {
    const i = layers.indexOf(layer);
    if (i >= 0) layers.splice(i, 1);
  };
}

/** In a component: while `key()` is set in the phone layout, the back gesture runs
 * `close`. Give each depth its own key ("compose", "open", …) so that when going
 * back reveals a layer underneath, that one is registered again. */
export function backLayer(key: () => string | false | null | undefined, close: () => unknown) {
  $effect(() => {
    if (!compact.on || !key()) return;
    return openLayer(close);
  });
}
