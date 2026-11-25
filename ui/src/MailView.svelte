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
  import Avatar from "./Avatar.svelte";
  import Icon from "./Icon.svelte";
  import Settings from "./Settings.svelte";
  import { prefs } from "./settings.svelte";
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
  let reader = $state<Reader | null>(null);
  let searchInput = $state<HTMLInputElement | null>(null);
  let menuOpen = $state(false);
  let settingsOpen = $state(false);
  let shortcutsOpen = $state(false);
  let markReadTimer: ReturnType<typeof setTimeout> | undefined;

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
    compose = null;
    clearTimeout(markReadTimer);
    const mb = actionMailbox(e);
    if (!e.seen && mb) {
      // Opening marks the conversation read (queued; works offline), per preference.
      const mark = () => run({ type: "markRead", threadIds: [e.threadId], mailboxId: mb, seen: true });
      if (prefs.value.markRead === "immediately") mark();
      else if (prefs.value.markRead === "afterDelay")
        markReadTimer = setTimeout(() => threadId === e.threadId && mark(), prefs.value.markReadDelay * 1000);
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
    else if (a.kind === "unread") {
      clearTimeout(markReadTimer);
      await run({ type: "markRead", ...base, seen: false });
    } else if (a.kind === "read") await run({ type: "markRead", ...base, seen: true });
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
    clearTimeout(markReadTimer);
  });

  // --- keyboard shortcuts ----------------------------------------------------------

  const SHORTCUTS: [string, string][] = [
    ["c", "New message"],
    ["r", "Reply"],
    ["a", "Reply all"],
    ["f", "Forward"],
    ["j / k", "Next / previous conversation"],
    ["e", "Archive"],
    ["#  or  Delete", "Delete"],
    ["s", "Flag / unflag"],
    ["u", "Mark unread"],
    ["/", "Search"],
    ["Ctrl+Enter", "Send (while writing)"],
    ["Esc", "Close / clear search"],
    [",", "Settings"],
    ["?", "This list"],
  ];

  function typing(target: EventTarget | null): boolean {
    const el = target as HTMLElement | null;
    return !!el && (el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName));
  }

  function moveSelection(step: number) {
    if (!items.length) return;
    const i = items.findIndex((x) => x.threadId === threadId);
    const next = items[i < 0 ? 0 : Math.min(Math.max(i + step, 0), items.length - 1)];
    if (next && next.threadId !== threadId) void selectThread(next);
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      if (shortcutsOpen) shortcutsOpen = false;
      else if (menuOpen) menuOpen = false;
      return;
    }
    if (settingsOpen || e.ctrlKey || e.metaKey || e.altKey || typing(e.target)) return;
    const openId = reader?.openEmailId() ?? null;
    const flagged = thread?.some((m) => m.flagged) ?? false;
    const handlers: Record<string, () => unknown> = {
      c: () => startCompose(null),
      r: () => openId && startCompose("reply", openId),
      a: () => openId && startCompose("replyAll", openId),
      f: () => openId && startCompose("forward", openId),
      j: () => moveSelection(1),
      k: () => moveSelection(-1),
      e: () => thread && onReaderAction({ kind: "archive" }),
      "#": () => thread && onReaderAction({ kind: "delete" }),
      Delete: () => thread && current?.role !== "trash" && onReaderAction({ kind: "delete" }),
      s: () => thread && onReaderAction({ kind: "flag", flagged: !flagged }),
      u: () => thread && onReaderAction({ kind: "unread" }),
      "/": () => searchInput?.focus(),
      ",": () => (settingsOpen = true),
      "?": () => (shortcutsOpen = !shortcutsOpen),
    };
    const handler = handlers[e.key];
    if (handler && !compose) {
      e.preventDefault();
      handler();
    } else if (handler && (e.key === "c" || e.key === "?" || e.key === ",")) {
      e.preventDefault();
      handler();
    }
  }
  updatePending();
  refreshDrafts();

  connectionStatus().then((s) => (status = s));
  loadMailboxes();
</script>

<svelte:window onkeydown={onKeydown} />

<div class="layout">
  <aside class="sidebar">
    <div class="brand">
      <span class="logo" aria-hidden="true">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"
          ><path d="M2 9c4-1 7 0 10 4 3-4 6-5 10-4-3 1-6 3-8 7l-2 3-2-3C8 12 5 10 2 9z" /></svg
        >
      </span>
      Tern
      <span class="conn {status.state}" title={status.state === "offline" ? `Offline: ${status.message}` : status.state === "online" ? "Connected" : "Connecting…"}></span>
    </div>
    <button class="new" onclick={() => startCompose(null)} title="New message (c)"><Icon name="compose" size={17} />New message</button>
    <MailboxList {mailboxes} selectedId={mailboxId} onSelect={selectMailbox} />
    {#if unsynced.length}
      <div class="local-drafts">
        <div class="label" title="Saved on this device; they reach the server's Drafts when you're online">
          Not yet synced
        </div>
        {#each unsynced as d (d.id)}
          <button class="local" onclick={() => (compose = { draft: d, context: null, kind: null })}>
            <Icon name="drafts" size={15} /><span>{d.subject || "(no subject)"}</span>
          </button>
        {/each}
      </div>
    {/if}
    <footer>
      {#if menuOpen}
        <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
        <div class="menu-catcher" onclick={() => (menuOpen = false)}></div>
        <div class="menu" role="menu">
          <div class="menu-head">
            <strong>{account.displayName || account.username}</strong>
            {#if account.displayName && account.displayName !== account.username}<span>{account.username}</span>{/if}
          </div>
          <button role="menuitem" onclick={() => ((menuOpen = false), (settingsOpen = true))}>
            <Icon name="settings" size={16} />Settings<kbd>,</kbd>
          </button>
          <button role="menuitem" onclick={() => ((menuOpen = false), (shortcutsOpen = true))}>
            <Icon name="keyboard" size={16} />Keyboard shortcuts<kbd>?</kbd>
          </button>
          <hr />
          <button role="menuitem" class="danger-item" onclick={() => ((menuOpen = false), onLogout())}>
            <Icon name="logout" size={16} />Sign out
          </button>
        </div>
      {/if}
      <button class="account" aria-haspopup="menu" aria-expanded={menuOpen} onclick={() => (menuOpen = !menuOpen)} title={account.key}>
        <Avatar address={{ name: account.displayName, email: account.username }} size={30} />
        <span class="who">
          {#if account.displayName && account.displayName !== account.username}
            <span class="name">{account.displayName}</span>
          {/if}
          <span class="mail" class:only={account.displayName === account.username}>{account.username}</span>
        </span>
        <Icon name="chevron" size={15} />
      </button>
      <button class="ghost gear" aria-label="Settings" title="Settings (,)" onclick={() => (settingsOpen = true)}>
        <Icon name="settings" size={18} />
      </button>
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
      <Icon name="search" size={16} />
      <input
        type="search"
        bind:this={searchInput}
        bind:value={searchText}
        placeholder="Search mail  ( / )"
        title={'Words or "phrases", plus from: to: subject: has:attachment is:unread is:read is:flagged before:YYYY-MM-DD after:YYYY-MM-DD'}
        aria-label="Search mail"
        onkeydown={(e) => {
          if (e.key === "Escape") {
            clearSearch();
            searchInput?.blur();
          }
        }}
      />
      {#if search}
        <button type="button" class="ghost clear" onclick={clearSearch} aria-label="Clear search"><Icon name="close" size={15} /></button>
      {/if}
    </form>
    <header class="pane-title">
      {#if search}
        <h1>Results</h1>
        <div class="scope segmented" role="group" aria-label="Search in">
          <button aria-pressed={search.scope === "folder"} onclick={() => runSearch("folder")}>{current?.name ?? "Folder"}</button>
          <button aria-pressed={search.scope === "all"} onclick={() => runSearch("all")}>All mail</button>
        </div>
      {:else}
        <h1>{current?.name ?? ""}</h1>
      {/if}
      <button
        class="ghost"
        aria-label="Refresh"
        onclick={() => {
          loadMailboxes();
          loadPage(0);
        }}
        title="Refresh"><Icon name="refresh" size={16} /></button
      >
    </header>
    {#if status.state === "offline"}
      <p class="status pad" role="status" title={status.message}>
        <Icon name="offline" size={14} /> Offline: showing saved mail. Reconnecting automatically…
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
          bind:this={reader}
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
      <div class="placeholder empty-state">
        <Icon name="mail" size={56} />
        <p>Select a conversation to read it.</p>
        <p class="tip">Tip: press <kbd>?</kbd> for keyboard shortcuts.</p>
      </div>
    {/if}
  </section>
</div>

{#if settingsOpen}
  <Settings {account} {status} onClose={() => (settingsOpen = false)} onLogout={() => ((settingsOpen = false), onLogout())} />
{/if}

{#if shortcutsOpen}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={() => (shortcutsOpen = false)}>
    <div class="shortcuts" role="dialog" aria-modal="true" aria-label="Keyboard shortcuts">
      <h2>Keyboard shortcuts</h2>
      <dl>
        {#each SHORTCUTS as [keys, what] (keys)}
          <dt>{#each keys.split(/\s+/) as k, i (i)}{#if k === "/" && keys.includes(" / ")}<span class="or">/</span>{:else if k === "or"}<span class="or">or</span>{:else}<kbd>{k}</kbd>{/if}{/each}</dt>
          <dd>{what}</dd>
        {/each}
      </dl>
    </div>
  </div>
{/if}

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(12rem, 15.5rem) minmax(18rem, 26rem) 1fr;
    height: 100vh;
    background: var(--bg);
  }
  .sidebar {
    display: flex;
    flex-direction: column;
    min-height: 0;
    background: var(--sidebar);
  }
  .brand {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    padding: 1rem 1.1rem 0.8rem;
    font-weight: 700;
    font-size: 1.1rem;
    letter-spacing: -0.01em;
  }
  .logo {
    display: grid;
    place-items: center;
    width: 1.9rem;
    height: 1.9rem;
    border-radius: 9px;
    color: #fff;
    background: linear-gradient(135deg, var(--accent), color-mix(in srgb, var(--accent) 55%, #22d3ee));
  }
  .conn {
    width: 0.5rem;
    height: 0.5rem;
    margin-left: auto;
    border-radius: 50%;
    background: #f59e0b;
  }
  .conn.online {
    background: var(--ok);
  }
  .conn.offline,
  .conn.stopped {
    background: var(--faint);
  }
  .new {
    margin: 0.2rem 0.75rem 0.8rem;
    padding: 0.65rem 1rem;
    border-radius: var(--radius);
    box-shadow: 0 4px 14px color-mix(in srgb, var(--accent) 30%, transparent);
  }
  .sidebar :global(nav) {
    flex: 1;
    overflow-y: auto;
  }
  .local-drafts {
    padding: 0.5rem 0.6rem;
    border-top: 1px solid var(--border);
  }
  .local-drafts .label {
    padding: 0.2rem 0.7rem;
    font-size: 0.75em;
    font-weight: 600;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--faint);
  }
  .local {
    display: flex;
    justify-content: flex-start;
    gap: 0.6rem;
    width: 100%;
    padding: 0.4rem 0.7rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .local span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .local:hover {
    background: var(--hover);
  }
  footer {
    position: relative;
    display: flex;
    align-items: center;
    gap: 0.25rem;
    padding: 0.6rem;
    border-top: 1px solid var(--border);
  }
  .account {
    flex: 1;
    min-width: 0;
    justify-content: flex-start;
    gap: 0.6rem;
    padding: 0.35rem 0.5rem;
    background: transparent;
    color: var(--muted);
    font-weight: normal;
    text-align: left;
  }
  .account:hover,
  .account[aria-expanded="true"] {
    background: var(--hover);
    color: var(--fg);
  }
  .who {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .who span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who .name {
    color: var(--fg);
    font-weight: 600;
    font-size: 0.92em;
  }
  .who .mail {
    font-size: 0.78em;
  }
  .who .mail.only {
    color: var(--fg);
    font-size: 0.88em;
    font-weight: 500;
  }
  .menu-catcher {
    position: fixed;
    inset: 0;
    z-index: 20;
  }
  .menu {
    position: absolute;
    left: 0.6rem;
    width: 15rem;
    white-space: nowrap;
    bottom: calc(100% + 0.3rem);
    z-index: 21;
    display: grid;
    padding: 0.35rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.15s var(--ease);
  }
  .menu-head {
    display: grid;
    padding: 0.5rem 0.6rem 0.6rem;
    margin-bottom: 0.2rem;
    border-bottom: 1px solid var(--border);
  }
  .menu-head span {
    color: var(--muted);
    font-size: 0.85em;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .menu button {
    justify-content: flex-start;
    gap: 0.6rem;
    padding: 0.5rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
  }
  .menu button:hover {
    background: var(--hover);
  }
  .menu kbd {
    margin-left: auto;
  }
  .menu hr {
    width: 100%;
    margin: 0.25rem 0;
    border: 0;
    border-top: 1px solid var(--border);
  }
  .danger-item {
    color: var(--danger) !important;
  }
  .list-pane {
    display: flex;
    flex-direction: column;
    min-height: 0;
    margin: 0.5rem 0 0.5rem;
    border: 1px solid var(--border);
    border-right: 0;
    border-radius: var(--radius) 0 0 var(--radius);
    background: var(--surface);
  }
  .reader-pane {
    min-width: 0;
    min-height: 0;
    margin: 0.5rem 0.5rem 0.5rem 0;
    border: 1px solid var(--border);
    border-radius: 0 var(--radius) var(--radius) 0;
    background: var(--surface-2);
    overflow: hidden;
  }
  :global([data-resolved-theme="dark"]) .reader-pane {
    background: var(--bg);
  }
  .search {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin: 0.75rem 0.75rem 0.2rem;
    padding: 0 0.4rem 0 0.75rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background: var(--surface-2);
    color: var(--faint);
    transition: border-color 0.15s, box-shadow 0.15s;
  }
  .search:focus-within {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
    background: var(--surface);
  }
  .search input {
    flex: 1;
    min-width: 0;
    border: 0;
    background: transparent;
    padding: 0.5rem 0.2rem;
  }
  .search input:focus {
    box-shadow: none;
  }
  .search .clear {
    padding: 0.2rem;
  }
  .pane-title {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.55rem 0.75rem 0.4rem 1.1rem;
  }
  h1 {
    flex: 1;
    margin: 0;
    font-size: 1.25rem;
    letter-spacing: -0.01em;
  }
  .scope button {
    padding: 0.2rem 0.6rem;
    font-size: 0.82em;
  }
  .scroll {
    flex: 1;
    overflow-y: auto;
  }
  .placeholder {
    display: grid;
    place-items: center;
    height: 100%;
    margin: 0;
    color: var(--muted);
  }
  .empty-state {
    align-content: center;
    gap: 0.3rem;
    color: var(--faint);
  }
  .empty-state p {
    margin: 0;
    color: var(--muted);
  }
  .empty-state .tip {
    font-size: 0.85em;
    color: var(--faint);
  }
  .pad {
    margin: 0.2rem 0.75rem 0.3rem;
    padding: 0.45rem 0.75rem;
    border-radius: var(--radius-sm);
  }
  .status {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    flex-wrap: wrap;
    font-size: 0.85em;
    color: var(--muted);
    background: var(--surface-2);
    border: 1px solid var(--border);
  }
  .toast {
    animation: fade-in 0.2s var(--ease);
  }
  .toast.error {
    background: color-mix(in srgb, var(--danger) 10%, transparent);
    border: 1px solid color-mix(in srgb, var(--danger) 30%, transparent);
    font-size: 0.88em;
  }
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .shortcuts {
    width: min(26rem, 92vw);
    padding: 1.4rem 1.6rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  .shortcuts h2 {
    margin: 0 0 1rem;
    font-size: 1.1rem;
  }
  .shortcuts dl {
    display: grid;
    grid-template-columns: max-content 1fr;
    gap: 0.5rem 1.2rem;
    margin: 0;
  }
  .shortcuts dt {
    display: flex;
    gap: 0.25rem;
    align-items: center;
  }
  .shortcuts dd {
    margin: 0;
    color: var(--muted);
  }
  .or {
    color: var(--faint);
    font-size: 0.85em;
  }
</style>
