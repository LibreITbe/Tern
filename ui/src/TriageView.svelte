<script lang="ts" module>
  // Kept outside the component: replying opens the composer (which replaces this
  // view), and coming back must continue where the user was.
  type Filter = "all" | "people" | "unread";
  const session = $state<{ filter: Filter; skipped: string[]; handled: string[]; done: number; total: number }>({
    filter: "all",
    skipped: [],
    handled: [],
    done: 0,
    total: 0,
  });
</script>

<script lang="ts">
  // Mail › Triage: the inbox one conversation at a time. Each gets one decision
  // (archive, reply later, snooze, delete, reply) or is skipped; a counter shows
  // what's left. The rows come from the cache ("All inboxes"); actions go through
  // MailView (`onAct`), so undo, toasts and the offline queue work as everywhere.
  import { getThread, listUnified, onAppEvent, toCommandError, type EmailView, type EventHint, type Row } from "./api";
  import { accounts } from "./accounts.svelte";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import { REPLY_LATER } from "./labels.svelte";
  import Reader, { type ReaderAction } from "./Reader.svelte";
  import WhenMenu from "./WhenMenu.svelte";
  import { onDestroy } from "svelte";

  let {
    onAct,
    onToast,
    onEventFrom,
    onDone,
  }: {
    /** Runs an action on the row, like the reader's buttons in a folder. */
    onAct: (row: Row, action: ReaderAction) => Promise<unknown> | unknown;
    onToast: (message: string, isError?: boolean) => void;
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
    /** Back to the inbox. */
    onDone: () => void;
  } = $props();

  let rows = $state<Row[]>([]);
  let loading = $state(true);
  let error = $state<string | null>(null);
  let thread = $state<EmailView[] | null>(null);
  let snoozing = $state(false);
  let busy = $state(false);
  let root = $state<HTMLElement | null>(null);
  $effect(() => {
    if (root && !root.contains(document.activeElement)) root.focus({ preventScroll: true });
  });

  const key = (r: Row) => `${r.account}|${r.threadId}`;
  const inboxOf = (account: string) => (accounts.mailboxes[account] ?? []).find((m) => m.role === "inbox") ?? null;

  /** Still to decide: not skipped, not already handled, not waiting as "reply later". */
  const queue = $derived(
    rows.filter(
      (r) =>
        !session.skipped.includes(key(r)) &&
        !session.handled.includes(key(r)) &&
        !(r.labels ?? []).includes(REPLY_LATER) &&
        (session.filter !== "unread" || !r.seen),
    ),
  );
  const current = $derived(queue[0] ?? null);
  const left = $derived(queue.length);
  const progress = $derived(session.total ? Math.min(1, session.done / session.total) : 0);

  async function load(fresh = false) {
    error = null;
    try {
      const page = await listUnified("inboxes", 0, 300, session.filter === "people" ? "people" : null);
      rows = page.items;
      if (fresh || !session.total) {
        session.done = 0;
        session.total = queue.length;
      }
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      loading = false;
    }
  }
  void load();

  function setFilter(f: Filter) {
    session.filter = f;
    session.skipped = [];
    session.handled = [];
    loading = true;
    void load(true);
  }

  function startOver() {
    session.skipped = [];
    session.handled = [];
    void load(true);
  }

  // New mail and actions elsewhere: reload (the current conversation stays if it's still there).
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced") void load();
  });
  onDestroy(() => void unlisten.then((f) => f()));

  // Open the current conversation; read after a moment (like opening it in a folder).
  let shown: string | null = null;
  let readTimer: ReturnType<typeof setTimeout> | undefined;
  onDestroy(() => clearTimeout(readTimer));
  $effect(() => {
    const r = current;
    if (!r) {
      shown = null;
      thread = null;
      return;
    }
    if (shown === key(r)) return;
    shown = key(r);
    thread = null;
    clearTimeout(readTimer);
    void getThread(r.account, r.threadId)
      .then((x) => {
        if (shown === key(r)) thread = x;
      })
      .catch((e) => onToast(toCommandError(e).message));
    if (!r.seen) readTimer = setTimeout(() => shown === key(r) && void onAct(r, { kind: "read" }), 1500);
  });

  /** A decision: the conversation leaves the queue at once; the action runs behind it. */
  async function decide(a: ReaderAction, leaves = true) {
    const r = current;
    if (!r || busy) return;
    if (leaves) {
      session.handled = [...session.handled, key(r)];
      session.done += 1;
    }
    busy = true;
    try {
      await onAct(r, a);
    } catch (e) {
      onToast(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }

  const archive = () => decide({ kind: "archive" });
  const remove = () => decide({ kind: "delete" });
  const replyLater = () => decide({ kind: "label", keyword: REPLY_LATER, value: true });
  function reply() {
    const r = current;
    if (r) void onAct(r, { kind: "compose", compose: "reply", emailId: thread?.at(-1)?.id ?? r.id });
  }
  function skip() {
    const r = current;
    if (!r) return;
    session.skipped = [...session.skipped, key(r)];
  }
  function back() {
    const last = session.skipped.at(-1);
    if (last) session.skipped = session.skipped.slice(0, -1);
  }

  /** The reader's own buttons: those that take the conversation away count as decisions. */
  function onAction(a: ReaderAction) {
    const leaves = ["archive", "delete", "move", "snooze", "spam"].includes(a.kind) || (a.kind === "label" && a.keyword === REPLY_LATER && a.value) || (a.kind === "mute" && a.muted);
    if (a.kind === "compose" || a.kind === "editDraft") return void (current && onAct(current, a));
    void decide(a, leaves);
  }

  function onKeydown(e: KeyboardEvent) {
    const el = e.target as HTMLElement;
    if (e.ctrlKey || e.metaKey || e.altKey || el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName)) return;
    if (document.querySelector('[aria-modal="true"]') || snoozing) return;
    const keys: Record<string, () => unknown> = {
      e: archive,
      "#": remove,
      Delete: remove,
      h: replyLater,
      b: () => current && (snoozing = true),
      r: reply,
      j: skip,
      ArrowRight: skip,
      k: back,
      ArrowLeft: back,
    };
    const f = keys[e.key];
    if (!f) return;
    e.preventDefault();
    e.stopPropagation();
    f();
  }

  // Phone: swipe the card left to archive, right to skip (the reader scrolls vertically).
  let swipe = $state(0);
  let start: { x: number; y: number; id: number } | null = null;
  let sideways = false;
  function touchDown(e: PointerEvent) {
    if (e.pointerType !== "touch") return;
    start = { x: e.clientX, y: e.clientY, id: e.pointerId };
    sideways = false;
  }
  function touchMove(e: PointerEvent) {
    if (!start || e.pointerId !== start.id) return;
    const dx = e.clientX - start.x;
    const dy = e.clientY - start.y;
    if (!sideways && Math.abs(dx) > 14 && Math.abs(dx) > 1.5 * Math.abs(dy)) sideways = true;
    if (sideways) swipe = dx;
  }
  function touchEnd() {
    if (start && sideways) {
      if (swipe < -110) void archive();
      else if (swipe > 110) skip();
    }
    start = null;
    sideways = false;
    swipe = 0;
  }
</script>

{#if snoozing && current}
  <WhenMenu
    title={t("Snooze until")}
    pickLabel={t("Snooze")}
    onPick={(until) => {
      snoozing = false;
      void decide({ kind: "snooze", until });
    }}
    onCancel={() => (snoozing = false)}
  />
{/if}

<!-- Keys anywhere in the app (not inside the message itself: the mail frame keeps
     its key presses, by design). The view takes focus when it opens. -->
<svelte:window onkeydown={onKeydown} />
<section class="wide-view triage" aria-label={t("Triage")} tabindex="-1" bind:this={root}>
  <header class="bar">
    <div class="title">
      <h1>{t("Triage")}</h1>
      <p class="hint" role="status">
        {#if loading}{t("Loading…")}{:else if left}{tn("{n} conversation left", "{n} conversations left", left)}{:else}{t("Nothing left to decide.")}{/if}
      </p>
    </div>
    <div class="segmented" role="radiogroup" aria-label={t("Which mail")}>
      {#each [["all", "Whole inbox"], ["people", "People"], ["unread", "Unread"]] as [v, l] (v)}
        <button role="radio" aria-checked={session.filter === v} onclick={() => setFilter(v as Filter)}>{t(l)}</button>
      {/each}
    </div>
    <button class="ghost" onclick={onDone}><Icon name="inbox" size={16} />{t("Back to the inbox")}</button>
  </header>
  <div class="progress" aria-hidden="true"><span style:width="{progress * 100}%"></span></div>

  {#if error}
    <p class="placeholder" role="alert">{error}</p>
  {:else if loading}
    <p class="placeholder">{t("Loading…")}</p>
  {:else if !current}
    <div class="finished">
      <Icon name="check" size={56} />
      <h2>{session.done ? t("Inbox triaged") : t("Nothing to triage")}</h2>
      <p>
        {session.done ? tn("You decided on {n} conversation.", "You decided on {n} conversations.", session.done) : t("No conversations here need a decision.")}
        {#if session.skipped.length}{tn("{n} skipped.", "{n} skipped.", session.skipped.length)}{/if}
      </p>
      <div class="finish-actions">
        {#if session.skipped.length}<button class="secondary" onclick={startOver}>{t("Go through the skipped ones")}</button>{/if}
        <button onclick={onDone}>{t("Back to the inbox")}</button>
      </div>
    </div>
  {:else}
    <div
      class="card"
      style:transform={swipe ? `translateX(${swipe}px)` : undefined}
      onpointerdown={touchDown}
      onpointermove={touchMove}
      onpointerup={touchEnd}
      onpointercancel={touchEnd}
      role="presentation"
    >
      {#if thread}
        {#key key(current)}
          <Reader
            account={current.account}
            emails={thread}
            mailboxes={accounts.mailboxes[current.account] ?? []}
            mailbox={inboxOf(current.account)}
            onRemoteAllowed={() => current && void getThread(current.account, current.threadId).then((x) => (thread = x))}
            {onAction}
            labels={current.labels ?? []}
            {onEventFrom}
          />
        {/key}
      {:else}
        <p class="placeholder">{t("Loading…")}</p>
      {/if}
    </div>
    <div class="decide" role="toolbar" aria-label={t("Decide")}>
      <button class="secondary" disabled={!session.skipped.length} onclick={back} title={t("Previous (K)")} aria-label={t("Previous")}><Icon name="left" size={16} /></button>
      <button onclick={archive} title={t("Archive (E)")}><Icon name="archive" size={16} /><span>{t("Archive")}</span><kbd>E</kbd></button>
      <button class="secondary" onclick={replyLater} title={t("Reply later (H)")}><Icon name="clock" size={16} /><span>{t("Reply later")}</span><kbd>H</kbd></button>
      <button class="secondary" onclick={() => (snoozing = true)} title={t("Snooze (B)")}><Icon name="snooze" size={16} /><span>{t("Snooze")}</span><kbd>B</kbd></button>
      <button class="secondary" onclick={reply} title={t("Reply (R)")}><Icon name="reply" size={16} /><span>{t("Reply")}</span><kbd>R</kbd></button>
      <button class="secondary danger-text" onclick={remove} title={t("Delete (#)")}><Icon name="trash" size={16} /><span>{t("Delete")}</span><kbd>#</kbd></button>
      <button class="secondary" onclick={skip} title={t("Skip (J)")}><span>{t("Skip")}</span><Icon name="right" size={16} /></button>
    </div>
  {/if}
</section>

<style>
  .triage {
    flex-direction: column;
    outline: none;
  }
  .bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.8rem 1rem;
    padding: 1.1rem 1.2rem 0.6rem;
  }
  .title {
    flex: 1;
    min-width: 10rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint {
    margin: 0.2rem 0 0;
    color: var(--muted);
  }
  .bar > button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .progress {
    height: 3px;
    margin: 0 1.2rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--fg) 8%, transparent);
    overflow: hidden;
  }
  .progress span {
    display: block;
    height: 100%;
    background: var(--accent);
    transition: width 0.3s var(--ease, ease);
  }
  .card {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-height: 0;
    width: 100%;
    max-width: 56rem;
    margin: 0.6rem auto 0;
    touch-action: pan-y;
  }
  .decide {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 0.5rem;
    padding: 0.7rem;
    border-top: 1px solid var(--border);
  }
  .decide button {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
  kbd {
    padding: 0 0.3rem;
    border: 1px solid color-mix(in srgb, currentColor 35%, transparent);
    border-radius: 4px;
    font-size: 0.72em;
    font-family: inherit;
    opacity: 0.75;
  }
  .placeholder {
    margin: 1.5rem 1.2rem;
    color: var(--muted);
  }
  .finished {
    display: grid;
    place-content: center;
    justify-items: center;
    gap: 0.6rem;
    flex: 1;
    padding: 2rem;
    color: var(--muted);
    text-align: center;
  }
  .finished h2 {
    margin: 0;
    color: var(--fg);
  }
  .finished p {
    margin: 0;
    max-width: 30rem;
  }
  .finish-actions {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 0.5rem;
    margin-top: 0.4rem;
  }
  /* Phone: the title is in the bar above (MailView); short buttons without key hints. */
  :global(:root[data-compact]) h1 {
    display: none;
  }
  :global(:root[data-compact]) .decide kbd,
  :global(:root[data-compact]) .decide span {
    display: none;
  }
</style>
