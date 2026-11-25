<script lang="ts">
  import type { EmailSummary } from "./api";
  import { displayName, shortDate } from "./format";

  let {
    items,
    total,
    loading,
    selectedThreadId,
    onSelect,
    onLoadMore,
  }: {
    items: EmailSummary[];
    total: number | null;
    loading: boolean;
    selectedThreadId: string | null;
    onSelect: (e: EmailSummary) => void;
    onLoadMore: () => void;
  } = $props();

  let hasMore = $derived(total === null ? false : items.length < total);
  let sentinel = $state<HTMLElement | null>(null);

  // Load the next page when the end of the list scrolls into view.
  $effect(() => {
    if (!sentinel || !hasMore) return;
    const observer = new IntersectionObserver((entries) => {
      if (entries.some((e) => e.isIntersecting) && !loading) onLoadMore();
    });
    observer.observe(sentinel);
    return () => observer.disconnect();
  });

  function senders(e: EmailSummary): string {
    return e.from.length ? e.from.map(displayName).join(", ") : "(no sender)";
  }
</script>

<ul class="list" aria-label="Messages">
  {#each items as e (e.id)}
    <li>
      <button
        class="row"
        class:unread={!e.seen}
        class:selected={e.threadId === selectedThreadId}
        aria-current={e.threadId === selectedThreadId ? "true" : undefined}
        onclick={() => onSelect(e)}
      >
        <span class="top">
          <span class="from">{senders(e)}</span>
          {#if e.threadSize > 1}<span class="badge" aria-label="{e.threadSize} messages">{e.threadSize}</span>{/if}
          {#if e.hasAttachment}<span class="icon" title="Has attachments" aria-label="has attachments">📎</span>{/if}
          {#if e.flagged}<span class="icon flag" title="Flagged" aria-label="flagged">★</span>{/if}
          <time>{shortDate(e.receivedAt)}</time>
        </span>
        <span class="subject">{e.subject || "(no subject)"}</span>
        <span class="preview">{e.preview}</span>
      </button>
    </li>
  {:else}
    {#if !loading}
      <li class="empty">No messages</li>
    {/if}
  {/each}
  {#if hasMore}
    <li bind:this={sentinel} class="more">
      <button class="secondary" disabled={loading} onclick={onLoadMore}>
        {loading ? "Loading…" : "Load more"}
      </button>
    </li>
  {:else if loading}
    <li class="more">Loading…</li>
  {/if}
</ul>

<style>
  .list {
    list-style: none;
    margin: 0;
    padding: 0;
  }
  .row {
    display: grid;
    gap: 0.15rem;
    width: 100%;
    padding: 0.6rem 0.9rem;
    border: 0;
    border-bottom: 1px solid var(--border);
    border-radius: 0;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .row:hover {
    background: var(--hover);
  }
  .row.selected {
    background: var(--selected);
  }
  .top {
    display: flex;
    align-items: baseline;
    gap: 0.4rem;
  }
  .from {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .unread .from,
  .unread .subject {
    font-weight: 700;
  }
  .unread {
    box-shadow: inset 3px 0 0 var(--accent);
  }
  time,
  .preview {
    color: var(--muted);
    font-size: 0.85em;
  }
  .subject,
  .preview {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .badge {
    font-size: 0.75em;
    padding: 0 0.35rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    color: var(--muted);
  }
  .icon {
    font-size: 0.85em;
  }
  .flag {
    color: #d4a017;
  }
  .empty,
  .more {
    padding: 1rem;
    text-align: center;
    color: var(--muted);
  }
</style>
