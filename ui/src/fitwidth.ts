// Phone: designed mail is often laid out for a fixed width (tables of 600 px), wider
// than the screen. Instead of a body that scrolls sideways (and swallows the swipe to
// the next message), it is zoomed out to the frame's width, like phone mail apps do.
// The frame can't be measured (sandboxed, no scripts, other origin), so the width is
// read from the document: the widest fixed width in attributes or CSS.

// `width="600"` on layout elements (not images: those get max-width: 100%).
const WIDTH_ATTR = /<(?:table|td|th|div|center)\b[^>]*?\swidth\s*=\s*["']?(\d{3,4})(?:px)?(?=["'\s/>])/gi;
// `width: 600px` / `min-width: 600px` in style attributes and <style> blocks (not max-width).
const WIDTH_CSS = /(?<![-\w])(?:min-)?width\s*:\s*(\d{3,4})(?:\.\d+)?px/gi;
/** Widths beyond this are mistakes or spacers, not a layout. */
const MOST = 1200;

/** The width the mail was laid out for, or 0 when it has none or adapts itself
 *  (media queries for narrow screens). */
export function designWidth(doc: string): number {
  if (/@media[^{]*max-width/i.test(doc)) return 0;
  let widest = 0;
  for (const re of [WIDTH_ATTR, WIDTH_CSS]) {
    for (const m of doc.matchAll(re)) {
      const w = Number(m[1]);
      if (w <= MOST && w > widest) widest = w;
    }
  }
  return widest;
}

/** The zoom that makes the mail fit `available` CSS pixels (1 when it already fits).
 *  Room is added for the body's 8 px margins and the padding newsletters usually put
 *  around their fixed-width table (24 px each side in a centred outer cell). */
export function fitZoom(doc: string, available: number): number {
  const fixed = designWidth(doc);
  const w = fixed ? fixed + 64 : 0;
  return available > 0 && w > available ? Math.max(0.4, Math.floor((available / w) * 1000) / 1000) : 1;
}

/** Safety net for what the width can't catch: images and long words stay inside. */
export const FIT_CSS =
  "img{max-width:100%!important;height:auto!important}" +
  "pre{white-space:pre-wrap!important}body{overflow-wrap:break-word}";
