<script lang="ts">
  import type { Mailbox } from "./api";
  import Icon, { iconForRole } from "./Icon.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { t } from "./i18n.svelte";

  let {
    mailboxes,
    selectedId,
    onSelect,
  }: { mailboxes: Mailbox[]; selectedId: string | null; onSelect: (m: Mailbox) => void } = $props();

  let nodes = $derived(flattenMailboxes(mailboxes));
</script>

<nav aria-label={t("Folders")}>
  <ul>
    {#each nodes as { mailbox, depth } (mailbox.id)}
      <li>
        <button
          class:selected={mailbox.id === selectedId}
          aria-current={mailbox.id === selectedId ? "true" : undefined}
          style:padding-left="{0.7 + depth * 0.9}rem"
          onclick={() => onSelect(mailbox)}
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
    gap: 1px;
  }
  button {
    display: flex;
    width: 100%;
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
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 600;
  }
  :global([data-resolved-theme="dark"]) button.selected {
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
    background: var(--accent);
    color: var(--accent-fg);
    font-size: 0.75em;
    font-weight: 700;
    line-height: 1.35rem;
    text-align: center;
  }
</style>
