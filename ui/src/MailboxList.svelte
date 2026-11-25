<script lang="ts">
  import type { Mailbox } from "./api";
  import { flattenMailboxes } from "./mailboxTree";

  let {
    mailboxes,
    selectedId,
    onSelect,
  }: { mailboxes: Mailbox[]; selectedId: string | null; onSelect: (m: Mailbox) => void } = $props();

  let nodes = $derived(flattenMailboxes(mailboxes));
</script>

<nav aria-label="Folders">
  <ul>
    {#each nodes as { mailbox, depth } (mailbox.id)}
      <li>
        <button
          class:selected={mailbox.id === selectedId}
          aria-current={mailbox.id === selectedId ? "true" : undefined}
          style:padding-left="{0.75 + depth * 1}rem"
          onclick={() => onSelect(mailbox)}
        >
          <span class="name">{mailbox.name}</span>
          {#if mailbox.unreadEmails > 0}
            <span class="count" aria-label="{mailbox.unreadEmails} unread">{mailbox.unreadEmails}</span>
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
    padding: 0.25rem 0;
  }
  button {
    display: flex;
    width: 100%;
    align-items: center;
    gap: 0.5rem;
    padding: 0.4rem 0.75rem;
    border: 0;
    border-radius: 0;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  button:hover {
    background: var(--hover);
  }
  button.selected {
    background: var(--selected);
    font-weight: 600;
  }
  .name {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .count {
    font-size: 0.8em;
    font-weight: 600;
    color: var(--accent);
  }
</style>
