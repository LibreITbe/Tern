// Dragging a message out of the list (onto the side panel: make a task or an event).
// Own pointer handling instead of HTML drag and drop, so the cursor and behaviour
// are Tern's on every platform (the system DnD kept a "not allowed" cursor under
// KDE/XWayland whatever the page did).

export type DraggedMail = {
  account: string;
  subject: string;
  sender: string;
  email: string;
  /** The rows being dragged (several when a selection is dragged). */
  rows?: { account: string; threadId: string; id: string }[];
};
/** task/event: the side panel; folder: a folder in the sidebar (`data-mailbox`). */
export type DropKind = "task" | "event" | "folder";
export type DropTarget = { kind: DropKind; mailbox?: string };

export const mailDrag = $state<{ current: { mail: DraggedMail; x: number; y: number; over: DropKind | null } | null }>({ current: null });

const THRESHOLD = 6;

/** Call on pointerdown of a row: becomes a drag once the pointer moves a few pixels. */
export function startMailDrag(ev: PointerEvent, mail: DraggedMail) {
  if (ev.button !== 0 || ev.pointerType === "touch") return;
  const x0 = ev.clientX;
  const y0 = ev.clientY;
  let dragging = false;

  const rows = mail.rows ?? [];
  const oneAccount = rows.every((r) => r.account === mail.account);
  /** The folder under the pointer, highlighted while it can take the drop. */
  let overFolder: HTMLElement | null = null;
  const zoneAt = (x: number, y: number): { target: DropTarget; el: HTMLElement } | null => {
    const el = document.elementFromPoint(x, y)?.closest<HTMLElement>("[data-drop]");
    const kind = el?.dataset.drop;
    if (!el) return null;
    if ((kind === "task" || kind === "event") && rows.length <= 1) return { target: { kind }, el };
    // A folder of the same account (moves can't cross accounts), not the one the mail is in.
    if (kind === "folder" && rows.length && oneAccount && el.dataset.account === mail.account && el.dataset.mailbox)
      return { target: { kind, mailbox: el.dataset.mailbox }, el };
    return null;
  };
  function highlight(el: HTMLElement | null) {
    if (overFolder === el) return;
    overFolder?.classList.remove("drop-over");
    overFolder = el;
    overFolder?.classList.add("drop-over");
  }

  function move(e: PointerEvent) {
    if (!dragging) {
      if (Math.hypot(e.clientX - x0, e.clientY - y0) < THRESHOLD) return;
      dragging = true;
      document.documentElement.classList.add("mail-dragging");
    }
    const zone = zoneAt(e.clientX, e.clientY);
    highlight(zone?.target.kind === "folder" ? zone.el : null);
    mailDrag.current = { mail, x: e.clientX, y: e.clientY, over: zone?.target.kind ?? null };
  }

  function end(e: PointerEvent) {
    removeEventListener("pointermove", move);
    removeEventListener("pointerup", end);
    removeEventListener("pointercancel", cancel);
    removeEventListener("keydown", key, true);
    if (!dragging) return;
    const zone = e.type === "pointerup" ? zoneAt(e.clientX, e.clientY) : null;
    finish();
    // The click that follows a drag must not open the row it started on.
    addEventListener("click", swallow, { capture: true, once: true });
    setTimeout(() => removeEventListener("click", swallow, true), 0);
    if (zone) dispatchEvent(new CustomEvent("tern-mail-drop", { detail: { kind: zone.target.kind, mailbox: zone.target.mailbox, mail } }));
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
    highlight(null);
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
