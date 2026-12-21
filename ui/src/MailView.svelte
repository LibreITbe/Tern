<script lang="ts">
  import { modal } from "./dialog";
  import { flattenMailboxes, mailboxName, type MailboxNode } from "./mailboxTree";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import FolderDialog from "./FolderDialog.svelte";
  import SenderRuleDialog, { type SenderRuleKind } from "./SenderRuleDialog.svelte";
  import WhenMenu from "./WhenMenu.svelte";
  import { onDestroy, untrack } from "svelte";
  import {
    desktopIntegration,
    integrateDesktop,
    CALENDARS_CAPABILITY,
    cancelSend,
    editServerDraft,
    attachmentHits,
    type AttachmentHit,
    resendDraft,
    type SendResult,
    type MergeResult,
    undoMerge,
    emailAction,
    undoAction,
    getThread,
    interpretSearch,
    listDrafts,
    listThreads,
    listUnified,
    newDraft,
    onAppEvent,
    claimDraft,
    onSent,
    openWindow,
    releaseDraft,
    searchAll,
    searchMail,
    syncNow,
    toCommandError,
    type Action,
    type Address,
    type ComposeContext,
    type ComposeKind,
    type NewDraft,
    type Draft,
    type EmailView,
    type Mailbox,
    type Row,
    translateMessage,
    categoryCounts,
    type CategoryCounts,
    type MailCategory,
  } from "./api";
  import InboxTabs from "./InboxTabs.svelte";
  import {
    accountLabel,
    accountOf,
    accounts,
    inboxOf,
    mailboxOf,
    refreshAccounts,
    refreshMailboxes,
    refreshPending,
    refreshAway,
    refreshLogo,
    refreshQuota,
    refreshStatuses,
  } from "./accounts.svelte";
  import Composer from "./Composer.svelte";
  import Icon, { iconForRole } from "./Icon.svelte";
  import Login from "./Login.svelte";
  import MessageList, { type QuickAction } from "./MessageList.svelte";
  import LabelMenu from "./LabelMenu.svelte";
  import BulkActions from "./BulkActions.svelte";
  import type { DraggedMail, DropKind } from "./maildrag.svelte";
  import PersonCard from "./PersonCard.svelte";
  import { ASSIGNED_PREFIX, MUTED, PINNED, REPLY_LATER, REPLYING_PREFIX, isMuted, isPinned, isReplyLater, replyingBy } from "./labels.svelte";
  import { isVip, lastDelivery, nextDelivery, rowIsVip, toggleVip } from "./vip.svelte";
  import { displayName } from "./format";
  import Reader, { type ReaderAction } from "./Reader.svelte";
  import Settings from "./Settings.svelte";
  import RecoverDialog from "./RecoverDialog.svelte";
  import Sidebar, { type LocalDraft, type Place } from "./Sidebar.svelte";
  import AttachmentsView from "./AttachmentsView.svelte";
  import CleanupView from "./CleanupView.svelte";
  import NotesView from "./NotesView.svelte";
  import OrdersView from "./OrdersView.svelte";
  import BillsView from "./BillsView.svelte";
  import NewsletterView from "./NewsletterView.svelte";
  import TriageView from "./TriageView.svelte";
  import type { AttachmentRow, EventHint } from "./api";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import AgendaPanel from "./AgendaPanel.svelte";
  import ScreenerView from "./ScreenerView.svelte";
  import { t, tn, dateFormat } from "./i18n.svelte";
  import { focusMode, reducedMotion, setFocusMode } from "./focus.svelte";
  import { backLayer, compact, isAndroid } from "./compact.svelte";
  import { haptic } from "./android.svelte";
  import { pullRefresh } from "./pullrefresh";
  import { attachShared, type MailtoDraft } from "./updates.svelte";
  import type { ComponentProps } from "svelte";

  let {
    active = true,
    onNoAccounts,
    onOpenCalendar = () => {},
    onEventFrom,
    onOpenSpace,
    onSettingsClosed,
  }: {
    active?: boolean;
    onNoAccounts: () => void;
    onOpenCalendar?: () => void;
    /** Make a calendar event from an email (opens Calendar's editor). */
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
    /** Open a space (its chips in the reader and the composer). */
    onOpenSpace?: (id: string) => void;
    /** Settings closed (the phone's bottom bar goes back to where it was opened). */
    onSettingsClosed?: () => void;
  } = $props();

  const hasCalendar = $derived(accounts.list.some((a) => a.capabilities.includes(CALENDARS_CAPABILITY)));
  const showAgenda = $derived(hasCalendar && prefs.value.agendaPanel && !focusMode.on && !compact.on);


  // Sidebar width: dragged on the handle (or arrow keys), saved on release.
  let dragWidth = $state<number | null>(null);
  const sidebarWidth = $derived(dragWidth ?? prefs.value.sidebarWidth);
  let layoutEl = $state<HTMLElement | null>(null);
  const clampWidth = (w: number) => Math.round(Math.min(480, Math.max(180, w)));
  function currentSidebarWidth(): number {
    return (layoutEl?.firstElementChild as HTMLElement | null)?.getBoundingClientRect().width ?? 248;
  }
  function resizeStart(e: PointerEvent) {
    if (e.button !== 0) return;
    e.preventDefault();
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    dragWidth = currentSidebarWidth();
  }
  function resizeMove(e: PointerEvent) {
    if (dragWidth === null || !layoutEl) return;
    dragWidth = clampWidth(e.clientX - layoutEl.getBoundingClientRect().left);
  }
  function resizeEnd() {
    if (dragWidth === null) return;
    const w = dragWidth;
    void updatePrefs({ sidebarWidth: w }).finally(() => (dragWidth = null));
  }
  function resizeKey(e: KeyboardEvent) {
    const step = e.key === "ArrowLeft" ? -16 : e.key === "ArrowRight" ? 16 : 0;
    if (e.key === "Home") void updatePrefs({ sidebarWidth: 0 });
    if (!step) return;
    e.preventDefault();
    void updatePrefs({ sidebarWidth: clampWidth(currentSidebarWidth() + step) });
  }

  // Reading pane: right of the list (default), below it (split saved per
  // device), or off (the list is full width; a conversation replaces it).
  const readingPane = $derived(compact.on ? "off" : (prefs.value.readingPane ?? "right"));
  const paneOff = $derived(readingPane === "off");
  let dragSplit = $state<number | null>(null);
  const readingSplit = $derived(dragSplit ?? prefs.value.readingSplit);
  let sheetEl = $state<HTMLElement | null>(null);
  const clampSplit = (p: number) => Math.round(Math.min(80, Math.max(20, p)));
  /** The box the list and reader share (the sheet in Aurora, else the layout). */
  function splitBox(): DOMRect | null {
    const el = sheetEl && getComputedStyle(sheetEl).display !== "contents" ? sheetEl : layoutEl;
    return el?.getBoundingClientRect() ?? null;
  }
  function splitStart(e: PointerEvent) {
    if (e.button !== 0) return;
    e.preventDefault();
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    dragSplit = readingSplit || 42;
  }
  function splitMove(e: PointerEvent) {
    const box = splitBox();
    if (dragSplit === null || !box || !box.height) return;
    dragSplit = clampSplit(((e.clientY - box.top) / box.height) * 100);
  }
  function splitEnd() {
    if (dragSplit === null) return;
    const p = dragSplit;
    void updatePrefs({ readingSplit: p }).finally(() => (dragSplit = null));
  }
  function splitKey(e: KeyboardEvent) {
    const step = e.key === "ArrowUp" ? -4 : e.key === "ArrowDown" ? 4 : 0;
    if (e.key === "Home") void updatePrefs({ readingSplit: 0 });
    if (!step) return;
    e.preventDefault();
    void updatePrefs({ readingSplit: clampSplit((readingSplit || 42) + step) });
  }
  /** Reading pane off: back from the conversation to the list (Esc). */
  function backToList() {
    open = null;
    thread = null;
    requestAnimationFrame(() => document.querySelector<HTMLElement>('.list-pane [tabindex="0"]')?.focus());
  }

  const PAGE = 50;

  let place = $state<Place | null>(null);
  let items = $state<Row[]>([]);
  let total = $state<number | null>(null);
  let listLoading = $state(false);
  /** The open conversation; `emailId` when lists show single messages. */
  let open = $state<{ account: string; threadId: string; emailId?: string } | null>(null);
  /** Does this row match what's open (its conversation, or its message)? */
  const isOpen = (x: Row) =>
    !!open && x.account === open.account && x.threadId === open.threadId && (!open.emailId || x.id === open.emailId);
  let thread = $state<EmailView[] | null>(null);
  let threadLoading = $state(false);
  let threadError = $state<string | null>(null);
  let error = $state<string | null>(null);
  // Active search (null = browsing). Scope: the folder, its account, or every account.
  let search = $state<{ query: string; scope: "folder" | "account" | "all"; offline: boolean } | null>(null);
  let searchText = $state("");
  /** A label or saved search shown now: its name heads the results. */
  let searchTitle = $state<string | null>(null);
  /** Naming the current search to keep it (Save search). */
  let savingSearch = $state<string | null>(null);
  /** Places that fill the list and reader columns with their own page. */
  const wideView = $derived(place?.kind === "attachments" || place?.kind === "cleanup" || place?.kind === "newsletters" || place?.kind === "notes" || place?.kind === "orders" || place?.kind === "bills" || place?.kind === "triage");
  let compose = $state<{

    account: string;
    draft: Draft;
    context: ComposeContext | null;
    kind: ComposeKind | null;
    /** A mailto: link's body (escaped HTML) for a new message. */
    intro?: string;
    /** A reply's conversation, for "Send and archive". */
    archive?: { account: string; threadId: string; mailboxId: string };
    /** Team inbox: someone else already writing a reply here. */
    collision?: { who: string; at: number } | null;
  } | null>(null);

  // --- Team inbox: "Bob is replying" -----------------------------------------------
  // Starting a reply in a shared folder puts `$tern-replying:<unix>:<me>` on the
  // conversation (a queued keyword, so colleagues see it); closing the composer
  // (sent or not) takes it off. Marks older than 30 minutes are ignored.
  const myAddresses = $derived(accounts.list.filter((a) => !a.sharedFrom).map((a) => a.username.toLowerCase()));
  let replyMark: { account: string; threadId: string; mailboxId: string; keyword: string; draftId: string } | null = null;
  function dropReplyMark() {
    const m = replyMark;
    replyMark = null;
    if (m) void emailAction(m.account, { type: "label", threadIds: [m.threadId], mailboxId: m.mailboxId, keyword: m.keyword, value: false }).catch(() => {});
  }
  $effect(() => {
    const id = compose?.draft.id ?? null;
    if (replyMark && replyMark.draftId !== id) dropReplyMark();
  });

  // Phone layout: folders in a drawer; a message or the composer covers the list and
  // Android's back gesture closes it (compact.svelte.ts).
  let drawer = $state(false);
  let composer = $state<{ closeSaved: () => Promise<void>; requestClose: () => boolean } | null>(null);
  backLayer(
    () => (compose ? "compose" : open ? "open" : null),
    () => {
      if (compose) return composer?.requestClose() === false ? "stay" : undefined;
      backToList();
    },
  );
  backLayer(() => drawer && "drawer", () => (drawer = false));
  // Wide views (attachments, clean up, …) have no list header: on a phone they get
  // their own bar with the menu button; going back returns to the last folder.
  let listPlace = $state<Place | null>(null);
  $effect(() => {
    if (place && !wideView) listPlace = place;
  });
  const wideTitle = $derived(
    place?.kind === "attachments"
      ? t("Attachments")
      : place?.kind === "cleanup"
        ? t("Clean up")
        : place?.kind === "newsletters"
          ? t("Newsletters")
          : place?.kind === "notes"
            ? t("Notes")
            : place?.kind === "orders"
              ? t("Orders & trips")
              : place?.kind === "bills"
                ? t("Bills & renewals")
              : place?.kind === "triage"
                ? t("Triage")
                : "",
  );
  backLayer(
    () => wideView && !compose && !open && "wide",
    () => {
      const back = listPlace ?? home();
      if (back) selectPlace(back);
    },
  );
  // Whatever the drawer opened (the composer, a message, Settings) replaces it.
  $effect(() => {
    if (compose || open || settingsOpen) drawer = false;
  });
  let localDrafts = $state<LocalDraft[]>([]);
  const unsynced = $derived(localDrafts.filter((d) => !d.draft.serverEmailId));
  let reader = $state<Reader | null>(null);
  let searchInput = $state<HTMLInputElement | null>(null);
  let settingsOpen = $state(false);
  /** Where Settings opens (e.g. the out-of-office tab of one account). */
  let settingsAt = $state<{ tab: SettingsTab; account?: string } | null>(null);
  type SettingsTab = NonNullable<ComponentProps<typeof Settings>["initialTab"]>;
  let shortcutsOpen = $state(false);
  /** Add an account, or sign in again to one (prefilled). */
  let signIn = $state<{ account: string | null } | null>(null);
  let markReadTimer: ReturnType<typeof setTimeout> | undefined;
  let toast = $state<string | null>(null);
  let toastIsError = $state(true);
  let toastTimer: ReturnType<typeof setTimeout> | undefined;
  /** A button in the toast (e.g. Undo). */
  let toastAction = $state<{ label: string; run: () => void } | null>(null);

  const several = $derived(accounts.list.length > 1);
  /** The account the current place belongs to (null for combined views). */
  const placeAccount = $derived(place?.kind === "mailbox" ? place.account : null);
  const currentMailbox = $derived(place?.kind === "mailbox" ? mailboxOf(place.account, place.mailboxId) : undefined);
  const spansAccounts = $derived(several && (place?.kind === "unified" || search?.scope === "all"));

  // --- Batched delivery: mail received after the last delivery time waits (VIPs don't) ---
  let clock = $state(new Date());
  const clockTimer = setInterval(() => (clock = new Date()), 30_000);
  onDestroy(() => clearInterval(clockTimer));
  /** "Show now" was clicked: held mail shows until this (the next delivery time). */
  let showHeldUntil = $state(0);
  const holds = $derived(
    !search && (currentMailbox?.role === "inbox" || (place?.kind === "unified" && (place.view === "inboxes" || place.view === "unread"))),
  );
  const release = $derived(holds && clock.getTime() >= showHeldUntil ? lastDelivery(prefs.value.deliveryTimes, clock) : null);
  const visibleItems = $derived(release ? items.filter((r) => r.receivedAt * 1000 <= release.getTime() || rowIsVip(r)) : items);
  const heldCount = $derived(items.length - visibleItems.length);
  const nextDeliveryAt = $derived(nextDelivery(prefs.value.deliveryTimes, clock));


  // --- smart inbox split: tabs over inboxes (and "All inboxes"); the choice
  // lasts for this session.
  const TAB_KEY = "tern.inboxTab";
  const savedTab = sessionStorage.getItem(TAB_KEY);
  let inboxTab = $state<MailCategory | null>(
    savedTab === "people" || savedTab === "newsletters" || savedTab === "notifications" ? savedTab : null,
  );
  let tabCounts = $state<CategoryCounts | null>(null);
  /** Inbox or All inboxes (not searching): the list header offers Clean up. */
  const inboxHere = $derived(
    !search && ((place?.kind === "unified" && place.view === "inboxes") || (place?.kind === "mailbox" && currentMailbox?.role === "inbox")),
  );
  /** An own Stalwart account's Trash (not searching): the header offers "Recover deleted items". */
  const recoverHere = $derived.by(() => {
    const p = place;
    if (search || p?.kind !== "mailbox" || currentMailbox?.role !== "trash") return null;
    const acc = accounts.list.find((a) => a.key === p.account);
    return acc && !acc.sharedFrom && acc.capabilities.includes("urn:stalwart:jmap") ? acc.key : null;
  });
  let recoverFor = $state<string | null>(null);
  const splitHere = $derived(
    prefs.value.splitInbox &&
      !search &&
      ((place?.kind === "unified" && place.view === "inboxes") || (place?.kind === "mailbox" && currentMailbox?.role === "inbox")),
  );
  /** The tab the list is limited to (null: everything). */
  const activeTab = $derived(splitHere ? inboxTab : null);

  async function refreshTabCounts() {
    if (!splitHere || !place) return (tabCounts = null);
    try {
      tabCounts = place.kind === "mailbox" ? await categoryCounts(place.account, place.mailboxId) : await categoryCounts(null, null);
    } catch {
      tabCounts = null;
    }
  }

  function chooseTab(tab: MailCategory | null) {
    if (tab === inboxTab) return;
    inboxTab = tab;
    if (tab) sessionStorage.setItem(TAB_KEY, tab);
    else sessionStorage.removeItem(TAB_KEY);
    items = [];
    total = null;
    open = null;
    thread = null;
    void loadPage(0);
  }

  // Turning the split on or off reloads the list.
  let lastSplit = prefs.value.splitInbox;
  $effect(() => {
    const split = prefs.value.splitInbox;
    if (split === lastSplit) return;
    lastSplit = split;
    untrack(() => {
      if (place && !search && inboxTab) void loadPage(0);
      void refreshTabCounts();
    });
  });
  const UNIFIED_TITLES = { inboxes: "All inboxes", unread: "Unread", flagged: "Flagged" };
  const title = $derived(
    place?.kind === "unified" ? t(UNIFIED_TITLES[place.view]) : (currentMailbox ? mailboxName(currentMailbox) : ""),
  );
  const offlineAccounts = $derived(
    accounts.list.filter((a) => ["offline", "stopped"].includes(accounts.statuses[a.key]?.state ?? "") && !accounts.authFailed[a.key]),
  );
  const pendingTotal = $derived(Object.values(accounts.pending).reduce((a, b) => a + b, 0));

  /** Ticks the "Sending in N seconds" countdown; any other toast stops it. */
  let countdown: ReturnType<typeof setInterval> | undefined;

  function showToast(message: string, isError = true, action: { label: string; run: () => void } | null = null, ms = 8000) {
    clearInterval(countdown);
    pendingUndo = null;
    toast = message;
    toastIsError = isError;
    toastAction = action;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      toast = null;
      toastAction = null;
    }, ms);
  }

  const whenFmt = () => dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });

  // AppImage (Linux): offer once to add Tern to the applications menu (icon on the
  // window, menu entry, mail links). Settings › Help can do it any time.
  const APPIMAGE_ASKED = "tern.appimageAsked";
  setTimeout(() => {
    if (localStorage.getItem(APPIMAGE_ASKED)) return;
    void desktopIntegration()
      .then((s) => {
        if (!s.appimage || s.integrated) return;
        localStorage.setItem(APPIMAGE_ASKED, "1");
        showToast(
          t("Add Tern to your applications menu? Then the window shows Tern's icon and Tern can open mail links."),
          false,
          {
            label: t("Add"),
            run: () => {
              toast = null;
              integrateDesktop(true)
                .then(() => showToast(t("Tern is now in your applications menu."), false))
                .catch((e) => showToast(toCommandError(e).message));
            },
          },
          20_000,
        );
      })
      .catch(() => {});
  }, 4000);

  /** Reopen a held or scheduled message as a draft. */
  async function unsend(account: string, emailId: string, threadId: string, submissionId: string | null) {
    clearInterval(countdown);
    toast = null;
    toastAction = null;
    const archived = archivedWithSend?.emailId === emailId ? archivedWithSend : null;
    archivedWithSend = null;
    if (archived) await undoAction(archived.account, archived.token).catch(() => {});
    try {
      const draft = await cancelSend(account, emailId, threadId, submissionId);
      await openDraft(account, draft);
      showToast(t("Not sent. It's back in the editor."), false);
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  const refreshDrafts = async () => {
    const lists = await Promise.all(
      accounts.list.map(async (a) => (await listDrafts(a.key).catch(() => [])).map((draft) => ({ account: a.key, draft }))),
    );
    localDrafts = lists.flat();
  };

  // --- places and lists ------------------------------------------------------------

  /** The first place to show: All inboxes with several accounts, else the inbox. */
  function home(): Place | null {
    if (several && prefs.value.unifiedViews) return { kind: "unified", view: "inboxes" };
    const first = accounts.list[0];
    const inbox = first && inboxOf(first.key);
    return inbox ? { kind: "mailbox", account: first.key, mailboxId: inbox.id } : null;
  }

  /** "Open conversation" in the attachments view: its folder (Inbox if it's there), with the thread open. */
  export function openAttachment(r: AttachmentRow) {
    const boxes = r.mailboxIds.map((id) => mailboxOf(r.account, id)).filter((m): m is Mailbox => !!m);
    const mb =
      boxes.find((m) => m.role === "inbox") ?? boxes.find((m) => m.role !== "trash" && m.role !== "junk") ?? inboxOf(r.account);
    if (!mb) return;
    selectPlace({ kind: "mailbox", account: r.account, mailboxId: mb.id });
    slide = null;
    open = { account: r.account, threadId: r.threadId, emailId: prefs.value.threaded ? undefined : r.emailId };
    void loadThread(r.account, r.threadId, true);
  }

  function selectPlace(p: Place) {
    drawer = false;
    place = p;
    search = null;
    searchText = "";
    items = [];
    total = null;
    open = null;
    thread = null;
    void loadPage(0);
  }

  // Switching between conversations and single messages reloads the list.
  let lastThreaded = prefs.value.threaded;
  $effect(() => {
    const threaded = prefs.value.threaded;
    if (threaded === lastThreaded) return;
    lastThreaded = threaded;
    untrack(() => {
      open = null;
      thread = null;
      if (place && !search) void loadPage(0);
    });
  });

  // Responses for a place/thread the user already left are dropped.
  let listToken = 0;
  let threadToken = 0;

  async function fetchPage(position: number, limit: number): Promise<{ items: Row[]; total: number | null }> {
    if (!place || place.kind === "attachments" || place.kind === "cleanup" || place.kind === "newsletters" || place.kind === "notes" || place.kind === "orders" || place.kind === "bills" || place.kind === "triage") return { items: [], total: 0 };
    if (search) {
      if (search.scope === "all" || place.kind === "unified") {
        const r = await searchAll(search.query, position, limit);
        search.offline = r.offline;
        return r;
      }
      const account = place.account;
      const mailbox = search.scope === "folder" ? place.mailboxId : null;
      const r = await searchMail(account, search.query, mailbox, position, limit);
      search.offline = r.offline;
      return { items: r.items.map((e) => ({ ...e, account })), total: r.total };
    }
    if (place.kind === "unified") return listUnified(place.view, position, limit, activeTab);
    const account = place.account;
    const page = await listThreads(account, place.mailboxId, position, limit, activeTab);
    return { items: page.items.map((e) => ({ ...e, account })), total: page.total };
  }

  async function loadPage(position: number, limit = PAGE) {
    const token = ++listToken;
    listLoading = true;
    error = null;
    try {
      const page = await fetchPage(position, limit);
      if (token !== listToken) return;
      // Guard against duplicates if the list shifted between pages.
      const key = (r: Row) => r.account + "/" + r.id;
      const seen = new Set(items.map(key));
      const fresh = page.items.filter((i) => !seen.has(key(i)));
      items = position === 0 ? page.items : [...items, ...fresh];
      // If a "load more" brought nothing new, stop asking (counts can disagree).
      total = position > 0 && fresh.length === 0 ? items.length : page.total;
      if (position === 0) void refreshTabCounts();
    } catch (e) {
      if (token === listToken) error = toCommandError(e).message;
    } finally {
      if (token === listToken) listLoading = false;
    }
  }

  /** The mailbox actions on a row apply to: the folder shown, or the row's own. */
  function actionMailbox(row: Row | undefined): Mailbox | undefined {
    if (!row) return place?.kind === "mailbox" ? currentMailbox : undefined;
    if (place?.kind === "mailbox" && place.account === row.account && row.mailboxIds.includes(place.mailboxId)) {
      return mailboxOf(row.account, place.mailboxId);
    }
    const boxes = row.mailboxIds.map((id) => mailboxOf(row.account, id)).filter((m): m is Mailbox => !!m);
    return boxes.find((m) => m.role === "inbox") ?? boxes[0];
  }

  const openRow = $derived(open ? items.find(isOpen) : undefined);

  /** Labels, saved searches, the palette: search all mail for `query`, titled `name`. */
  export function searchFor(query: string, name: string | null = null) {
    if (!place || wideView) place = { kind: "unified", view: "inboxes" };
    searchText = query;
    runSearch("all");
    searchTitle = name;
  }

  async function saveSearch(ev: SubmitEvent) {
    ev.preventDefault();
    const name = (savingSearch ?? "").trim();
    if (!name || !search) return;
    const rest = prefs.value.savedSearches.filter((s) => s.name.toLowerCase() !== name.toLowerCase());
    await updatePrefs({ savedSearches: [...rest, { name, query: search.query, account: null }] });
    savingSearch = null;
    searchTitle = name;
    showToast(t("Saved as “{name}” in the sidebar.", { name }), false);
  }

  /** Plain words the search understood ("from bob last week") and what it searches for. */
  let understood = $state<{ typed: string; query: string } | null>(null);

  async function runSearch(scope = search?.scope ?? (place?.kind === "unified" ? "all" : "folder"), literal = false) {
    searchTitle = null;
    savingSearch = null;
    const typed = searchText.trim();
    understood = null;
    if (!typed) return clearSearch();
    // Plain words → operators (a quick local call); "Search the words instead" skips it.
    const query = literal ? null : await interpretSearch(typed).catch(() => null);
    if (searchText.trim() !== typed) return; // typed on meanwhile: that search runs next
    if (query && query !== typed) understood = { typed, query };
    search = { query: query || typed, scope, offline: false };
    items = [];
    total = null;
    open = null;
    thread = null;
    void loadPage(0);
  }

  // Searching inside attachments: which attachment of a result holds the words
  // (`account|emailId` → hits), asked per result once per query.
  let found = $state<Record<string, AttachmentHit[]>>({});
  let foundFor = "";
  let foundAsked = new Set<string>();
  $effect(() => {
    const s = search;
    const list = items;
    if (!s) {
      found = {};
      foundFor = "";
      return;
    }
    const q = s.query;
    if (q !== foundFor) {
      found = {};
      foundFor = q;
      foundAsked = new Set();
    }
    const perAccount = new Map<string, string[]>();
    for (const r of list.slice(0, 60)) {
      if (!r.hasAttachment || foundAsked.has(`${r.account}|${r.id}`)) continue;
      foundAsked.add(`${r.account}|${r.id}`);
      perAccount.set(r.account, [...(perAccount.get(r.account) ?? []), r.id]);
    }
    for (const [account, ids] of perAccount) {
      void attachmentHits(account, ids, q)
        .then((hits) => {
          if (foundFor !== q || !hits.length) return;
          const next = { ...found };
          for (const h of hits) next[`${account}|${h.emailId}`] = [...(next[`${account}|${h.emailId}`] ?? []), h];
          found = next;
        })
        .catch(() => {});
    }
  });

  function clearSearch() {
    understood = null;
    searchTitle = null;
    savingSearch = null;
    search = null;
    searchText = "";
    items = [];
    total = null;
    void loadPage(0);
  }

  // --- conversations and actions ---------------------------------------------------

  /** `loaded`: the conversation, already fetched (a swipe shows it without a blank pane). */
  async function selectThread(e: Row, loaded?: EmailView[]) {
    if (!loaded) slide = null; // opened some other way: the new reader fades in as usual
    open = { account: e.account, threadId: e.threadId, emailId: prefs.value.threaded ? undefined : e.id };
    if (loaded) {
      ++threadToken; // a load still under way for another conversation is dropped
      threadLoading = false;
      thread = prefs.value.threaded ? loaded : loaded.filter((x) => x.id === e.id);
    } else thread = null;
    threadError = null;
    compose = null;
    clearTimeout(markReadTimer);
    const mb = actionMailbox(e);
    if (!e.seen && mb) {
      // Opening marks the conversation read (queued; works offline), per preference.
      const only = prefs.value.threaded ? undefined : [e.id];
      const mark = () => run(e.account, { type: "markRead", threadIds: [e.threadId], mailboxId: mb.id, seen: true }, only);
      if (prefs.value.markRead === "immediately") mark();
      else if (prefs.value.markRead === "afterDelay")
        markReadTimer = setTimeout(
          () => isOpen(e) && mark(),
          prefs.value.markReadDelay * 1000,
        );
    }
    if (!loaded) await loadThread(e.account, e.threadId, true);
  }

  /** `only`: these emails rather than whole conversations (defaults to the open message in single-message view).
   *  Resolves to an undo token for archive / delete / move / snooze. */
  /** `only`: just these emails of the conversations; null = the whole conversations. */
  async function run(account: string, action: Action, only: string[] | null | undefined = open?.emailId ? [open.emailId] : undefined) {
    try {
      return await emailAction(account, action, only ?? undefined);
    } catch (err) {
      showToast(toCommandError(err).message);
      return null;
    }
  }

  /** The Undo of the toast on screen (Ctrl+Z runs it). */
  let pendingUndo: (() => void) | null = null;

  // --- Several messages at once (Ctrl/Shift+click, Ctrl+A; MessageList) ---------------
  /** Selected rows (`account/id`). */
  let checked = $state<string[]>([]);
  // Phone: a long press starts selecting; the back gesture clears the selection.
  backLayer(() => compact.on && checked.length > 0 && "selection", () => (checked = []));
  /** Phone: the selection bar's "more" menu. */
  let selectMenu = $state<{ x: number; y: number } | null>(null);
  function selectMenuItems(): MenuItem[] {
    const rows = checkedRows;
    const shared = rows.some((r) => !!accountOf(r.account)?.sharedFrom);
    const oneAccount = new Set(rows.map((r) => r.account)).size === 1;
    const flagged = rows.every((r) => r.flagged);
    const items: MenuItem[] = [
      { label: flagged ? t("Unflag") : t("Flag"), icon: "star", onSelect: () => void bulk({ kind: "flag", flagged: !flagged }) },
      { label: t("Label…"), icon: "tag", onSelect: () => (bulkLabels = { x: selectMenu?.x ?? 0, y: selectMenu?.y ?? 0 }) },
    ];
    if (oneAccount && rows.length)
      items.push({
        label: t("Move to…"),
        icon: "move",
        onSelect: () =>
          (moveFor = {
            mailboxes: flattenMailboxes(accounts.mailboxes[rows[0].account] ?? []).filter((n) => n.mailbox.role !== "drafts" && n.mailbox.role !== "scheduled"),
            run: (to) => void bulk({ kind: "move", to }),
          }),
      });
    if (!shared) items.push({ label: t("Report spam"), icon: "spam", onSelect: () => void bulk({ kind: "spam", spam: true }) });
    if (rows.length < visibleItems.length) items.push({ label: t("Select all"), icon: "check", onSelect: () => (checked = visibleItems.map(rowKey)) });
    return items;
  }

  // Phone: pull down to refresh (instead of the Refresh button), and the search
  // field slides away while scrolling down the list and comes back scrolling up.
  async function refreshList() {
    await syncNow().catch(() => {});
    for (const a of accounts.list) void refreshMailboxes(a.key);
    await loadPage(0);
  }
  let searchTucked = $state(false);
  let lastScrollTop = 0;
  function onListScroll(e: Event) {
    if (!compact.on) return;
    const top = (e.currentTarget as HTMLElement).scrollTop;
    const focused = !!searchInput && document.activeElement === searchInput;
    if (top < 40 || search || focused) searchTucked = false;
    else if (top > lastScrollTop + 8) searchTucked = true;
    else if (top < lastScrollTop - 8) searchTucked = false;
    if (Math.abs(top - lastScrollTop) > 8 || top < 40) lastScrollTop = top;
  }
  /** The label picker for the selection. */
  let bulkLabels = $state<{ x: number; y: number } | null>(null);
  const rowKey = (r: Row) => r.account + "/" + r.id;
  const checkedRows = $derived(checked.length ? visibleItems.filter((r) => checked.includes(rowKey(r))) : []);
  // A new folder, view or search starts without a selection.
  $effect(() => {
    void place;
    void search;
    checked = [];
  });

  type BulkAction = Extract<ReaderAction, { kind: "archive" | "delete" | "read" | "unread" | "flag" | "move" | "label" | "spam" }>;

  /** Run an action on every selected conversation (per account and folder), with one Undo. */
  /** Archive these conversations without a toast (Welcome back shows its own);
   * returns the undo, or null when nothing could be undone. */
  export async function archiveRows(rows: Row[]): Promise<(() => Promise<void>) | null> {
    return (await bulk({ kind: "archive" }, rows, true, true)) ?? null;
  }

  async function bulk(a: BulkAction, rows: Row[] = checkedRows, confirmed = false, quiet = false): Promise<(() => Promise<void>) | undefined> {
    const groups = new Map<string, { account: string; box: Mailbox; rows: Row[] }>();
    for (const r of rows) {
      const box = actionMailbox(r);
      if (!box) continue;
      // Moving scheduled mail wouldn't stop it; archive/snooze don't exist in shared folders.
      if (box.role === "scheduled" && ["archive", "delete", "move"].includes(a.kind)) continue;
      if (a.kind === "archive" && (box.role === "archive" || accountOf(r.account)?.sharedFrom)) continue;
      const k = r.account + "|" + box.id;
      const g = groups.get(k) ?? { account: r.account, box, rows: [] };
      g.rows.push(r);
      groups.set(k, g);
    }
    if (!groups.size) return;
    const forever = [...groups.values()].some((g) => g.box.role === "trash" || !!accountOf(g.account)?.sharedFrom);
    if (a.kind === "delete" && forever && !confirmed) {
      confirmFor = {
        title: t("Delete forever?"),
        message: tn("{n} conversation will be deleted for good. This can't be undone.", "{n} conversations will be deleted for good. This can't be undone.", rows.length),
        action: t("Delete forever"),
        onSubmit: async () => void (await bulk(a, rows, true)),
      };
      return;
    }
    const tokens: [string, number][] = [];
    for (const g of groups.values()) {
      const base = { threadIds: [...new Set(g.rows.map((r) => r.threadId))], mailboxId: g.box.id };
      const only = prefs.value.threaded ? null : g.rows.map((r) => r.id);
      const action: Action =
        a.kind === "archive"
          ? { type: "archive", ...base }
          : a.kind === "delete"
            ? { type: "delete", ...base }
            : a.kind === "read" || a.kind === "unread"
              ? { type: "markRead", ...base, seen: a.kind === "read" }
              : a.kind === "flag"
                ? { type: "flag", ...base, flagged: a.flagged }
                : a.kind === "move"
                  ? { type: "move", ...base, toMailboxId: a.to }
                  : a.kind === "label"
                    ? { type: "label", ...base, keyword: a.keyword, value: a.value }
                    : { type: "spam", ...base, spam: a.spam };
      if (a.kind === "move" && (g.account !== rows[0]?.account || g.box.id === a.to)) continue;
      const token = await run(g.account, action, only);
      if (typeof token === "number") tokens.push([g.account, token]);
    }
    const n = rows.length;
    const leaves = ["archive", "delete", "move", "spam"].includes(a.kind);
    if (leaves) {
      checked = [];
      if (open && rows.some((r) => r.account === open!.account && r.threadId === open!.threadId)) {
        open = null;
        thread = null;
      }
    }
    const message =
      a.kind === "archive"
        ? tn("{n} conversation archived.", "{n} conversations archived.", n)
        : a.kind === "delete"
          ? tn("{n} conversation deleted.", "{n} conversations deleted.", n)
          : a.kind === "move"
            ? tn("{n} conversation moved.", "{n} conversations moved.", n)
            : a.kind === "spam"
              ? a.spam
                ? tn("{n} conversation reported as spam.", "{n} conversations reported as spam.", n)
                : tn("{n} conversation moved to the Inbox.", "{n} conversations moved to the Inbox.", n)
              : null;
    if (!message) return;
    if (!tokens.length) return void (quiet || showToast(message, false));
    const undo = async () => {
      pendingUndo = null;
      toast = null;
      toastAction = null;
      try {
        // Last first, like the actions themselves.
        for (const [account, token] of tokens.reverse()) await undoAction(account, token);
        showToast(t("Undone."), false, null, 3000);
      } catch (e) {
        showToast(toCommandError(e).message);
      }
    };
    if (quiet) return undo;
    showToast(message, false, { label: t("Undo"), run: () => void undo() }, 6000);
    pendingUndo = () => void undo();
    return undo;
  }

  // Dropping dragged mail on a folder (maildrag.svelte.ts) moves it there.
  function onMailDrop(e: Event) {
    const { kind, mailbox, mail } = (e as CustomEvent<{ kind: DropKind; mailbox?: string; mail: DraggedMail }>).detail;
    if (kind !== "folder" || !mailbox || !mail.rows?.length) return;
    const keys = new Set(mail.rows.map((r) => r.account + "/" + r.id));
    const rows = visibleItems.filter((r) => keys.has(rowKey(r)));
    void bulk({ kind: "move", to: mailbox }, rows);
  }
  addEventListener("tern-mail-drop", onMailDrop);
  onDestroy(() => removeEventListener("tern-mail-drop", onMailDrop));

  // Phone: swipe the open message sideways for the next one in the list (left =
  // older, right = newer, like other phone mail apps). Android reports the swipe
  // (MainActivity.dispatchTouchEvent: touches on a mail body never reach the page).
  // The open message slides out, the next one waits hidden until its body has loaded
  // (a mail frame paints a moment after it's put in; showing it at once flickered),
  // then slides in from the side the finger came from.
  type Slide = { dir: "left" | "right"; phase: "out" | "wait" | "in" };
  let slide = $state<Slide | null>(null);
  let slideTimer: ReturnType<typeof setTimeout> | undefined;
  const OUT_MS = 140;
  /** The longest the next message stays hidden waiting for its body. */
  const WAIT_MS = 500;
  function slideIn() {
    if (slide?.phase !== "wait") return;
    clearTimeout(slideTimer);
    // Stays "in" until something else is opened: dropping the class would hand the
    // reader its normal fade-in animation again, which restarts it from invisible.
    slide = { dir: slide.dir, phase: "in" };
  }
  function scrollsSideways(el: Element | null): boolean {
    for (let e = el; e && e !== document.body; e = e.parentElement) {
      const o = getComputedStyle(e).overflowX;
      if ((o === "auto" || o === "scroll") && e.scrollWidth > e.clientWidth + 2) return true;
    }
    return false;
  }
  let newsletters = $state<NewsletterView | null>(null);
  function onReaderSwipe(dir: "left" | "right", x: number, y: number): boolean {
    if (!compact.on || !active || compose || checked.length || settingsOpen || signIn) return false;
    if (snoozeFor || moveFor || confirmFor || rowMenu || labelMenu || personFor || ruleFor) return false;
    if (document.querySelector('[aria-modal="true"]')) return false;
    // The Newsletters reading view has its own open issue.
    const hit = document.elementFromPoint(x, y);
    if (newsletters && hit?.closest(".newsletters .page")) return !scrollsSideways(hit) && newsletters.swipe(dir);
    if (!open) return false;
    if (slide && slide.phase !== "in") return false; // still changing
    const at = document.elementFromPoint(x, y);
    if (!at?.closest(".reader-pane") || scrollsSideways(at)) return false;
    if (reader && !reader.swipeAllowedAt(x, y)) return false;
    const i = visibleItems.findIndex(isOpen);
    const next = i < 0 ? undefined : visibleItems[i + (dir === "left" ? 1 : -1)];
    if (!next) {
      haptic("long"); // the end of the list
      return false;
    }
    haptic("tick");
    const from = open;
    const still = reducedMotion();
    clearTimeout(slideTimer);
    slide = still ? null : { dir, phase: "out" };
    const outDone = new Promise((r) => setTimeout(r, still ? 0 : OUT_MS));
    const show = (emails?: EmailView[]) => {
      // Only if nothing else was opened meanwhile.
      if (open !== from) {
        slide = null;
        return;
      }
      slide = { dir, phase: "wait" };
      slideTimer = setTimeout(slideIn, WAIT_MS);
      void selectThread(next, emails);
    };
    void Promise.all([getThread(next.account, next.threadId), outDone]).then(
      ([emails]) => show(emails),
      () => show(),
    );
    return true;
  }
  /** Phone: two fingers pinching on the open message zoom it live (Android reports it). */
  function onReaderPinch(phase: "start" | "move" | "end", scale: number, x: number, y: number): boolean {
    if (phase === "start") {
      if (!compact.on || !active || !open || compose || settingsOpen) return false;
      if (!document.elementFromPoint(x, y)?.closest(".reader-pane")) return false;
    }
    return !!reader?.pinch(phase, scale, x, y);
  }
  type Gestures = { ternSwipe?: typeof onReaderSwipe; ternPinch?: typeof onReaderPinch };
  if (isAndroid) {
    (window as unknown as Gestures).ternSwipe = onReaderSwipe;
    (window as unknown as Gestures).ternPinch = onReaderPinch;
    onDestroy(() => {
      clearTimeout(slideTimer);
      delete (window as unknown as Gestures).ternSwipe;
      delete (window as unknown as Gestures).ternPinch;
    });
  }

  /** "Archived · Undo" for a few seconds. */
  function offerUndo(account: string, token: number | null, message: string) {
    if (token === null) return;
    const undo = async () => {
      pendingUndo = null;
      toast = null;
      toastAction = null;
      try {
        await undoAction(account, token);
        showToast(t("Undone."), false, null, 3000);
      } catch (e) {
        showToast(toCommandError(e).message);
      }
    };
    showToast(message, false, { label: t("Undo"), run: () => void undo() }, 6000);
    pendingUndo = () => void undo();
  }

  /** Account for a new blank message: the preferred address's, else the one shown. */
  function composeAccount(): string | undefined {
    const preferred = (prefs.value.defaultIdentity ?? "").split("|")[0];
    if (accountOf(preferred)) return preferred;
    return placeAccount ?? accounts.list[0]?.key;
  }

  async function startCompose(kind: ComposeKind | null, account = composeAccount(), emailId?: string, threadId = open?.threadId, intro?: string) {
    if (!account) return;
    try {
      const nd = await newDraft(account, kind ?? undefined, emailId, emailId ? threadId : undefined);
      // A reply to the open conversation may archive it when sent (same rules as Archive).
      const box = actionMailbox(openRow);
      const archive =
        (kind === "reply" || kind === "replyAll") &&
        open &&
        threadId &&
        open.account === account &&
        open.threadId === threadId &&
        box &&
        !openShared &&
        !["archive", "drafts", "scheduled", "trash", "sent"].includes(box.role ?? "")
          ? { account, threadId, mailboxId: box.id }
          : undefined;
      // Someone else already replying here (team inbox)?
      const collision = threadId && openRow?.threadId === threadId ? replyingBy(openRow.labels, myAddresses) : null;
      await openDraft(nd.account, nd.draft, nd.context, kind, intro);
      if (compose && compose.draft.id === nd.draft.id) {
        compose.archive = archive;
        compose.collision = collision;
      }
      // Tell colleagues: a reply in a shared folder.
      const sharedFrom = accounts.list.find((a) => a.key === account)?.sharedFrom;
      const me = accounts.list.find((a) => a.key === sharedFrom)?.username.toLowerCase();
      if ((kind === "reply" || kind === "replyAll") && threadId && sharedFrom && me && box && compose?.draft.id === nd.draft.id) {
        dropReplyMark();
        const keyword = `${REPLYING_PREFIX}${Math.floor(Date.now() / 1000)}:${me}`;
        replyMark = { account, threadId, mailboxId: box.id, keyword, draftId: nd.draft.id };
        void emailAction(account, { type: "label", threadIds: [threadId], mailboxId: box.id, keyword, value: true }).catch(() => {});
      }
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  /** A reply to one message that starts with `introHtml` (escaped HTML), e.g. a
   * friendly reminder from the promise keeper. Opens the conversation first. */
  export async function replyWith(to: { account: string; emailId: string; threadId: string }, introHtml: string) {
    await openNotified({ account: to.account, emailId: to.emailId, threadId: to.threadId });
    try {
      const nd = await newDraft(to.account, "reply", to.emailId, to.threadId);
      if (!(await claimDraft(nd.draft.id).catch(() => true))) return;
      compose = { account: nd.account, draft: nd.draft, context: nd.context, kind: "reply", intro: introHtml };
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  /** A draft Rust made (e.g. a reply with a signed PDF attached). */
  export function openNewDraft(nd: NewDraft) {
    void openDraft(nd.account, nd.draft, nd.context, "reply");
  }

  /** A blank new message (e.g. "New message" in the tray menu). */
  export const newMessage = () => startCompose(null);

  /** A new message to `to` from `account` (e.g. "Write" in Contacts). */
  export async function composeTo(account: string, to: Address) {
    try {
      const nd = await newDraft(account);
      nd.draft.to = [to];
      await openDraft(nd.account, nd.draft, nd.context);
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  /** A new message from a mailto: link (Tern as the system's mail app). */
  export async function composeMailto(m: MailtoDraft, from?: string) {
    const account = from && accountOf(from) ? from : composeAccount();
    if (!account) return;
    try {
      const nd = await newDraft(account);
      nd.draft.to = m.to;
      nd.draft.cc = m.cc;
      nd.draft.bcc = m.bcc;
      nd.draft.subject = m.subject;
      // Files shared from another app (Android): read by Rust from the share.
      if (m.files > 0) {
        try {
          nd.draft.attachments = [...nd.draft.attachments, ...(await attachShared(nd.account, nd.draft.id))];
        } catch (e) {
          showToast(toCommandError(e).message);
        }
      }
      if (!(await claimDraft(nd.draft.id).catch(() => true))) return;
      compose = { account: nd.account, draft: nd.draft, context: nd.context, kind: null, intro: m.bodyHtml };
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  // --- command palette (App.svelte) ---------------------------------------------------

  /** What the open conversation allows (null: none open, or writing). Same rules as the shortcuts and the row menu. */
  export function paletteState() {
    if (compose || !open || !thread) return { open: null };
    const role = readerMailbox?.role ?? null;
    const inDrafts = role === "drafts";
    const inScheduled = role === "scheduled";
    return {
      open: {
        flagged: thread.some((m) => m.flagged),
        seen: thread.every((m) => m.seen),
        canReply: !inDrafts && !inScheduled && !!reader?.openEmailId(),
        canArchive: !openShared && !inDrafts && !inScheduled && role !== "archive",
        canSnooze: !openShared && !inDrafts && !inScheduled,
        forever: openShared || role === "trash",
      },
    };
  }

  /** Run an action on the open conversation, as its shortcut does. */
  export function command(c: "reply" | "replyAll" | "forward" | "archive" | "delete" | "read" | "unread" | "flag" | "snooze") {
    if (!open || !thread) return;
    const openId = reader?.openEmailId() ?? null;
    if (c === "reply" || c === "replyAll" || c === "forward") return openId ? startCompose(c, open.account, openId) : undefined;
    if (c === "snooze") return reader?.snooze();
    if (c === "flag") return onReaderAction({ kind: "flag", flagged: !thread.some((m) => m.flagged) });
    if (c === "delete" && (openShared || actionMailbox(openRow)?.role === "trash")) {
      confirmFor = {
        title: t("Delete forever?"),
        message: t("This can't be undone."),
        action: t("Delete forever"),
        onSubmit: async () => void (await onReaderAction({ kind: "delete" })),
      };
      return;
    }
    return onReaderAction({ kind: c });
  }

  export const goTo = (p: Place) => selectPlace(p);

  /** Open a message found by the palette: in its folder (its inbox, if it's there). */
  export async function openMessage(row: Row) {
    const boxes = row.mailboxIds.map((id) => mailboxOf(row.account, id)).filter((m): m is Mailbox => !!m);
    const box = boxes.find((m) => m.role === "inbox") ?? boxes[0];
    if (box && !(place?.kind === "mailbox" && place.account === row.account && place.mailboxId === box.id && !search)) {
      selectPlace({ kind: "mailbox", account: row.account, mailboxId: box.id });
    }
    await selectThread(row);
  }

  /** A click on a new-mail notification (Rust `notify.rs`, event `tern-notification`):
   * one message opens it (Reply also starts the reply); several open the inbox. */
  export async function openNotified(n: {
    account?: string | null;
    emailId?: string | null;
    threadId?: string | null;
    mailboxId?: string | null;
    reply?: boolean;
  }) {
    if (!n.account) return;
    if (!accounts.mailboxes[n.account]) await refreshMailboxes(n.account);
    const inbox = n.mailboxId ?? flattenMailboxes(accounts.mailboxes[n.account] ?? []).find((x) => x.mailbox.role === "inbox")?.mailbox.id;
    if (!inbox) return;
    if (!(place?.kind === "mailbox" && place.account === n.account && place.mailboxId === inbox && !search)) {
      selectPlace({ kind: "mailbox", account: n.account, mailboxId: inbox });
    }
    if (!n.emailId || !n.threadId) return;
    // The list row if it's there (its read state), else enough of one to open it.
    const row =
      items.find((r) => r.account === n.account && r.id === n.emailId) ??
      ({ account: n.account, id: n.emailId, threadId: n.threadId, mailboxIds: [inbox], seen: false } as Row);
    await selectThread(row);
    if (n.reply) await startCompose("reply", n.account, n.emailId, n.threadId);
  }

  export function openSettings(tab?: SettingsTab) {
    settingsAt = tab ? { tab } : null;
    settingsOpen = true;
  }

  export const showShortcuts = () => (shortcutsOpen = true);

  /** A new message to `to` from the account a blank message would use. */
  export function writeTo(to: Address) {
    const account = composeAccount();
    if (account) void composeTo(account, to);
  }

  // Leaving focus mode brings the panes back with a short fade.
  let leavingFocus = $state(false);
  let wasFocus = false;
  $effect(() => {
    const on = focusMode.on;
    const left = wasFocus && !on;
    wasFocus = on;
    if (!left) return void (leavingFocus = false);
    leavingFocus = true;
    const timer = setTimeout(() => (leavingFocus = false), 260);
    return () => clearTimeout(timer);
  });

  /** Show a draft in the inline composer, unless another window is writing it (that one comes to the front). */
  async function openDraft(account: string, draft: Draft, context: ComposeContext | null = null, kind: ComposeKind | null = null, intro?: string) {
    if (!(await claimDraft(draft.id).catch(() => true))) return;
    compose = { account, draft, context, kind, intro };
  }

  // The inline composer gives up its draft when it closes or switches to another one.
  let claimed: string | null = null;
  $effect(() => {
    const id = compose?.draft.id ?? null;
    if (claimed && claimed !== id) void releaseDraft(claimed).catch(() => {});
    claimed = id;
  });

  /** Move the inline draft (just saved) into a window of its own. */
  async function popOutCompose(account: string, draftId: string) {
    const kind = compose?.kind ?? undefined;
    const title = compose?.draft.subject;
    try {
      await releaseDraft(draftId);
      await openWindow({ kind: "compose", account, draftId, compose: kind, title });
      compose = null;
      void refreshDrafts();
    } catch (e) {
      showToast(toCommandError(e).message);
    }
  }

  /** A conversation (or, in single-message view, a message) in a window of its own. */
  function popOut(target: Target, row: Row | undefined, subject?: string) {
    if (isAndroid) return; // one window on Android
    const box = actionMailbox(row);
    const request =
      box?.role === "drafts" && row
        ? { kind: "compose" as const, account: target.account, threadId: target.threadId, emailId: row.id, editServerDraft: true }
        : {
            kind: target.emailId ? ("email" as const) : ("thread" as const),
            account: target.account,
            threadId: target.threadId,
            emailId: target.emailId,
            mailboxId: box?.id,
          };
    void openWindow({ ...request, title: subject ?? row?.subject }).catch((e) => showToast(toCommandError(e).message));
  }

  function popOutOpen() {
    if (!open) return;
    popOut({ account: open.account, threadId: open.threadId, emailId: open.emailId }, openRow, thread?.[0]?.subject);
  }

  /** Archived together with a sent reply: Undo of the send puts the conversation back too. */
  let archivedWithSend: { emailId: string; account: string; token: number } | null = null;

  async function closeCompose(sent: SendResult | null, archive = false) {
    const account = compose?.account;
    const target = compose?.archive;
    compose = null;
    if (sent && archive && target) {
      if (open && open.account === target.account && open.threadId === target.threadId) {
        open = null;
        thread = null;
      }
      // No toast of its own: the send's (with its Undo) stays on screen.
      const token = await run(target.account, { type: "archive", threadIds: [target.threadId], mailboxId: target.mailboxId }, null);
      archivedWithSend = token === null ? null : { emailId: sent.emailId, account: target.account, token };
    }
    if (sent && account) sentToast(account, sent);
    void refreshDrafts();
    if (open) void loadThread(open.account, open.threadId, false);
  }

  /** A mail merge went out: one toast for all copies, Undo stops them all. */
  function mergeToast(account: string, m: MergeResult) {
    const text = tn("Sending to {n} person…", "Sending to {n} people…", m.sent);
    const undo = m.undo
      ? {
          label: t("Undo"),
          run: async () => {
            toast = null;
            toastAction = null;
            try {
              await openDraft(account, await undoMerge(account, m.undo!));
              showToast(t("Not sent. It's back in the editor."), false);
            } catch (e) {
              showToast(translateMessage(toCommandError(e).message));
            }
          },
        }
      : null;
    const left = m.sendAt === null ? 0 : m.sendAt * 1000 - Date.now();
    if (!undo || left <= 0) showToast(tn("Sent to {n} person.", "Sent to {n} people.", m.sent), false);
    else showToast(text, false, undo, left + 1500);
  }

  /** "Sending…" with Undo (also for messages sent from another window). */
  function sentToast(account: string, sent: SendResult) {
    if (sent.merge) return mergeToast(account, sent.merge);
    const undo = { label: t("Undo"), run: () => void unsend(account, sent.emailId, sent.threadId, sent.submissionId) };
    const left = sent.sendAt === null ? 0 : sent.sendAt * 1000 - Date.now();
    if (sent.sendAt === null) showToast(t("Message sent."), false);
    else if (left > 60_000) showToast(t("Scheduled for {when}.", { when: whenFmt().format(new Date(sent.sendAt * 1000)) }), false, undo, 10_000);
    else {
      // Count down the undo time (Settings › Writing › Undo send), then confirm.
      const label = (secs: number) => tn("Sending in {n} second…", "Sending in {n} seconds…", secs);
      showToast(label(Math.max(1, Math.ceil(left / 1000))), false, undo, left + 2000);
      const tick = () => {
        const secs = Math.ceil((sent.sendAt! * 1000 - Date.now()) / 1000);
        if (secs > 0) toast = label(secs);
        else showToast(t("Message sent."), false, null, 3000);
      };
      countdown = setInterval(tick, 250);
    }
  }

  /** What an action applies to: a conversation, or one message of it (single-message view). */
  type Target = { account: string; threadId: string; emailId?: string };

  function onReaderAction(a: ReaderAction) {
    if (!open) return;
    return act({ account: open.account, threadId: open.threadId, emailId: open.emailId }, openRow, a);
  }

  /** Runs a reader or context-menu action on `target` (`row`: its list row, if known). */
  async function act(target: Target, row: Row | undefined, a: ReaderAction) {
    if (a.kind === "assign") {
      // One assignee at a time: take the old one off, then put the new one on.
      const old = (row?.labels ?? []).filter((k) => k.toLowerCase().startsWith(ASSIGNED_PREFIX));
      for (const k of old) await act(target, row, { kind: "label", keyword: k, value: false });
      if (a.to) await act(target, row, { kind: "label", keyword: ASSIGNED_PREFIX + a.to.trim().toLowerCase(), value: true });
      return;
    }
    const { account, threadId } = target;
    if (a.kind === "compose") return startCompose(a.compose, account, a.emailId, threadId, a.intro);
    if (a.kind === "cancelScheduled") return unsend(account, a.emailId, threadId, null);
    if (a.kind === "resend") {
      try {
        await openDraft(account, await resendDraft(account, a.emailId, a.threadId, a.to));
      } catch (e) {
        showToast(translateMessage(toCommandError(e).message));
      }
      return;
    }
    if (a.kind === "openEmail") {
      const box = flattenMailboxes(accounts.mailboxes[account] ?? []).find((x) => x.mailbox.role === a.role)?.mailbox.id;
      return openNotified({ account, emailId: a.emailId, threadId: a.threadId, mailboxId: box });
    }
    if (a.kind === "editDraft") {
      try {
        await openDraft(account, await editServerDraft(account, a.emailId, threadId));
      } catch (e) {
        showToast(toCommandError(e).message);
      }
      return;
    }
    const box = actionMailbox(row);
    if (!box) return;
    if (box.role === "scheduled" && ["archive", "delete", "move", "snooze"].includes(a.kind)) {
      showToast(t('Moving a scheduled message won\'t stop it. Use "Cancel sending" first.'));
      return;
    }
    const base = { threadIds: [threadId], mailboxId: box.id };
    const only = target.emailId ? [target.emailId] : undefined;
    const isOpenTarget = !!open && open.account === account && open.threadId === threadId && open.emailId === target.emailId;
    const leaves =
      a.kind === "archive" ||
      a.kind === "delete" ||
      a.kind === "move" ||
      a.kind === "snooze" ||
      a.kind === "spam" ||
      (a.kind === "mute" && a.muted && box.role !== "archive") ||
      (a.kind === "flag" && !a.flagged && place?.kind === "unified" && place.view === "flagged");
    let next: Row | null = null;
    if (leaves && isOpenTarget) {
      // The open conversation leaves this list: open the next one.
      const i = visibleItems.findIndex(isOpen);
      next = visibleItems[i + 1] ?? visibleItems[i - 1] ?? null;
      open = null;
      thread = null;
    }
    if (a.kind === "archive") offerUndo(account, await run(account, { type: "archive", ...base }, only), t("Archived."));
    else if (a.kind === "delete") offerUndo(account, await run(account, { type: "delete", ...base }, only), t("Moved to Trash."));
    else if (a.kind === "move") {
      const to = mailboxOf(account, a.to);
      const token = await run(account, { type: "move", ...base, toMailboxId: a.to }, only);
      offerUndo(account, token, to ? t("Moved to {folder}.", { folder: mailboxName(to) }) : t("Moved."));
    } else if (a.kind === "snooze") {
      const token = await run(account, { type: "snooze", ...base, until: a.until }, only);
      const message = t("Snoozed until {when}.", { when: whenFmt().format(new Date(a.until * 1000)) });
      if (token === null) showToast(message, false);
      else offerUndo(account, token, message);
    }
    else if (a.kind === "unread") {
      if (isOpenTarget) clearTimeout(markReadTimer);
      await run(account, { type: "markRead", ...base, seen: false }, only);
    } else if (a.kind === "read") await run(account, { type: "markRead", ...base, seen: true }, only);
    else if (a.kind === "flag") await run(account, { type: "flag", ...base, flagged: a.flagged }, only);
    else if (a.kind === "label") await run(account, { type: "label", ...base, keyword: a.keyword, value: a.value }, only);
    else if (a.kind === "mute") {
      // The whole conversation, also in the one-message-per-row view.
      await run(account, { type: "label", ...base, keyword: MUTED, value: a.muted }, null);
      if (a.muted && box.role !== "archive" && !accountOf(account)?.sharedFrom)
        offerUndo(account, await run(account, { type: "archive", ...base }, null), t("Conversation muted: new replies skip your inbox."));
      else showToast(a.muted ? t("Conversation muted: new replies skip your inbox.") : t("Conversation unmuted."), false);
    } else if (a.kind === "spam") {
      const token = await run(account, { type: "spam", ...base, spam: a.spam }, only);
      offerUndo(account, token, a.spam ? t("Reported as spam.") : t("Not spam: moved to the Inbox."));
    }
    if (next) await selectThread(next);
  }

  // --- labels, quick actions, swipe -------------------------------------------------

  /** The person card shown (a sender clicked in the reader). */
  let personFor = $state<Address | null>(null);
  let labelMenu = $state<{ x: number; y: number; target: Target; row: Row | undefined; active: string[] } | null>(null);

  function rowTarget(row: Row): Target {
    return { account: row.account, threadId: row.threadId, emailId: prefs.value.threaded ? undefined : row.id };
  }

  /** The hover bar of a row: the same rules as the reader's toolbar. */
  function quickActions(row: Row): QuickAction[] {
    const box = actionMailbox(row);
    const role = box?.role ?? null;
    if (!box || role === "scheduled" || role === "drafts") return [];
    const shared = !!accountOf(row.account)?.sharedFrom;
    const go = (a: ReaderAction) => () => void act(rowTarget(row), row, a);
    const out: QuickAction[] = [];
    const code = row.code && Date.now() / 1000 - row.receivedAt < 86400 ? row.code : null;
    if (code)
      out.push({
        icon: "key",
        label: t("Copy code {code}", { code }),
        run: () =>
          void navigator.clipboard
            .writeText(code)
            .then(() => showToast(t("Code {code} copied.", { code }), false))
            .catch(() => {}),
      });
    if (!shared && role !== "archive") out.push({ icon: "archive", label: t("Archive"), run: go({ kind: "archive" }) });
    if (role !== "trash" && !shared) out.push({ icon: "trash", label: t("Delete"), run: go({ kind: "delete" }), danger: true });
    out.push(
      row.seen
        ? { icon: "mail", label: t("Mark unread"), run: go({ kind: "unread" }) }
        : { icon: "check", label: t("Mark read"), run: go({ kind: "read" }) },
      { icon: "star", label: row.flagged ? t("Unflag") : t("Flag"), run: go({ kind: "flag", flagged: !row.flagged }) },
    );
    if (!shared) out.push({ icon: "snooze", label: t("Snooze…"), run: () => (snoozeFor = { target: rowTarget(row), row }) });
    const later = isReplyLater(row.labels);
    out.push({ icon: "clock", label: later ? t("Remove from Reply later") : t("Reply later"), run: go({ kind: "label", keyword: REPLY_LATER, value: !later }) });
    return out;
  }

  /** A row swiped sideways (touchpad or finger): the action chosen in Settings › Reading
   *  for that side, with the same rules as the hover bar (Archive falls back to
   *  Delete where there is no archiving). */
  function onSwipe(row: Row, direction: "left" | "right") {
    const quick = quickActions(row);
    const kind = direction === "left" ? prefs.value.swipeLeft : prefs.value.swipeRight;
    const by = (icon: string) => quick.find((q) => q.icon === icon);
    const action =
      kind === "archive" ? (by("archive") ?? by("trash"))
      : kind === "delete" ? by("trash")
      : kind === "read" ? (by("check") ?? by("mail"))
      : kind === "flag" ? by("star")
      : kind === "snooze" ? by("snooze")
      : kind === "later" ? by("clock")
      : undefined;
    action?.run();
  }

  // --- context menu on a message row ------------------------------------------------

  let rowMenu = $state<{ x: number; y: number; row: Row; items: MenuItem[] } | null>(null);
  /** Second steps of a menu choice: pick a time, a folder, or confirm. */
  let snoozeFor = $state<{ target: Target; row: Row } | null>(null);
  let moveFor = $state<{ mailboxes: MailboxNode[]; run: (to: string) => void } | null>(null);
  let confirmFor = $state<{ title: string; message: string; action: string; onSubmit: () => Promise<void> } | null>(null);
  /** "Always … mail from {sender}" being set up. */
  let ruleFor = $state<{ account: string; sender: string; kind: SenderRuleKind } | null>(null);

  function senderRuleDone(account: string, message: string) {
    showToast(message, false, {
      label: t("Open filters"),
      run: () => {
        toast = null;
        settingsAt = { tab: "rules", account };
        settingsOpen = true;
      },
    });
  }

  function openRowMenu(row: Row, x: number, y: number) {
    const target: Target = { account: row.account, threadId: row.threadId, emailId: prefs.value.threaded ? undefined : row.id };
    const go = (a: ReaderAction) => () => void act(target, row, a);
    const box = actionMailbox(row);
    const role = box?.role ?? null;
    // Same rules as the reader's toolbar.
    const shared = !!accountOf(row.account)?.sharedFrom;
    const inDrafts = role === "drafts";
    const inScheduled = role === "scheduled";
    const forever = role === "trash" || shared;
    const inbox = inboxOf(row.account);
    const items: MenuItem[] = [];
    if (inDrafts) items.push({ label: t("Edit draft"), icon: "drafts", onSelect: go({ kind: "editDraft", emailId: row.id }) });
    else items.push({ label: t("Open"), icon: "mail", onSelect: () => void selectThread(row) });
    // Android apps have one window.
    if (!isAndroid) items.push({ label: t("Open in new window"), icon: "popOut", onSelect: () => popOut(target, row) });
    if (!inDrafts && !inScheduled) {
      items.push(
        { label: t("Reply"), icon: "reply", onSelect: go({ kind: "compose", compose: "reply", emailId: row.id }) },
        { label: t("Reply all"), icon: "replyAll", onSelect: go({ kind: "compose", compose: "replyAll", emailId: row.id }) },
        { label: t("Forward"), icon: "forward", onSelect: go({ kind: "compose", compose: "forward", emailId: row.id }) },
      );
    }
    if (inScheduled) items.push({ label: t("Cancel sending"), icon: "close", onSelect: go({ kind: "cancelScheduled", emailId: row.id }) });
    items.push(
      row.seen
        ? { label: t("Mark unread"), icon: "mail", onSelect: go({ kind: "unread" }) }
        : { label: t("Mark read"), icon: "check", onSelect: go({ kind: "read" }) },
      { label: row.flagged ? t("Unflag") : t("Flag"), icon: "star", onSelect: go({ kind: "flag", flagged: !row.flagged }) },
    );
    if (box && !inScheduled) {
      if (!inDrafts && !shared) items.push({ label: t("Snooze…"), icon: "snooze", onSelect: () => (snoozeFor = { target, row }) });
      if (role === "snoozed" && inbox) items.push({ label: t("Back to Inbox"), icon: "inbox", onSelect: go({ kind: "move", to: inbox.id }) });
      if (!inDrafts && !shared && role !== "archive") items.push({ label: t("Archive"), icon: "archive", onSelect: go({ kind: "archive" }) });
      items.push({
        label: t("Move to…"),
        icon: "move",
        onSelect: () =>
          (moveFor = {
            mailboxes: flattenMailboxes(accounts.mailboxes[row.account] ?? []).filter((n) => n.mailbox.id !== box.id),
            run: (to) => void act(target, row, { kind: "move", to }),
          }),
      });
      if (forever) {
        items.push({
          label: t("Delete forever…"),
          icon: "trash",
          danger: true,
          onSelect: () =>
            (confirmFor = {
              title: t("Delete forever?"),
              message: t("This can't be undone."),
              action: t("Delete forever"),
              onSubmit: () => act(target, row, { kind: "delete" }),
            }),
        });
      } else items.push({ label: t("Delete"), icon: "trash", danger: true, onSelect: go({ kind: "delete" }) });
    }
    if (box && !inDrafts && !inScheduled) {
      // Same as dragging the message onto the side panel (keyboard users get it here).
      const mail = { account: row.account, subject: row.subject, sender: row.from[0] ? displayName(row.from[0]) : "", email: row.from[0]?.email ?? "" };
      const make = (kind: "task" | "event") => () => dispatchEvent(new CustomEvent("tern-mail-drop", { detail: { kind, mail } }));
      if (showAgenda && onEventFrom) items.push({ label: t("Make an event"), icon: "calendar", onSelect: make("event") });
      if (showAgenda) items.push({ label: t("Make a task"), icon: "check", onSelect: make("task") });
      items.push(
        isPinned(row.labels)
          ? { label: t("Unpin"), icon: "pushpin", onSelect: go({ kind: "label", keyword: PINNED, value: false }) }
          : { label: t("Pin to the top"), icon: "pushpin", onSelect: go({ kind: "label", keyword: PINNED, value: true }) },
      );
      items.push({ label: t("Label…"), icon: "tag", onSelect: () => (labelMenu = { x, y, target, row, active: row.labels ?? [] }) });
      if (role !== "sent" && role !== "trash" && role !== "junk")
        items.push(
          isMuted(row.labels)
            ? { label: t("Unmute conversation"), icon: "bell", onSelect: go({ kind: "mute", muted: false }) }
            : { label: t("Mute conversation"), icon: "bell", onSelect: go({ kind: "mute", muted: true }) },
        );
      if (!shared && role === "junk") items.push({ label: t("Not spam"), icon: "inbox", onSelect: go({ kind: "spam", spam: false }) });
      else if (!shared && role !== "sent" && role !== "trash") items.push({ label: t("Report spam"), icon: "spam", onSelect: go({ kind: "spam", spam: true }) });
    }
    const sender = row.from[0]?.email;
    if (sender && !inDrafts && !inScheduled && role !== "sent") {
      items.push(
        isVip(sender)
          ? { label: t("Remove from VIPs"), title: sender, icon: "star", onSelect: () => void toggleVip(sender) }
          : { label: t("Mark sender as VIP"), title: sender, icon: "star", onSelect: () => void toggleVip(sender) },
      );
    }
    if (sender && !shared && !inDrafts && !inScheduled && role !== "sent") {
      const rule = (kind: SenderRuleKind) => () => (ruleFor = { account: row.account, sender, kind });
      items.push(
        { label: t("Rule: always move to…"), title: t("Always move mail from {sender} to…", { sender }), icon: "filter", onSelect: rule("move") },
        { label: t("Rule: always mark as read"), title: t("Always mark mail from {sender} as read", { sender }), icon: "filter", onSelect: rule("markRead") },
        { label: t("Rule: always delete"), title: t("Always delete mail from {sender}", { sender }), icon: "filter", onSelect: rule("delete") },
      );
    }
    rowMenu = { x, y, row, items };
  }

  async function loadThread(account: string, id: string, showSpinner: boolean) {
    const token = ++threadToken;
    if (showSpinner) threadLoading = true;
    try {
      const emails = await getThread(account, id);
      if (token === threadToken) {
        // Single-message view shows just that message.
        const one = open?.emailId;
        thread = one && emails.some((x) => x.id === one) ? emails.filter((x) => x.id === one) : emails;
        threadError = null;
      }
    } catch (err) {
      // Keep showing a loaded thread if only a background refresh failed.
      if (token === threadToken && (showSpinner || !thread)) threadError = toCommandError(err).message;
    } finally {
      if (token === threadToken) threadLoading = false;
    }
  }

  // --- events -------------------------------------------------------------------

  /** A background sync of `account` changed something: refresh what shows it. */
  async function synced(account: string, mailboxes: boolean, emailsChanged: boolean) {
    if (mailboxes || !accounts.mailboxes[account]) await refreshMailboxes(account);
    void refreshQuota(account);
    if (!place) {
      place = home();
      if (place) void loadPage(0);
      return;
    }
    const shows = place.kind === "unified" || (place.kind === "mailbox" && place.account === account) || search?.scope === "all";
    if (emailsChanged && shows) await loadPage(0, Math.max(PAGE, items.length));
    if (emailsChanged && open?.account === account) await loadThread(account, open.threadId, false);
  }

  async function accountsChanged() {
    await refreshAccounts();
    if (accounts.list.length === 0) return onNoAccounts();
    for (const a of accounts.list) if (!accounts.mailboxes[a.key]) await refreshMailboxes(a.key);
    // The place shown may belong to a removed account; rows of removed accounts go.
    if (place?.kind === "mailbox" && !accountOf(place.account)) selectPlace(home() ?? place);
    else if (items.some((r) => !accountOf(r.account))) void loadPage(0);
    if (open && !accountOf(open.account)) {
      open = null;
      thread = null;
    }
    if (compose && !accountOf(compose.account)) compose = null;
    await refreshStatuses();
    void refreshDrafts();
  }

  // Combined views gone (one account left, or switched off): show the inbox.
  $effect(() => {
    if (place?.kind === "unified" && !(several && prefs.value.unifiedViews)) {
      const next = home();
      if (next) selectPlace(next);
    }
  });

  const unlisten = onAppEvent((e) => {
    if (e.type === "accountsChanged") return void accountsChanged();
    if (e.type === "invoicesFiled") {
      return void showToast(
        tn("{n} invoice filed in Files › {folder}.", "{n} invoices filed in Files › {folder}.", e.count, { folder: prefs.value.invoices.folder }),
        false,
      );
    }
    if (e.type === "status") {
      accounts.statuses[e.account] = e.status;
      if (e.status.state === "online") {
        delete accounts.authFailed[e.account];
        // Once per account: is an out-of-office reply on?
        if (!(e.account in accounts.away)) void refreshAway(e.account);
        // The server logo (Rust asks the server at most once a day).
        void refreshLogo(e.account);
      }
    } else if (e.type === "synced") void synced(e.account, e.mailboxes, e.emails || e.threads);
    else if (e.type === "brandsKnown") {
      // Rows on screen learn it at once (the cache already has it for the next load).
      for (const r of items) if (r.account === e.account && e.brands[r.id] && !r.brand) r.brand = e.brands[r.id];
    }
    else if (e.type === "actionFailed") {
      const who = several ? `${accountLabel(accountOf(e.account))}: ` : "";
      showToast(who + translateMessage(e.message));
    } else if (e.type === "authFailed") accounts.authFailed[e.account] = e.error;
    if (e.type === "status" || e.type === "synced") {
      void refreshPending();
      void refreshDrafts();
    }
  });
  // Sent from a message window: the toast (and Undo) shows here.
  const unlistenSent = onSent((n) => {
    sentToast(n.account, n.sent);
    void refreshDrafts();
  });
  onDestroy(() => {
    unlisten.then((f) => f());
    unlistenSent.then((f) => f());
    clearTimeout(toastTimer);
    clearTimeout(markReadTimer);
  });

  async function startup() {
    await Promise.all(accounts.list.map((a) => refreshMailboxes(a.key)));
    for (const a of accounts.list) void refreshQuota(a.key);
    for (const a of accounts.list) void refreshLogo(a.key);
    await refreshStatuses();
    for (const a of accounts.list) if (accounts.statuses[a.key]?.state === "online") void refreshAway(a.key);
    await refreshStatuses();
    void refreshPending();
    void refreshDrafts();
    if (!place) {
      place = home();
      if (place) void loadPage(0);
    }
  }
  void startup();

  async function signedIn() {
    const wasAdding = signIn?.account === null;
    signIn = null;
    await accountsChanged();
    if (wasAdding) showToast(t("Account added. Its mail is being downloaded…"), false);
  }

  // --- keyboard shortcuts ----------------------------------------------------------

  const SHORTCUTS: [string, string][] = [
    ["c", "New message"],
    ["r", "Reply"],
    ["a", "Reply all"],
    ["f", "Forward"],
    ["j / k", "Next / previous conversation"],
    ["Shift+Enter", "Open in new window"],
    ["e", "Archive"],
    ["b", "Snooze"],
    ["#  or  Delete", "Delete"],
    ["s", "Flag / unflag"],
    ["l", "Labels"],
    ["h", "Reply later"],
    ["u", "Mark unread"],
    ["Ctrl+click / Shift+click", "Select several messages"],
    ["/", "Search"],
    ["Ctrl+Enter", "Send (while writing)"],
    ["Esc", "Close / clear search"],
    ["Ctrl+1 / 2 / 3 / 4 / 5 / 6", "Today / Mail / Calendar / Contacts / Files / Statistics"],
    ["Ctrl + / − / 0", "Text size"],
    [",", "Settings"],
    ["Ctrl+K  or  Ctrl+P", "Command palette"],
    ["z", "Focus mode"],
    ["?", "This list"],
  ];

  function typing(target: EventTarget | null): boolean {
    const el = target as HTMLElement | null;
    return !!el && (el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName));
  }

  function moveSelection(step: number) {
    if (!visibleItems.length) return;
    const i = visibleItems.findIndex(isOpen);
    const next = visibleItems[i < 0 ? 0 : Math.min(Math.max(i + step, 0), visibleItems.length - 1)];
    if (next && !isOpen(next)) void selectThread(next);
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      if (shortcutsOpen) shortcutsOpen = false;
      else if (checked.length && active && !e.defaultPrevented && !settingsOpen && !confirmFor && !bulkLabels) checked = [];
      else if (paneOff && open && !compose && active && !e.defaultPrevented && !settingsOpen && !signIn && !snoozeFor && !moveFor && !confirmFor && !rowMenu) backToList();
      else if (focusMode.on && active && !e.defaultPrevented && !settingsOpen && !signIn && !snoozeFor && !moveFor && !confirmFor && !rowMenu) setFocusMode(false);
      return;
    }
    // Ctrl+Z: the Undo of the toast on screen (not while typing: that's the text's undo).
    if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === "z" && pendingUndo && toast && active && !typing(e.target)) {
      e.preventDefault();
      pendingUndo();
      return;
    }
    if (!active || settingsOpen || signIn || snoozeFor || moveFor || confirmFor || e.ctrlKey || e.metaKey || e.altKey || typing(e.target)) return;
    const openId = reader?.openEmailId() ?? null;
    const flagged = thread?.some((m) => m.flagged) ?? false;
    const acc = open?.account;
    const always: Record<string, () => unknown> = {
      // Not while writing: a stray key must never swap the open draft for a new one.
      ...(compose ? {} : { c: () => startCompose(null) }),
      ",": () => (settingsOpen = true),
      z: () => setFocusMode(),
      "?": () => (shortcutsOpen = !shortcutsOpen),
    };
    const reading: Record<string, () => unknown> = {
      r: () => openId && startCompose("reply", acc, openId),
      a: () => openId && startCompose("replyAll", acc, openId),
      f: () => openId && startCompose("forward", acc, openId),
      j: () => moveSelection(1),
      k: () => moveSelection(-1),
      // In shared folders deleting is permanent (confirmed in the reader) and there's no Archive.
      e: () => thread && !openShared && onReaderAction({ kind: "archive" }),
      "#": () => thread && !openShared && onReaderAction({ kind: "delete" }),
      Delete: () => thread && !openShared && actionMailbox(openRow)?.role !== "trash" && onReaderAction({ kind: "delete" }),
      s: () => thread && onReaderAction({ kind: "flag", flagged: !flagged }),
      u: () => thread && onReaderAction({ kind: "unread" }),
      b: () => thread && reader?.snooze(),
      h: () => thread && onReaderAction({ kind: "label", keyword: REPLY_LATER, value: !isReplyLater(openRow?.labels) }),
      l: () => {
        if (!thread || !open) return;
        // Under the reader's label button when it is there, else the middle of the window.
        const r = document.querySelector<HTMLElement>('.reader [aria-label="' + t("Labels") + '"]')?.getBoundingClientRect();
        labelMenu = {
          x: r ? r.left : window.innerWidth / 2 - 120,
          y: r ? r.bottom + 4 : 120,
          target: { account: open.account, threadId: open.threadId, emailId: open.emailId },
          row: openRow,
          active: openRow?.labels ?? [],
        };
      },
      "/": () => searchInput?.focus(),
    };
    if (e.key === "Enter" && e.shiftKey) {
      // Shift+Enter: the open conversation in a window of its own.
      if (!compose && open) {
        e.preventDefault();
        popOutOpen();
      }
      return;
    }
    // A selection of several: the mail keys act on all of them.
    const selection: Record<string, () => unknown> = {
      e: () => bulk({ kind: "archive" }),
      "#": () => bulk({ kind: "delete" }),
      Delete: () => bulk({ kind: "delete" }),
      s: () => bulk({ kind: "flag", flagged: !checkedRows.every((r) => r.flagged) }),
      u: () => bulk({ kind: "unread" }),
    };
    const handler = always[e.key] ?? (compose ? undefined : checkedRows.length > 1 ? selection[e.key] : reading[e.key]);
    if (handler) {
      e.preventDefault();
      handler();
    }
  }

  const openShared = $derived(!!open && !!accounts.list.find((a) => a.key === open!.account)?.sharedFrom);
  const readerMailbox = $derived(open ? (actionMailbox(openRow) ?? null) : null);
  const searchScopes = $derived<["folder" | "account" | "all", string][]>(
    place?.kind === "unified"
      ? []
      : [
          ["folder", currentMailbox ? mailboxName(currentMailbox) : t("Folder")],
          ...(several ? ([["account", accountLabel(accountOf(placeAccount))], ["all", t("All accounts")]] as ["account" | "all", string][]) : []),
        ],
  );
</script>

<svelte:window onkeydown={onKeydown} />

<div class="layout" class:wide={wideView && !compose} class:with-agenda={showAgenda} class:focus={focusMode.on} class:focus-reading={focusMode.on && (!!compose || !!open)} class:leaving-focus={leavingFocus} class:resizing={dragWidth !== null} class:pane-bottom={readingPane === "bottom"} class:pane-off={paneOff} class:pane-off-reading={paneOff && (!!compose || !!open)} class:splitting={dragSplit !== null} class:compact={compact.on} class:drawer-open={compact.on && drawer} class:covered={compact.on && settingsOpen} bind:this={layoutEl} style:--sidebar-w={sidebarWidth ? `${sidebarWidth}px` : null} style:--list-h={readingSplit ? `${readingSplit}%` : null}>
  <Sidebar
    {place}
    {unsynced}
    onPlace={selectPlace}
    onCompose={() => startCompose(null)}
    onOpenDraft={(d) => void openDraft(d.account, d.draft)}
    onSettings={() => (settingsOpen = true)}
    onShortcuts={() => (shortcutsOpen = true)}
    onAddAccount={() => (signIn = { account: null })}
    onSignInAgain={(account) => (signIn = { account })}
    onOutOfOffice={(account) => ((settingsAt = { tab: "vacation", account }), (settingsOpen = true))}
    onServerHealth={(account) => ((settingsAt = { tab: "server", account }), (settingsOpen = true))}
    onSearch={searchFor}
    searchTitle={search ? searchTitle : null}
  />
  {#if compact.on && drawer}
    <button class="drawer-backdrop" aria-label={t("Close the folder list")} onclick={() => (drawer = false)}></button>
  {/if}
  <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
  <div
    class="resize"
    role="separator"
    aria-orientation="vertical"
    aria-label={t("Sidebar width")}
    aria-valuemin={180}
    aria-valuemax={480}
    aria-valuenow={sidebarWidth || undefined}
    title={t("Drag to resize, double-click to reset")}
    tabindex="0"
    onpointerdown={resizeStart}
    onpointermove={resizeMove}
    onpointerup={resizeEnd}
    onpointercancel={resizeEnd}
    ondblclick={() => void updatePrefs({ sidebarWidth: 0 })}
    onkeydown={resizeKey}
  ></div>

  <!-- One surface in looks that join the panes (Aurora); `display: contents` elsewhere. -->
  <div class="sheet" bind:this={sheetEl}>
  {#if compact.on && wideView && !compose}
    <div class="phone-head wide-head">
      <button class="ghost drawer-button" aria-label={t("Folders and views")} title={t("Folders and views")} onclick={() => (drawer = true)}>
        <Icon name="menu" size={20} />
      </button>
      <h1>{wideTitle}</h1>
    </div>
  {/if}
  {#if place?.kind === "attachments" && !compose}
    <AttachmentsView onOpenConversation={openAttachment} />
  {:else if place?.kind === "triage" && !compose}
    <TriageView
      onAct={(row, a) => act({ account: row.account, threadId: row.threadId, emailId: prefs.value.threaded ? undefined : row.id }, row, a)}
      onToast={(m, err = true) => showToast(m, err)}
      {onEventFrom}
      onDone={() => selectPlace(listPlace ?? home() ?? { kind: "unified", view: "inboxes" })}
    />
  {:else if place?.kind === "newsletters" && !compose}
    <NewsletterView bind:this={newsletters} onToast={(m, err = true) => showToast(m, err)} {onEventFrom} />
  {:else if place?.kind === "orders" && !compose}
    <OrdersView
      onOpen={(r) => openAttachment({ account: r.account, threadId: r.threadId, emailId: r.emailId, mailboxIds: r.mailboxIds } as AttachmentRow)}
      {onEventFrom}
    />
  {:else if place?.kind === "bills" && !compose}
    <BillsView onOpen={(to) => void openNotified(to)} onToast={(m, err = true) => showToast(m, err)} />
  {:else if place?.kind === "notes" && !compose}
    <NotesView onOpen={(row) => void openMessage(row)} />
  {:else if place?.kind === "cleanup" && !compose}
    <CleanupView tab={place?.kind === "cleanup" ? place.tab : undefined} onToast={(m, err = true) => showToast(m, err)} onRule={(account, sender) => (ruleFor = { account, sender, kind: "move" })}
      onOpen={(r) => void openMessage({ account: r.account, id: r.id, threadId: r.threadId, mailboxIds: r.mailboxIds, seen: true } as Row)}
    />
  {:else}
  <section class="list-pane" aria-label={title ? t("{folder} messages", { folder: title }) : t("Messages")}>
    {#if compact.on && !open && !compose && !drawer && !checked.length}
      <button class="fab" aria-label={t("New message")} title={t("New message")} onclick={() => startCompose(null)}>
        <Icon name="compose" size={22} />
      </button>
    {/if}
    {#if compact.on && checkedRows.length}
      {@const selShared = checkedRows.some((r) => !!accountOf(r.account)?.sharedFrom)}
      {@const selUnread = checkedRows.some((r) => !r.seen)}
      <div class="select-bar" role="toolbar" aria-label={t("Selected conversations")}>
        <button class="ghost" aria-label={t("Clear selection")} title={t("Clear selection")} onclick={() => (checked = [])}><Icon name="close" size={20} /></button>
        <span class="select-count" aria-live="polite">{t("{n} selected", { n: checkedRows.length })}</span>
        {#if !selShared}
          <button class="ghost" aria-label={t("Archive")} title={t("Archive")} onclick={() => void bulk({ kind: "archive" })}><Icon name="archive" size={19} /></button>
        {/if}
        <button class="ghost" aria-label={t("Delete")} title={t("Delete")} onclick={() => void bulk({ kind: "delete" })}><Icon name="trash" size={19} /></button>
        {#if selUnread}
          <button class="ghost" aria-label={t("Mark read")} title={t("Mark read")} onclick={() => void bulk({ kind: "read" })}><Icon name="check" size={19} /></button>
        {:else}
          <button class="ghost" aria-label={t("Mark unread")} title={t("Mark unread")} onclick={() => void bulk({ kind: "unread" })}><Icon name="mail" size={19} /></button>
        {/if}
        <button class="ghost" aria-label={t("More actions")} title={t("More actions")} onclick={(e) => (selectMenu = { x: e.clientX, y: e.clientY })}><Icon name="more" size={19} /></button>
      </div>
    {/if}
    <form
      class="search"
      class:tucked={searchTucked || (compact.on && checkedRows.length > 0)}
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
        placeholder={place?.kind === "unified" && several ? t("Search all accounts") + "  ( / )" : t("Search mail") + "  ( / )"}
        title={t('Words or "phrases", plus {operators}; or plain words like "from bob last week with pdf"', { operators: "from: to: subject: has:attachment is:unread is:read is:flagged before:YYYY-MM-DD after:YYYY-MM-DD" })}
        spellcheck="false"
        aria-label={t("Search mail")}
        onkeydown={(e) => {
          if (e.key === "Escape") {
            clearSearch();
            searchInput?.blur();
          }
        }}
      />
      {#if search}
        <button type="button" class="ghost clear" onclick={clearSearch} aria-label={t("Clear search")}><Icon name="close" size={15} /></button>
      {/if}
    </form>
    <header class="pane-title" class:hidden-by-selection={compact.on && checkedRows.length > 0}>
      {#if compact.on}
        <button class="ghost drawer-button" aria-label={t("Folders and views")} title={t("Folders and views")} onclick={() => (drawer = true)}>
          <Icon name="menu" size={20} />
        </button>
      {/if}
      {#if search}
        {#if savingSearch !== null}
          <form class="save-search" onsubmit={saveSearch}>
            <!-- svelte-ignore a11y_autofocus -->
            <input bind:value={savingSearch} aria-label={t("Name of the saved search")} maxlength="60" autofocus onkeydown={(e) => e.key === "Escape" && (savingSearch = null)} />
            <button class="small" disabled={!savingSearch.trim()}>{t("Save")}</button>
          </form>
        {:else}
          <h1>{searchTitle ?? t("Results")}</h1>
          {#if !searchTitle}
            <button class="ghost" aria-label={t("Save search")} title={t("Save search")} onclick={() => (savingSearch = search?.query ?? "")}><Icon name="plus" size={16} /></button>
          {/if}
        {/if}
        {#if searchScopes.length > 1}
          <div class="scope segmented" role="group" aria-label={t("Search in")}>
            {#each searchScopes as [scope, label] (scope)}
              <button aria-pressed={search.scope === scope} onclick={() => runSearch(scope)}>{label}</button>
            {/each}
          </div>
        {/if}
      {:else}
        <h1>{title}</h1>
      {/if}
      {#if hasCalendar && !showAgenda && !compact.on}
        <button class="ghost" aria-label={t("Show calendar and tasks")} title={t("Show calendar and tasks")} onclick={() => void updatePrefs({ agendaPanel: true })}>
          <Icon name="calendar" size={17} />
        </button>
      {/if}
      {#if recoverHere}
        <button class="ghost" aria-label={t("Recover deleted items")} title={t("Recover deleted items")} onclick={() => (recoverFor = recoverHere)}>
          <Icon name="undo" size={16} />
        </button>
      {/if}
      {#if inboxHere && !compact.on}
        <button class="ghost" aria-label={t("Triage")} title={t("Triage: decide on each conversation, one at a time")} onclick={() => selectPlace({ kind: "triage" })}>
          <Icon name="sparkle" size={16} />
        </button>
        <button class="ghost" aria-label={t("Clean up")} title={t("Clean up: who fills your inbox")} onclick={() => selectPlace({ kind: "cleanup" })}>
          <Icon name="broom" size={16} />
        </button>
      {/if}
      {#if !compact.on}
      <button
        class="ghost"
        aria-label={t("Refresh")}
        onclick={() => {
          for (const a of accounts.list) void refreshMailboxes(a.key);
          void loadPage(0);
        }}
        title={t("Refresh")}><Icon name="refresh" size={16} /></button
      >
      {/if}
    </header>
    {#if splitHere}
      <InboxTabs value={inboxTab} counts={tabCounts} onChange={chooseTab} onRead={() => selectPlace({ kind: "newsletters" })} />
    {/if}
    {#if offlineAccounts.length}
      <p class="status pad" role="status" title={offlineAccounts.map((a) => accounts.statuses[a.key]).map((s) => (s?.state === "offline" ? translateMessage(s.message) : "")).join("\n")}>
        <Icon name="offline" size={14} />
        {several && offlineAccounts.length < accounts.list.length
          ? t("{accounts}: offline, showing saved mail.", { accounts: offlineAccounts.map(accountLabel).join(", ") })
          : t("Offline: showing saved mail.")}
        {t("Reconnecting automatically…")}
        {#if pendingTotal > 0}
          {tn("{n} change waiting to sync.", "{n} changes waiting to sync.", pendingTotal)}
        {/if}
      </p>
    {/if}
    {#if search && understood && search.query === understood.query}
      <p class="understood pad" role="status">
        <Icon name="sparkle" size={14} />
        <span>{t("Searching for")} <code>{understood.query}</code></span>
        <button class="ghost small" onclick={() => void runSearch(search?.scope, true)}>{t("Search the words instead")}</button>
      </p>
    {/if}
    {#if search?.offline}
      <p class="status pad" role="status">{t("Some results come from mail saved on this device only.")}</p>
    {/if}
    {#if error}<p class="error pad" role="alert">{error}</p>{/if}
    {#if toast}
      <p class="pad toast" class:error={toastIsError} class:status={!toastIsError} role={toastIsError ? "alert" : "status"}>
        {toast}
        {#if toastAction}
          <button class="small toast-action" onclick={() => toastAction?.run()}>{toastAction.label}</button>
        {/if}
      </p>
    {/if}
    <div class="scroll" use:pullRefresh={{ enabled: compact.on && !search && !checked.length, onRefresh: refreshList }} onscroll={onListScroll}>
      {#if !search && place?.kind === "mailbox" && currentMailbox && accounts.screener[place.account] === currentMailbox.id}
        <ScreenerView account={place.account} mailboxId={currentMailbox.id} selected={open} onOpen={selectThread} />
      {:else}
      {#if heldCount > 0 && nextDeliveryAt}
        <div class="held" role="status">
          <Icon name="clock" size={15} />
          <span>{tn("{n} new message arrives at {time}.", "{n} new messages arrive at {time}.", heldCount, { time: dateFormat({ hour: "numeric", minute: "2-digit" }).format(nextDeliveryAt) })}</span>
          <button class="small secondary" onclick={() => (showHeldUntil = nextDeliveryAt.getTime())}>{t("Show now")}</button>
        </div>
      {/if}
      <MessageList
        items={visibleItems}
        {total}
        loading={listLoading}
        selected={open}
        showAccount={spansAccounts}
        outgoing={!search && ["sent", "drafts", "scheduled"].includes(currentMailbox?.role ?? "")}
        onSelect={selectThread}
        onMenu={openRowMenu}
        {quickActions}
        {onSwipe}
        emptyInbox={!search && (currentMailbox?.role === "inbox" || (place?.kind === "unified" && place.view === "inboxes"))}
        menuFor={rowMenu?.row ?? null}
        onLoadMore={() => loadPage(items.length)}
        {checked}
        onCheck={(keys) => (checked = keys)}
        touchSelect={compact.on}
        found={search ? found : undefined}
      />
      {/if}
    </div>
  </section>

  {#if readingPane === "bottom"}
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
    <div
      class="split"
      role="separator"
      aria-orientation="horizontal"
      aria-label={t("Height of the message list")}
      aria-valuemin={20}
      aria-valuemax={80}
      aria-valuenow={readingSplit || 42}
      title={t("Drag to resize, double-click to reset")}
      tabindex="0"
      onpointerdown={splitStart}
      onpointermove={splitMove}
      onpointerup={splitEnd}
      onpointercancel={splitEnd}
      ondblclick={() => void updatePrefs({ readingSplit: 0 })}
      onkeydown={splitKey}
    ></div>
  {/if}
  <section
    class="reader-pane"
    class:slide-left={slide?.dir === "left"}
    class:slide-right={slide?.dir === "right"}
    class:slide-out={slide?.phase === "out"}
    class:slide-wait={slide?.phase === "wait"}
    class:slide-in={slide?.phase === "in"}
  >
    {#if paneOff && open && !compose && !compact.on}
      <div class="back-bar">
        <button class="ghost" onclick={backToList} title={t("Back to the list") + " (Esc)"}>
          <Icon name="left" size={16} /><span>{title ? t("Back to {folder}", { folder: title }) : t("Back to the list")}</span>
        </button>
      </div>
    {/if}
    {#if compose}
      {#key compose.account + compose.draft.id}
        <Composer
          bind:this={composer}
          account={compose.account}
          initial={compose.draft}
          context={compose.context}
          kind={compose.kind}
          intro={compose.intro}
          collision={compose.collision ?? null}
          canArchive={!!compose.archive}
          online={accounts.statuses[compose.account]?.state === "online"}
          onClose={closeCompose}
          onPopOut={isAndroid ? undefined : popOutCompose}
          {onOpenSpace}
        />
      {/key}
    {:else if checkedRows.length > 1}
      {@const accountsIn = [...new Set(checkedRows.map((r) => r.account))]}
      <BulkActions
        rows={checkedRows}
        mailboxes={accountsIn.length === 1 ? (accounts.mailboxes[accountsIn[0]] ?? []) : null}
        onAction={(a) => void bulk(a)}
        onLabels={(x, y) => (bulkLabels = { x, y })}
        onClear={() => (checked = [])}
      />
    {:else if thread && open}
      {#key open.account + open.threadId}
        <Reader
          bind:this={reader}
          account={open.account}
          emails={thread}
          mailboxes={accounts.mailboxes[open.account] ?? []}
          mailbox={readerMailbox}
          onRemoteAllowed={() => open && loadThread(open.account, open.threadId, false)}
          onAction={onReaderAction}
          onPopOut={isAndroid ? undefined : popOutOpen}
          onBack={compact.on ? backToList : undefined}
          onBodyLoad={slideIn}
          backLabel={title ? t("Back to {folder}", { folder: title }) : t("Back to the list")}
          labels={openRow?.labels ?? []}
          onPerson={(who) => (personFor = who)}
          onLabels={(x, y) => open && (labelMenu = { x, y, target: { account: open.account, threadId: open.threadId, emailId: open.emailId }, row: openRow, active: openRow?.labels ?? [] })}
          onSenderRule={(kind, sender) => open && (ruleFor = { account: open.account, sender, kind })}
          {onEventFrom}
          {onOpenSpace}
        />
      {/key}
    {:else if threadLoading}
      <p class="placeholder">{t("Loading…")}</p>
    {:else if open && threadError}
      <p class="placeholder">{threadError}</p>
    {:else}
      {@const tip = t("Tip: press {key} for keyboard shortcuts.").split("{key}")}
      <div class="placeholder empty-state">
        <Icon name="mail" size={56} />
        <p>{t("Select a conversation to read it.")}</p>
        <p class="tip">{tip[0]}<kbd>?</kbd>{tip[1] ?? ""}</p>
      </div>
    {/if}
  </section>
  {/if}
  {#if showAgenda}
    <AgendaPanel {onOpenCalendar} {onEventFrom} onFindMail={(q) => searchFor(q, null)} onClose={() => void updatePrefs({ agendaPanel: false })} />
  {/if}
  </div>
</div>

{#if personFor}
  <PersonCard
    person={personFor}
    onClose={() => (personFor = null)}
    onOpen={(row) => void openMessage(row)}
    onWrite={writeTo}
    onSearch={(q, name) => searchFor(q, name)}
  />
{/if}
{#if labelMenu}
  {@const lm = labelMenu}
  <LabelMenu
    x={lm.x}
    y={lm.y}
    active={lm.active}
    onToggle={(keyword, value) => void act(lm.target, lm.row, { kind: "label", keyword, value })}
    onClose={() => (labelMenu = null)}
  />
{/if}
{#if bulkLabels}
  {@const bl = bulkLabels}
  <LabelMenu
    x={bl.x}
    y={bl.y}
    active={checkedRows.length ? (checkedRows[0].labels ?? []).filter((k) => checkedRows.every((r) => r.labels?.includes(k))) : []}
    onToggle={(keyword, value) => void bulk({ kind: "label", keyword, value })}
    onClose={() => (bulkLabels = null)}
  />
{/if}
{#if selectMenu}
  <ContextMenu x={selectMenu.x} y={selectMenu.y} label={t("Selected conversations")} items={selectMenuItems()} onClose={() => (selectMenu = null)} />
{/if}
{#if rowMenu}
  <ContextMenu
    x={rowMenu.x}
    y={rowMenu.y}
    label={t("Message “{subject}”", { subject: rowMenu.row.subject || t("(no subject)") })}
    items={rowMenu.items}
    onClose={() => (rowMenu = null)}
  />
{/if}

{#if snoozeFor}
  {@const { target, row } = snoozeFor}
  <WhenMenu
    title={t("Snooze until")}
    pickLabel={t("Snooze")}
    onPick={(until) => {
      snoozeFor = null;
      void act(target, row, { kind: "snooze", until });
    }}
    onCancel={() => (snoozeFor = null)}
  />
{/if}

{#if moveFor}
  {@const { mailboxes, run: moveTo } = moveFor}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && (moveFor = null)} onkeydown={(e) => e.stopPropagation()}>
    <div class="move-dialog" role="dialog" aria-modal="true" aria-labelledby="move-dialog-title" use:modal={{ onClose: () => (moveFor = null) }}>
      <h2 id="move-dialog-title">{t("Move to folder")}</h2>
      <ul>
        {#each mailboxes as { mailbox: m, depth } (m.id)}
          <li>
            <button
              class="folder"
              style:padding-left="{0.6 + depth * 1.1}rem"
              onclick={() => {
                moveFor = null;
                moveTo(m.id);
              }}
            >
              <Icon name={iconForRole[m.role ?? ""] ?? "folder"} size={16} /><span>{mailboxName(m)}</span>
            </button>
          </li>
        {/each}
      </ul>
      <button class="secondary cancel" onclick={() => (moveFor = null)}>{t("Cancel")}</button>
    </div>
  </div>
{/if}

{#if ruleFor}
  {@const r = ruleFor}
  <SenderRuleDialog
    account={r.account}
    sender={r.sender}
    kind={r.kind}
    mailboxes={accounts.mailboxes[r.account] ?? []}
    onDone={(message) => senderRuleDone(r.account, message)}
    onClose={() => (ruleFor = null)}
  />
{/if}

{#if confirmFor}
  <FolderDialog {...confirmFor} danger onClose={() => (confirmFor = null)} />
{/if}

{#if recoverFor}
  <RecoverDialog account={recoverFor} onClose={() => (recoverFor = null)} />
{/if}

{#if settingsOpen}
  <Settings
    initialTab={settingsAt?.tab}
    initialAccount={settingsAt?.account}
    onClose={() => ((settingsOpen = false), (settingsAt = null), onSettingsClosed?.())}
    onAddAccount={() => ((settingsOpen = false), (signIn = { account: null }))}
    onSignInAgain={(account) => ((settingsOpen = false), (signIn = { account }))}
  />
{/if}

{#if signIn}
  {@const prefill = signIn.account ? accountOf(signIn.account) : undefined}
  <div
    class="backdrop login-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label={signIn.account ? t("Sign in again") : t("Add an account")}
    use:modal={{ onClose: () => (signIn = null) }}
  >
    <Login
      title={prefill ? t("Sign in again") : t("Add an account")}
      lead={prefill ? t("{account} needs you to sign in again.", { account: accountLabel(prefill) }) : t("Sign in to another mail account.")}
      notice={prefill ? translateMessage(accounts.authFailed[prefill.key]?.message ?? "") || null : null}
      initialServer={prefill?.server ?? ""}
      initialUsername={prefill?.username ?? ""}
      initialMode={prefill?.auth.type === "oAuth" ? "browser" : "password"}
      onLogin={signedIn}
      onCancel={() => (signIn = null)}
    />
  </div>
{/if}

{#if shortcutsOpen}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={() => (shortcutsOpen = false)}>
    <div class="shortcuts" role="dialog" aria-modal="true" use:modal={{ onClose: () => (shortcutsOpen = false) }} aria-label={t("Keyboard shortcuts")}>
      <h2>{t("Keyboard shortcuts")}</h2>
      <dl>
        {#each SHORTCUTS as [keys, what] (keys)}
          <dt>{#each keys.split(/\s+/) as k, i (i)}{#if k === "/" && keys.includes(" / ")}<span class="or">/</span>{:else if k === "or"}<span class="or">{t("or")}</span>{:else}<kbd>{k}</kbd>{/if}{/each}</dt>
          <dd>{t(what)}</dd>
        {/each}
      </dl>
    </div>
  </div>
{/if}

<style>
  .layout {
    --sidebar-w: 15.5rem;
    position: relative;
    display: grid;
    grid-template-columns: var(--sidebar-w) minmax(18rem, 26rem) 1fr;
    /* The same columns minus the sidebar, for the Aurora/Business sheet (app.css):
       it has its own grid rather than a subgrid, see the wide-view note below. */
    --sheet-cols: minmax(18rem, 26rem) 1fr;
    height: var(--app-h, 100vh);
    background: var(--bg);
  }
  .layout.with-agenda {
    grid-template-columns: var(--sidebar-w) minmax(16rem, 24rem) 1fr minmax(14rem, 17rem);
    --sheet-cols: minmax(16rem, 24rem) 1fr minmax(14rem, 17rem);
  }
  .sheet {
    display: contents;
  }
  /* Focus mode: no sidebar or side panel; while reading or writing, only that pane,
     centred at a comfortable width. */
  .layout.focus {
    grid-template-columns: minmax(18rem, 26rem) 1fr;
    --sheet-cols: minmax(18rem, 26rem) 1fr;
  }
  .layout.focus-reading {
    grid-template-columns: 1fr;
    --sheet-cols: 1fr;
  }
  .layout.focus > :global(.sidebar),
  .layout.focus > .resize,
  .layout.focus-reading .list-pane {
    display: none;
  }
  .layout.focus .list-pane {
    margin-left: var(--pane-gap);
  }
  .layout.focus-reading .reader-pane {
    justify-self: center;
    width: calc(100% - 2 * var(--pane-gap));
    max-width: 52rem;
    margin: var(--pane-gap) auto;
  }
  :global([data-style="classic"]) .layout.focus-reading .reader-pane {
    margin: 0.5rem auto;
    border-radius: var(--radius);
  }
  :global([data-style="minimal"]) .layout.focus-reading .reader-pane {
    margin: 0 auto;
    border-right: 1px solid var(--border);
  }
  /* Aurora: the one sheet spans the layout, centred while reading. */
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.focus > .sheet {
    grid-column: 1 / -1;
    margin-left: 0.7rem;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.focus-reading > .sheet {
    justify-self: center;
    width: calc(100% - 1.4rem);
    max-width: 52rem;
    margin: 0.7rem auto;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.focus-reading .reader-pane {
    justify-self: stretch;
    width: auto;
    max-width: none;
    margin: 0;
    border-left: 0;
    border-image: none;
  }
  .layout.focus .reader-pane,
  .layout.focus .list-pane {
    animation: focus-in 0.22s var(--ease);
  }
  /* Another name, so the reader (already animated) plays it again. */
  .layout.leaving-focus > :global(.sidebar),
  .layout.leaving-focus .list-pane,
  .layout.leaving-focus .reader-pane {
    animation: focus-out 0.22s var(--ease);
  }
  @keyframes focus-out {
    from {
      opacity: 0.35;
      transform: scale(0.99);
    }
  }
  @keyframes focus-in {
    from {
      opacity: 0.35;
      transform: scale(0.99);
    }
    to {
      opacity: 1;
      transform: none;
    }
  }
  /* Reading pane below the list: list | reader stacked in one column. */
  .layout {
    --list-h: 42%;
  }
  .layout.pane-bottom {
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
    grid-template-rows: var(--list-h) minmax(0, 1fr);
    grid-template-areas: "side list" "side reader";
  }
  .layout.pane-bottom.with-agenda {
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr) minmax(14rem, 17rem);
    grid-template-areas: "side list agenda" "side reader agenda";
  }
  .layout.pane-bottom.focus {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas: "list" "reader";
  }
  .layout.pane-bottom.focus-reading {
    grid-template-rows: minmax(0, 1fr);
    grid-template-areas: "reader";
  }
  .layout.pane-bottom > :global(.sidebar),
  .layout.pane-off > :global(.sidebar) {
    grid-area: side;
  }
  .layout.pane-bottom .list-pane {
    grid-area: list;
  }
  .layout.pane-bottom .reader-pane {
    grid-area: reader;
    margin-top: 0;
    margin-left: var(--pane-gap);
  }
  .layout.pane-bottom :global(.agenda),
  .layout.pane-off :global(.agenda) {
    grid-area: agenda;
  }
  .layout.pane-bottom .sheet > :global(:is(.attachments-view, .wide-view)) {
    grid-column: list;
    grid-row: list-start / reader-end;
  }
  .layout.pane-bottom.focus-reading .split {
    display: none;
  }
  .split {
    grid-area: reader;
    align-self: start;
    position: relative;
    z-index: 5;
    height: 0.6rem;
    margin-top: calc(-0.3rem - var(--pane-gap) / 2);
    cursor: row-resize;
    touch-action: none;
  }
  .split::after {
    content: "";
    position: absolute;
    left: 1rem;
    right: 1rem;
    top: calc(0.3rem - 1px);
    height: 2px;
    border-radius: 2px;
    background: transparent;
    transition: background 0.15s var(--ease);
  }
  .split:hover::after,
  .split:focus-visible::after,
  .layout.splitting .split::after {
    background: var(--accent);
  }
  .split:focus-visible {
    outline: none;
  }
  .layout.splitting {
    cursor: row-resize;
    user-select: none;
  }
  :global([data-style="classic"]) .layout.pane-bottom .list-pane {
    margin: 0.5rem 0.5rem 0 0.5rem;
    border-right: 1px solid var(--pane-border);
    border-bottom: 0;
    border-radius: var(--radius) var(--radius) 0 0;
  }
  :global([data-style="classic"]) .layout.pane-bottom .reader-pane {
    margin: 0 0.5rem 0.5rem 0.5rem;
    border-radius: 0 0 var(--radius) var(--radius);
  }
  :global([data-style="minimal"]) .layout.pane-bottom .reader-pane {
    margin: 0;
    border-top: 1px solid var(--border);
  }
  :global([data-style="minimal"]) .layout.pane-off .reader-pane {
    margin: 0;
  }

  /* Reading pane off: the list takes the width; a conversation replaces it. */
  .layout.pane-off {
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
    grid-template-areas: "side main";
  }
  .layout.pane-off.with-agenda {
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr) minmax(14rem, 17rem);
    grid-template-areas: "side main agenda";
  }
  .layout.pane-off.focus {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas: "main";
  }
  .layout.pane-off .list-pane,
  .layout.pane-off .reader-pane,
  .layout.pane-off .sheet > :global(:is(.attachments-view, .wide-view)) {
    grid-area: main;
  }
  .layout.pane-off .reader-pane {
    display: flex;
    flex-direction: column;
    margin-left: var(--pane-gap);
  }
  .layout.pane-off .reader-pane > :global(:not(.back-bar)) {
    flex: 1 1 auto;
    min-height: 0;
    height: auto;
  }
  .layout.pane-off:not(.pane-off-reading) .reader-pane,
  .layout.pane-off-reading .list-pane {
    display: none;
  }
  :global([data-style="classic"]) .layout.pane-off .list-pane,
  :global([data-style="classic"]) .layout.pane-off .reader-pane {
    margin: 0.5rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
  }
  /* Swiping: the open message slides out, the next one waits hidden for its body,
     then slides in from the side the finger came from. */
  .reader-pane.slide-out > :global(.reader) {
    opacity: 0;
    transition:
      transform 0.14s var(--ease),
      opacity 0.14s var(--ease);
  }
  .reader-pane.slide-out.slide-left > :global(.reader) {
    transform: translateX(-14%);
  }
  .reader-pane.slide-out.slide-right > :global(.reader) {
    transform: translateX(14%);
  }
  .reader-pane.slide-wait > :global(.reader) {
    opacity: 0;
    animation: none;
  }
  .reader-pane.slide-in.slide-left > :global(.reader) {
    animation: slide-from-right 0.22s var(--ease);
  }
  .reader-pane.slide-in.slide-right > :global(.reader) {
    animation: slide-from-left 0.22s var(--ease);
  }
  @keyframes slide-from-right {
    from {
      opacity: 0;
      transform: translateX(14%);
    }
  }
  @keyframes slide-from-left {
    from {
      opacity: 0;
      transform: translateX(-14%);
    }
  }
  .back-bar {
    flex: none;
    display: flex;
    padding: 0.4rem 0.6rem 0;
  }
  .back-bar button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    font-weight: 600;
  }

  /* Aurora/Business: no subgrid. WebView2's renderer crashed
     (STATUS_ACCESS_VIOLATION, a null child in a box's fragment list) when a page
     spanning two subgrid columns was replaced by the list and reader. The sheet
     has its own columns (--sheet-cols) and a wide page takes the first. */
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.wide:not(.pane-bottom, .pane-off) > .sheet {
    grid-template-columns: minmax(0, 1fr);
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.wide.with-agenda:not(.pane-bottom, .pane-off) > .sheet {
    grid-template-columns: minmax(0, 1fr) minmax(14rem, 17rem);
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.wide:not(.pane-bottom, .pane-off) .sheet > :global(:is(.attachments-view, .wide-view)) {
    grid-column: 1;
  }

  /* Aurora: in these layouts the sheet has its own rows/areas (no subgrid). */
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom > .sheet,
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-off > .sheet {
    grid-row: 1 / -1;
    grid-template-columns: minmax(0, 1fr);
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom.with-agenda > .sheet,
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-off.with-agenda > .sheet {
    grid-template-columns: minmax(0, 1fr) minmax(14rem, 17rem);
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom > .sheet {
    grid-template-rows: var(--list-h) minmax(0, 1fr);
    grid-template-areas: "list" "reader";
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom.with-agenda > .sheet {
    grid-template-areas: "list agenda" "reader agenda";
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom.focus-reading > .sheet {
    grid-template-rows: minmax(0, 1fr);
    grid-template-areas: "reader";
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-off > .sheet {
    grid-template-rows: minmax(0, 1fr);
    grid-template-areas: "main";
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-off.with-agenda > .sheet {
    grid-template-areas: "main agenda";
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom .reader-pane {
    margin: 0;
    border-left: 0;
    border-top: 1px solid;
    border-image: linear-gradient(90deg, transparent, var(--divider) 12%, var(--divider) 88%, transparent) 1;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-off .reader-pane {
    margin: 0;
    border-left: 0;
    border-image: none;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom .split {
    margin-top: -0.3rem;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.pane-bottom.focus-reading .reader-pane {
    border-top: 0;
  }

  /* Switching conversations: the new one fades in (no animation with reduced motion, see app.css). */
  .reader-pane > :global(*) {
    animation: swap-in 0.14s var(--ease);
  }
  @keyframes swap-in {
    from {
      opacity: 0;
    }
  }
  .layout.resizing {
    cursor: col-resize;
    user-select: none;
  }
  /* Drag handle on the gap between the sidebar and the list. */
  .resize {
    position: absolute;
    z-index: 5;
    top: 0;
    bottom: 0;
    left: calc(var(--sidebar-w) - 2px);
    width: 0.5rem;
    cursor: col-resize;
    touch-action: none;
  }
  .resize::after {
    content: "";
    position: absolute;
    top: 0.5rem;
    bottom: 0.5rem;
    left: calc(0.25rem - 1px);
    width: 2px;
    border-radius: 2px;
    background: transparent;
    transition: background 0.15s var(--ease);
  }
  .resize:hover::after,
  .resize:focus-visible::after,
  .layout.resizing .resize::after {
    background: var(--accent);
  }
  .resize:focus-visible {
    outline: none;
  }

  /* List and reader are panes of the theme (separate floating cards in Glass,
     one joined card in Classic, hairline columns in Minimal). */
  .list-pane,
  .reader-pane {
    min-width: 0;
    min-height: 0;
    margin: var(--pane-gap) var(--pane-gap) var(--pane-gap) 0;
    border: 1px solid var(--pane-border);
    border-radius: var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
  }
  .list-pane {
    display: flex;
    flex-direction: column;
    margin-left: var(--pane-gap);
  }
  .reader-pane {
    overflow: hidden;
    background: var(--well);
    border-color: transparent;
    box-shadow: none;
  }
  :global([data-style="glass"]) .reader-pane {
    background: var(--pane-bg);
    border-color: var(--pane-border);
    box-shadow: var(--pane-shadow);
  }
  :global([data-style="classic"]) .list-pane {
    margin: 0.5rem 0 0.5rem 0.5rem;
    border-right: 0;
    border-radius: var(--radius) 0 0 var(--radius);
  }
  :global([data-style="classic"]) .reader-pane {
    margin: 0.5rem 0.5rem 0.5rem 0;
    border-color: var(--border);
    border-radius: 0 var(--radius) var(--radius) 0;
  }
  :global([data-style="minimal"]) .list-pane,
  :global([data-style="minimal"]) .reader-pane {
    margin: 0;
    border: 0;
    border-left: 1px solid var(--border);
    border-radius: 0;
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
  /* Phone: the search field slides away while scrolling down (and while selecting). */
  .layout.compact .search {
    max-height: 3rem;
    transition:
      max-height 0.2s var(--ease),
      margin 0.2s var(--ease),
      opacity 0.15s var(--ease),
      border-color 0.15s;
  }
  .layout.compact .search.tucked {
    max-height: 0;
    margin-top: 0;
    margin-bottom: 0;
    border-width: 0;
    opacity: 0;
    overflow: hidden;
  }
  .pane-title.hidden-by-selection {
    display: none;
  }
  /* Phone: what to do with the selected conversations, in place of the header. */
  .select-bar {
    display: flex;
    align-items: center;
    gap: 0.1rem;
    padding: 0.6rem 0.5rem 0.5rem;
  }
  .select-bar .select-count {
    flex: 1;
    margin-left: 0.3rem;
    font-size: 1.1rem;
    font-weight: 650;
  }
  .select-bar button {
    padding: 0.55rem;
  }
  .pane-title {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    padding: 0.55rem 0.75rem 0.4rem 1.1rem;
  }
  /* In a narrow list the search scope goes to its own line instead of
     pushing the header buttons out of the column. */
  .pane-title .scope {
    order: 1;
  }
  .held {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0 0.75rem 0.4rem;
    padding: 0.45rem 0.7rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--accent) 10%, transparent);
    color: var(--fg);
    font-size: 0.88em;
  }
  .held span {
    flex: 1;
  }
  .save-search {
    display: flex;
    flex: 1;
    gap: 0.4rem;
    min-width: 0;
  }
  .save-search input {
    flex: 1;
    min-width: 0;
  }
  h1 {
    flex: 1;
    margin: 0;
    font-size: var(--title-size);
    font-weight: 750;
    letter-spacing: -0.02em;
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
  /* How plain words in the search box were read. */
  .understood {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    font-size: 0.85em;
    color: var(--muted);
    background: color-mix(in srgb, var(--accent) 7%, var(--surface-2));
    border: 1px solid color-mix(in srgb, var(--accent) 25%, var(--border));
  }
  .understood code {
    color: var(--fg);
    font-size: 0.95em;
    overflow-wrap: anywhere;
  }
  .understood button {
    margin-left: auto;
  }
  /* Messages float at the bottom centre, above everything. */
  .toast {
    position: fixed;
    z-index: 60;
    left: 50%;
    bottom: 1.4rem;
    transform: translateX(-50%);
    display: flex;
    align-items: center;
    gap: 0.9rem;
    max-width: min(36rem, 90vw);
    margin: 0;
    padding: 0.55rem 0.6rem 0.55rem 1.1rem;
    border: 1px solid var(--pane-border);
    border-radius: 999px;
    background: var(--float-bg);
    color: var(--fg);
    font-size: 0.92em;
    box-shadow: var(--shadow-lg);
    backdrop-filter: blur(18px) saturate(160%);
    animation: toast-in 0.25s var(--ease);
  }
  .toast:not(:has(.toast-action)) {
    padding-right: 1.1rem;
  }
  .toast-action {
    border-radius: 999px;
  }
  .toast.error {
    border-color: color-mix(in srgb, var(--danger) 35%, transparent);
    color: var(--danger);
  }
  @keyframes toast-in {
    from {
      opacity: 0;
      transform: translate(-50%, 8px);
    }
    to {
      opacity: 1;
      transform: translate(-50%, 0);
    }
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
    width: min(34rem, 92vw);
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
  .move-dialog {
    display: grid;
    gap: 0.6rem;
    width: min(22rem, 92vw);
    max-height: 80vh;
    padding: 1rem 1.1rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.15s var(--ease);
  }
  .move-dialog h2 {
    margin: 0;
    font-size: 1.05rem;
  }
  .move-dialog ul {
    display: grid;
    gap: 2px;
    margin: 0;
    padding: 0;
    list-style: none;
    overflow-y: auto;
  }
  .move-dialog .folder {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.6rem;
    width: 100%;
    padding-top: 0.4rem;
    padding-bottom: 0.4rem;
    padding-right: 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: left;
  }
  .move-dialog .folder:hover,
  .move-dialog .folder:focus-visible {
    background: var(--hover);
  }
  .move-dialog .cancel {
    justify-self: end;
  }
  .login-backdrop {
    overflow-y: auto;
    padding: 2rem;
  }
  .or {
    color: var(--faint);
    font-size: 0.85em;
  }

  /* ---- Phone layout (compact.svelte.ts): one column; folders in a drawer. ---- */
  .layout.compact {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas: "main";
    --sheet-cols: minmax(0, 1fr);
    height: 100%;
  }
  .layout.compact > .resize {
    display: none;
  }
  /* Phone: list and reader fill the screen edge to edge, like the other modules. */
  :global(:root) .layout.compact :is(.list-pane, .reader-pane) {
    margin: 0;
    border: 0;
    border-radius: 0;
    box-shadow: none;
  }
  .layout.compact > :global(.sidebar) {
    position: fixed;
    z-index: 40;
    top: 0;
    bottom: 0;
    left: 0;
    width: calc(min(86vw, 21rem) + var(--safe-left, 0px));
    padding-top: var(--safe-top, 0px);
    padding-bottom: var(--safe-bottom, 0px);
    padding-left: var(--safe-left, 0px);
    box-sizing: border-box;
    background-color: var(--surface);
    box-shadow: 0 0 40px rgb(0 0 0 / 0.3);
    transform: translateX(-105%);
    visibility: hidden;
    transition:
      transform 0.22s var(--ease),
      visibility 0s linear 0.22s;
  }
  .layout.compact.drawer-open > :global(.sidebar) {
    transform: none;
    visibility: visible;
    transition: transform 0.22s var(--ease);
  }
  :global(:root:is([data-style="aurora"], [data-style="business"])) .layout.compact > .sheet {
    grid-column: 1 / -1;
    margin: 0;
    border: 0;
    border-radius: 0;
  }
  /* Phone layout, wide views: their bar above the view. */
  .layout.compact.wide {
    grid-template-rows: auto minmax(0, 1fr);
    grid-template-areas: "head" "main";
  }
  .wide-head {
    grid-area: head;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .layout.compact.wide > .sheet {
    grid-template-rows: auto minmax(0, 1fr);
    grid-template-areas: "head" "main";
  }
  /* Phone layout: "New message" floats above the bottom bar. */
  .fab {
    position: fixed;
    z-index: 30;
    right: calc(var(--safe-right, 0px) + 1.1rem);
    bottom: calc(var(--safe-bottom, 0px) + var(--rail-h, 0px) + 1.1rem);
    display: grid;
    place-items: center;
    width: 3.6rem;
    height: 3.6rem;
    padding: 0;
    border-radius: 1.2rem;
    background: var(--primary-bg, var(--accent));
    color: var(--primary-fg, #fff);
    box-shadow: 0 8px 22px -6px color-mix(in srgb, var(--accent) 70%, transparent);
  }
  /* Phone: Settings covers the whole screen; the mail view under it isn't drawn
     at all (Android's webview briefly painted its glass layers over Settings
     when the drawer finished closing). */
  .layout.covered {
    visibility: hidden;
  }
</style>
