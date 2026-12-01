<script lang="ts">
  // Mail › Clean up: who fills the Inbox, most mail first, with one-click
  // archive / delete of everything from a sender, unsubscribe, or a rule.
  // Counted on the server (newest 3000 Inbox messages per account).
  import { clearSender, inboxSenders, toCommandError, unsubscribeSender, type BigRow, type CleanupList, type SenderRow } from "./api";
  import BiggestMail from "./BiggestMail.svelte";
  import { accountOf, accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";

  let {
    tab,
    onToast,
    onRule,
    onOpen,
  }: {
    /** The tab to start on ("size" from the storage bar in the sidebar). */
    tab?: "senders" | "size";
    onToast: (message: string, isError?: boolean) => void;
    /** "Always archive/delete mail from …" (opens the rule dialog). */
    onRule: (account: string, sender: string) => void;
    /** Open a message (Biggest messages). */
    onOpen: (row: BigRow) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let view = $state<"senders" | "size">(tab ?? "senders");
  $effect(() => {
    if (tab) view = tab;
  });
  let sendersAsked = false;
  $effect(() => {
    if (view === "senders" && !sendersAsked) {
      sendersAsked = true;
      void load();
    }
  });

  let data = $state<CleanupList | null>(null);
  let error = $state<string | null>(null);
  let busy = $state<Record<string, string>>({});
  /** Asking "Unsubscribe from …?" for this row. */
  let confirming = $state<string | null>(null);
  const several = $derived(accounts.list.filter((a) => !a.sharedFrom).length > 1);

  async function load() {
    error = null;
    try {
      data = await inboxSenders();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  const rowKey = (r: SenderRow) => r.account + "|" + r.email;

  async function clear(r: SenderRow, del: boolean) {
    busy = { ...busy, [rowKey(r)]: del ? "delete" : "archive" };
    try {
      const n = await clearSender(r.account, r.email, del);
      if (data) data = { ...data, senders: data.senders.filter((x) => x !== r) };
      onToast(del ? tn("{n} message moved to Trash.", "{n} messages moved to Trash.", n) : tn("{n} message archived.", "{n} messages archived.", n), false);
    } catch (e) {
      onToast(toCommandError(e).message);
    } finally {
      const { [rowKey(r)]: _, ...rest } = busy;
      busy = rest;
    }
  }

  async function leave(r: SenderRow) {
    confirming = null;
    busy = { ...busy, [rowKey(r)]: "unsubscribe" };
    try {
      const outcome = await unsubscribeSender(r.account, r.email);
      onToast(outcome === "unsubscribed" ? t("Unsubscribed.") : t("The unsubscribe page opened in your browser."), false);
      if (data) data = { ...data, senders: data.senders.map((x) => (x === r ? { ...x, list: false } : x)) };
    } catch (e) {
      onToast(toCommandError(e).message);
    } finally {
      const { [rowKey(r)]: _, ...rest } = busy;
      busy = rest;
    }
  }
</script>

<section class="wide-view cleanup" aria-label={t("Clean up")}>
  <header class="bar">
    <div>
      <h1>{t("Clean up")}</h1>
      <p class="hint">
        {#if view === "size"}
          {t("What takes the most room on your server, biggest first.")}
        {:else if data}
          {t("Who sends the most mail to your inbox (the newest {n} messages).", { n: data.scanned })}
        {:else}
          {t("Counting who sends the most mail to your inbox…")}
        {/if}
      </p>
    </div>
    {#if view === "senders"}
      <button class="ghost" aria-label={t("Count again")} title={t("Count again")} onclick={() => ((data = null), void load())}><Icon name="refresh" /></button>
    {/if}
  </header>
  <div class="tabs" role="tablist">
    <button role="tab" aria-selected={view === "senders"} class:on={view === "senders"} onclick={() => (view = "senders")}>{t("Who sends the most")}</button>
    <button role="tab" aria-selected={view === "size"} class:on={view === "size"} onclick={() => (view = "size")}>{t("Biggest messages")}</button>
  </div>
  <div class="scroll">
    {#if view === "size"}
      <BiggestMail {onToast} {onOpen} />
    {:else if error}
      <p class="error" role="alert">{error}</p>
    {:else if !data}
      <p class="placeholder">{t("Loading…")}</p>
    {:else if !data.senders.length}
      <p class="placeholder">{t("Your inbox is empty.")}</p>
    {:else}
      {#if data.offline.length}
        <p class="hint">{t("Some accounts are offline and weren't counted.")}</p>
      {/if}
      <ul>
        {#each data.senders as r (rowKey(r))}
          {@const b = busy[rowKey(r)]}
          <li style:--acc={accountOf(r.account)?.color}>
            <Avatar address={{ name: r.name, email: r.email }} size={34} />
            <div class="who">
              <strong>{r.name ?? r.email}</strong>
              <span>
                {#if several}<span class="dot" title={accountOf(r.account)?.username}></span>{/if}
                {r.name ? `${r.email} · ` : ""}{t("latest {date}", { date: shortDate(r.newestAt) })}
              </span>
            </div>
            <div class="count" title={tn("{n} unread", "{n} unread", r.unread)}>
              <strong>{r.count}</strong>
              {#if r.unread}<span>{tn("{n} unread", "{n} unread", r.unread)}</span>{/if}
            </div>
            <div class="actions">
              {#if confirming === rowKey(r)}
                <span class="ask">{t("Unsubscribe?")}</span>
                <button class="small danger" onclick={() => void leave(r)}>{t("Unsubscribe")}</button>
                <button class="small secondary" onclick={() => (confirming = null)}>{t("Cancel")}</button>
              {:else}
                {#if r.list}
                  <button class="small secondary" disabled={!!b} onclick={() => (confirming = rowKey(r))}>{t("Unsubscribe")}</button>
                {/if}
                <button class="small secondary" disabled={!!b} onclick={() => void clear(r, false)}>
                  <Icon name="archive" size={15} />{b === "archive" ? t("Archiving…") : t("Archive all")}
                </button>
                <button class="ghost" disabled={!!b} aria-label={t("Delete all")} title={t("Delete all")} onclick={() => void clear(r, true)}><Icon name="trash" size={16} /></button>
                <button class="ghost" disabled={!!b} aria-label={t("Make a rule")} title={t("Make a rule")} onclick={() => onRule(r.account, r.email)}><Icon name="filter" size={16} /></button>
              {/if}
            </div>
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
  .tabs {
    display: flex;
    gap: 0.3rem;
    padding: 0 1.3rem 0.5rem;
  }
  .tabs button {
    padding: 0.3rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background: none;
    color: var(--muted);
    cursor: pointer;
  }
  .tabs button.on {
    border-color: var(--accent);
    background: var(--accent-soft);
    color: var(--fg);
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 0.3rem 0.8rem 1.2rem;
  }
  .placeholder,
  .error {
    margin: 2rem 1rem;
    color: var(--muted);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 2px;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    padding: 0.55rem 0.6rem;
    border-radius: var(--radius-sm);
  }
  li:hover {
    background: var(--hover);
  }
  .who {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .who > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who span {
    color: var(--muted);
    font-size: 0.85em;
  }
  .dot {
    display: inline-block;
    width: 0.5rem;
    height: 0.5rem;
    margin-right: 0.3rem;
    border-radius: 50%;
    background: var(--acc);
  }
  .count {
    display: grid;
    justify-items: end;
    min-width: 4.5rem;
  }
  .count strong {
    font-size: 1.15em;
    font-variant-numeric: tabular-nums;
  }
  .count span {
    color: var(--muted);
    font-size: 0.78em;
    white-space: nowrap;
  }
  .actions {
    display: flex;
    align-items: center;
    gap: 0.3rem;
    flex-shrink: 0;
  }
  .ask {
    color: var(--muted);
    font-size: 0.9em;
  }
  /* By the window, not measured: nothing in the page depends on its own width
     (see the wide-view note in MailView). */
  @media (max-width: 70rem) {
    .count span {
      display: none;
    }
  }
  /* Phone layout: the title is in the bar above (MailView). */
  :global(:root[data-compact]) h1 {
    display: none;
  }
</style>
