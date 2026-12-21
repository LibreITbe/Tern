<script lang="ts">
  import { flattenMailboxes } from "./mailboxTree";
  import { compact } from "./compact.svelte";
  import { askNotificationsOnce, hasBridge, setStayConnected } from "./android.svelte";
  import { loadPrefs, prefs, updatePrefs } from "./prefs.svelte";
  import { onDestroy } from "svelte";
  import { listen } from "@tauri-apps/api/event";
  import { CALENDARS_CAPABILITY, CONTACTS_CAPABILITY, FILES_CAPABILITY, notificationTapped, onAppEvent, startAccounts, toCommandError, windowParams, type Address, type ComposeKind } from "./api";
  import { accounts, refreshAccounts, overallState, overallTitle } from "./accounts.svelte";
  import CalendarView from "./CalendarView.svelte";
  import ContactsView from "./ContactsView.svelte";
  import FilesView from "./FilesView.svelte";
  import Icon from "./Icon.svelte";
  import Login from "./Login.svelte";
  import MailView from "./MailView.svelte";
  import TransferPanel from "./TransferPanel.svelte";
  import AiAsk from "./AiAsk.svelte";
  import CommandPalette from "./CommandPalette.svelte";
  import { focusMode } from "./focus.svelte";
  import StandaloneComposer from "./StandaloneComposer.svelte";
  import StandaloneReader from "./StandaloneReader.svelte";
  import { forgetPeople, refreshBrands, refreshGravatars, refreshGravatarsSoon } from "./people.svelte";
  import { t } from "./i18n.svelte";
  import AuroraBackdrop from "./AuroraBackdrop.svelte";
  import TitleBar from "./TitleBar.svelte";
  import AppLock from "./AppLock.svelte";
  import StatsView from "./StatsView.svelte";
  import SpacesView from "./SpacesView.svelte";
  import MeetingView from "./MeetingView.svelte";
  import WeekReview from "./WeekReview.svelte";
  import WelcomeBack from "./WelcomeBack.svelte";
  import { away, startPresence, welcomeDone } from "./away.svelte";
  import MeetingSoon from "./MeetingSoon.svelte";
  import type { NewDraft, OccurrenceRow } from "./api";
  import TodayView from "./TodayView.svelte";
  import TernMark from "./TernMark.svelte";
  import WelcomeTour from "./WelcomeTour.svelte";
  import { tour } from "./tour.svelte";
  import UpdateBanner from "./UpdateBanner.svelte";
  import { attachShared, takeAndroidShare, takeMailto } from "./updates.svelte";
  import { takeModule, takeNotificationTap, takeShare } from "./android.svelte";

  type View = { name: "loading" } | { name: "login"; notice: string | null } | { name: "main" };
  type Module = "today" | "mail" | "spaces" | "calendar" | "contacts" | "files" | "stats" | "meeting" | "review" | "welcome";

  /** A message or draft window (`#window=…`), or null in the main window. */
  const extra = windowParams();
  const param = (name: string) => extra?.params.get(name) ?? null;
  const composeKind = (): ComposeKind | null => {
    const k = param("compose");
    return k === "reply" || k === "replyAll" || k === "forward" ? k : null;
  };

  let view = $state<View>({ name: "loading" });
  let module = $state<Module>("mail");
  let mail = $state<MailView | null>(null);
  /** Phone: the module Settings was opened from (the bottom bar); closing returns there. */
  let settingsFrom = $state<Module | null>(null);
  let calendar = $state<CalendarView | null>(null);
  let contactsView = $state<ContactsView | null>(null);
  let filesView = $state<FilesView | null>(null);
  let paletteOpen = $state(false);

  const hasCalendar = $derived(accounts.list.some((a) => a.capabilities.includes(CALENDARS_CAPABILITY)));
  const hasContacts = $derived(accounts.list.some((a) => a.capabilities.includes(CONTACTS_CAPABILITY)));
  const hasFiles = $derived(accounts.list.some((a) => a.capabilities.includes(FILES_CAPABILITY)));
  /** The rail is always there (Statistics is a module of its own). */
  const showRail = true;
  /** Focus mode (Mail) hides the rail too. */
  const railShown = $derived(showRail && !(focusMode.on && module === "mail"));
  const paletteModules = $derived([
    { id: "today" as Module, label: t("Today"), icon: "sparkle", hint: "Ctrl+1" },
    { id: "mail" as Module, label: t("Mail"), icon: "mail", hint: "Ctrl+2" },
    { id: "spaces" as Module, label: t("Spaces"), icon: "compass", hint: "Ctrl+7" },
    ...(hasCalendar ? [{ id: "calendar" as Module, label: t("Calendar"), icon: "calendar", hint: "Ctrl+3" }] : []),
    ...(hasContacts ? [{ id: "contacts" as Module, label: t("Contacts"), icon: "contacts", hint: "Ctrl+4" }] : []),
    ...(hasFiles ? [{ id: "files" as Module, label: t("Files"), icon: "cloud", hint: "Ctrl+5" }] : []),
    { id: "stats" as Module, label: t("Statistics"), icon: "chart", hint: "Ctrl+6" },
  ]);

  async function start() {
    try {
      // Cached mail shows right away; connecting happens in the background.
      accounts.list = await startAccounts();
      view = accounts.list.length ? { name: "main" } : { name: "login", notice: null };
    } catch (e) {
      view = { name: "login", notice: toCommandError(e).message };
    }
  }

  async function signedIn() {
    await refreshAccounts();
    view = { name: "main" };
  }

  // The meeting companion: a page of its own (not in the rail); Back returns to where it was opened.
  let meetingRow = $state<OccurrenceRow | null>(null);
  let meetingBack: Module = "today";
  let spacesView = $state<SpacesView | null>(null);
  function openMeeting(row: OccurrenceRow) {
    if (module !== "meeting") meetingBack = module;
    meetingRow = row;
    module = "meeting";
  }

  // Week in review: a page of its own, like the meeting companion.
  let reviewBack: Module = "today";
  function openReview() {
    if (module !== "review") reviewBack = module;
    module = "review";
  }
  /** A new message starting with some text (keep in touch, week in review). */
  function writeWith(to: Address[], account: string | null, subject: string, html: string) {
    module = "mail";
    void mail?.composeMailto({ to, cc: [], bcc: [], subject, bodyHtml: html, files: 0 }, account ?? undefined);
  }
  type MailTarget = { account: string; emailId: string; threadId: string; mailboxId?: string };
  const roleMailbox = (account: string, role: string) =>
    flattenMailboxes(accounts.mailboxes[account] ?? []).find((x) => x.mailbox.role === role)?.mailbox.id;
  const openMail = (to: MailTarget) => ((module = "mail"), void mail?.openNotified(to));

  function write(account: string, to: Address) {
    module = "mail";
    void mail?.composeTo(account, to);
  }

  // Contact changes (here or elsewhere): photos and "is a contact" are asked again.
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.contacts) forgetPeople();
    if (e.type === "synced") refreshGravatarsSoon();
    else if (e.type === "avatarsChanged") {
      refreshGravatars();
      refreshBrands();
    }
    // Preferences taken from another device (settings sync).
    else if (e.type === "settingsChanged") void loadPrefs();
  });
  // "New message" in the tray menu (main window only).
  const unlistenCompose = extra
    ? Promise.resolve(() => {})
    : listen("tern-compose", () => {
        module = "mail";
        void mail?.newMessage();
      });
  // "Reply with signed copy" in the PDF viewer: Rust made the reply with the
  // signed PDF attached; the mail view opens it.
  const unlistenSigned = extra
    ? Promise.resolve(() => {})
    : listen<NewDraft>("tern-open-draft", (e) => {
        module = "mail";
        void mail?.openNewDraft(e.payload);
      });
  // A click or Reply on a new-mail notification (Rust shows the window first).
  const unlistenNotified = extra
    ? Promise.resolve(() => {})
    : listen<Parameters<NonNullable<typeof mail>["openNotified"]>[0]>("tern-notification", (e) => {
        if (!e.payload.account) return;
        module = "mail";
        void mail?.openNotified(e.payload);
      });
  // mailto: links (Tern as the system's mail app): taken once the mail view is
  // there (at start, after signing in, and when another launch hands one over).
  async function openMailtoLink() {
    if (extra || view.name !== "main" || !mail) return;
    const share = takeShare();
    const m = share
      ? await takeAndroidShare(share).catch(() => null)
      : await takeMailto().catch(() => null);
    if (!m) return;
    module = "mail";
    await mail.composeMailto(m);
  }
  const unlistenMailto = extra ? Promise.resolve(() => {}) : listen("tern-mailto", () => void openMailtoLink());
  // Android: a tapped notification (the plugin doesn't say which; MainActivity does).
  function openTappedNotification() {
    if (extra || view.name !== "main" || !mail) return;
    const id = takeNotificationTap();
    if (id !== null) void notificationTapped(id).catch(() => {});
  }
  if (!extra) window.addEventListener("tern-notification-tap", openTappedNotification);
  // Android: a launcher shortcut (long-press the icon) chose a module.
  function openShortcutModule() {
    if (extra || view.name !== "main") return;
    const m = takeModule();
    if (m === "today" || m === "mail") module = m;
    else if (m === "calendar" && hasCalendar) module = "calendar";
    else if (m === "contacts" && hasContacts) module = "contacts";
  }
  if (!extra) window.addEventListener("tern-module", openShortcutModule);
  $effect(() => {
    if (view.name === "main" && accounts.list.length) openShortcutModule();
  });
  $effect(() => {
    if (view.name === "main" && mail && accounts.list.length) openTappedNotification();
  });
  // Welcome back: when you've been away (away.svelte.ts).
  $effect(() => {
    if (view.name === "main" && !extra && accounts.list.length) startPresence();
  });
  let welcomeSince = $state(Math.floor(Date.now() / 1000) - 7 * 86_400);
  let welcomeBack: Module = "today";
  function openWelcome(since?: number) {
    welcomeSince = since ?? away.since ?? Math.floor(Date.now() / 1000) - 7 * 86_400;
    welcomeDone();
    if (module !== "welcome") welcomeBack = module;
    module = "welcome";
  }

  // Android: shared while Tern was already open (MainActivity.onNewIntent).
  const onShare = () => void openMailtoLink();
  if (!extra) window.addEventListener("tern-share", onShare);
  $effect(() => {
    if (view.name === "main" && mail && accounts.list.length) void openMailtoLink();
  });
  onDestroy(() => {
    unlisten.then((f) => f());
    unlistenCompose.then((f) => f());
    unlistenSigned.then((f) => f());
    unlistenMailto.then((f) => f());
    unlistenNotified.then((f) => f());
    window.removeEventListener("tern-share", onShare);
    window.removeEventListener("tern-notification-tap", openTappedNotification);
    window.removeEventListener("tern-module", openShortcutModule);
  });

  function onKeydown(e: KeyboardEvent) {
    // Text size: Ctrl + / Ctrl - / Ctrl 0 (anywhere, like a browser).
    if (e.ctrlKey && !e.altKey && !e.metaKey && ["+", "=", "-", "0"].includes(e.key)) {
      e.preventDefault();
      const now = prefs.value.textScale || 100;
      const next = e.key === "0" ? 100 : Math.min(150, Math.max(80, now + (e.key === "-" ? -10 : 10)));
      if (next !== now) void updatePrefs({ textScale: next });
      return;
    }
    if (view.name !== "main" || !e.ctrlKey || e.altKey || e.metaKey) return;
    // Command palette: Ctrl+K (or Ctrl+P), not over another dialog.
    if (!e.shiftKey && (e.key === "k" || e.key === "K" || e.key === "p" || e.key === "P")) {
      e.preventDefault();
      if (paletteOpen) paletteOpen = false;
      else if (!document.querySelector('[aria-modal="true"]')) paletteOpen = true;
      return;
    }
    if (e.key === "1") module = "today";
    else if (e.key === "2") module = "mail";
    else if (e.key === "3" && hasCalendar) module = "calendar";
    else if (e.key === "4" && hasContacts) module = "contacts";
    else if (e.key === "5" && hasFiles) module = "files";
    else if (e.key === "6") module = "stats";
    else if (e.key === "7") module = "spaces";
    else return;
    e.preventDefault();
  }

  /** The webview's own menu (Back, Reload, …) only where it helps: editing text and copying a selection. */
  function onContextMenu(e: MouseEvent) {
    if (e.defaultPrevented) return;
    const el = e.target as HTMLElement | null;
    const editable =
      !!el &&
      (el.isContentEditable ||
        el.tagName === "TEXTAREA" ||
        (el.tagName === "INPUT" && !["checkbox", "radio", "button", "submit", "reset", "range", "color", "file"].includes((el as HTMLInputElement).type)));
    const selection = window.getSelection();
    if (editable || (selection && !selection.isCollapsed && selection.toString().trim())) return;
    e.preventDefault();
  }

  // Android, once signed in: the background connection as set (Settings ›
  // Notifications), and the one-time question whether Tern may notify.
  $effect(() => {
    if (!hasBridge || extra) return;
    const signedIn = view.name === "main" && accounts.list.length > 0;
    setStayConnected(signedIn && prefs.value.stayConnected);
    if (signedIn && prefs.value.notifyNewMail) askNotificationsOnce();
  });

  // The welcome tour: once per device, after the first sign-in (shortly, so the
  // mail view has drawn what it points at). Always in Mail.
  let tourOffered = false;
  $effect(() => {
    if (extra || tourOffered || view.name !== "main" || prefs.value.tourSeen || !accounts.list.length || compact.on) return;
    tourOffered = true;
    setTimeout(() => (tour.open = true), 800);
  });
  $effect(() => {
    if (tour.open) module = "mail";
  });
  function closeTour() {
    tour.open = false;
    if (!prefs.value.tourSeen) void updatePrefs({ tourSeen: true });
  }

  // Extra windows don't start the accounts (the main window did); they pick up
  // preference changes made elsewhere when they come to the front.
  if (!extra) start();
</script>

<svelte:window onkeydown={onKeydown} oncontextmenu={onContextMenu} onfocus={() => extra && void loadPrefs()} />

{#if prefs.value.titleBar === "integrated"}
  <TitleBar />
{/if}
<main class:full={view.name === "main" || !!extra}>
  {#if extra && param("account")}
    {#if extra.kind === "compose"}
      <StandaloneComposer
        account={param("account")!}
        draftId={param("draft")}
        kind={composeKind()}
        emailId={param("email")}
        threadId={param("thread")}
        serverDraft={param("serverDraft") === "1"}
      />
    {:else if param("thread")}
      <StandaloneReader
        account={param("account")!}
        threadId={param("thread")!}
        emailId={extra.kind === "email" ? param("email") : null}
        mailboxId={param("mailbox")}
      />
    {/if}
  {:else if view.name === "loading"}
    <p class="starting">{t("Starting…")}</p>
  {:else if view.name === "login"}
    <Login onLogin={signedIn} notice={view.notice} />
  {:else}
    <div class="shell" class:with-rail={railShown} class:compact={compact.on}>
      {#if railShown}
        <nav class="rail" aria-label={t("Apps")}>
          <!-- The app's mark, with all accounts' connection as a badge (details on hover). -->
          <span class="rail-logo" role="img" aria-label={"Tern · " + overallTitle()} title={overallTitle()}>
            <TernMark tile size={36} />
            <span class="conn {overallState()}"></span>
          </span>
          <button class:active={module === "today"} aria-current={module === "today" ? "page" : undefined} title={t("Today") + " (Ctrl+1)"} onclick={() => (module = "today")}>
            <Icon name="sparkle" size={20} /><span>{t("Today")}</span>
          </button>
          <button class:active={module === "mail"} aria-current={module === "mail" ? "page" : undefined} title={t("Mail") + " (Ctrl+2)"} onclick={() => (module = "mail")}>
            <Icon name="mail" size={20} /><span>{t("Mail")}</span>
          </button>
          <!-- Spaces (and its Flock) need a bigger screen than a phone; tablets keep it. -->
          {#if !compact.on}
            <button class:active={module === "spaces"} aria-current={module === "spaces" ? "page" : undefined} title={t("Spaces") + " (Ctrl+7)"} onclick={() => (module = "spaces")}>
              <Icon name="compass" size={20} /><span>{t("Spaces")}</span>
            </button>
          {/if}
          {#if hasCalendar}
            <button
              class:active={module === "calendar"}
              aria-current={module === "calendar" ? "page" : undefined}
              title={t("Calendar") + " (Ctrl+3)"}
              onclick={() => (module = "calendar")}
            >
              <Icon name="calendar" size={20} /><span>{t("Calendar")}</span>
            </button>
          {/if}
          {#if hasContacts}
            <button
              class:active={module === "contacts"}
              aria-current={module === "contacts" ? "page" : undefined}
              title={t("Contacts") + " (Ctrl+4)"}
              onclick={() => (module = "contacts")}
            >
              <Icon name="contacts" size={20} /><span>{t("Contacts")}</span>
            </button>
          {/if}
          {#if hasFiles}
            <button
              class:active={module === "files"}
              aria-current={module === "files" ? "page" : undefined}
              title={t("Files") + " (Ctrl+5)"}
              onclick={() => (module = "files")}
            >
              <Icon name="cloud" size={20} /><span>{t("Files")}</span>
            </button>
          {/if}
          <!-- Phone: Settings from every module (on larger screens it is in the account menu). -->
          {#if compact.on}
            <button title={t("Settings")} onclick={() => ((settingsFrom = module), (module = "mail"), mail?.openSettings())}>
              <Icon name="settings" size={20} /><span>{t("Settings")}</span>
            </button>
          {/if}
          <button
            class="stats"
            class:active={module === "stats"}
            aria-current={module === "stats" ? "page" : undefined}
            title={t("Statistics") + " (Ctrl+6)"}
            onclick={() => (module = "stats")}
          >
            <Icon name="chart" size={20} /><span>{t("Statistics")}</span>
          </button>
        </nav>
      {/if}
      <!-- Both stay mounted so switching keeps your place (and an open draft). -->
      <div class="module" class:hidden={module !== "mail"}>
        <MailView
          bind:this={mail}
          active={module === "mail"}
          onNoAccounts={() => (view = { name: "login", notice: null })}
          onOpenCalendar={() => (module = "calendar")}
          onEventFrom={hasCalendar ? (title, description, when) => ((module = "calendar"), calendar?.startEventFrom(title, description, when)) : undefined}
          onOpenSpace={(id) => ((module = "spaces"), spacesView?.openSpace(id))}
          onSettingsClosed={() => {
            if (settingsFrom && module === "mail") module = settingsFrom;
            settingsFrom = null;
          }}
        />
      </div>
      {#if hasCalendar}
        <div class="module" class:hidden={module !== "calendar"}>
          <CalendarView
            bind:this={calendar}
            active={module === "calendar"}
            onMeetingPage={openMeeting}
            onOpenMail={(to) => openMail({ ...to, mailboxId: to.role ? roleMailbox(to.account, to.role) : undefined })}
            onOpenContact={hasContacts ? (account, id) => ((module = "contacts"), contactsView?.openContact(account, id)) : undefined}
          />
        </div>
      {/if}
      {#if hasContacts}
        <div class="module" class:hidden={module !== "contacts"}>
          <ContactsView bind:this={contactsView} active={module === "contacts"} onWrite={write} />
        </div>
      {/if}
      {#if hasFiles}
        <div class="module" class:hidden={module !== "files"}>
          <FilesView bind:this={filesView} active={module === "files"} />
        </div>
      {/if}
      {#if module === "today"}
        <div class="module today">
          <TodayView
            onMeeting={openMeeting}
            onOpen={(row) => ((module = "mail"), void mail?.openMessage(row))}
            onPlace={(view) => ((module = "mail"), mail?.goTo({ kind: "unified", view }))}
            onBills={() => ((module = "mail"), mail?.goTo({ kind: "bills" }))}
            onOpenMail={openMail}
            onNudge={(to, html) => ((module = "mail"), void mail?.replyWith(to, html))}
            onWrite={(to, account, html) => writeWith([to], account, "", html)}
            onOpenSpace={(id) => ((module = "spaces"), spacesView?.openSpace(id))}
            onReview={openReview}
            awaySince={away.since}
            onWelcome={() => openWelcome()}
            onWelcomeDismiss={welcomeDone}
            onBlockTime={hasCalendar ? (title, description, start, end) => ((module = "calendar"), void calendar?.startEventFrom(title, description, { start, end })) : undefined}
          />
        </div>
      {/if}
      <!-- Stays mounted (hidden) like Mail, so a space keeps its scroll position. -->
      <div class="module" class:hidden={module !== "spaces"}>
        <SpacesView
          bind:this={spacesView}
          active={module === "spaces"}
          onOpenMeeting={openMeeting}
          onOpen={(row) => ((module = "mail"), void mail?.openMessage(row))}
          onOpenAttachment={(row) => ((module = "mail"), mail?.openAttachment(row))}
          onOpenEvent={(row) => ((module = "calendar"), calendar?.showEvent(row))}
          onOpenFile={(account, parentId, id, isFolder) => ((module = "files"), void filesView?.reveal(account, parentId, id, isFolder))}
          onWrite={write}
          onPlanMeeting={(title, description, participants) => ((module = "calendar"), void calendar?.startEventFrom(title, description, { participants }))}
          onSearch={(q, title) => ((module = "mail"), mail?.searchFor(q, title))}
        />
      </div>
      {#if module === "meeting" && meetingRow}
        {#key meetingRow.account + meetingRow.eventId + (meetingRow.recurrenceId ?? "")}
          <div class="module">
            <MeetingView
              row={meetingRow}
              onBack={() => (module = meetingBack)}
              onOpen={(row) => ((module = "mail"), void mail?.openMessage(row))}
              onOpenAttachment={(row) => ((module = "mail"), mail?.openAttachment(row))}
              onOpenSpace={(id) => ((module = "spaces"), spacesView?.openSpace(id))}
              onSummary={(draft, account) => ((module = "mail"), void mail?.composeMailto(draft, account))}
              onPlanNext={(title, description, participants) => ((module = "calendar"), void calendar?.startEventFrom(title, description, { participants }))}
            />
          </div>
        {/key}
      {/if}
      {#if module === "welcome"}
        {#key welcomeSince}
          <div class="module">
            <WelcomeBack
              since={welcomeSince}
              onBack={() => (module = welcomeBack)}
              onOpen={(row) => ((module = "mail"), void mail?.openMessage(row))}
              onOpenMail={openMail}
              onArchive={async (rows) => (await mail?.archiveRows(rows)) ?? null}
              onTriage={() => ((module = "mail"), mail?.goTo({ kind: "triage" }))}
              onMeeting={openMeeting}
              onOpenAttachment={(row) => ((module = "mail"), mail?.openAttachment(row))}
            />
          </div>
        {/key}
      {/if}
      {#if module === "review"}
        <div class="module">
          <WeekReview
            onBack={() => (module = reviewBack)}
            onOpen={(row) => ((module = "mail"), void mail?.openMessage(row))}
            onOpenMail={openMail}
            onMeeting={openMeeting}
            onOpenSpace={(id) => ((module = "spaces"), spacesView?.openSpace(id))}
            onMailMe={(to, subject, html) => writeWith([{ name: null, email: to }], null, subject, html)}
          />
        </div>
      {/if}
      {#if module === "stats"}
        <div class="module">
          <StatsView active onSearch={(q, title) => ((module = "mail"), mail?.searchFor(q, title))} />
        </div>
      {/if}
    </div>
  {/if}
</main>

<AuroraBackdrop />

{#if tour.open && view.name === "main" && !extra && !paletteOpen}
  <WelcomeTour onClose={closeTour} />
{/if}

{#if view.name === "main" && !extra}
  <TransferPanel />
  <UpdateBanner />
  <AiAsk />
  {#if hasCalendar && module !== "meeting"}<MeetingSoon onOpen={openMeeting} />{/if}
{/if}

{#if paletteOpen && view.name === "main" && !extra}
  <CommandPalette {mail} {calendar} files={filesView} {module} modules={paletteModules} onModule={(m) => (module = m)} onClose={() => (paletteOpen = false)} onOpenSpace={(id) => ((module = "spaces"), spacesView?.openSpace(id))} />
{/if}

<!-- Android: fingerprint / face lock over everything (Settings › Reading). -->
{#if hasBridge}<AppLock />{/if}

<style>
  main {
    display: grid;
    place-items: center;
    height: var(--app-h, 100vh);
    overflow: auto;
    padding: 2rem;
    box-sizing: border-box;
    background:
      radial-gradient(60rem 30rem at 15% -10%, var(--accent-soft), transparent 70%),
      radial-gradient(40rem 30rem at 110% 110%, var(--accent-soft), transparent 70%),
      var(--bg);
  }
  .starting {
    color: var(--muted);
  }
  main.full {
    display: block;
    /* WebKit applies place-items to block layout too (CSS box alignment),
       which would shrink-wrap and center the mail layout. */
    place-items: normal;
    padding: 0;
    overflow: hidden;
    background: var(--bg);
  }
  .shell {
    display: grid;
    grid-template-columns: 1fr;
    height: var(--app-h, 100vh);
  }
  .shell.with-rail {
    grid-template-columns: 5.2rem 1fr;
  }
  .module {
    min-width: 0;
    grid-row: 1;
    grid-column: -2;
  }
  .module.hidden {
    display: none;
  }
  .rail {
    grid-row: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0.35rem;
    padding: 0.8rem 0.4rem;
    background: color-mix(in srgb, var(--sidebar) 70%, var(--bg));
    border-right: 1px solid var(--border);
  }
  :global([data-style="glass"]) .rail,
  :global([data-style="minimal"]) .rail {
    border-right-color: transparent;
  }
  /* Wide enough for the longest translated label ("Bestanden", "Contacten");
     anything longer shrinks with an ellipsis instead of leaving the button. */
  .rail button {
    display: grid;
    justify-items: center;
    gap: 0.15rem;
    width: 4.6rem;
    min-width: 0;
    padding: 0.5rem 0.15rem 0.4rem;
    background: transparent;
    color: var(--muted);
    font-size: 0.68rem;
    font-weight: 600;
  }
  .rail button span {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .rail button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .rail button.active {
    background: var(--nav-selected-bg);
    color: var(--nav-selected-fg);
    box-shadow: var(--nav-selected-shadow);
  }
  /* Phone layout: the rail is a bar at the bottom (no mark; Statistics only on
     larger screens). */
  .shell.compact.with-rail {
    --rail-h: 3.7rem;
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: minmax(0, 1fr) auto;
  }
  :global(:root[data-keyboard]) .shell.compact.with-rail {
    --rail-h: 0px;
  }
  /* Every module sizes itself by --app-h: here that is the room above the bar. */
  .shell.compact .module {
    --app-h: calc(100dvh - var(--safe-top, 0px) - var(--safe-bottom, 0px) - var(--rail-h, 0px));
    grid-row: 1;
    grid-column: 1;
    min-height: 0;
    overflow: hidden;
    /* Above the bar, so drawers and dialogs that reach over it take the taps. */
    position: relative;
    z-index: 2;
  }
  .shell.compact .rail {
    grid-row: 2;
    height: var(--rail-h);
    box-sizing: border-box;
    flex-direction: row;
    justify-content: space-around;
    gap: 0;
    padding: 0.3rem 0.2rem;
    border-right: 0;
    border-top: 1px solid var(--border);
  }
  :global(:root[data-keyboard]) .shell.compact .rail,
  .shell.compact .rail-logo,
  .shell.compact .rail .stats {
    display: none;
  }
  .shell.compact .rail button {
    flex: 1 1 0;
    width: auto;
    max-width: 5.5rem;
  }
  .rail-logo {
    position: relative;
    display: grid;
    place-items: center;
    margin: 0.15rem 0 0.6rem;
    border-radius: 23%;
    box-shadow: 0 4px 12px -3px rgba(79, 70, 229, 0.55);
  }
  /* Connection badge on the mark: a lit dot (online), a half ring (connecting),
     a hollow ring (offline), red with "!" (sign in again). Static: no animation. */
  .conn {
    position: absolute;
    right: -4px;
    bottom: -4px;
    display: grid;
    place-items: center;
    width: 0.72rem;
    height: 0.72rem;
    box-sizing: border-box;
    border-radius: 50%;
    box-shadow: 0 0 0 1.5px color-mix(in srgb, var(--surface) 75%, transparent);
  }
  .conn.online {
    background: radial-gradient(circle at 35% 30%, #a7f3d0, #22c55e 45%, #15803d);
    box-shadow:
      0 0 0 1.5px color-mix(in srgb, var(--surface) 75%, transparent),
      0 0 10px 2px color-mix(in srgb, #22c55e 55%, transparent);
  }
  .conn.connecting {
    background:
      radial-gradient(circle, var(--surface) 42%, transparent 44%),
      conic-gradient(#f59e0b 0 62%, color-mix(in srgb, #f59e0b 25%, transparent) 62% 100%);
  }
  .conn.offline {
    border: 2px solid var(--faint);
    background: var(--surface);
  }
  .conn.attention {
    background: radial-gradient(circle at 35% 30%, #fecaca, #ef4444 45%, #b91c1c);
    box-shadow:
      0 0 0 1.5px color-mix(in srgb, var(--surface) 75%, transparent),
      0 0 10px 2px color-mix(in srgb, #ef4444 50%, transparent);
  }
  .conn.attention::after {
    content: "!";
    color: #fff;
    font-size: 0.55rem;
    font-weight: 900;
    line-height: 1;
  }
</style>
