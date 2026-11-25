<script lang="ts">
  import {
    getThread,
    listMailboxes,
    listThreads,
    toCommandError,
    type Account,
    type EmailSummary,
    type EmailView,
    type Mailbox,
  } from "./api";
  import MailboxList from "./MailboxList.svelte";
  import MessageList from "./MessageList.svelte";
  import Reader from "./Reader.svelte";

  let { account, onLogout }: { account: Account; onLogout: () => void } = $props();

  const PAGE = 50;

  let mailboxes = $state<Mailbox[]>([]);
  let mailboxId = $state<string | null>(null);
  let items = $state<EmailSummary[]>([]);
  let total = $state<number | null>(null);
  let listLoading = $state(false);
  let threadId = $state<string | null>(null);
  let thread = $state<EmailView[] | null>(null);
  let threadLoading = $state(false);
  let error = $state<string | null>(null);

  // Responses for a folder/thread the user already left are dropped.
  let listToken = 0;
  let threadToken = 0;

  let current = $derived(mailboxes.find((m) => m.id === mailboxId) ?? null);

  async function loadMailboxes() {
    try {
      mailboxes = await listMailboxes();
      if (!mailboxId) {
        const inbox = mailboxes.find((m) => m.role === "inbox") ?? mailboxes[0];
        if (inbox) selectMailbox(inbox);
      }
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function selectMailbox(m: Mailbox) {
    mailboxId = m.id;
    items = [];
    total = null;
    threadId = null;
    thread = null;
    await loadPage(0);
  }

  async function loadPage(position: number) {
    if (!mailboxId) return;
    const token = ++listToken;
    listLoading = true;
    error = null;
    try {
      const page = await listThreads(mailboxId, position, PAGE);
      if (token !== listToken) return;
      // Guard against duplicates if the list shifted between pages.
      const seen = new Set(items.map((i) => i.id));
      items = position === 0 ? page.items : [...items, ...page.items.filter((i) => !seen.has(i.id))];
      total = page.total;
    } catch (e) {
      if (token === listToken) error = toCommandError(e).message;
    } finally {
      if (token === listToken) listLoading = false;
    }
  }

  async function selectThread(e: EmailSummary) {
    threadId = e.threadId;
    const token = ++threadToken;
    threadLoading = true;
    thread = null;
    try {
      const emails = await getThread(e.threadId);
      if (token === threadToken) thread = emails;
    } catch (err) {
      if (token === threadToken) error = toCommandError(err).message;
    } finally {
      if (token === threadToken) threadLoading = false;
    }
  }

  loadMailboxes();
</script>

<div class="layout">
  <aside class="sidebar">
    <div class="brand">Tern</div>
    <MailboxList {mailboxes} selectedId={mailboxId} onSelect={selectMailbox} />
    <footer>
      <div class="account" title={account.key}>{account.displayName}</div>
      <button class="secondary small" onclick={onLogout}>Sign out</button>
    </footer>
  </aside>

  <section class="list-pane" aria-label={current ? `${current.name} messages` : "Messages"}>
    <header class="pane-title">
      <h1>{current?.name ?? ""}</h1>
      <button
        class="secondary small"
        onclick={() => {
          loadMailboxes();
          loadPage(0);
        }}
        title="Refresh">↻</button
      >
    </header>
    {#if error}<p class="error pad" role="alert">{error}</p>{/if}
    <div class="scroll">
      <MessageList
        {items}
        {total}
        loading={listLoading}
        selectedThreadId={threadId}
        onSelect={selectThread}
        onLoadMore={() => loadPage(items.length)}
      />
    </div>
  </section>

  <section class="reader-pane">
    {#if thread}
      {#key threadId}
        <Reader emails={thread} />
      {/key}
    {:else if threadLoading}
      <p class="placeholder">Loading…</p>
    {:else}
      <p class="placeholder">Select a message to read it.</p>
    {/if}
  </section>
</div>

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(10rem, 15rem) minmax(16rem, 24rem) 1fr;
    height: 100vh;
  }
  .sidebar,
  .list-pane {
    display: flex;
    flex-direction: column;
    min-height: 0;
    border-right: 1px solid var(--border);
  }
  .sidebar {
    background: var(--bg);
  }
  .brand {
    padding: 0.9rem 0.75rem 0.4rem;
    font-weight: 700;
    font-size: 1.1rem;
    color: var(--accent);
  }
  .sidebar :global(nav) {
    flex: 1;
    overflow-y: auto;
  }
  footer {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.6rem 0.75rem;
    border-top: 1px solid var(--border);
  }
  .account {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 0.85em;
    color: var(--muted);
  }
  .list-pane,
  .reader-pane {
    background: var(--surface);
  }
  .pane-title {
    display: flex;
    align-items: center;
    padding: 0.7rem 0.9rem;
    border-bottom: 1px solid var(--border);
  }
  h1 {
    flex: 1;
    margin: 0;
    font-size: 1.05rem;
  }
  .scroll {
    flex: 1;
    overflow-y: auto;
  }
  .reader-pane {
    min-width: 0;
    min-height: 0;
  }
  .placeholder {
    display: grid;
    place-items: center;
    height: 100%;
    margin: 0;
    color: var(--muted);
  }
  .pad {
    padding: 0.5rem 0.9rem;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.85em;
  }
</style>
