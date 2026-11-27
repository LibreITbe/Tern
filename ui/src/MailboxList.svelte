<script lang="ts">
  import type { Mailbox } from "./api";
  import Icon, { iconForRole } from "./Icon.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { t } from "./i18n.svelte";

  let {
    account = null,
    mailboxes,
    selectedId,
    onSelect,
    onMenu,
  }: {
    /** The folders' account: makes them drop targets for dragged mail. */
    account?: string | null;
    mailboxes: Mailbox[];
    selectedId: string | null;
    onSelect: (m: Mailbox) => void;
    /** Open the folder's context menu at this point (right-click, the
     * context-menu key or Shift+F10). */
    onMenu?: (m: Mailbox, x: number, y: number) => void;
  } = $props();

  let nodes = $derived(flattenMailboxes(mailboxes));

  function atElement(m: Mailbox, el: HTMLElement) {
    const r = el.getBoundingClientRect();
    onMenu?.(m, r.left + 24, r.bottom);
  }

  function contextMenu(e: MouseEvent, m: Mailbox) {
    if (!onMenu) return;
    e.preventDefault();
    // A keyboard-triggered event has no mouse position.
    if (e.clientX === 0 && e.clientY === 0) atElement(m, e.currentTarget as HTMLElement);
    else onMenu(m, e.clientX, e.clientY);
  }

  function keydown(e: KeyboardEvent, m: Mailbox) {
    if (!onMenu) return;
    if (e.key === "ContextMenu" || (e.key === "F10" && e.shiftKey)) {
      e.preventDefault();
      e.stopPropagation();
      atElement(m, e.currentTarget as HTMLElement);
    }
  }
</script>

<nav aria-label={t("Folders")}>
  <ul>
    {#each nodes as { mailbox, depth } (mailbox.id)}
      <li>
        <button
          class:selected={mailbox.id === selectedId}
          aria-current={mailbox.id === selectedId ? "true" : undefined}
          style:padding-left="{0.7 + depth * 0.9}rem"
          data-drop={account && mailbox.role !== "drafts" && mailbox.role !== "scheduled" ? "folder" : undefined}
          data-account={account}
          data-mailbox={mailbox.id}
          onclick={() => onSelect(mailbox)}
          oncontextmenu={(e) => contextMenu(e, mailbox)}
          onkeydown={(e) => keydown(e, mailbox)}
        >
          <Icon name={iconForRole[mailbox.role ?? ""] ?? "folder"} size={17} />
          <span class="name">{mailboxName(mailbox)}</span>
          {#if mailbox.unreadEmails > 0}
            <span class="count" aria-label={t("{n} unread", { n: mailbox.unreadEmails })}>{mailbox.unreadEmails}</span>
          {/if}
        </button>
      </li>
    {/each}
  </ul>
</nav>

<style>
  ul {
    list-style: none;
    margin: 0;
    padding: 0.25rem 0.6rem;
    display: grid;
    /* Long folder names end in "…" instead of widening the list. */
    grid-template-columns: minmax(0, 1fr);
    gap: 1px;
  }
  button {
    display: flex;
    width: 100%;
    min-width: 0;
    align-items: center;
    gap: 0.65rem;
    padding: 0.45rem 0.7rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--muted);
    font-weight: 500;
    text-align: left;
  }
  button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  button.selected {
    background: var(--nav-selected-bg);
    color: var(--nav-selected-fg);
    box-shadow: var(--nav-selected-shadow);
    font-weight: 600;
  }
  :global([data-style="classic"][data-resolved-theme="dark"]) button.selected {
    color: color-mix(in srgb, var(--accent) 55%, white);
  }
  .name {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--fg);
  }
  .selected .name {
    color: inherit;
  }
  .count {
    min-width: 1.4rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--count-bg);
    color: var(--count-fg);
    font-size: 0.75em;
    font-weight: 700;
    line-height: 1.35rem;
    text-align: center;
  }
</style>
