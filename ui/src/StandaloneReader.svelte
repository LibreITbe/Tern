<script lang="ts">
  // A conversation (or one message) in a window of its own. Actions go
  // through the same commands as the main window; the main window's lists
  // follow through the usual sync events.
  import { onDestroy } from "svelte";
  import {
    cancelSend,
    closeWindow,
    emailAction,
    getThread,
    onAppEvent,
    openWindow,
    resendDraft,
    setWindowTitle,
    toCommandError,
    translateMessage,
    type Action,
    type ComposeKind,
    type EmailView,
  } from "./api";
  import { accountOf, accounts, inboxOf, mailboxOf, refreshAccounts, refreshMailboxes, refreshStatuses } from "./accounts.svelte";
  import Reader, { type ReaderAction } from "./Reader.svelte";
  import { prefs } from "./prefs.svelte";
  import { t } from "./i18n.svelte";

  let { account, threadId, emailId = null, mailboxId = null }: {
    account: string;
    threadId: string;
    /** Only this message (single-message view). */
    emailId?: string | null;
    mailboxId?: string | null;
  } = $props();

  let thread = $state<EmailView[] | null>(null);
  let gone = $state(false);
  let error = $state<string | null>(null);
  let reader = $state<Reader | null>(null);
  let markReadTimer: ReturnType<typeof setTimeout> | undefined;
  let markedRead = false;

  const mailbox = $derived(mailboxOf(account, mailboxId) ?? inboxOf(account) ?? null);
  const shared = $derived(!!accountOf(account)?.sharedFrom);
  const only = $derived(emailId ? [emailId] : undefined);

  async function load() {
    try {
      const emails = await getThread(account, threadId);
      const shown = emailId ? emails.filter((e) => e.id === emailId) : emails;
      if (!shown.length) {
        gone = true;
        thread = null;
        return;
      }
      gone = false;
      thread = shown;
      error = null;
      void setWindowTitle(`${shown[0].subject || t("(no subject)")} – Tern`);
      markRead(shown);
    } catch (e) {
      if (!thread) error = toCommandError(e).message;
    }
  }

  /** Opening marks the conversation read, per preference (once per window). */
  function markRead(emails: EmailView[]) {
    if (markedRead || !mailbox || emails.every((e) => e.seen)) return;
    markedRead = true;
    const mark = () => void run({ type: "markRead", threadIds: [threadId], mailboxId: mailbox.id, seen: true });
    if (prefs.value.markRead === "immediately") mark();
    else if (prefs.value.markRead === "afterDelay") markReadTimer = setTimeout(mark, prefs.value.markReadDelay * 1000);
  }

  async function run(action: Action): Promise<boolean> {
    try {
      await emailAction(account, action, only);
      return true;
    } catch (e) {
      error = toCommandError(e).message;
      return false;
    }
  }

  function compose(kind: ComposeKind, id: string) {
    void openWindow({ kind: "compose", account, threadId, emailId: id, compose: kind }).catch((e) => (error = toCommandError(e).message));
  }

  async function onAction(a: ReaderAction) {
    error = null;
    if (a.kind === "compose") return compose(a.compose, a.emailId);
    if (a.kind === "editDraft") {
      return void openWindow({ kind: "compose", account, threadId, emailId: a.emailId, editServerDraft: true }).catch(
        (e) => (error = toCommandError(e).message),
      );
    }
    if (a.kind === "resend") {
      try {
        const draft = await resendDraft(account, a.emailId, a.threadId, a.to);
        await openWindow({ kind: "compose", account, draftId: draft.id, title: draft.subject });
      } catch (e) {
        error = toCommandError(e).message;
      }
      return;
    }
    if (a.kind === "openEmail") {
      return void openWindow({ kind: "thread", account, threadId: a.threadId }).catch((e) => (error = toCommandError(e).message));
    }
    if (a.kind === "cancelScheduled") {
      try {
        const draft = await cancelSend(account, a.emailId, threadId, null);
        await openWindow({ kind: "compose", account, draftId: draft.id, title: draft.subject });
        void closeWindow();
      } catch (e) {
        error = toCommandError(e).message;
      }
      return;
    }
    if (!mailbox) return;
    if (mailbox.role === "scheduled" && ["archive", "delete", "move", "snooze"].includes(a.kind)) {
      error = t('Moving a scheduled message won\'t stop it. Use "Cancel sending" first.');
      return;
    }
    const base = { threadIds: [threadId], mailboxId: mailbox.id };
    // Leaving the folder: this window has done its job.
    let leaves: Action | null = null;
    if (a.kind === "archive") leaves = { type: "archive", ...base };
    else if (a.kind === "delete") leaves = { type: "delete", ...base };
    else if (a.kind === "move") leaves = { type: "move", ...base, toMailboxId: a.to };
    else if (a.kind === "snooze") leaves = { type: "snooze", ...base, until: a.until };
    if (leaves) {
      if (await run(leaves)) void closeWindow();
      return;
    }
    if (a.kind === "unread") clearTimeout(markReadTimer);
    if (a.kind === "unread" || a.kind === "read") await run({ type: "markRead", ...base, seen: a.kind === "read" });
    else if (a.kind === "flag") await run({ type: "flag", ...base, flagged: a.flagged });
    await load();
  }

  function typing(target: EventTarget | null): boolean {
    const el = target as HTMLElement | null;
    return !!el && (el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName));
  }

  // The main window's reading shortcuts, plus Esc to close.
  function onKeydown(e: KeyboardEvent) {
    if (e.defaultPrevented || e.ctrlKey || e.metaKey || e.altKey || typing(e.target)) return;
    if (document.querySelector('[role="dialog"]')) return;
    const openId = reader?.openEmailId() ?? null;
    const flagged = thread?.some((m) => m.flagged) ?? false;
    const keys: Record<string, () => unknown> = {
      Escape: () => closeWindow(),
      r: () => openId && compose("reply", openId),
      a: () => openId && compose("replyAll", openId),
      f: () => openId && compose("forward", openId),
      e: () => thread && !shared && onAction({ kind: "archive" }),
      "#": () => thread && !shared && onAction({ kind: "delete" }),
      Delete: () => thread && !shared && mailbox?.role !== "trash" && onAction({ kind: "delete" }),
      s: () => thread && onAction({ kind: "flag", flagged: !flagged }),
      u: () => thread && onAction({ kind: "unread" }),
      b: () => thread && reader?.snooze(),
    };
    const handler = keys[e.key];
    if (handler) {
      e.preventDefault();
      handler();
    }
  }

  const unlisten = onAppEvent((e) => {
    if (e.type === "accountsChanged") {
      void refreshAccounts().then(() => {
        if (!accountOf(account)) void closeWindow();
      });
    } else if (e.type === "status" && e.account === account) accounts.statuses[account] = e.status;
    else if (e.type === "synced" && e.account === account) {
      if (e.mailboxes) void refreshMailboxes(account);
      if (e.emails || e.threads) void load();
    } else if (e.type === "actionFailed" && e.account === account) error = translateMessage(e.message);
  });
  onDestroy(() => {
    unlisten.then((f) => f());
    clearTimeout(markReadTimer);
  });

  async function start() {
    await refreshAccounts().catch(() => {});
    await Promise.all([refreshMailboxes(account), refreshStatuses().catch(() => {})]);
    await load();
  }
  void start();
</script>

<svelte:window onkeydown={onKeydown} />

<div class="standalone">
  {#if error}<p class="error pad" role="alert">{error}</p>{/if}
  {#if thread}
    <Reader
      smartReplies={false}
      bind:this={reader}
      {account}
      emails={thread}
      mailboxes={accounts.mailboxes[account] ?? []}
      {mailbox}
      onRemoteAllowed={() => void load()}
      {onAction}
    />
  {:else if gone}
    <p class="placeholder">{t("This conversation is no longer here.")}</p>
  {:else if !error}
    <p class="placeholder">{t("Loading…")}</p>
  {/if}
</div>

<style>
  .standalone {
    display: flex;
    flex-direction: column;
    height: var(--app-h, 100vh);
    background: var(--well);
  }
  .standalone > :global(.reader) {
    flex: 1;
    min-height: 0;
  }
  .placeholder {
    margin: auto;
    color: var(--muted);
  }
  .pad {
    margin: 0;
    padding: 0.5rem 1rem;
  }
</style>
