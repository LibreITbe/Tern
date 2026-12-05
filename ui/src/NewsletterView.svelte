<script lang="ts">
  // Mail › Newsletters: every inbox's newsletters as a calm reading list. Issues on
  // the left, the open one in a wide, centred column; "Next" reads on (marking it
  // read), "Archive and next" clears as you go, "Mark all as read" ends the session.
  // The rows come from the cache (inbox split category "newsletters").
  import { emailAction, getThread, listUnified, onAppEvent, toCommandError, type EmailView, type EventHint, type Row } from "./api";
  import { accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import Reader, { type ReaderAction } from "./Reader.svelte";
  import { onDestroy } from "svelte";
  import { backLayer, compact } from "./compact.svelte";
  import { haptic } from "./android.svelte";

  let {
    onToast,
    onEventFrom,
  }: {
    onToast: (message: string, isError?: boolean) => void;
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
  } = $props();

  let rows = $state<Row[]>([]);
  let loading = $state(true);
  let error = $state<string | null>(null);
  let open = $state<Row | null>(null);
  let thread = $state<EmailView[] | null>(null);
  let unreadOnly = $state(false);
  let listEl = $state<HTMLElement | null>(null);

  const shown = $derived(unreadOnly ? rows.filter((r) => !r.seen || r === open) : rows);
  const unread = $derived(rows.filter((r) => !r.seen).length);
  const key = (r: Row) => `${r.account}|${r.threadId}`;
  const inboxOf = (account: string) => (accounts.mailboxes[account] ?? []).find((m) => m.role === "inbox") ?? null;

  async function load() {
    error = null;
    try {
      const page = await listUnified("inboxes", 0, 100, "newsletters");
      rows = page.items;
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      loading = false;
    }
  }
  void load();

  // New mail, actions elsewhere: reload the list (the open issue stays open).
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced") void load();
  });
  onDestroy(() => void unlisten.then((f) => f()));

  let readTimer: ReturnType<typeof setTimeout> | undefined;
  onDestroy(() => clearTimeout(readTimer));

  async function openRow(r: Row) {
    open = r;
    thread = null;
    clearTimeout(readTimer);
    try {
      thread = await getThread(r.account, r.threadId);
    } catch (e) {
      onToast(toCommandError(e).message);
      return;
    }
    if (!r.seen) readTimer = setTimeout(() => void mark(r, true), 1200);
    // Keep the open issue in view in the list.
    listEl?.querySelector(`[data-key="${CSS.escape(key(r))}"]`)?.scrollIntoView({ block: "nearest" });
  }

  async function mark(r: Row, seen: boolean) {
    const inbox = inboxOf(r.account);
    if (!inbox) return;
    await emailAction(r.account, { type: "markRead", threadIds: [r.threadId], mailboxId: inbox.id, seen }).catch(() => {});
    rows = rows.map((x) => (x === r ? { ...x, seen } : x));
    if (open && key(open) === key(r)) open = { ...open, seen };
  }

  function neighbour(r: Row): Row | null {
    const i = shown.findIndex((x) => key(x) === key(r));
    return shown[i + 1] ?? null;
  }

  async function next() {
    if (!open) return void (shown[0] && openRow(shown[0]));
    const n = neighbour(open);
    if (!open.seen) await mark(open, true);
    if (n) void openRow(n);
  }

  async function archiveAndNext() {
    if (!open) return;
    const r = open;
    const n = neighbour(r) ?? shown[shown.findIndex((x) => key(x) === key(r)) - 1] ?? null;
    const inbox = inboxOf(r.account);
    if (!inbox) return;
    try {
      await emailAction(r.account, { type: "archive", threadIds: [r.threadId], mailboxId: inbox.id });
      rows = rows.filter((x) => key(x) !== key(r));
      open = null;
      thread = null;
      if (n) void openRow(n);
    } catch (e) {
      onToast(toCommandError(e).message);
    }
  }

  async function markAllRead() {
    const byAccount = new Map<string, string[]>();
    for (const r of rows.filter((x) => !x.seen)) byAccount.set(r.account, [...(byAccount.get(r.account) ?? []), r.threadId]);
    for (const [account, threadIds] of byAccount) {
      const inbox = inboxOf(account);
      if (inbox) await emailAction(account, { type: "markRead", threadIds, mailboxId: inbox.id, seen: true }).catch(() => {});
    }
    const n = rows.filter((x) => !x.seen).length;
    rows = rows.map((x) => ({ ...x, seen: true }));
    onToast(tn("{n} newsletter marked as read.", "{n} newsletters marked as read.", n), false);
  }

  /** The reader's own buttons, for this issue. */
  async function onAction(a: ReaderAction) {
    if (!open) return;
    const r = open;
    const inbox = inboxOf(r.account);
    if (!inbox) return;
    const base = { threadIds: [r.threadId], mailboxId: inbox.id };
    try {
      if (a.kind === "archive") return void archiveAndNext();
      if (a.kind === "delete") {
        await emailAction(r.account, { type: "delete", ...base });
        rows = rows.filter((x) => key(x) !== key(r));
        open = null;
        thread = null;
      } else if (a.kind === "read" || a.kind === "unread") await mark(r, a.kind === "read");
      else if (a.kind === "flag") await emailAction(r.account, { type: "flag", ...base, flagged: a.flagged });
      else if (a.kind === "move") {
        await emailAction(r.account, { type: "move", ...base, toMailboxId: a.to });
        rows = rows.filter((x) => key(x) !== key(r));
        open = null;
        thread = null;
      }
    } catch (e) {
      onToast(toCommandError(e).message);
    }
  }

  // Phone: the list, or the open issue full screen (back returns to the list).
  function close() {
    clearTimeout(readTimer);
    open = null;
    thread = null;
  }
  backLayer(() => compact.on && !!open && "newsletter", close);

  /** Phone: a sideways swipe on the open issue (MailView passes Android's swipe on);
   *  left = the next issue, right = the previous one. */
  export function swipe(dir: "left" | "right"): boolean {
    if (!open) return false;
    const i = shown.findIndex((x) => key(x) === key(open!));
    const target = shown[i + (dir === "left" ? 1 : -1)];
    if (!target) {
      haptic("long");
      return false;
    }
    haptic("tick");
    void openRow(target);
    return true;
  }

  function onKeydown(e: KeyboardEvent) {
    const el = e.target as HTMLElement;
    if (e.ctrlKey || e.metaKey || e.altKey || el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName)) return;
    if (document.querySelector('[aria-modal="true"]')) return;
    if (e.key === "j" || e.key === "n") {
      e.preventDefault();
      void next();
    } else if (e.key === "k" && open) {
      e.preventDefault();
      const i = shown.findIndex((x) => key(x) === key(open!));
      if (shown[i - 1]) void openRow(shown[i - 1]);
    } else if (e.key === "e" && open) {
      e.preventDefault();
      void archiveAndNext();
    }
  }
</script>

<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
<section class="wide-view newsletters" class:reading={!!open} aria-label={t("Newsletters")} onkeydown={onKeydown}>
  <div class="issues">
    <header class="bar">
      <div>
        <h1>{t("Newsletters")}</h1>
        <p class="hint">{unread ? tn("{n} unread issue", "{n} unread issues", unread) : t("All caught up.")}</p>
      </div>
      <button class="ghost" aria-label={t("Mark all as read")} title={t("Mark all as read")} disabled={!unread} onclick={() => void markAllRead()}><Icon name="check" /></button>
    </header>
    <label class="only">
      <input type="checkbox" bind:checked={unreadOnly} />
      {t("Unread only")}
    </label>
    <ul bind:this={listEl} aria-label={t("Issues")}>
      {#if error}
        <li class="placeholder" role="alert">{error}</li>
      {:else if loading}
        <li class="placeholder">{t("Loading…")}</li>
      {:else if !shown.length}
        <li class="placeholder">{t("No newsletters in your inbox.")}</li>
      {/if}
      {#each shown as r (key(r))}
        <li>
          <button class="issue" class:unread={!r.seen} class:selected={open && key(open) === key(r)} data-key={key(r)} onclick={() => void openRow(r)}>
            <Avatar address={r.from[0]} size={30} />
            <span class="text">
              <span class="top"><strong>{r.from[0]?.name ?? r.from[0]?.email ?? ""}</strong><time>{shortDate(r.receivedAt)}</time></span>
              <span class="subject">{r.subject || t("(no subject)")}</span>
            </span>
          </button>
        </li>
      {/each}
    </ul>
  </div>
  <div class="page">
    {#if open && thread}
      {@const inbox = inboxOf(open.account)}
      {#key key(open)}
        <div class="column">
          <Reader
            smartReplies={false}
            account={open.account}
            emails={thread}
            mailboxes={accounts.mailboxes[open.account] ?? []}
            mailbox={inbox}
            onRemoteAllowed={() => open && void getThread(open.account, open.threadId).then((x) => (thread = x))}
            {onAction}
            labels={open.labels ?? []}
            {onEventFrom}
            onBack={compact.on ? close : undefined}
            backLabel={t("Back to the newsletters")}
          />
        </div>
      {/key}
      <footer class="read-on">
        <button class="secondary" onclick={() => void archiveAndNext()}><Icon name="archive" size={16} />{t("Archive and next")}</button>
        <button onclick={() => void next()} disabled={!neighbour(open)}>{t("Next issue")}<Icon name="right" size={16} /></button>
      </footer>
    {:else if open}
      <p class="placeholder">{t("Loading…")}</p>
    {:else}
      <div class="empty">
        <Icon name="book" size={56} />
        <p>{shown.length ? t("Pick an issue, or press J to start reading.") : t("Nothing to read right now.")}</p>
        {#if shown.length}<button onclick={() => void next()}>{t("Start reading")}</button>{/if}
      </div>
    {/if}
  </div>
</section>

<style>
  .newsletters {
    flex-direction: row;
  }
  .issues {
    display: flex;
    flex-direction: column;
    width: min(22rem, 38%);
    flex-shrink: 0;
    min-height: 0;
    border-right: 1px solid var(--border);
  }
  .bar {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.5rem;
    padding: 1.1rem 1rem 0.4rem 1.2rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint {
    margin: 0.2rem 0 0;
    color: var(--muted);
  }
  .only {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0 1.2rem 0.5rem;
    color: var(--muted);
    font-size: 0.88em;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0 0.5rem 1rem;
    overflow-y: auto;
    flex: 1;
    min-height: 0;
  }
  .placeholder {
    margin: 1.5rem 0.8rem;
    color: var(--muted);
  }
  .issue {
    display: flex;
    gap: 0.6rem;
    align-items: flex-start;
    width: 100%;
    padding: 0.55rem 0.6rem;
    border: 0;
    border-radius: var(--radius-sm);
    background: none;
    color: var(--fg);
    text-align: left;
    font: inherit;
    cursor: pointer;
  }
  .issue:hover {
    background: var(--hover);
  }
  .issue.selected {
    background: var(--row-selected-bg, var(--hover));
  }
  .text {
    display: grid;
    min-width: 0;
    flex: 1;
  }
  .top {
    display: flex;
    justify-content: space-between;
    gap: 0.5rem;
    font-size: 0.85em;
    color: var(--muted);
  }
  .top strong {
    font-weight: 500;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .top time {
    flex-shrink: 0;
  }
  .subject {
    overflow: hidden;
    text-overflow: ellipsis;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
  }
  .unread .subject,
  .unread .top strong {
    font-weight: 650;
    color: var(--fg);
  }
  .page {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-width: 0;
    min-height: 0;
  }
  .column {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-height: 0;
    width: 100%;
    max-width: 56rem;
    margin: 0 auto;
  }
  .read-on {
    display: flex;
    justify-content: center;
    gap: 0.6rem;
    padding: 0.6rem;
    border-top: 1px solid var(--border);
  }
  .read-on button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .empty {
    display: grid;
    place-content: center;
    justify-items: center;
    gap: 0.6rem;
    flex: 1;
    color: var(--muted);
    text-align: center;
  }
  .empty p {
    margin: 0;
  }
  /* Phone layout: the title is in the bar above (MailView). */
  :global(:root[data-compact]) h1 {
    display: none;
  }
  /* Phone layout: one thing at a time, the list or the open issue. */
  :global(:root[data-compact]) .issues {
    width: 100%;
    border-right: 0;
  }
  :global(:root[data-compact]) .newsletters.reading .issues,
  :global(:root[data-compact]) .newsletters:not(.reading) .page {
    display: none;
  }
  :global(:root[data-compact]) .read-on {
    padding: 0.35rem 0.6rem;
  }
  :global(:root[data-compact]) .read-on button {
    flex: 1;
    justify-content: center;
  }
</style>
