// Pull down to refresh (phone layout): on a list scrolled to the top, a finger
// pulling down shows a round indicator above the list; let go past the mark and
// `onRefresh` runs while it spins. Only clearly downward moves count (sideways
// ones are row swipes), and only touch (the mouse and touchpad scroll as usual).

import { haptic } from "./android.svelte";

const MARK = 72; // px of pull (after damping) that refreshes
const MAX = 110;

export interface PullOptions {
  enabled: boolean;
  onRefresh: () => Promise<unknown>;
}

export function pullRefresh(node: HTMLElement, initial: PullOptions) {
  let opts = initial;
  let start: { x: number; y: number } | null = null;
  let pulling = false;
  let dist = 0;
  let busy = false;

  const indicator = document.createElement("div");
  indicator.className = "pull-indicator";
  indicator.setAttribute("aria-hidden", "true");
  const knob = document.createElement("span");
  indicator.append(knob);
  node.before(indicator);

  function show(d: number) {
    // Separate translate and rotate: the knob turns around its own centre.
    knob.style.translate = `-50% ${d - 44}px`;
    knob.style.rotate = `${d * 4}deg`;
    knob.style.opacity = String(Math.min(1, d / MARK));
    knob.classList.toggle("ready", d >= MARK);
  }
  function reset() {
    knob.classList.add("settling");
    show(0);
    setTimeout(() => knob.classList.remove("settling"), 220);
  }

  function down(e: TouchEvent) {
    if (!opts.enabled || busy || e.touches.length !== 1 || node.scrollTop > 0) {
      start = null;
      return;
    }
    start = { x: e.touches[0].clientX, y: e.touches[0].clientY };
    pulling = false;
    dist = 0;
  }
  function move(e: TouchEvent) {
    if (!start) return;
    const dx = e.touches[0].clientX - start.x;
    const dy = e.touches[0].clientY - start.y;
    if (!pulling) {
      if (dy > 10 && dy > Math.abs(dx) * 1.5 && node.scrollTop <= 0) pulling = true;
      else if (Math.abs(dx) > 10 || dy < -4) {
        start = null;
        return;
      } else return;
    }
    e.preventDefault(); // no overscroll glow or page bounce while pulling
    const before = dist;
    dist = Math.max(0, Math.min(MAX, dy * 0.5));
    if (before < MARK && dist >= MARK) haptic("tick");
    show(dist);
  }
  async function up() {
    if (!start) return;
    start = null;
    if (!pulling) return;
    pulling = false;
    if (dist < MARK) return reset();
    busy = true;
    knob.classList.add("spinning");
    show(MARK);
    const done = Promise.all([opts.onRefresh().catch(() => {}), new Promise((r) => setTimeout(r, 700))]);
    await done;
    knob.classList.remove("spinning");
    busy = false;
    reset();
  }

  node.addEventListener("touchstart", down, { passive: true });
  node.addEventListener("touchmove", move, { passive: false });
  node.addEventListener("touchend", up);
  node.addEventListener("touchcancel", up);
  return {
    update(next: PullOptions) {
      opts = next;
    },
    destroy() {
      node.removeEventListener("touchstart", down);
      node.removeEventListener("touchmove", move);
      node.removeEventListener("touchend", up);
      node.removeEventListener("touchcancel", up);
      indicator.remove();
    },
  };
}
