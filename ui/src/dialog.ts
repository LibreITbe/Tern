// Modal dialog behaviour for screen-reader and keyboard users:
// focus moves into the dialog, Tab stays inside it, Escape closes it, and
// focus returns to where it was when the dialog goes away.
//   <div role="dialog" aria-modal="true" use:modal={{ onClose }}>
// On Android the back gesture closes it too: `onBack`, else `onClose` (dialogs that
// handle Escape themselves pass only onBack). Without either the dialog stays open
// (the gesture is used up, Tern doesn't leave from under it).

import { isAndroid, openLayer } from "./compact.svelte";

const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), iframe, [contenteditable="true"], [tabindex]:not([tabindex="-1"])';

function focusables(node: HTMLElement): HTMLElement[] {
  return [...node.querySelectorAll<HTMLElement>(FOCUSABLE)].filter((el) => el.offsetParent !== null || el === document.activeElement);
}

type ModalOptions = { onClose?: () => void; onBack?: () => void };

export function modal(node: HTMLElement, options: ModalOptions = {}) {
  let opts = options;
  const before = document.activeElement as HTMLElement | null;

  // Focus the first field unless something inside already has focus (autofocus).
  requestAnimationFrame(() => {
    if (!node.contains(document.activeElement)) (focusables(node)[0] ?? node).focus();
  });

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape" && opts.onClose) {
      e.preventDefault();
      e.stopPropagation();
      opts.onClose();
      return;
    }
    if (e.key !== "Tab") return;
    const list = focusables(node);
    if (!list.length) {
      e.preventDefault();
      return;
    }
    const [first, last] = [list[0], list[list.length - 1]];
    if (e.shiftKey && (document.activeElement === first || !node.contains(document.activeElement))) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && document.activeElement === last) {
      e.preventDefault();
      first.focus();
    }
  }
  node.addEventListener("keydown", onKeydown);
  if (!node.hasAttribute("tabindex")) node.tabIndex = -1;

  let removeLayer: (() => void) | null = null;
  const register = () => {
    removeLayer = openLayer(() => {
      removeLayer = null;
      const close = opts.onBack ?? opts.onClose;
      if (close) close();
      else register();
    });
  };
  if (isAndroid) register();

  return {
    update(next: ModalOptions) {
      opts = next;
    },
    destroy() {
      node.removeEventListener("keydown", onKeydown);
      removeLayer?.();
      // Back to where the user was, if that's still on the page.
      if (before && document.contains(before)) before.focus();
    },
  };
}
