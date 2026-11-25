<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    connectionStatus,
    emailAction,
    getThread,
    listMailboxes,
    listThreads,
    onAppEvent,
    pendingActions,
    toCommandError,
    type ConnStatus,
    type Account,
    type EmailSummary,
    type EmailView,
    type Mailbox,
  } from "./api";
  import MailboxList from "./MailboxList.svelte";
  import MessageList from "./MessageList.svelte";
  import Reader, { type ReaderAction } from "./Reader.svelte";
  import Composer from "./Composer.svelte";
  import {
    editServerDraft,
    listDrafts,
    searchMail,
    newDraft,
    type ComposeContext,
    type ComposeKind,
    type Draft,
  } from "./api";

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
  let threadError = $state<string | null>(null);
  let error = $state<string | null>(null);
  let status = $state<ConnStatus>({ state: "connecting" });
  let pending = $state(0);
  // Active search (null = browsing the folder).
  let search = $state<{ query: string; scope: "folder" | "all"; offline: boolean } | null>(null);
  let searchText = $state("");
  let compose = $state<{ draft: Draft; context: ComposeContext | null; kind: ComposeKind | null } | null>(null);
  let localDrafts = $state<Draft[]>([]);
  const unsynced = $derived(localDrafts.filter((d) => !d.serverEmailId));

  const refreshDrafts = () => listDrafts().then((d) => (localDrafts = d)).catch(() => {});

  async function startCompose(kind: ComposeKind | null, emailId?: string) {
    try {
      const nd = await newDraft(kind ?? undefined, emailId, emailId ? threadId ?? undefined : undefined);
      compose = { ...nd, kind };
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  function closeCompose(sent: boolean) {
    compose = null;
    if (sent) showToast("Message sent.", false);
    refreshDrafts();
    if (threadId) loadThread(threadId, false);
  }
  let toast = $state<string | null>(null);
  let toastIsError = $state(true);
  let toastTimer: ReturnType<typeof setTimeout> | undefined;

  function showToast(message: string, isError = true) {
    toast = message;
    toastIsError = isError;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => (toast = null), 8000);
  }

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
    search = null;
    searchText = "";
    items = [];
    total = null;
    threadId = null;
    thread = null;
    await loadPage(0);
  }

  async function loadPage(position: number, limit = PAGE) {
    if (!mailboxId) return;
    const token = ++listToken;
    listLoading = true;
    error = null;
    try {
      let page: { items: EmailSummary[]; total: number | null };
      if (search) {
        const r = await searchMail(search.query, search.scope === "folder" ? mailboxId : null, position, limit);
        if (token === listToken && search) search.offline = r.offline;
        page = r;
      } else {
        page = await listThreads(mailboxId, position, limit);
      }
      if (token !== listToken) return;
      // Guard against duplicates if the list shifted between pages.
      const seen = new Set(items.map((i) => i.id));
      const fresh = page.items.filter((i) => !seen.has(i.id));
      items = position === 0 ? page.items : [...items, ...fresh];
      // If a "load more" brought nothing new, stop asking (counts can disagree).
      total = position > 0 && fresh.length === 0 ? items.length : page.total;
    } catch (e) {
      if (token === listToken) error = toCommandError(e).message;
    } finally {
      if (token === listToken) listLoading = false;
    }
  }

  /** The mailbox actions on a row apply to: the folder, or (searching all mail) the row's own. */
  function actionMailbox(row: EmailSummary | undefined): string | null {
    if (search?.scope === "all" && row) return row.mailboxIds.includes(mailboxId ?? "") ? mailboxId : (row.mailboxIds[0] ?? null);
    return mailboxId;
  }

  function runSearch(scope: "folder" | "all" = search?.scope ?? "folder") {
    const query = searchText.trim();
    if (!query) return clearSearch();
    search = { query, scope, offline: false };
    items = [];
    total = null;
    threadId = null;
    thread = null;
    void loadPage(0);
  }

  function clearSearch() {
    search = null;
    searchText = "";
    items = [];
    total = null;
    void loadPage(0);
  }

  async function selectThread(e: EmailSummary) {
    threadId = e.threadId;
    thread = null;
    threadError = null;
    const mb = actionMailbox(e);
    if (!e.seen && mb) {
      // Opening marks the conversation read (queued; works offline).
      run({ type: "markRead", threadIds: [e.threadId], mailboxId: mb, seen: true });
    }
    await loadThread(e.threadId, true);
  }

  async function run(action: Parameters<typeof emailAction>[0]) {
    try {
      await emailAction(action);
    } catch (err) {
      showToast(toCommandError(err).message);
    }
  }

  async function onReaderAction(a: ReaderAction) {
    if (a.kind === "compose") return startCompose(a.compose, a.emailId);
    if (a.kind === "editDraft") {
      if (!threadId) return;
      try {
        compose = { draft: await editServerDraft(a.emailId, threadId), context: null, kind: null };
      } catch (e) {
        showToast(toCommandError(e).message);
      }
      return;
    }
    const actionBox = actionMailbox(items.find((x) => x.threadId === threadId));
    if (!threadId || !actionBox) return;
    const base = { threadIds: [threadId], mailboxId: actionBox };
    const leaves = a.kind === "archive" || a.kind === "delete" || a.kind === "move";
    let next: EmailSummary | null = null;
    if (leaves) {
      // The conversation leaves this folder: open the next one in the list.
      const i = items.findIndex((x) => x.threadId === threadId);
      next = items[i + 1] ?? items[i - 1] ?? null;
      threadId = null;
      thread = null;
    }
    if (a.kind === "archive") await run({ type: "archive", ...base });
    else if (a.kind === "delete") await run({ type: "delete", ...base });
    else if (a.kind === "move") await run({ type: "move", ...base, toMailboxId: a.to });
    else if (a.kind === "unread") await run({ type: "markRead", ...base, seen: false });
    else if (a.kind === "flag") await run({ type: "flag", ...base, flagged: a.flagged });
    if (next) await selectThread(next);
  }

  async function loadThread(id: string, showSpinner: boolean) {
    const token = ++threadToken;
    if (showSpinner) threadLoading = true;
    try {
      const emails = await getThread(id);
      if (token === threadToken) {
        thread = emails;
        threadError = null;
      }
    } catch (err) {
      // Keep showing a loaded thread if only a background refresh failed.
      if (token === threadToken && (showSpinner || !thread)) threadError = toCommandError(err).message;
    } finally {
      if (token === threadToken) threadLoading = false;
    }
  }

  // Refresh from the cache when the background sync changed something.
  async function refresh(emailsChanged: boolean) {
    await loadMailboxes();
    if (mailboxId && emailsChanged) await loadPage(0, Math.max(PAGE, items.length));
    if (threadId && emailsChanged) await loadThread(threadId, false);
  }

  const updatePending = () => pendingActions().then((n) => (pending = n)).catch(() => {});

  const unlisten = onAppEvent((e) => {
    if (e.type === "status") status = e.status;
    else if (e.type === "synced") refresh(e.emails || e.threads);
    else if (e.type === "actionFailed") showToast(e.message);
    if (e.type === "status" || e.type === "synced") {
      updatePending();
      refreshDrafts();
    }
  });
  onDestroy(() => {
    unlisten.then((f) => f());
    clearTimeout(toastTimer);
  });
  updatePending();
  refreshDrafts();

  connectionStatus().then((s) => (status = s));
  loadMailboxes();
</script>

<div class="layout">
  <aside class="sidebar">
    <div class="brand">Tern</div>
    <button class="new" onclick={() => startCompose(null)}>✎ New message</button>
    <MailboxList {mailboxes} selectedId={mailboxId} onSelect={selectMailbox} />
    {#if unsynced.length}
      <div class="local-drafts">
        <div class="label" title="Saved on this device; they reach the server's Drafts when you're online">
          Not yet synced
        </div>
        {#each unsynced as d (d.id)}
          <button class="local" onclick={() => (compose = { draft: d, context: null, kind: null })}>
            ✎ {d.subject || "(no subject)"}
          </button>
        {/each}
      </div>
    {/if}
    <footer>
      <div class="account" title={account.key}>{account.displayName}</div>
      <button class="secondary small" onclick={onLogout}>Sign out</button>
    </footer>
  </aside>

  <section class="list-pane" aria-label={current ? `${current.name} messages` : "Messages"}>
    <form
      class="search"
      role="search"
      onsubmit={(e) => {
        e.preventDefault();
        runSearch();
      }}
    >
      <input
        type="search"
        bind:value={searchText}
        placeholder="Search mail"
        title={'Words or "phrases", plus from: to: subject: has:attachment is:unread is:read is:flagged before:YYYY-MM-DD after:YYYY-MM-DD'}
        aria-label="Search mail"
        onkeydown={(e) => e.key === "Escape" && clearSearch()}
      />
      {#if search}
        <button type="button" class="secondary small" onclick={clearSearch} aria-label="Clear search">✕</button>
      {/if}
    </form>
    <header class="pane-title">
      {#if search}
        <h1>Results</h1>
        <div class="scope" role="group" aria-label="Search in">
          <button
            class="small"
            class:secondary={search.scope !== "folder"}
            aria-pressed={search.scope === "folder"}
            onclick={() => runSearch("folder")}>{current?.name ?? "Folder"}</button
          >
          <button
            class="small"
            class:secondary={search.scope !== "all"}
            aria-pressed={search.scope === "all"}
            onclick={() => runSearch("all")}>All mail</button
          >
        </div>
      {:else}
        <h1>{current?.name ?? ""}</h1>
      {/if}
      <button
        class="secondary small"
        onclick={() => {
          loadMailboxes();
          loadPage(0);
        }}
        title="Refresh">↻</button
      >
    </header>
    {#if status.state === "offline"}
      <p class="status pad" role="status" title={status.message}>
        Offline: showing saved mail. Reconnecting automatically…
        {#if pending > 0}
          {pending} {pending === 1 ? "change" : "changes"} waiting to sync.
        {/if}
      </p>
    {:else if status.state === "connecting"}
      <p class="status pad" role="status">Connecting…</p>
    {/if}
    {#if search?.offline}
      <p class="status pad" role="status">Searching mail saved on this device only.</p>
    {/if}
    {#if error}<p class="error pad" role="alert">{error}</p>{/if}
    {#if toast}
      <p class="pad toast" class:error={toastIsError} class:status={!toastIsError} role={toastIsError ? "alert" : "status"}>
        {toast}
      </p>
    {/if}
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
    {#if compose}
      {#key compose.draft.id}
        <Composer
          initial={compose.draft}
          context={compose.context}
          kind={compose.kind}
          online={status.state === "online"}
          onClose={closeCompose}
        />
      {/key}
    {:else if thread}
      {#key threadId}
        <Reader
          emails={thread}
          {mailboxes}
          mailbox={current}
          onRemoteAllowed={() => threadId && loadThread(threadId, false)}
          onAction={onReaderAction}
        />
      {/key}
    {:else if threadLoading}
      <p class="placeholder">Loading…</p>
    {:else if threadId && threadError}
      <p class="placeholder">{threadError}</p>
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
  .new {
    margin: 0.2rem 0.75rem 0.5rem;
  }
  .local-drafts {
    border-top: 1px solid var(--border);
    padding: 0.4rem 0;
  }
  .local-drafts .label {
    padding: 0.2rem 0.75rem;
    font-size: 0.8em;
    color: var(--muted);
  }
  .local {
    display: block;
    width: 100%;
    padding: 0.3rem 0.75rem;
    border: 0;
    border-radius: 0;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .local:hover {
    background: var(--hover);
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
  .search {
    display: flex;
    gap: 0.4rem;
    padding: 0.6rem 0.9rem 0;
  }
  .search input {
    flex: 1;
    min-width: 0;
    font: inherit;
    font-size: 0.9em;
    padding: 0.4rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--fg);
  }
  .scope {
    display: flex;
    gap: 0.3rem;
    margin-right: 0.4rem;
  }
  .status {
    margin: 0;
    font-size: 0.85em;
    color: var(--muted);
    background: var(--hover);
    border-bottom: 1px solid var(--border);
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.85em;
  }
</style>
