// Find in a message (Ctrl+F in the reader): the hits are wrapped in
// <mark class="tern-find" id="tern-find-N"> in the already sanitized document
// (the iframe stays script-free). The reader jumps between hits by pointing the
// frame at `about:srcdoc#tern-find-N`; `:target` marks the current one.

const STYLE =
  "<style>mark.tern-find{background:#fde047!important;color:#000!important;border-radius:2px}" +
  "mark.tern-find:target{background:#fb923c!important;outline:2px solid #ea580c}" +
  "html{scroll-padding-block:40%}</style>";

/** Text nodes inside these aren't text the reader sees. */
const SKIP = new Set(["STYLE", "SCRIPT", "TITLE", "HEAD", "NOSCRIPT", "TEMPLATE"]);
const MAX_HITS = 999;

export function markMatches(document: string, query: string): { html: string; count: number } {
  const q = query.trim().toLowerCase();
  if (!q) return { html: document, count: 0 };
  const doc = new DOMParser().parseFromString(document, "text/html");
  const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT, {
    acceptNode: (n) => {
      for (let p = n.parentElement; p; p = p.parentElement) if (SKIP.has(p.tagName)) return NodeFilter.FILTER_REJECT;
      return NodeFilter.FILTER_ACCEPT;
    },
  });
  const nodes: Text[] = [];
  for (let n = walker.nextNode(); n; n = walker.nextNode()) nodes.push(n as Text);
  let count = 0;
  for (const node of nodes) {
    const text = node.data;
    const lower = text.toLowerCase();
    let at = lower.indexOf(q);
    if (at < 0) continue;
    const frag = doc.createDocumentFragment();
    let from = 0;
    while (at >= 0 && count < MAX_HITS) {
      frag.append(text.slice(from, at));
      const mark = doc.createElement("mark");
      mark.className = "tern-find";
      mark.id = `tern-find-${count++}`;
      mark.textContent = text.slice(at, at + q.length);
      frag.append(mark);
      // A hit inside a folded quote: open it, else the jump lands on nothing.
      for (let p = node.parentElement; p; p = p.parentElement) if (p.tagName === "DETAILS") p.setAttribute("open", "");
      from = at + q.length;
      at = lower.indexOf(q, from);
    }
    frag.append(text.slice(from));
    node.replaceWith(frag);
    if (count >= MAX_HITS) break;
  }
  doc.head.insertAdjacentHTML("beforeend", STYLE);
  return { html: "<!DOCTYPE html>" + doc.documentElement.outerHTML, count };
}
