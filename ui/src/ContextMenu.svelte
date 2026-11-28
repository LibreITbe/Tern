<script lang="ts" module>
  export interface MenuItem {
    label: string;
    icon?: string;
    danger?: boolean;
    disabled?: boolean;
    /** Explains why an item is disabled (shown as its title). */
    title?: string;
    onSelect: () => void;
  }
</script>

<script lang="ts">
  // A small context menu at a point (mouse position or the focused element):
  // arrow keys / Home / End move, Enter or Space chooses, Escape, Tab, a click
  // outside, scrolling or resizing close it. Focus returns to where it was.
  import { onMount, tick } from "svelte";
  import Icon from "./Icon.svelte";
  import { backLayer } from "./compact.svelte";

  let {
    x,
    y,
    items,
    label,
    onClose,
  }: { x: number; y: number; items: MenuItem[]; label: string; onClose: () => void } = $props();

  // Android: the back gesture closes the menu.
  backLayer(() => "menu", () => onClose());

  let menu = $state<HTMLDivElement>();
  let left = $state(0);
  let top = $state(0);
  const before = document.activeElement as HTMLElement | null;

  function buttons(): HTMLButtonElement[] {
    return [...(menu?.querySelectorAll<HTMLButtonElement>("button:not(:disabled)") ?? [])];
  }

  function close(restore = true) {
    onClose();
    if (restore && before && document.contains(before)) before.focus();
  }

  function choose(item: MenuItem) {
    close();
    item.onSelect();
  }

  function onKeydown(e: KeyboardEvent) {
    // App shortcuts (j/k, Delete, …) don't apply while the menu is open.
    e.stopPropagation();
    const list = buttons();
    const i = list.indexOf(document.activeElement as HTMLButtonElement);
    let next: number | null = null;
    if (e.key === "ArrowDown") next = i < 0 ? 0 : (i + 1) % list.length;
    else if (e.key === "ArrowUp") next = i <= 0 ? list.length - 1 : i - 1;
    else if (e.key === "Home") next = 0;
    else if (e.key === "End") next = list.length - 1;
    else if (e.key === "Escape") {
      e.preventDefault();
      close();
      return;
    } else if (e.key === "Tab") {
      e.preventDefault();
      close();
      return;
    }
    if (next !== null && list.length) {
      e.preventDefault();
      list[next].focus();
    }
  }

  onMount(() => {
    // Keep the whole menu on screen.
    void tick().then(() => {
      const r = menu!.getBoundingClientRect();
      left = Math.max(4, Math.min(x, window.innerWidth - r.width - 4));
      top = Math.max(4, Math.min(y, window.innerHeight - r.height - 4));
      buttons()[0]?.focus();
    });
    const outside = (e: Event) => {
      if (menu && !menu.contains(e.target as Node)) close(false);
    };
    const away = () => close(false);
    // Capture phase, so a click elsewhere closes the menu before it acts.
    window.addEventListener("pointerdown", outside, true);
    window.addEventListener("contextmenu", outside, true);
    window.addEventListener("resize", away);
    window.addEventListener("blur", away);
    window.addEventListener("scroll", away, true);
    return () => {
      window.removeEventListener("pointerdown", outside, true);
      window.removeEventListener("contextmenu", outside, true);
      window.removeEventListener("resize", away);
      window.removeEventListener("blur", away);
      window.removeEventListener("scroll", away, true);
    };
  });
</script>

<div
  class="context-menu"
  role="menu"
  tabindex="-1"
  aria-label={label}
  bind:this={menu}
  style:left="{left}px"
  style:top="{top}px"
  onkeydown={onKeydown}
  oncontextmenu={(e) => e.preventDefault()}
>
  {#each items as item, i (i)}
    <button
      role="menuitem"
      tabindex="-1"
      class:destructive={item.danger}
      disabled={item.disabled}
      title={item.title ?? item.label}
      onclick={() => choose(item)}
    >
      {#if item.icon}<Icon name={item.icon} size={16} />{/if}
      <span>{item.label}</span>
    </button>
  {/each}
</div>

<style>
  .context-menu {
    position: fixed;
    z-index: 70;
    display: grid;
    /* Items may not grow past the menu: long labels end in "…" (full text in the
       tooltip) instead of sticking out of the background. */
    grid-template-columns: minmax(0, 1fr);
    min-width: 12rem;
    max-width: min(26rem, calc(100vw - 1rem));
    padding: 0.3rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.12s var(--ease);
  }
  .context-menu:focus {
    outline: none;
  }
  button {
    min-width: 0;
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.6rem;
    padding: 0.45rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: left;
    white-space: nowrap;
  }
  button span {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  button:hover:not(:disabled),
  button:focus-visible {
    background: var(--hover);
  }
  button:disabled {
    color: var(--faint);
    cursor: default;
  }
  button.destructive:not(:disabled) {
    color: var(--danger);
  }
</style>
