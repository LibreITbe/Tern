<script lang="ts" module>
  import type { Draft, UnifiedView } from "./api";
  import TernMark from "./TernMark.svelte";
  import { translateMessage } from "./api";

  /** What the message list shows. */
  export type Place =
    | { kind: "unified"; view: UnifiedView }
    | { kind: "mailbox"; account: string; mailboxId: string }
    /** Every attachment, across accounts (AttachmentsView). */
    | { kind: "attachments" }
    /** The day at a glance (TodayView). */
    | { kind: "today" }
    /** Who sends the most mail, with bulk archive / unsubscribe (CleanupView). */
    | { kind: "cleanup" };

  export interface LocalDraft {
    account: string;
    draft: Draft;
  }
</script>

<script lang="ts">
  import { accountLabel, accounts, inboxOf } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import Icon from "./Icon.svelte";
  import MailboxList from "./MailboxList.svelte";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import FolderDialog from "./FolderDialog.svelte";
  import { exportFolder, openImport } from "./transfer.svelte";
  import {
    createMailbox,
    deleteMailbox,
    markMailboxRead,
    renameMailbox,
    toCommandError,
    type AccountInfo,
    type Mailbox,
    type MailboxRights,
  } from "./api";
  import { mailboxName } from "./mailboxTree";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { labelName } from "./labels.svelte";
  import type { SavedSearch } from "./api";
  import { fileSize, usage } from "./format";
  import { ensureHealth, findingText, health } from "./health.svelte";
  import { t, tn } from "./i18n.svelte";
  import { startTour } from "./tour.svelte";

  let {
    place,
    unsynced,
    onPlace,
    onCompose,
    onOpenDraft,
    onSettings,
    onShortcuts,
    onAddAccount,
    onSignInAgain,
    onOutOfOffice,
    onServerHealth,
    onSearch,
    searchTitle = null,
  }: {
    place: Place | null;
    unsynced: LocalDraft[];
    onPlace: (p: Place) => void;
    onCompose: () => void;
    onOpenDraft: (d: LocalDraft) => void;
    onSettings: () => void;
    onShortcuts: () => void;
    onAddAccount: () => void;
    onSignInAgain: (account: string) => void;
    /** Open the out-of-office settings of this account. */
    onOutOfOffice: (account: string) => void;
    /** Open Settings › Server for this account (from the warning chip). */
    onServerHealth?: (account: string) => void;
    /** Run a search (labels, saved searches) with a title for the results. */
    onSearch?: (query: string, title: string) => void;
    /** The title of the search shown now (marks its sidebar entry). */
    searchTitle?: string | null;
  } = $props();

  // Labels and saved searches: collapsible sections (remembered on this device).
  let openSections = $state<Record<string, boolean>>(JSON.parse(localStorage.getItem("tern.sidebarSections") ?? '{"labels":true,"saved":true}'));
  function toggleSection(k: string) {
    openSections = { ...openSections, [k]: !openSections[k] };
    localStorage.setItem("tern.sidebarSections", JSON.stringify(openSections));
  }

  function savedSearchMenu(ev: MouseEvent, s: SavedSearch) {
    ev.preventDefault();
    menu = {
      x: ev.clientX,
      y: ev.clientY,
      label: t("Saved search “{name}”", { name: s.name }),
      items: [
        {
          label: t("Remove saved search"),
          icon: "trash",
          danger: true,
          onSelect: () => void updatePrefs({ savedSearches: prefs.value.savedSearches.filter((x) => x !== s) }),
        },
      ],
    };
  }

  let menuOpen = $state(false);
  let menuPos = $state<{ left: number; bottom: number } | null>(null);
  let menuEl = $state<HTMLDivElement>();
  let accountButton = $state<HTMLButtonElement>();

  /** Moves a node to <body> (escapes the sidebar's clipping); removed with it. */
  function portal(node: HTMLElement) {
    document.body.append(node);
    return { destroy: () => node.remove() };
  }

  function openMenu() {
    if (!accountButton) return;
    const r = accountButton.getBoundingClientRect();
    menuPos = { left: Math.max(8, r.left - 4), bottom: Math.max(8, window.innerHeight - r.top + 6) };
    menuOpen = true;
    requestAnimationFrame(() => menuEl?.querySelector<HTMLElement>('[role="menuitem"]')?.focus());
  }

  function closeMenu(refocus = true) {
    menuOpen = false;
    if (refocus) accountButton?.focus();
  }

  function menuKey(e: KeyboardEvent) {
    const items = [...(menuEl?.querySelectorAll<HTMLElement>('[role="menuitem"]') ?? [])];
    const i = items.indexOf(document.activeElement as HTMLElement);
    const go = (n: number) => {
      e.preventDefault();
      items[(n + items.length) % items.length]?.focus();
    };
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closeMenu();
    } else if (e.key === "ArrowDown") go(i + 1);
    else if (e.key === "ArrowUp") go(i < 0 ? -1 : i - 1);
    else if (e.key === "Home") go(0);
    else if (e.key === "End") go(-1);
    else if (e.key === "Tab") closeMenu(false);
  }

  /** An account card in the menu: go to that account's Inbox. */
  function openAccount(key: string) {
    const inbox = inboxOf(key);
    if (inbox) onPlace({ kind: "mailbox", account: key, mailboxId: inbox.id });
  }
  // Server health (certificate, storage, queue): asked once an own account is online.
  $effect(() => {
    for (const a of accounts.list) if (!a.sharedFrom && accounts.statuses[a.key]?.state === "online") ensureHealth(a.key);
  });
  /** The most serious server warning per account (shown as a chip in the account menu). */
  const healthAlerts = $derived(
    accounts.list.flatMap((a) => {
      const f = health.reports[a.key]?.alerts[0];
      return f && !a.sharedFrom ? [{ account: a, finding: f }] : [];
    }),
  );
  // Collapsed account sections survive restarts (UI state only).
  let collapsed = $state<Record<string, boolean>>(JSON.parse(localStorage.getItem("tern.collapsed") ?? "{}"));
  $effect(() => localStorage.setItem("tern.collapsed", JSON.stringify(collapsed)));

  const several = $derived(accounts.list.length > 1);
  const showUnified = $derived(several && prefs.value.unifiedViews);
  const unreadInboxes = $derived(
    accounts.list.reduce((n, a) => n + (inboxOf(a.key)?.role === "inbox" ? (inboxOf(a.key)?.unreadEmails ?? 0) : 0), 0),
  );
  const overall = $derived.by(() => {
    const states = accounts.list.map((a) => accounts.statuses[a.key]?.state ?? "connecting");
    if (Object.keys(accounts.authFailed).length) return "attention";
    if (states.every((s) => s === "online")) return "online";
    if (states.some((s) => s === "connecting")) return "connecting";
    return "offline";
  });
  const first = $derived(accounts.list[0]);

  const UNIFIED: [UnifiedView, string, string][] = [
    ["inboxes", "All inboxes", "inbox"],
    ["unread", "Unread", "mail"],
    ["flagged", "Flagged", "star"],
  ];

  function statusTitle(key: string): string {
    if (accounts.authFailed[key]) return translateMessage(accounts.authFailed[key].message);
    const s = accounts.statuses[key];
    if (!s || s.state === "connecting") return t("Connecting…");
    if (s.state === "offline") return t("Offline: {reason}", { reason: translateMessage(s.message) });
    if (s.state === "stopped") return t("Not connected");
    return t("Connected");
  }

  // --- Folder management (context menu on folders and account headers) -------

  let menu = $state<{ x: number; y: number; label: string; items: MenuItem[] } | null>(null);
  let dialog = $state<{
    title: string;
    message?: string;
    name?: string;
    action: string;
    danger?: boolean;
    cancel?: boolean;
    onSubmit: (name: string) => Promise<void>;
  } | null>(null);

  const ALL: MailboxRights = { maySetSeen: true, mayCreateChild: true, mayRename: true, mayDelete: true };
  const NONE: MailboxRights = { maySetSeen: false, mayCreateChild: false, mayRename: false, mayDelete: false };

  /** Known rights decide; unknown ones mean read-only in a shared account. */
  function rightsOf(account: AccountInfo, m: Mailbox): MailboxRights {
    return m.rights ?? (account.sharedFrom ? { ...NONE, maySetSeen: true } : ALL);
  }

  const online = (key: string) => accounts.statuses[key]?.state === "online";

  /** The folder and everything below it. */
  function subtree(key: string, id: string): Set<string> {
    const all = accounts.mailboxes[key] ?? [];
    const out = new Set([id]);
    for (let grew = true; grew; ) {
      grew = false;
      for (const m of all) {
        if (m.parentId && out.has(m.parentId) && !out.has(m.id)) {
          out.add(m.id);
          grew = true;
        }
      }
    }
    return out;
  }

  function askName(account: AccountInfo, parent: Mailbox | null) {
    dialog = {
      title: parent ? t("New folder in “{name}”", { name: mailboxName(parent) }) : t("New folder"),
      name: "",
      action: t("Create"),
      onSubmit: async (name) => void (await createMailbox(account.key, parent?.id ?? null, name)),
    };
  }

  function topLevelItem(account: AccountInfo): MenuItem | null {
    if (account.sharedFrom) return null;
    return {
      label: t("New folder…"),
      icon: "plus",
      disabled: !online(account.key),
      title: online(account.key) ? undefined : t("Connect to change folders"),
      onSelect: () => askName(account, null),
    };
  }

  function openAccountMenu(account: AccountInfo, x: number, y: number) {
    const item = topLevelItem(account);
    if (item) menu = { x, y, label: accountLabel(account), items: [item] };
  }

  function accountContextMenu(e: MouseEvent, account: AccountInfo) {
    e.preventDefault();
    if (e.clientX === 0 && e.clientY === 0) {
      const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
      openAccountMenu(account, r.left + 24, r.bottom);
    } else openAccountMenu(account, e.clientX, e.clientY);
  }

  function accountKeydown(e: KeyboardEvent, account: AccountInfo) {
    if (e.key === "ContextMenu" || (e.key === "F10" && e.shiftKey)) {
      e.preventDefault();
      const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
      openAccountMenu(account, r.left + 24, r.bottom);
    }
  }

  function openFolderMenu(account: AccountInfo, m: Mailbox, x: number, y: number) {
    const rights = rightsOf(account, m);
    const up = online(account.key);
    const offlineTitle = up ? undefined : t("Connect to change folders");
    const name = mailboxName(m);
    const items: MenuItem[] = [];
    if (rights.mayCreateChild) {
      items.push({
        label: t("New subfolder…"),
        icon: "plus",
        disabled: !up,
        title: offlineTitle,
        onSelect: () => askName(account, m),
      });
    }
    const top = topLevelItem(account);
    if (top) items.push({ ...top, label: t("New top-level folder…") });
    if (!m.role && rights.mayRename) {
      items.push({
        label: t("Rename…"),
        icon: "compose",
        disabled: !up,
        title: offlineTitle,
        onSelect: () =>
          (dialog = {
            title: t("Rename “{name}”", { name }),
            name: m.name,
            action: t("Rename"),
            onSubmit: (n) => renameMailbox(account.key, m.id, n),
          }),
      });
    }
    if (rights.maySetSeen) {
      items.push({
        label: t("Mark all as read"),
        icon: "check",
        disabled: m.unreadEmails === 0,
        onSelect: () =>
          void markMailboxRead(account.key, m.id).catch(
            (e) =>
              (dialog = {
                title: t("Couldn't mark the folder as read"),
                message: toCommandError(e).message,
                action: t("Close"),
                cancel: false,
                onSubmit: async () => {},
              }),
          ),
      });
    }
    // Import / export (online: the mail is read from or written to the server).
    if (!account.sharedFrom) {
      items.push({
        label: t("Import into this folder…"),
        icon: "upload",
        disabled: !up,
        title: up ? undefined : t("Connect to import or export mail"),
        onSelect: () => openImport(account.key, m.id),
      });
    }
    items.push({
      label: t("Export folder as mbox…"),
      icon: "download",
      disabled: !up || m.totalEmails === 0,
      title: up ? undefined : t("Connect to import or export mail"),
      onSelect: () => void exportFolder(account.key, m.id),
    });
    if (!m.role && rights.mayDelete) {
      const below = subtree(account.key, m.id);
      const subfolders = below.size - 1;
      items.push({
        label: t("Delete…"),
        icon: "trash",
        danger: true,
        disabled: !up,
        title: offlineTitle,
        onSelect: () =>
          (dialog = {
            title: t("Delete “{name}”?", { name }),
            message:
              subfolders === 0
                ? t("The folder and the mail in it will be deleted. This can't be undone.")
                : tn(
                    "The folder, its subfolder and the mail in them will be deleted. This can't be undone.",
                    "The folder, its {n} subfolders and the mail in them will be deleted. This can't be undone.",
                    subfolders,
                  ),
            action: t("Delete"),
            danger: true,
            onSubmit: async () => {
              await deleteMailbox(account.key, m.id);
              // Don't stay in a folder that's gone.
              if (place?.kind === "mailbox" && place.account === account.key && below.has(place.mailboxId)) {
                const inbox = inboxOf(account.key);
                if (inbox) onPlace({ kind: "mailbox", account: account.key, mailboxId: inbox.id });
              }
            },
          }),
      });
    }
    if (items.length) menu = { x, y, label: t("Folder “{name}”", { name }), items };
  }
</script>

<aside class="sidebar">
  <div class="brand">
    <span class="brand-mark">
      <TernMark tile size={32} />
      <!-- Connection status as a small badge on the mark's corner. -->
      <span
        class="conn {overall}"
        role="img"
        aria-label={several ? t("Connection (see each account below)") : first ? statusTitle(first.key) : ""}
        title={several ? t("Connection (see each account below)") : first ? statusTitle(first.key) : ""}
      ></span>
    </span>
    <span class="word">Tern</span>
  </div>
  <button class="new" onclick={onCompose} title={t("New message") + " (c)"}><Icon name="compose" size={17} />{t("New message")}</button>

  <div class="folders">
    {#if showUnified}
      <ul class="unified" aria-label={t("All accounts")}>
        {#each UNIFIED as [view, label, icon] (view)}
          {@const active = place?.kind === "unified" && place.view === view}
          <li>
            <button class:selected={active} aria-current={active ? "true" : undefined} onclick={() => onPlace({ kind: "unified", view })}>
              <Icon name={icon} size={17} filled={view === "flagged" && active} />
              <span class="name">{t(label)}</span>
              {#if view === "inboxes" && unreadInboxes > 0}<span class="count">{unreadInboxes}</span>{/if}
            </button>
          </li>
        {/each}
      </ul>
    {/if}
    <ul class="unified" aria-label={t("Mail views")}>
      <li>
        <button class:selected={place?.kind === "today"} aria-current={place?.kind === "today" ? "true" : undefined} onclick={() => onPlace({ kind: "today" })}>
          <Icon name="sparkle" size={17} />
          <span class="name">{t("Today")}</span>
        </button>
      </li>
      {#if onSearch && prefs.value.vips.length}
        <li>
          <button class:selected={searchTitle === t("VIP")} onclick={() => onSearch("is:vip", t("VIP"))}>
            <Icon name="star" size={17} />
            <span class="name">{t("VIP")}</span>
          </button>
        </li>
      {/if}
      {#if onSearch}
        <li>
          <button class:selected={searchTitle === t("Reply later")} onclick={() => onSearch("label:$replylater", t("Reply later"))}>
            <Icon name="clock" size={17} />
            <span class="name">{t("Reply later")}</span>
          </button>
        </li>
      {/if}
      <li>
        <button class:selected={place?.kind === "attachments"} aria-current={place?.kind === "attachments" ? "true" : undefined} onclick={() => onPlace({ kind: "attachments" })}>
          <Icon name="paperclip" size={17} />
          <span class="name">{t("Attachments")}</span>
        </button>
      </li>
      <li>
        <button class:selected={place?.kind === "cleanup"} aria-current={place?.kind === "cleanup" ? "true" : undefined} onclick={() => onPlace({ kind: "cleanup" })}>
          <Icon name="broom" size={17} />
          <span class="name">{t("Clean up")}</span>
        </button>
      </li>
    </ul>

    {#if onSearch && prefs.value.labels.length}
      <section class="smart">
        <button class="smart-head" aria-expanded={!!openSections.labels} onclick={() => toggleSection("labels")}>
          <span class="chev" class:closed={!openSections.labels}><Icon name="chevron" size={13} /></span>{t("Labels")}
        </button>
        {#if openSections.labels}
          <ul class="unified" aria-label={t("Labels")}>
            {#each prefs.value.labels as l (l.keyword)}
              {@const name = labelName(l)}
              <li>
                <button class:selected={searchTitle === name} onclick={() => onSearch(`label:"${l.name}"`, name)}>
                  <span class="swatch" style:--lc={l.color}></span>
                  <span class="name">{name}</span>
                </button>
              </li>
            {/each}
          </ul>
        {/if}
      </section>
    {/if}
    {#if onSearch && prefs.value.savedSearches.length}
      <section class="smart">
        <button class="smart-head" aria-expanded={!!openSections.saved} onclick={() => toggleSection("saved")}>
          <span class="chev" class:closed={!openSections.saved}><Icon name="chevron" size={13} /></span>{t("Saved searches")}
        </button>
        {#if openSections.saved}
          <ul class="unified" aria-label={t("Saved searches")}>
            {#each prefs.value.savedSearches as s, i (i)}
              <li>
                <button class:selected={searchTitle === s.name} title={s.query} onclick={() => onSearch(s.query, s.name)} oncontextmenu={(e) => savedSearchMenu(e, s)}>
                  <Icon name="search" size={16} />
                  <span class="name">{s.name}</span>
                </button>
              </li>
            {/each}
          </ul>
        {/if}
      </section>
    {/if}

    {#each accounts.list.filter((a) => !a.sharedFrom || (accounts.mailboxes[a.key]?.length ?? 0) > 0) as account (account.key)}
      {@const failed = accounts.authFailed[account.key]}
      {@const state = accounts.statuses[account.key]?.state}
      {@const quota = accounts.quotas[account.key]}
      <section class="account-section" style:--acc={account.color}>
        {#if several}
          <button
            class="account-head"
            aria-expanded={!collapsed[account.key]}
            onclick={() => (collapsed[account.key] = !collapsed[account.key])}
            oncontextmenu={(e) => accountContextMenu(e, account)}
            onkeydown={(e) => accountKeydown(e, account)}
            title={statusTitle(account.key)}
          >
            <span class="chev" class:closed={collapsed[account.key]}><Icon name="chevron" size={13} /></span>
            {#if accounts.logos[account.key]}
              <!-- The server's logo (maybe SVG): only ever in an <img>, never inline. -->
              <img class="logo" src={accounts.logos[account.key]} alt="" />
            {:else}
              <span class="dot"></span>
            {/if}
            <span class="label">{accountLabel(account)}</span>
            {#if account.sharedFrom}<span class="shared-tag" title={t("Shared with you")}>{t("shared")}</span>{/if}
            {#if failed}
              <span class="warn" aria-label={t("needs sign-in")}>!</span>
            {:else if state === "offline" || state === "stopped"}
              <span class="state-icon" aria-label={t("offline")}><Icon name="offline" size={13} /></span>
            {/if}
          </button>
        {/if}
        {#if quota}
          {#if quota.limit}
            {@const share = Math.min(quota.used / quota.limit, 1)}
            <div class="quota" class:under-head={several} class:after-logo={several && !!accounts.logos[account.key]} title={t("Storage used on the server: {usage}", { usage: usage(quota.used, quota.limit) })}>
              <div class="bar"><span class:full={share > 0.9} style:width="{Math.max(share * 100, 1.5)}%"></span></div>
              <span class="quota-text">{usage(quota.used, quota.limit)}</span>
            </div>
          {:else}
            <div
              class="quota"
              class:under-head={several}
              class:after-logo={several && !!accounts.logos[account.key]}
              title={t("Storage used on the server, mail and files added up: {size}. No storage limit is set for this account.", { size: fileSize(quota.used) })}
            >
              <span class="quota-text">{t("{usage} used", { usage: fileSize(quota.used) })}</span>
            </div>
          {/if}
        {/if}
        {#if failed}
          <div class="signin">
            <span>{several ? t("Sign-in expired.") : translateMessage(failed.message)}</span>
            <button class="small" onclick={() => onSignInAgain(account.key)}>{t("Sign in again")}</button>
          </div>
        {/if}
        {#if accounts.away[account.key]}
          <button class="away" onclick={() => onOutOfOffice(account.key)} title={t("Change the out-of-office reply")}>
            <span class="away-dot"></span>{t("Out-of-office reply is on")}
          </button>
        {/if}
        {#if !several || !collapsed[account.key]}
          {@const screenerId = accounts.screener[account.key]}
          {@const screenerBox = screenerId ? accounts.mailboxes[account.key]?.find((m) => m.id === screenerId) : undefined}
          {#if screenerBox}
            {@const active = place?.kind === "mailbox" && place.account === account.key && place.mailboxId === screenerBox.id}
            <!-- The screener (when on): first-time senders, instead of the plain folder. -->
            <ul class="unified screener-place" aria-label={t("Screener")}>
              <li>
                <button class:selected={active} aria-current={active ? "true" : undefined} onclick={() => onPlace({ kind: "mailbox", account: account.key, mailboxId: screenerBox.id })}>
                  <Icon name="shield" size={17} />
                  <span class="name">{t("Screener")}</span>
                  {#if screenerBox.totalEmails > 0}<span class="count" title={tn("{n} message waiting", "{n} messages waiting", screenerBox.totalEmails)}>{screenerBox.totalEmails}</span>{/if}
                </button>
              </li>
            </ul>
          {/if}
          <MailboxList
            mailboxes={(accounts.mailboxes[account.key] ?? []).filter((m) => m.id !== screenerBox?.id)}
            selectedId={place?.kind === "mailbox" && place.account === account.key ? place.mailboxId : null}
            onSelect={(m) => onPlace({ kind: "mailbox", account: account.key, mailboxId: m.id })}
            onMenu={(m, x, y) => openFolderMenu(account, m, x, y)}
          />
        {/if}
      </section>
    {/each}
  </div>

  {#if unsynced.length}
    <div class="local-drafts">
      <div class="small-label" title={t("Saved on this device; they reach the server's Drafts when you're online")}>
        {t("Not yet synced")}
      </div>
      {#each unsynced as d (d.account + d.draft.id)}
        <button class="local" style:--acc={accounts.list.find((a) => a.key === d.account)?.color} onclick={() => onOpenDraft(d)}>
          <Icon name="drafts" size={15} /><span>{d.draft.subject || t("(no subject)")}</span>
          {#if several}<span class="dot"></span>{/if}
        </button>
      {/each}
    </div>
  {/if}

  <footer>
    {#if menuOpen && menuPos}
      <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
      <div class="menu-catcher" use:portal onclick={() => closeMenu(false)}></div>
      <!-- Floats over the app (moved to <body>), so the sidebar's width can't clip it. -->
      <div
        class="menu account-menu"
        role="menu"
        tabindex="-1"
        aria-label={t("Accounts")}
        use:portal
        bind:this={menuEl}
        style:left="{menuPos.left}px"
        style:bottom="{menuPos.bottom}px"
        onkeydown={menuKey}
      >
        <div class="menu-head">{t("Accounts")}</div>
        {#each accounts.list as a (a.key)}
          {@const failed = !!accounts.authFailed[a.key]}
          {@const state = failed ? "failed" : (accounts.statuses[a.key]?.state ?? "connecting")}
          {@const quota = accounts.quotas[a.key]}
          <button
            role="menuitem"
            class="acct"
            style:--acc={a.color}
            title={statusTitle(a.key)}
            onclick={() => (closeMenu(false), failed ? onSignInAgain(a.key) : openAccount(a.key))}
          >
            <span class="acct-mark">
              {#if accounts.logos[a.key]}
                <img class="logo" src={accounts.logos[a.key]} alt="" />
              {:else}
                <span class="dot"></span>
              {/if}
              <span class="status {state}" aria-hidden="true"></span>
            </span>
            <span class="who">
              <strong>{accountLabel(a)}</strong>
              {#if a.sharedFrom}<span>{t("Shared with you")}</span>
              {:else if accountLabel(a) !== a.username}<span>{a.username}</span>{/if}
              {#if failed}
                <span class="acct-warn">{t("Sign in again")}</span>
              {:else if quota?.limit}
                <span class="acct-bar" aria-hidden="true"><i style:width="{Math.min(quota.used / quota.limit, 1) * 100}%"></i></span>
                <span class="acct-usage">{usage(quota.used, quota.limit)}</span>
              {:else if quota}
                <span class="acct-usage">{t("{usage} used", { usage: fileSize(quota.used) })}</span>
              {/if}
            </span>
          </button>
          {@const alert = healthAlerts.find((h) => h.account.key === a.key)}
          {#if alert}
            <button role="menuitem" class="health-chip" class:problem={alert.finding.level === "problem"} onclick={() => (closeMenu(false), onServerHealth?.(a.key))}>
              <Icon name="shieldAlert" size={14} /><span>{findingText(alert.finding)}</span>
            </button>
          {/if}
        {/each}
        <hr />
        <button role="menuitem" onclick={() => (closeMenu(false), onAddAccount())}>
          <Icon name="userPlus" size={16} /><span class="label">{t("Add account")}</span>
        </button>
        <button role="menuitem" onclick={() => (closeMenu(false), onSettings())}>
          <Icon name="settings" size={16} /><span class="label">{t("Settings")}</span><kbd>,</kbd>
        </button>
        <button role="menuitem" onclick={() => (closeMenu(false), onShortcuts())}>
          <Icon name="keyboard" size={16} /><span class="label">{t("Keyboard shortcuts")}</span><kbd>?</kbd>
        </button>
        <button role="menuitem" onclick={() => (closeMenu(false), startTour())}>
          <Icon name="compass" size={16} /><span class="label">{t("Welcome tour")}</span>
        </button>
      </div>
    {/if}
    <button class="account" aria-haspopup="menu" aria-expanded={menuOpen} bind:this={accountButton} title={several ? tn("{n} account", "{n} accounts", accounts.list.length) : first ? accountLabel(first) : undefined} onclick={() => (menuOpen ? closeMenu(false) : openMenu())}>
      {#if several}
        <span class="stack" aria-hidden="true">
          {#each accounts.list.slice(0, 3) as a (a.key)}
            {#if accounts.logos[a.key]}
              <img class="mini mini-logo" src={accounts.logos[a.key]} alt="" />
            {:else}
              <span class="mini" style:background={a.color}></span>
            {/if}
          {/each}
        </span>
        <span class="who"><span class="name">{tn("{n} account", "{n} accounts", accounts.list.length)}</span></span>
      {:else if first}
        <Avatar address={{ name: first.displayName, email: first.username }} size={30} />
        <span class="who"><span class="name">{accountLabel(first)}</span></span>
      {/if}
      {#if healthAlerts.length}<span class="health-badge" class:problem={healthAlerts.some((h) => h.finding.level === "problem")} title={t("Your mail server needs attention")}></span>{/if}
      <Icon name="chevron" size={15} />
    </button>
    <button class="ghost gear" aria-label={t("Settings")} title={t("Settings") + " (,)"} onclick={onSettings}>
      <Icon name="settings" size={18} />
    </button>
  </footer>
  {#if menu}
    <ContextMenu x={menu.x} y={menu.y} label={menu.label} items={menu.items} onClose={() => (menu = null)} />
  {/if}
  {#if dialog}
    <FolderDialog {...dialog} onClose={() => (dialog = null)} />
  {/if}
</aside>

<style>
  .sidebar {
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
    overflow: hidden;
    background: var(--sidebar);
  }
  /* Mark and word on the same left edge as "New message" (its 0.75rem margin). */
  .brand {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 1rem 0.75rem 0.85rem;
  }
  .word {
    font-size: 1.15rem;
    font-weight: 750;
    letter-spacing: -0.02em;
    /* Without descender room the word centres optically on the tile. */
    line-height: 1;
    padding-top: 1px;
  }
  /* The app's mark (not `.logo`: that's the account/server logo below). */
  .brand-mark {
    position: relative;
    display: grid;
    place-items: center;
    width: 2rem;
    height: 2rem;
    flex-shrink: 0;
    border-radius: 23%;
    box-shadow: 0 4px 12px -3px rgba(79, 70, 229, 0.55);
  }
  .conn {
    position: absolute;
    right: -3px;
    bottom: -3px;
    width: 0.62rem;
    height: 0.62rem;
    border-radius: 50%;
    background: #f59e0b;
    box-shadow: 0 0 0 2px var(--surface);
  }
  .conn.online {
    background: var(--ok);
  }
  .conn.offline {
    background: var(--faint);
  }
  .conn.attention {
    background: var(--danger);
  }
  .new {
    margin: 0.2rem 0.75rem 0.8rem;
    padding: 0.65rem 1rem;
    border-radius: var(--radius);
    box-shadow: var(--primary-glow);
  }
  .folders {
    flex: 1;
    overflow-x: hidden;
    overflow-y: auto;
    padding-bottom: 0.5rem;
  }
  /* Consecutive view lists share one divider. */
  .unified:has(+ .unified) {
    margin-bottom: 0;
    padding-bottom: 0;
    border-bottom: 0;
  }
  .unified {
    list-style: none;
    margin: 0 0 0.4rem;
    padding: 0.25rem 0.6rem 0.5rem;
    display: grid;
    gap: 1px;
    border-bottom: 1px solid var(--border);
  }
  .unified button {
    display: flex;
    width: 100%;
    align-items: center;
    gap: 0.65rem;
    padding: 0.45rem 0.7rem;
    background: transparent;
    color: var(--muted);
    font-weight: 500;
    justify-content: flex-start;
  }
  .unified button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .unified button.selected {
    background: var(--nav-selected-bg);
    color: var(--nav-selected-fg);
    box-shadow: var(--nav-selected-shadow);
    font-weight: 600;
  }
  .smart-head {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    width: calc(100% - 1.2rem);
    margin: 0.2rem 0.6rem 0;
    padding: 0.25rem 0.5rem;
    background: transparent;
    color: var(--muted);
    font-size: 0.72em;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    justify-content: flex-start;
  }
  .smart-head:hover {
    color: var(--fg);
    background: transparent;
  }
  .smart .unified .name {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .swatch {
    flex-shrink: 0;
    width: 0.65rem;
    height: 0.65rem;
    margin: 0 0.2rem;
    border-radius: 50%;
    background: var(--lc);
  }
  .screener-place {
    margin: 0;
    padding-bottom: 0.1rem;
    border-bottom: 0;
  }
  .unified .name {
    flex: 1;
    text-align: left;
    color: var(--fg);
  }
  .count {
    min-width: 1.4rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--count-bg);
    color: var(--count-fg);
    font-size: 0.75em;
    font-weight: 700;
    line-height: 1.35rem;
    text-align: center;
  }
  .shared-tag {
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--muted);
    font-size: 0.72em;
    font-weight: 600;
    text-transform: none;
    letter-spacing: 0;
  }
  .account-head {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    width: calc(100% - 1.2rem);
    margin: 0.35rem 0.6rem 0;
    padding: 0.3rem 0.5rem;
    background: transparent;
    color: var(--muted);
    justify-content: flex-start;
    font-size: 0.78em;
    font-weight: 700;
    letter-spacing: 0.03em;
    text-transform: uppercase;
  }
  .account-head:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .chev {
    display: inline-flex;
    transition: transform 0.15s var(--ease);
  }
  .chev.closed {
    transform: rotate(-90deg);
  }
  .dot {
    width: 0.55rem;
    height: 0.55rem;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--acc);
  }
  /* The mail server's logo in place of the dot (a bit larger). */
  .logo {
    width: 1.1rem;
    height: 1.1rem;
    flex-shrink: 0;
    border-radius: 0.25rem;
    object-fit: contain;
  }
  .label {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: left;
  }
  .warn {
    display: grid;
    place-items: center;
    width: 1rem;
    height: 1rem;
    border-radius: 50%;
    background: var(--danger);
    color: #fff;
    font-size: 0.7rem;
  }
  .state-icon {
    display: inline-flex;
    color: var(--faint);
  }
  .away {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.5rem;
    width: calc(100% - 1.8rem);
    margin: 0.3rem 0.9rem;
    padding: 0.4rem 0.7rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #f59e0b 16%, transparent);
    color: var(--fg);
    font-size: 0.85em;
    font-weight: 500;
  }
  .away:hover {
    background: color-mix(in srgb, #f59e0b 26%, transparent);
  }
  .away-dot {
    width: 0.5rem;
    height: 0.5rem;
    border-radius: 50%;
    background: #f59e0b;
  }
  .signin {
    display: grid;
    gap: 0.4rem;
    margin: 0.3rem 0.9rem 0.3rem;
    padding: 0.55rem 0.7rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--danger) 10%, transparent);
    font-size: 0.85em;
  }
  .signin button {
    justify-self: start;
  }
  button.small {
    padding: 0.25rem 0.65rem;
    font-size: 0.88em;
  }
  .quota {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0.1rem 1.1rem 0.3rem;
  }
  /* Under the account name: line up with the label (after the chevron and dot). */
  .quota.under-head {
    margin: 0 1.1rem 0.25rem 2.95rem;
  }
  .quota.under-head.after-logo {
    margin-left: 3.5rem;
  }
  .bar {
    flex: 1;
    min-width: 2rem;
    height: 3px;
    border-radius: 999px;
    background: var(--hover);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    border-radius: inherit;
    background: var(--acc, var(--accent));
  }
  .bar span.full {
    background: var(--danger);
  }
  .quota-text {
    flex-shrink: 0;
    font-size: 0.7em;
    color: var(--faint);
    white-space: nowrap;
  }
  .local-drafts {
    padding: 0.5rem 0.6rem;
    border-top: 1px solid var(--border);
  }
  .small-label {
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
    align-items: center;
    gap: 0.6rem;
    width: 100%;
    padding: 0.4rem 0.7rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .local span:not(.dot) {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .local:hover {
    background: var(--hover);
  }
  footer {
    position: relative;
    container-type: inline-size;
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
  /* A narrow sidebar: only the account circles (the name would read "2 acc…"). */
  @container (max-width: 12.5rem) {
    .account .who {
      position: absolute;
      width: 1px;
      height: 1px;
      overflow: hidden;
      clip-path: inset(50%);
    }
    .account {
      flex: 0 1 auto;
    }
  }
  .who span,
  .who strong {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who .name {
    color: var(--fg);
    font-weight: 600;
    font-size: 0.92em;
  }
  .stack {
    display: flex;
    padding-left: 0.3rem;
  }
  .mini {
    width: 1.3rem;
    height: 1.3rem;
    margin-left: -0.35rem;
    border-radius: 50%;
    border: 2px solid var(--sidebar);
  }
  .mini-logo {
    object-fit: contain;
    background-color: var(--sidebar);
  }
  /* Floats over the app (fixed, in <body>): its own width whatever the sidebar's. */
  .menu {
    position: fixed;
    z-index: 60;
    display: grid;
    width: 19rem;
    max-width: calc(100vw - 1rem);
    max-height: calc(100vh - 1rem);
    overflow-y: auto;
    padding: 0.4rem;
    border: 1px solid var(--border);
    border-radius: calc(var(--radius) + 2px);
    background-color: var(--float-bg, var(--surface));
    backdrop-filter: blur(24px) saturate(1.4);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.15s var(--ease);
    outline: none;
  }
  .menu-catcher {
    position: fixed;
    inset: 0;
    z-index: 59;
  }
  .menu-head {
    padding: 0.45rem 0.6rem 0.25rem;
    color: var(--muted);
    font-size: 0.72em;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
  }
  .menu button {
    min-width: 0;
    justify-content: flex-start;
    gap: 0.65rem;
    padding: 0.5rem 0.6rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: left;
  }
  .menu button:hover,
  .menu button:focus-visible {
    background: var(--hover);
  }
  .menu .label {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .menu kbd {
    flex-shrink: 0;
    margin-left: auto;
  }
  .menu .acct {
    align-items: center;
    padding: 0.55rem 0.6rem;
  }
  .acct-mark {
    position: relative;
    display: grid;
    flex-shrink: 0;
    place-items: center;
    width: 2rem;
    height: 2rem;
    border-radius: 50%;
    background: color-mix(in srgb, var(--acc, var(--accent)) 16%, transparent);
  }
  .acct-mark .dot {
    width: 0.7rem;
    height: 0.7rem;
    border-radius: 50%;
    background: var(--acc, var(--accent));
  }
  .acct-mark .logo {
    width: 1.35rem;
    height: 1.35rem;
    object-fit: contain;
  }
  .status {
    position: absolute;
    right: -1px;
    bottom: -1px;
    width: 0.6rem;
    height: 0.6rem;
    border-radius: 50%;
    border: 2px solid var(--float-bg, var(--surface));
    background: var(--faint);
  }
  .status.online {
    background: var(--ok, #16a34a);
  }
  .status.connecting {
    background: #f59e0b;
  }
  .status.failed {
    background: var(--danger);
  }
  .acct .who {
    display: grid;
    gap: 0.05rem;
    min-width: 0;
  }
  .acct .who > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .acct .who strong {
    font-weight: 600;
  }
  .acct .who > span {
    color: var(--muted);
    font-size: 0.82em;
  }
  .acct .who > .acct-warn {
    color: var(--danger);
    font-weight: 600;
  }
  .acct-bar {
    display: block;
    height: 3px;
    margin-top: 0.25rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--fg) 10%, transparent);
    overflow: hidden;
  }
  .acct-bar i {
    display: block;
    height: 100%;
    border-radius: inherit;
    background: var(--acc, var(--accent));
  }
  .who > .acct-usage {
    font-size: 0.75em;
  }
  .health-chip {
    margin: 0 0.4rem 0.3rem 3.2rem;
    padding: 0.3rem 0.6rem;
    border-radius: 999px;
    white-space: normal;
    text-align: left;
    font-size: 0.82em;
    font-weight: 550;
    background-color: color-mix(in srgb, #f59e0b 18%, transparent);
    color: var(--fg);
  }
  .health-chip.problem {
    background-color: color-mix(in srgb, var(--danger) 16%, transparent);
  }
  .menu .health-chip:hover {
    background-color: color-mix(in srgb, #f59e0b 28%, transparent);
  }
  .health-badge {
    flex-shrink: 0;
    width: 0.5rem;
    height: 0.5rem;
    border-radius: 50%;
    background-color: #f59e0b;
  }
  .health-badge.problem {
    background-color: var(--danger);
  }
  .menu hr {
    width: 100%;
    margin: 0.25rem 0;
    border: 0;
    border-top: 1px solid var(--border);
  }
</style>
