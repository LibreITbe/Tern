<script lang="ts">
  // A draft in a window of its own: an existing local draft, a new message,
  // a reply / forward, or a server draft opened for editing. The window claims
  // the draft (one editor per draft) and closes once it's sent or put away.
  import { onDestroy } from "svelte";
  import {
    announceSent,
    claimDraft,
    closeWindow,
    editServerDraft,
    getDraft,
    newDraft,
    onAppEvent,
    releaseDraft,
    setWindowTitle,
    toCommandError,
    type ComposeContext,
    type ComposeKind,
    type Draft,
    type SendResult,
  } from "./api";
  import { accountOf, accounts, refreshAccounts, refreshStatuses } from "./accounts.svelte";
  import Composer from "./Composer.svelte";
  import { t } from "./i18n.svelte";

  let {
    account: requested,
    draftId = null,
    kind = null,
    emailId = null,
    threadId = null,
    serverDraft = false,
  }: {
    account: string;
    draftId?: string | null;
    kind?: ComposeKind | null;
    emailId?: string | null;
    threadId?: string | null;
    serverDraft?: boolean;
  } = $props();

  let open = $state<{ account: string; draft: Draft; context: ComposeContext | null } | null>(null);
  let error = $state<string | null>(null);

  async function load(): Promise<{ account: string; draft: Draft; context: ComposeContext | null } | null> {
    if (draftId) {
      const draft = await getDraft(requested, draftId);
      return draft && { account: requested, draft, context: null };
    }
    if (serverDraft && emailId && threadId) {
      return { account: requested, draft: await editServerDraft(requested, emailId, threadId), context: null };
    }
    const nd = await newDraft(requested, kind ?? undefined, emailId ?? undefined, emailId ? (threadId ?? undefined) : undefined);
    return { account: nd.account, draft: nd.draft, context: nd.context };
  }

  async function start() {
    await refreshAccounts().catch(() => {});
    await refreshStatuses().catch(() => {});
    try {
      const found = await load();
      if (!found) {
        error = t("This draft is no longer here.");
        return;
      }
      // Already being written in another window: that one comes to the front.
      if (!(await claimDraft(found.draft.id))) return void closeWindow();
      open = found;
      const heading = found.draft.subject.trim() || (kind === "forward" ? t("Forward") : kind ? t("Reply") : t("New message"));
      void setWindowTitle(`${heading} – Tern`);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  function closed(sent: SendResult | null) {
    const account = open?.account ?? requested;
    const id = open?.draft.id;
    // The main window shows "Sending…" with Undo (this window is about to go).
    if (sent) void announceSent({ account, sent }).catch(() => {});
    void (async () => {
      if (id) await releaseDraft(id).catch(() => {});
      await closeWindow();
    })();
  }

  const unlisten = onAppEvent((e) => {
    if (e.type === "status") accounts.statuses[e.account] = e.status;
    else if (e.type === "accountsChanged") {
      void refreshAccounts().then(() => {
        if (open && !accountOf(open.account)) void closeWindow();
      });
    }
  });
  onDestroy(() => {
    unlisten.then((f) => f());
  });

  void start();
</script>

<div class="standalone">
  {#if open}
    <Composer
      account={open.account}
      initial={open.draft}
      context={open.context}
      {kind}
      online={accounts.statuses[open.account]?.state === "online"}
      onClose={closed}
    />
  {:else if error}
    <p class="placeholder" role="alert">{error}</p>
  {:else}
    <p class="placeholder">{t("Loading…")}</p>
  {/if}
</div>

<style>
  .standalone {
    display: flex;
    flex-direction: column;
    height: var(--app-h, 100vh);
    background: var(--surface);
  }
  .standalone > :global(.composer) {
    flex: 1;
    min-height: 0;
  }
  .placeholder {
    margin: auto;
    color: var(--muted);
  }
</style>
