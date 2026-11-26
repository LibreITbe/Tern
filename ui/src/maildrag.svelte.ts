// Dragging a message out of the list (onto the side panel: make a task or an event).
// Own pointer handling instead of HTML drag and drop, so the cursor and behaviour
// are Tern's on every platform (the system DnD kept a "not allowed" cursor under
// KDE/XWayland whatever the page did).

export type DraggedMail = { account: string; subject: string; sender: string; email: string };
export type DropKind = "task" | "event";

export const mailDrag = $state<{ current: { mail: DraggedMail; x: number; y: number; over: DropKind | null } | null }>({ current: null });

const THRESHOLD = 6;

/** Call on pointerdown of a row: becomes a drag once the pointer moves a few pixels. */
export function startMailDrag(ev: PointerEvent, mail: DraggedMail) {
  if (ev.button !== 0 || ev.pointerType === "touch") return;
  const x0 = ev.clientX;
  const y0 = ev.clientY;
  let dragging = false;

  const zoneAt = (x: number, y: number): DropKind | null => {
    const el = document.elementFromPoint(x, y)?.closest<HTMLElement>("[data-drop]");
    const kind = el?.dataset.drop;
    return kind === "task" || kind === "event" ? kind : null;
  };

  function move(e: PointerEvent) {
    if (!dragging) {
      if (Math.hypot(e.clientX - x0, e.clientY - y0) < THRESHOLD) return;
      dragging = true;
      document.documentElement.classList.add("mail-dragging");
    }
    mailDrag.current = { mail, x: e.clientX, y: e.clientY, over: zoneAt(e.clientX, e.clientY) };
  }

  function end(e: PointerEvent) {
    removeEventListener("pointermove", move);
    removeEventListener("pointerup", end);
    removeEventListener("pointercancel", cancel);
    removeEventListener("keydown", key, true);
    if (!dragging) return;
    const kind = e.type === "pointerup" ? zoneAt(e.clientX, e.clientY) : null;
    finish();
    // The click that follows a drag must not open the row it started on.
    addEventListener("click", swallow, { capture: true, once: true });
    setTimeout(() => removeEventListener("click", swallow, true), 0);
    if (kind) dispatchEvent(new CustomEvent("tern-mail-drop", { detail: { kind, mail } }));
  }
  const cancel = (e: PointerEvent) => end(e);
  function key(e: KeyboardEvent) {
    if (e.key === "Escape" && dragging) {
      e.preventDefault();
      e.stopPropagation();
      dragging = false;
      finish();
    }
  }
  function finish() {
    mailDrag.current = null;
    document.documentElement.classList.remove("mail-dragging");
  }
  function swallow(e: Event) {
    e.stopPropagation();
    e.preventDefault();
  }

  addEventListener("pointermove", move);
  addEventListener("pointerup", end);
  addEventListener("pointercancel", cancel);
  addEventListener("keydown", key, true);
}
