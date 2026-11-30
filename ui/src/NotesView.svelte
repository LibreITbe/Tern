<script lang="ts">
  // Mail › Notes: every conversation note of your own accounts, newest first,
  // searchable; a card opens its conversation.
  import type { NoteRow, Row } from "./api";
  import { accountOf, accounts } from "./accounts.svelte";
  import { shortDate } from "./format";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { conversationNotes, notes, startNotes } from "./notes.svelte";

  let { onOpen }: { onOpen: (row: Row) => void } = $props();

  startNotes();
  let query = $state("");
  const several = $derived(accounts.list.filter((a) => !a.sharedFrom).length > 1);
  const shown = $derived.by(() => {
    const words = query.toLowerCase().split(/\s+/).filter(Boolean);
    return conversationNotes().filter((n) => words.every((w) => `${n.text} ${n.subject}`.toLowerCase().includes(w)));
  });

  const open = (n: NoteRow) => n.newest && onOpen({ ...n.newest, account: n.account });
</script>

<section class="wide-view notes-view" aria-label={t("Notes")}>
  <header class="bar">
    <div>
      <h1>{t("Notes")}</h1>
      <p class="hint">{t("Your private notes on conversations. Only you see them; they're kept in your Files.")}</p>
    </div>
    <input type="search" spellcheck="false" bind:value={query} placeholder={t("Search notes")} aria-label={t("Search notes")} />
  </header>
  <div class="scroll">
    {#if !notes.loaded}
      <p class="placeholder">{t("Loading…")}</p>
    {:else if !conversationNotes().length}
      <p class="placeholder">{t("No notes yet. Open a conversation and use the note button to add one.")}</p>
    {:else if !shown.length}
      <p class="placeholder">{t("No notes match.")}</p>
    {:else}
      <p class="count">{tn("{n} note", "{n} notes", shown.length)}</p>
      <ul>
        {#each shown as n (n.account + n.threadId)}
          <li style:--acc={accountOf(n.account)?.color}>
            <button class="card" disabled={!n.newest} title={n.newest ? t("Open conversation") : t("This conversation isn't on this device yet")} onclick={() => open(n)}>
              <span class="head">
                {#if several}<span class="dot"></span>{/if}
                <strong>{n.subject || t("(no subject)")}</strong>
                <time>{shortDate(Math.floor(n.updated / 1000))}</time>
              </span>
              <span class="text"><Icon name="note" size={14} />{n.text}</span>
            </button>
          </li>
        {/each}
      </ul>
    {/if}
  </div>
</section>

<style>
  .bar {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 1rem;
    padding: 1.1rem 1.3rem 0.6rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint {
    margin: 0.2rem 0 0;
    color: var(--muted);
  }
  .bar input {
    width: min(18rem, 40%);
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 0.3rem 1rem 1.2rem;
  }
  .placeholder {
    margin: 2rem 0.4rem;
    color: var(--muted);
  }
  .count {
    margin: 0 0.4rem 0.4rem;
    color: var(--muted);
    font-size: 0.85em;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(18rem, 1fr));
    gap: 0.6rem;
  }
  .card {
    display: grid;
    gap: 0.4rem;
    width: 100%;
    height: 100%;
    padding: 0.7rem 0.85rem;
    border: 1px solid color-mix(in srgb, #eab308 40%, transparent);
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #eab308 9%, transparent);
    color: var(--fg);
    box-shadow: none;
    font-weight: normal;
    text-align: left;
    align-content: start;
  }
  .card:hover:not(:disabled) {
    background: color-mix(in srgb, #eab308 16%, transparent);
  }
  .head {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
  }
  .head strong {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  time {
    flex: none;
    color: var(--muted);
    font-size: 0.82em;
  }
  .dot {
    flex: none;
    width: 0.5rem;
    height: 0.5rem;
    border-radius: 50%;
    background: var(--acc);
  }
  .text {
    display: flex;
    gap: 0.4rem;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    display: -webkit-box;
    -webkit-line-clamp: 6;
    line-clamp: 6;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }
  .text :global(svg) {
    color: #ca8a04;
    margin-right: 0.3rem;
    vertical-align: -0.15em;
  }
  /* Phone layout: the title is in the bar above (MailView). */
  :global(:root[data-compact]) h1 {
    display: none;
  }
</style>
