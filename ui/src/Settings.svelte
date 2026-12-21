<script lang="ts">
  import { modal } from "./dialog";
  import { onMount } from "svelte";
  import {
    ACCENTS,
    CALENDARS_CAPABILITY,
    allowedSenders,
    listIdentities,
    removeAllowedSender,
    resetCache,
    logout,
    setAccountColor,
    setAccountOrder,
    setSignature,
    toCommandError,
    type Identity,
  } from "./api";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import { fileSize, usage } from "./format";
  import Avatar from "./Avatar.svelte";
  import Icon, { type IconName } from "./Icon.svelte";
  import RichEditor from "./RichEditor.svelte";
  import MailRules from "./MailRules.svelte";
  import SharingPane from "./SharingPane.svelte";
  import EncryptionPane from "./EncryptionPane.svelte";
  import ServerHealth from "./ServerHealth.svelte";
  import UpdatePanel from "./UpdatePanel.svelte";
  import DesktopIntegration from "./DesktopIntegration.svelte";
  import AccountSecurity from "./AccountSecurity.svelte";
  import AppPasswords from "./AppPasswords.svelte";
  import LabelSettings from "./LabelSettings.svelte";
  import { micaStatus, offlineStatus, type SwipeAction } from "./api";
  import DeliverySettings from "./DeliverySettings.svelte";
  import DefaultMailApp from "./DefaultMailApp.svelte";
  import QuickCompose from "./QuickCompose.svelte";
  import AiAccess from "./AiAccess.svelte";
  import VideoCallSettings from "./VideoCallSettings.svelte";
  import WorldClock from "./WorldClock.svelte";
  import MaskedAddresses from "./MaskedAddresses.svelte";
  import InvoiceSettings from "./InvoiceSettings.svelte";
  import NotifyFolders from "./NotifyFolders.svelte";
  import IdentitySettings from "./IdentitySettings.svelte";
  import { prefs, resolvedAccent, updatePrefs } from "./prefs.svelte";
  import { refreshBrands, refreshGravatars } from "./people.svelte";
  import { t, tn } from "./i18n.svelte";
  import { FILES_CAPABILITY } from "./api";
  import { backdrop, chooseBackdropImage, loadBackdrop, removeBackdropImage } from "./backdrop.svelte";
  import { startTour } from "./tour.svelte";
  import { backupAccount, openImport } from "./transfer.svelte";
  import { compact, isAndroid } from "./compact.svelte";
  import { allowNotifications, androidState, askBatteryExemption, askUnlock, canLock, hideConnectionNotification } from "./android.svelte";

  type Tab =
    | "appearance"
    | "reading"
    | "writing"
    | "calendar"
    | "notifications"
    | "vacation"
    | "rules"
    | "sharing"
    | "encryption"
    | "server"
    | "accounts"
    | "system"
    | "help";

  let {
    initialTab = "appearance",
    initialAccount,
    onClose,
    onAddAccount,
    onSignInAgain,
  }: {
    initialTab?: Tab;
    /** Account for the Out of office / Filters tabs. */
    initialAccount?: string;
    onClose: () => void;
    onAddAccount: () => void;
    onSignInAgain: (account: string) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let tab = $state<Tab>(initialTab);
  /** The scrolling page: every tab starts at its top (else a tab opens halfway down). */
  let content = $state<HTMLElement | null>(null);
  $effect(() => {
    void tab;
    content?.scrollTo(0, 0);
  });
  // svelte-ignore state_referenced_locally
  let rulesAccount = $state(initialAccount ?? accounts.list[0]?.key ?? "");
  // svelte-ignore state_referenced_locally
  const healthAccount = accounts.list.find((a) => a.key === initialAccount && !a.sharedFrom)?.key;
  /** Allowed senders per account. */
  let senders = $state<Record<string, string[]>>({});
  /** Sending addresses of all accounts; `value` is "account|identity id". */
  let identities = $state<{ account: string; identity: Identity; value: string }[]>([]);
  let sigIdentity = $state<string | null>(null);
  let sigEditor = $state<RichEditor | null>(null);
  let sigState = $state<"clean" | "dirty" | "saving" | "saved">("clean");
  /** Size of the signature as edited (bytes of HTML), checked against the server's limit. */
  let sigBytes = $state(0);
  let sigFile = $state<HTMLInputElement | null>(null);
  let error = $state<string | null>(null);
  /** Account with a pending confirmation ("reset" or "remove"). */
  let confirm = $state<{ account: string; what: "reset" | "remove" } | null>(null);
  /** Account whose saved mail was just cleared (the notice is rendered in the current language). */
  let notice = $state<string | null>(null);

  // Labels are translated where rendered, so a language change shows at once.
  const hasCalendar = $derived(accounts.list.some((a) => a.capabilities.includes(CALENDARS_CAPABILITY)));
  const TABS: [Tab, string, IconName][] = $derived([
    ["appearance", "Appearance", "palette"],
    ["reading", "Reading", "mail"],
    ["writing", "Writing", "compose"],
    ...(hasCalendar ? [["calendar", "Calendar", "calendar"] as [Tab, string, IconName]] : []),
    ["notifications", "Notifications", "bell"],
    ["vacation", "Out of office", "clock"],
    ["rules", "Filters", "filter"],
    ["sharing", "Sharing", "contacts"],
    ["encryption", "Security", "lock"],
    ["server", "Server", "shieldCheck"],
    ["accounts", accounts.list.length > 1 ? "Accounts" : "Account", "user"],
    // Mail links, quick compose, updates, menu entry, tray; on Android only updates.
    isAndroid ? (["system", "Updates", "download"] as [Tab, string, IconName]) : (["system", "System", "settings"] as [Tab, string, IconName]),
    // The welcome tour and keyboard hints are about the desktop window.
    ...(isAndroid ? [] : [["help", "Help", "book"] as [Tab, string, IconName]]),
  ]);

  /** What a sideways swipe on a message can do (labels translated where shown). */
  const SWIPE_CHOICES: [SwipeAction, string][] = [
    ["archive", "Archive"],
    ["delete", "Delete"],
    ["read", "Mark read or unread"],
    ["flag", "Flag or unflag"],
    ["snooze", "Snooze"],
    ["later", "Reply later"],
    ["none", "Nothing"],
  ];

  /** Own accounts with Files: where synced preferences can be kept. */
  const syncCandidates = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(FILES_CAPABILITY)));
  const syncHolder = $derived(syncCandidates.find((a) => a.key === p.syncAccount) ?? syncCandidates[0]);

  $effect(() => {
    if ((p.style || "glass") === "aurora") void loadBackdrop();
  });
  async function pickPicture() {
    try {
      await chooseBackdropImage();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  async function removePicture() {
    try {
      await removeBackdropImage();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  const p = $derived(prefs.value);
  const sigCurrent = $derived(identities.find((i) => i.value === sigIdentity));
  const label = (i: Identity) => (i.name && i.name !== i.email ? `${i.name} <${i.email}>` : i.email);
  const several = $derived(accounts.list.length > 1);
  const ACCOUNT_COLORS = ["#4f46e5", "#0d9488", "#e11d48", "#d97706", "#2563eb", "#16a34a", "#9333ea", "#64748b"];

  async function loadAccountData() {
    const entries = await Promise.all(
      accounts.list.map(async (a) => {
        const [allowed, ids] = await Promise.all([
          allowedSenders(a.key).catch(() => [] as string[]),
          listIdentities(a.key).catch(() => [] as Identity[]),
        ]);
        return { a, allowed, ids };
      }),
    );
    senders = Object.fromEntries(entries.map((e) => [e.a.key, e.allowed]));
    identities = entries.flatMap((e) => e.ids.map((identity) => ({ account: e.a.key, identity, value: `${e.a.key}|${identity.id}` })));
    if (!identities.some((i) => i.value === sigIdentity)) sigIdentity = identities[0]?.value ?? null;
  }

  onMount(loadAccountData);

  // Android app lock: switching it on asks once, so it's known to work.
  let lockError = $state<string | null>(null);
  async function toggleLock(box: HTMLInputElement) {
    lockError = null;
    if (!box.checked) return set({ appLock: false });
    box.checked = false;
    if (!canLock()) {
      lockError = t("Set up a screen lock or fingerprint on your phone first.");
      return;
    }
    if (await askUnlock(t("Lock Tern"), t("Use your fingerprint, face or screen lock"))) set({ appLock: true });
  }

  const set = (change: Parameters<typeof updatePrefs>[0]) =>
    updatePrefs(change).catch((e) => (error = toCommandError(e).message));

  async function forget(account: string, sender: string) {
    try {
      await removeAllowedSender(account, sender);
      senders[account] = (senders[account] ?? []).filter((s) => s !== sender);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  /** Stalwart refuses signatures of 2 KB or more (also checked in Rust). */
  const SIGNATURE_MAX_BYTES = 2047;
  /** Larger files can't be a signature anyway; don't read them. */
  const SIGNATURE_FILE_MAX = 64 * 1024;

  function sigChanged() {
    sigState = "dirty";
    sigBytes = new TextEncoder().encode(sigEditor?.getHtml() ?? "").length;
  }

  /** Load an .html file into the editor (sanitized in Rust by `setHtml`); saved as usual. */
  async function importSignature(e: Event) {
    const input = e.currentTarget as HTMLInputElement;
    const file = input.files?.[0];
    input.value = "";
    if (!file || !sigEditor) return;
    error = null;
    if (file.size > SIGNATURE_FILE_MAX) {
      error = t("That file is too large for a signature (at most 64 KB).");
      return;
    }
    try {
      await sigEditor.setHtml(await file.text());
      sigChanged();
    } catch (err) {
      error = toCommandError(err).message;
    }
  }

  async function saveSignature() {
    if (!sigCurrent || !sigEditor) return;
    sigState = "saving";
    error = null;
    try {
      await setSignature(sigCurrent.account, sigCurrent.identity.id, sigEditor.getHtml());
      await loadAccountData();
      sigState = "saved";
    } catch (e) {
      error = toCommandError(e).message;
      sigState = "dirty";
    }
  }

  async function reset(account: string) {
    error = null;
    try {
      await resetCache(account);
      confirm = null;
      notice = account;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function remove(account: string) {
    error = null;
    try {
      // The app hears "accountsChanged" and updates (or returns to the sign-in screen).
      await logout(account);
      confirm = null;
      if (accounts.list.length <= 1) onClose();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function move(account: string, step: number) {
    const keys = accounts.list.map((a) => a.key);
    const i = keys.indexOf(account);
    const j = i + step;
    if (j < 0 || j >= keys.length) return;
    [keys[i], keys[j]] = [keys[j], keys[i]];
    await setAccountOrder(keys).catch((e) => (error = toCommandError(e).message));
  }

  async function recolor(account: string, color: string) {
    await setAccountColor(account, color).catch((e) => (error = toCommandError(e).message));
  }

  function statusLabel(key: string): [string, string] {
    if (accounts.authFailed[key]) return [t("Needs sign-in"), "failed"];
    const state = accounts.statuses[key]?.state ?? "connecting";
    return [
      { stopped: t("Not connected"), connecting: t("Connecting…"), online: t("Connected"), offline: t("Offline") }[state],
      state,
    ];
  }

  /** Mail kept offline (Reading tab): [emails with contents, bytes]; asked when
   * the tab opens and again a while after the setting changes (it fills in the background). */
  let offline = $state<[number, number] | null>(null);
  $effect(() => {
    if (tab !== "reading") return;
    void p.offlineDays;
    const ask = () => offlineStatus().then((r) => (offline = r)).catch(() => {});
    ask();
    const timer = setInterval(ask, 5000);
    return () => clearInterval(timer);
  });

  /** Nothing to choose: one account with a single sender address. */
  const onlyOne = $derived(!several && identities.length === 1);
  /** The default "Send from" value, accepting the old format (identity id only). */
  const defaultFrom = $derived.by(() => {
    const v = p.defaultIdentity ?? "";
    if (v.includes("|")) return v;
    return identities.find((i) => i.identity.id === v)?.value ?? "";
  });


  // Windows: what Mica is doing in this window (asked again when the look or
  // the title bar changes; saving reaches Rust a moment later).
  let mica = $state<string | null>(null);
  $effect(() => {
    void p.mica;
    void p.style;
    void p.titleBar;
    if (!navigator.userAgent.includes("Windows")) return;
    const timer = setTimeout(() => void micaStatus().then((s) => (mica = s)).catch(() => {}), 400);
    return () => clearTimeout(timer);
  });
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()}>
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
  <div class="dialog" role="dialog" aria-modal="true" use:modal={{ onClose }} aria-label={t("Settings")} tabindex="-1">
    {#if compact.on}
      <header class="phone-title">
        <button class="ghost" aria-label={t("Close settings")} title={t("Close settings")} onclick={onClose}><Icon name="left" size={20} /></button>
        <h2>{t("Settings")}</h2>
      </header>
    {/if}
    <nav aria-label={t("Settings sections")}>
      <h2>{t("Settings")}</h2>
      {#each TABS as [id, name, icon] (id)}
        <button class="tab" class:active={tab === id} aria-current={tab === id ? "page" : undefined} onclick={() => (tab = id)}
          ><Icon name={icon} size={17} />{t(name)}</button
        >
      {/each}
    </nav>

    <!-- Outside the scrolling content: nothing in a tab can cover or scroll it away. -->
    <button class="ghost close" aria-label={t("Close settings")} title={t("Close settings")} onclick={onClose}><Icon name="close" /></button>
    <section class="content" bind:this={content}>

      {#if tab === "appearance"}
        <h3>{t("Appearance")}</h3>
        <div class="row">
          <div class="label" id="textsize-label">{t("Text size")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="textsize-label">
            {#each [90, 100, 110, 125, 150] as v (v)}
              <button role="radio" aria-checked={(p.textScale || 100) === v} onclick={() => set({ textScale: v })}>{v}%</button>
            {/each}
          </div>
        </div>
        {#if !isAndroid}<p class="hint">{t("Also with Ctrl + and Ctrl −; Ctrl 0 goes back to 100%.")}</p>{/if}
        <div class="row">
          <div class="label" id="language-label">{t("Language")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="language-label">
            {#each [["system", isAndroid ? "Like the phone" : "Like the computer"], ["en", "English"], ["nl", "Nederlands"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.language === v} onclick={() => set({ language: v as typeof p.language })}
                >{v === "system" ? t(l) : l}</button
              >
            {/each}
          </div>
        </div>
        {#if p.syncSettings}
          <label class="check">
            <input type="checkbox" checked={p.ownLook} onchange={(e) => set({ ownLook: e.currentTarget.checked })} />
            {t("Own look and layout on this device")}
          </label>
          <p class="hint">
            {p.ownLook
              ? t("Look, theme, accent colour, density, text size, \"Show mail as\", preview lines, reading pane and side panel stay as set here; your other devices keep theirs. Everything else is still shared.")
              : t("Look, theme, accent colour, density, text size, \"Show mail as\", preview lines, reading pane and side panel are the same on all your devices (with settings shared). Turn this on to give this device its own.")}
          </p>
        {/if}
        <div class="row">
          <div class="label">{t("Look")}</div>
          <div class="looks" role="radiogroup" aria-label={t("Look")}>
            {#each [["aurora", "Aurora", "Deep colour and light, glass panels with lit edges"], ["glass", "Glass", "Floating panels on a soft, tinted background"], ["business", "Business", "Ink side column, one crisp work sheet"], ["classic", "Classic", "The original Tern look"], ["minimal", "Minimal", "One calm surface, hardly any colour"]] as [v, l, d] (v)}
              <button class="look look-{v}" role="radio" aria-checked={(p.style || "glass") === v} title={t(d)} onclick={() => set({ style: v as typeof p.style })}>
                <span class="mini" aria-hidden="true"><span class="mini-side"></span><span class="mini-list"></span><span class="mini-read"></span></span>
                <span class="look-name">{t(l)}</span>
              </button>
            {/each}
          </div>
        </div>
        {#if (p.style || "glass") === "aurora"}
          <div class="row">
            <div class="label" id="backdrop-label">{t("Background")}</div>
            <div class="backdrop-choice">
              <div class="segmented" role="radiogroup" aria-labelledby="backdrop-label">
                {#each [["", "Glows only"], ["northern", "Northern lights"], ["sunset", "Sunset"], ["deepSea", "Deep sea"]] as [v, l] (v)}
                  <button role="radio" aria-checked={(p.auroraBackdrop || "") === v} onclick={() => set({ auroraBackdrop: v as typeof p.auroraBackdrop })}>{t(l)}</button>
                {/each}
                {#if backdrop.url}
                  <button role="radio" aria-checked={p.auroraBackdrop === "image"} onclick={() => set({ auroraBackdrop: "image" })}>{t("Your picture")}</button>
                {/if}
              </div>
              <div class="backdrop-actions">
                <button class="secondary small" onclick={pickPicture}>{t("Background image…")}</button>
                {#if backdrop.url}
                  <button class="ghost small" onclick={removePicture}>{t("Remove")}</button>
                {/if}
              </div>
            </div>
          </div>
          <p class="hint">{t("Only on this device: backgrounds aren't synced. A picture (PNG, JPEG, GIF, WebP or BMP, at most 10 MB) is shown blurred and dimmed so text stays readable.")}</p>
        {/if}
        <div class="row">
          <div class="label">{t("Theme")}</div>
          <div class="segmented" role="radiogroup" aria-label={t("Theme")}>
            {#each [["system", "System"], ["light", "Light"], ["dark", "Dark"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.theme === v} onclick={() => set({ theme: v as typeof p.theme })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        <div class="row">
          <div class="label">{t("Accent colour")}</div>
          <div class="swatches" role="radiogroup" aria-label={t("Accent colour")}>
            {#each ACCENTS as c (c)}
              <button
                class="swatch"
                role="radio"
                aria-checked={p.accent.toLowerCase() === c}
                aria-label={c}
                style:--c={c}
                onclick={() => set({ accent: c })}
              >
                {#if p.accent.toLowerCase() === c}<Icon name="check" size={14} />{/if}
              </button>
            {/each}
            <label class="swatch custom" title={t("Custom colour")} style:--c={p.accent === "auto" ? resolvedAccent(p) : p.accent}>
              <span aria-hidden="true">+</span>
              <input type="color" aria-label={t("Custom accent colour")} value={resolvedAccent(p)} onchange={(e) => set({ accent: e.currentTarget.value })} />
            </label>
            <button
              class="swatch auto"
              role="radio"
              aria-checked={p.accent === "auto"}
              aria-label={t("Automatic: the system's accent colour")}
              title={t("Automatic: the system's accent colour")}
              style:--c={resolvedAccent({ ...p, accent: "auto" })}
              onclick={() => set({ accent: "auto" })}
            >
              {#if p.accent === "auto"}<Icon name="check" size={14} />{:else}<span aria-hidden="true">A</span>{/if}
            </button>
          </div>
        </div>
        <div class="row">
          <div class="label">{t("Density")}</div>
          <div class="segmented" role="radiogroup" aria-label={t("Density")}>
            {#each [["comfortable", "Comfortable"], ["compact", "Compact"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.density === v} onclick={() => set({ density: v as typeof p.density })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        <div class="row">
          <div class="label">{t("Message preview")}</div>
          <div class="segmented" role="radiogroup" aria-label={t("Preview lines")}>
            {#each [[0, "None"], [1, "1 line"], [2, "2 lines"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.previewLines === v} onclick={() => set({ previewLines: v as number })}>{t(l as string)}</button>
            {/each}
          </div>
        </div>
        {#if !isAndroid}
        <div class="row">
          <div class="label" id="pane-label">{t("Reading pane")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="pane-label">
            {#each [["right", "Right"], ["bottom", "Bottom"], ["off", "Off"]] as [v, l] (v)}
              <button role="radio" aria-checked={(p.readingPane ?? "right") === v} onclick={() => set({ readingPane: v as typeof p.readingPane })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        <p class="hint">{t("Bottom: drag the line between the list and the message to resize. Off: the list takes the whole width and a conversation opens in its place (Esc goes back).")}</p>
        <div class="row">
          <div class="label" id="titlebar-label">{t("Title bar")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="titlebar-label">
            {#each [["integrated", "Integrated"], ["system", "System"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.titleBar === v} onclick={() => set({ titleBar: v as typeof p.titleBar })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        <p class="hint">{t("Integrated: Tern draws the window buttons in its own top strip, without the system's title bar. Only on this device.")}</p>
        {/if}
        {#if navigator.userAgent.includes("Windows")}
          <label class="check">
            <input type="checkbox" checked={p.mica} onchange={(e) => set({ mica: e.currentTarget.checked })} />
            {t("Let the desktop show through (Mica, Windows 11)")}
          </label>
          <p class="hint">{t("With the integrated title bar, in Glass and Aurora. Takes effect for new windows: restart Tern after turning it on.")}</p>
          {#if mica}
            <p class="hint mica-status" class:ok={mica === "active"} role="status">
              {mica === "active"
                ? t("Mica is on in this window.")
                : mica === "restart"
                  ? t("Restart Tern to apply it (this window was opened without it).")
                  : mica === "look"
                    ? t("Mica shows in the Glass and Aurora looks.")
                    : mica === "system"
                      ? t("Mica needs the integrated title bar.")
                      : mica === "off"
                        ? t("Off.")
                        : mica.startsWith("error")
                          ? t("Windows didn't apply Mica: {reason}", { reason: mica.slice(6).trim() })
                          : ""}
            </p>
          {/if}
        {/if}
        <div class="row">
          <span class="label">{t("Messages in the dark theme")}</span>
          <label class="check">
            <input type="checkbox" checked={p.darkMessages} onchange={(e) => set({ darkMessages: e.currentTarget.checked })} />
            {t("Show simple messages and the editor dark too (designed mail keeps its own colours)")}
          </label>
        </div>
        {#if several}
          <div class="row">
            <span class="label">{t("Combined views")}</span>
            <label class="check">
              <input type="checkbox" checked={p.unifiedViews} onchange={(e) => set({ unifiedViews: e.currentTarget.checked })} />
              {t('Show "All inboxes", "Unread" and "Flagged" for all accounts')}
            </label>
          </div>
        {/if}
      {:else if tab === "reading"}
        <h3>{t("Reading")}</h3>
        <div class="row">
          <div class="label" id="threaded-label">{t("Show mail as")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="threaded-label">
            {#each [[true, "Conversations"], [false, "Separate messages"]] as [v, l] (String(v))}
              <button role="radio" aria-checked={p.threaded === v} onclick={() => set({ threaded: v as boolean })}>{t(l as string)}</button>
            {/each}
          </div>
        </div>
        <div class="row">
          <div class="label">{t("Mark as read")}</div>
          <div class="segmented" role="radiogroup" aria-label={t("Mark as read")}>
            {#each [["immediately", "When opened"], ["afterDelay", "After a delay"], ["manually", "Manually"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.markRead === v} onclick={() => set({ markRead: v as typeof p.markRead })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        {#if p.markRead === "afterDelay"}
          <div class="row">
            <label class="label" for="delay">{t("Delay")}</label>
            <div class="inline">
              <input
                id="delay"
                type="number"
                min="1"
                max="30"
                value={p.markReadDelay}
                onchange={(e) => set({ markReadDelay: Number(e.currentTarget.value) || 3 })}
              />
              {t("seconds")}
            </div>
          </div>
        {/if}
        <div class="row">
          <div class="label" id="receipts-label">{t("Read receipts")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="receipts-label">
            {#each [["ask", "Ask me"], ["always", "Always send"], ["never", "Never send"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.readReceipts === v} onclick={() => set({ readReceipts: v as typeof p.readReceipts })}>{t(l)}</button>
            {/each}
          </div>
        </div>
        <label class="check">
          <input type="checkbox" checked={p.splitInbox} onchange={(e) => set({ splitInbox: e.currentTarget.checked })} />
          {t("Sort the inbox into People, Newsletters and Notifications")}
        </label>
        <p class="hint">{t("Tabs above the inbox list. Mail from your contacts and people you've written to always counts as People.")}</p>
        <label class="check">
          <input type="checkbox" checked={p.swipeActions} onchange={(e) => set({ swipeActions: e.currentTarget.checked })} />
          {isAndroid ? t("Swipe messages with your finger") : t("Swipe with two fingers on the touchpad")}
        </label>
        {#if p.swipeActions}
          {#each [["swipeLeft", "Swipe left"], ["swipeRight", "Swipe right"]] as [side, label] (side)}
            <div class="row">
              <label class="label" for="swipe-{side}">{t(label)}</label>
              <select
                id="swipe-{side}"
                value={side === "swipeLeft" ? p.swipeLeft : p.swipeRight}
                onchange={(e) => set({ [side]: e.currentTarget.value as SwipeAction })}
              >
                {#each SWIPE_CHOICES as [v, l] (v)}
                  <option value={v}>{t(l)}</option>
                {/each}
              </select>
            </div>
          {/each}
        {/if}
        <h4>{t("Profile pictures")}</h4>
        <label class="check">
          <input
            type="checkbox"
            checked={p.gravatar}
            onchange={(e) => void set({ gravatar: e.currentTarget.checked }).then(refreshGravatars)}
          />
          {t("Load profile pictures from Gravatar")}
        </label>
        <p class="hint">
          {t("Gravatar then learns which addresses you write with. Only people you've written to or have as contacts are looked up.")}
        </p>
        <label class="check">
          <input
            type="checkbox"
            checked={p.brandLogos}
            onchange={(e) => void set({ brandLogos: e.currentTarget.checked }).then(refreshBrands)}
          />
          {t("Show verified company logos")}
        </label>
        <p class="hint">
          {t("Only for mail that passed the sender check, from companies whose logo is certified (BIMI). Looking a logo up tells a DNS service (Quad9) and the company that you get mail from them.")}
        </p>
        <h4>{t("Remote images")}</h4>
        <p class="hint">
          {t("Images from the internet are blocked until you allow them, so senders can't see when you read their mail. These senders are always allowed:")}
        </p>
        {#if Object.values(senders).some((l) => l.length)}
          {#each accounts.list as a (a.key)}
            {#if senders[a.key]?.length}
              {#if several}<div class="group" style:--acc={a.color}><span class="dot"></span>{accountLabel(a)}</div>{/if}
              <ul class="list">
                {#each senders[a.key] as s (s)}
                  <li>
                    <span>{s}</span>
                    <button class="ghost small" onclick={() => forget(a.key, s)}>{t("Remove")}</button>
                  </li>
                {/each}
              </ul>
            {/if}
          {/each}
        {:else}
          <p class="empty">{t('No senders allowed yet. Use "Always from …" on a message to add one.')}</p>
        {/if}
        <LabelSettings />
        <h4>{t("Offline")}</h4>
        <div class="row">
          <label class="label" for="offline-days">{t("Keep mail offline")}</label>
          <select id="offline-days" value={p.offlineDays} onchange={(e) => set({ offlineDays: Number(e.currentTarget.value) })}>
            <option value={0}>{t("Only what I've opened")}</option>
            <option value={7}>{t("The last week")}</option>
            <option value={30}>{t("The last month")}</option>
            <option value={90}>{t("The last 3 months")}</option>
            <option value={365}>{t("The last year")}</option>
          </select>
        </div>
        <p class="hint">{t("Recent conversations are downloaded in full in the background, so they open and can be searched without a connection. Images from the internet are never downloaded for this.")}</p>
        {#if isAndroid && p.offlineDays > 0}
          <label class="check">
            <input type="checkbox" checked={p.offlineWifiOnly} onchange={(e) => set({ offlineWifiOnly: e.currentTarget.checked })} />
            {t("Only on Wi-Fi")}
          </label>
        {/if}
        {#if offline}
          <p class="hint sub" role="status">{tn("{n} message available offline · {size} on this device", "{n} messages available offline · {size} on this device", offline[0], { n: offline[0].toLocaleString(), size: fileSize(offline[1]) })}</p>
        {/if}
      {:else if tab === "writing"}
        <h3>{t("Writing")}</h3>
        <div class="row">
          <label class="label" for="from">{t("Send from")}</label>
          <select id="from" value={onlyOne ? "" : defaultFrom} onchange={(e) => set({ defaultIdentity: e.currentTarget.value || null })}>
            <option value="">{several ? t("The account I'm looking at") : identities[0] ? label(identities[0].identity) : t("Default")}</option>
            <!-- One account with one address: the first option already is it (no duplicate). -->
            {#each onlyOne ? [] : identities as i (i.value)}
              <option value={i.value}>{label(i.identity)}{several ? ` (${accountLabel(accountOf(i.account))})` : ""}</option>
            {/each}
          </select>
        </div>
        <div class="row">
          <div class="label">{t("When replying")}</div>
          <div class="segmented" role="radiogroup" aria-label={t("Reply position")}>
            {#each [["above", "Write above the quote"], ["below", "Write below"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.replyPosition === v} onclick={() => set({ replyPosition: v as typeof p.replyPosition })}
                >{t(l)}</button
              >
            {/each}
          </div>
        </div>
        <div class="row">
          <span class="label"></span>
          <label class="check">
            <input type="checkbox" checked={p.includeQuote} onchange={(e) => set({ includeQuote: e.currentTarget.checked })} />
            {t("Quote the original message in replies")}
          </label>
        </div>
        <div class="row">
          <span class="label"></span>
          <label class="check">
            <input type="checkbox" checked={p.spellCheck} onchange={(e) => set({ spellCheck: e.currentTarget.checked })} />
            {t("Underline spelling mistakes while writing")}
          </label>
        </div>
        <div class="row">
          <div class="label" id="undo-label">{t("Undo send")}</div>
          <div class="segmented" role="radiogroup" aria-labelledby="undo-label">
            {#each [[0, "Off"], [5, "5 s"], [10, "10 s"], [20, "20 s"], [30, "30 s"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.undoSendSecs === v} onclick={() => set({ undoSendSecs: v as number })}>{v === 0 ? t("Off") : l}</button>
            {/each}
          </div>
        </div>

        <IdentitySettings onChanged={() => void loadAccountData()} />

        <h4>{t("Signature")}</h4>
        {#if identities.length === 0}
          <p class="empty">{t("Sending addresses load once you're connected.")}</p>
        {:else}
          <p class="hint">{t("Saved on your mail server, so webmail and your other devices use it too.")}</p>
          {#if identities.length > 1}
            <select
              class="identity"
              aria-label={t("Signature for")}
              bind:value={sigIdentity}
              onchange={() => ((sigState = "clean"), (sigBytes = 0))}
            >
              {#each identities as i (i.value)}
                <option value={i.value}>{label(i.identity)}{several ? ` (${accountLabel(accountOf(i.account))})` : ""}</option>
              {/each}
            </select>
          {/if}
          <div class="sig-editor">
            {#key sigIdentity}
              <RichEditor
                bind:this={sigEditor}
                compact
                signature
                minHeight="8rem"
                initialHtml={sigCurrent?.identity.htmlSignature ||
                  (sigCurrent?.identity.textSignature ?? "")
                    .split("\n")
                    .map((l) => l.replaceAll("&", "&amp;").replaceAll("<", "&lt;"))
                    .join("<br>")}
                onChange={sigChanged}
                onError={(m) => (error = m)}
              />
            {/key}
          </div>
          {#if sigBytes > SIGNATURE_MAX_BYTES}
            <p class="error" role="alert">
              {t("This signature is {size} including formatting; the mail server accepts at most 2 KB. Shorten it or remove images before saving.", {
                size: fileSize(sigBytes),
              })}
            </p>
          {/if}
          <div class="actions">
            <button onclick={saveSignature} disabled={sigState !== "dirty"}>
              {sigState === "saving" ? t("Saving…") : t("Save signature")}
            </button>
            <button class="ghost" onclick={() => sigFile?.click()}>{t("Import HTML file…")}</button>
            <input
              bind:this={sigFile}
              type="file"
              accept=".html,.htm,text/html"
              hidden
              aria-label={t("Import HTML file…")}
              onchange={importSignature}
            />
            {#if sigState === "saved"}
              <span class="ok" role="status">
                {sigCurrent && accounts.statuses[sigCurrent.account]?.state === "online"
                  ? t("Saved.")
                  : t("Saved on this device; it reaches the server when you're online.")}
              </span>
            {/if}
          </div>
          <p class="hint">
            {t("Importing replaces the signature above; check it before saving. Images from the web are sent as links (recipients' mail apps may ask before showing them); embedded images don't fit, since the server keeps signatures under 2 KB.")}
          </p>
        {/if}
      {:else if tab === "calendar"}
        <h3>{t("Calendar")}</h3>
        <VideoCallSettings />
        <div class="row">
          <span class="label">{t("Side panel")}</span>
          <label class="check">
            <input type="checkbox" checked={p.agendaPanel} onchange={(e) => set({ agendaPanel: e.currentTarget.checked })} />
            {t("Show the coming week and your tasks next to your mail")}
          </label>
        </div>
        <div class="row">
          <span class="label">{t("World clock")}</span>
          <div class="clock-box"><WorldClock heading={false} /></div>
        </div>
      {:else if tab === "notifications"}
        <h3>{t("Notifications")}</h3>
        {#if p.syncSettings}
          <label class="check">
            <input type="checkbox" checked={p.ownNotifications} onchange={(e) => set({ ownNotifications: e.currentTarget.checked })} />
            {t("Own notification settings on this device")}
          </label>
          <p class="hint">
            {p.ownNotifications
              ? t("Everything on this page stays as set here; your other devices keep theirs.")
              : t("The settings on this page are the same on all your devices (with settings shared). Turn this on to give this device its own, e.g. other quiet hours on your phone.")}
          </p>
        {/if}
        <label class="check">
          <input type="checkbox" checked={p.notifyNewMail} onchange={(e) => set({ notifyNewMail: e.currentTarget.checked })} />
          {t("Notify me of new mail")}
        </label>
        <p class="hint">
          {isAndroid
            ? t("A notification for new unread mail in your inboxes, while Tern isn't on screen.")
            : t("A desktop notification for new unread mail in your inboxes, while Tern isn't the active window.")}
        </p>
        <label class="check">
          <input type="checkbox" checked={p.newMailSound} disabled={!p.notifyNewMail} onchange={(e) => set({ newMailSound: e.currentTarget.checked })} />
          {t("Play a sound with it")}
        </label>
        <label class="check">
          <input type="checkbox" checked={p.notifyPeopleOnly} disabled={!p.notifyNewMail} onchange={(e) => set({ notifyPeopleOnly: e.currentTarget.checked })} />
          {t("Only for mail from people")}
        </label>
        <p class="hint">{t("Newsletters and automated mail (the inbox's other tabs) arrive without a notification. VIPs always notify.")}</p>
        <NotifyFolders onError={(m) => (error = m)} />
        {#if isAndroid}
          {#if !androidState.notifications}
            <p class="hint">
              {t("Android doesn't let Tern show notifications yet.")}
              <button class="secondary small" onclick={allowNotifications}>{t("Allow notifications")}</button>
            </p>
          {/if}
          <label class="check">
            <input type="checkbox" checked={p.stayConnected} onchange={(e) => set({ stayConnected: e.currentTarget.checked })} />
            {t("Stay connected in the background")}
          </label>
          <p class="hint">{t("Keeps the connection to your server open while Tern isn't on screen, so new mail is announced at once. Android shows a small \"Tern is connected\" notification for this; you can hide it in Android's settings. Uses some battery.")}</p>
          {#if p.stayConnected}
            <p class="hint">
              {t("Some phones count that notification in the number on Tern's icon. Hiding it keeps Tern connected.")}
              <button class="secondary small" onclick={hideConnectionNotification}>{t("Hide the connection notification")}</button>
            </p>
          {/if}
          {#if p.stayConnected && !androidState.batteryExempt}
            <p class="hint">
              {t("Android may still cut the connection while the phone sleeps.")}
              <button class="secondary small" onclick={askBatteryExemption}>{t("Let Tern run in the background")}</button>
            </p>
          {/if}
        {/if}
        <h4>{t("Morning briefing")}</h4>
        <label class="check">
          <input type="checkbox" checked={!!p.briefing} onchange={(e) => set({ briefing: e.currentTarget.checked ? "08:00" : "" })} />
          {t("One notification at a set time with today's meetings, tasks due and unread mail from people")}
        </label>
        {#if p.briefing}
          <label class="inline-time">{t("At")} <input type="time" value={p.briefing} onchange={(e) => e.currentTarget.value && set({ briefing: e.currentTarget.value })} /></label>
        {/if}
        <DeliverySettings />
      {:else if tab === "system" && isAndroid}
        <h3>{t("Updates")}</h3>
        <UpdatePanel />
      {:else if tab === "system"}
        <h3>{t("System")}</h3>
        <DefaultMailApp />
        <QuickCompose />
        <AiAccess />
        <UpdatePanel />
        <DesktopIntegration />
        <h4>{t("Closing the window")}</h4>
        <label class="check">
          <input type="checkbox" checked={p.closeToTray} onchange={(e) => set({ closeToTray: e.currentTarget.checked })} />
          {t("Keep running in the tray when the window is closed")}
        </label>
        <p class="hint">{t("Quit Tern from its tray icon. Without a tray icon on this system, closing the window still quits.")}</p>
      {:else if tab === "vacation"}
        <h3>{t("Out of office")}</h3>
        <MailRules section="vacation" bind:account={rulesAccount} />
      {:else if tab === "rules"}
        <h3>{t("Filters")}</h3>
        <MailRules section="rules" bind:account={rulesAccount} />
        {#if rulesAccount && !accounts.list.find((a) => a.key === rulesAccount)?.sharedFrom}
          <MaskedAddresses account={rulesAccount} />
        {/if}
        <InvoiceSettings />
      {:else if tab === "sharing"}
        <h3>{t("Sharing")}</h3>
        <SharingPane />
      {:else if tab === "encryption"}
        <h3>{t("Security")}</h3>
        {#if isAndroid}
          <h4>{t("Lock")}</h4>
          <label class="check">
            <input type="checkbox" checked={p.appLock} onchange={(e) => void toggleLock(e.currentTarget)} />
            {t("Ask for your fingerprint, face or screen lock to open Tern")}
          </label>
          {#if p.appLock}
            <label class="check">
              {t("Lock again after leaving Tern")}
              <select value={p.lockAfter} onchange={(e) => set({ lockAfter: Number(e.currentTarget.value) })}>
                <option value={0}>{t("at once")}</option>
                <option value={60}>{t("after 1 minute")}</option>
                <option value={300}>{t("after 5 minutes")}</option>
              </select>
            </label>
          {/if}
          <p class="hint">{t("While it's on, Tern's content is also hidden in the recent-apps overview and screenshots are blocked. New-mail notifications still show the sender and subject.")}</p>
          {#if lockError}<p class="error" role="alert">{lockError}</p>{/if}
        {/if}
        <EncryptionPane onShowAccounts={() => (tab = "accounts")} />
      {:else if tab === "server"}
        <h3>{t("My server")}</h3>
        <ServerHealth account={healthAccount} />
      {:else if tab === "help"}
        <h3>{t("Help")}</h3>
        <div class="row">
          <span class="label">{t("Welcome tour")}</span>
          <div>
            <button class="secondary" onclick={() => (onClose(), startTour())}>{t("Show the tour again")}</button>
          </div>
        </div>
        <p class="hint">{t("Press Ctrl+K for the command palette and ? for all keyboard shortcuts.")}</p>
      {:else}
        <h3>{several ? t("Accounts") : t("Account")}</h3>
        {#if syncCandidates.length}
          <div class="row">
            <span class="label">{t("Settings on all devices")}</span>
            <label class="check">
              <input type="checkbox" checked={p.syncSettings} onchange={(e) => set({ syncSettings: e.currentTarget.checked })} />
              {t("Use the same settings on every device where you use Tern")}
            </label>
          </div>
          {#if p.syncSettings && syncCandidates.length > 1}
            <div class="row">
              <label class="label" for="sync-account">{t("Kept in")}</label>
              <select id="sync-account" value={syncHolder?.key} onchange={(e) => set({ syncAccount: e.currentTarget.value })}>
                {#each syncCandidates as a (a.key)}
                  <option value={a.key}>{accountLabel(a)}</option>
                {/each}
              </select>
            </div>
          {/if}
          <p class="hint">
            {t("Look, theme, reading and writing preferences are kept in a small file in the Files of {account} (folder .tern). Other apps that show your files can see that folder; Tern hides it. Things about this computer (sidebar width, background picture, closing to the tray) stay here.", { account: syncHolder ? accountLabel(syncHolder) : "" })}
          </p>
        {/if}
        {#each accounts.list as a, i (a.key)}
          {@const [statusText, statusClass] = statusLabel(a.key)}
          <div class="account-card" style:--acc={a.color}>
            <div class="account-top">
              <Avatar address={{ name: a.displayName, email: a.sharedFrom ? a.displayName : a.username }} size={44} />
              <div class="grow">
                <strong>{accountLabel(a)}</strong>
                <div class="muted small-text">
                  {#if a.sharedFrom}
                    {t("Shared with you · seen through {account}", { account: accountLabel(accounts.list.find((x) => x.key === a.sharedFrom)) })}
                  {:else}
                    {a.username !== accountLabel(a) ? `${a.username} · ` : ""}{new URL(a.server).host} ·
                    {a.auth.type === "oAuth"
                      ? t("browser sign-in ({host})", { host: new URL(a.auth.issuer).host })
                      : t("password in your system keyring")}
                  {/if}
                </div>
                {#if accounts.quotas[a.key]}
                  {@const q = accounts.quotas[a.key]!}
                  <div class="muted small-text">
                    {#if q.limit}
                      {t("Storage: {usage} ({percent}%)", { usage: usage(q.used, q.limit), percent: Math.round((q.used / q.limit) * 100) })}
                    {:else}
                      {t("Storage: {size} used (mail and files; no limit set)", { size: fileSize(q.used) })}
                    {/if}
                  </div>
                {/if}
              </div>
              <span class="pill {statusClass}">{statusText}</span>
              {#if several}
                <div class="order">
                  <button class="ghost tiny" aria-label={t("Move up")} title={t("Move up")} disabled={i === 0} onclick={() => move(a.key, -1)}>▲</button>
                  <button
                    class="ghost tiny"
                    aria-label={t("Move down")}
                    title={t("Move down")}
                    disabled={i === accounts.list.length - 1}
                    onclick={() => move(a.key, 1)}>▼</button
                  >
                </div>
              {/if}
            </div>
            {#if several}
              <div class="swatches small-swatches" role="radiogroup" aria-label={t("Colour of {account}", { account: accountLabel(a) })}>
                {#each ACCOUNT_COLORS as c (c)}
                  <button
                    class="swatch"
                    role="radio"
                    aria-checked={a.color.toLowerCase() === c}
                    aria-label={c}
                    style:--c={c}
                    onclick={() => recolor(a.key, c)}
                  ></button>
                {/each}
              </div>
            {/if}
            <div class="actions">
              {#if accounts.authFailed[a.key]}
                <button onclick={() => onSignInAgain(a.key)}>{t("Sign in again")}</button>
              {/if}
              {#if confirm?.account === a.key && confirm.what === "reset"}
                <span class="confirm-text">{t("Download all mail of this account again?")}</span>
                <button class="danger" onclick={() => reset(a.key)}>{t("Clear and sync again")}</button>
                <button class="secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
              {:else if confirm?.account === a.key && confirm.what === "remove"}
                <span class="confirm-text">{t("Remove {account} and its saved mail from this device?", { account: accountLabel(a) })}</span>
                <button class="danger" onclick={() => remove(a.key)}>{t("Remove")}</button>
                <button class="secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
              {:else}
                {#if !a.sharedFrom && !isAndroid}
                  <button
                    class="secondary"
                    disabled={accounts.statuses[a.key]?.state !== "online"}
                    title={accounts.statuses[a.key]?.state === "online"
                      ? t("From Thunderbird and other mail programs: mbox and .eml files")
                      : t("Connect to import or export mail")}
                    onclick={() => openImport(a.key, null)}><Icon name="upload" size={16} />{t("Import mail…")}</button
                  >
                  {#if !isAndroid}
                  <button
                    class="secondary"
                    disabled={accounts.statuses[a.key]?.state !== "online"}
                    title={accounts.statuses[a.key]?.state === "online"
                      ? t("Mail, contacts, calendars and files, into a folder on this computer")
                      : t("Connect to make a backup")}
                    onclick={() => void backupAccount(a.key)}><Icon name="download" size={16} />{t("Back up everything…")}</button
                  >
                  {/if}
                {/if}
                <button
                  class="secondary"
                  title={t("Keeps drafts and changes waiting to sync")}
                  onclick={() => ((confirm = { account: a.key, what: "reset" }), (notice = null))}>{t("Clear saved mail…")}</button
                >
                {#if !a.sharedFrom}
                  <button class="secondary danger-text" onclick={() => (confirm = { account: a.key, what: "remove" })}>
                    <Icon name="logout" size={16} />{several ? t("Remove") : t("Sign out")}
                  </button>
                {/if}
              {/if}
            </div>
            {#if !a.sharedFrom && a.capabilities.includes("urn:stalwart:jmap")}
              <AccountSecurity account={a.key} />
              <AppPasswords account={a.key} />
            {/if}
          </div>
        {/each}
        {#if notice}
          <p class="ok" role="status">
            {t("{account}: saved mail cleared, syncing again…", { account: accountLabel(accountOf(notice)) })}
          </p>
        {/if}
        <div class="actions">
          <button onclick={onAddAccount}><Icon name="plus" size={16} />{t("Add account")}</button>
        </div>
        <p class="hint add-hint">
          {t("Each account keeps its own saved mail. Removing one deletes only its saved mail and sign-in from this device; the mail stays on the server.")}
        </p>
      {/if}

      {#if error}<p class="error" role="alert">{error}</p>{/if}
    </section>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    padding: 2rem;
    background: rgba(8, 10, 18, 0.5);
    backdrop-filter: blur(10px) saturate(120%);
    animation: fade 0.15s ease-out;
  }
  @keyframes fade {
    from {
      opacity: 0;
    }
  }
  /* A roomy sheet in the look's own glass; sections in the content area read as
     grouped rows (name left, control right), checkboxes are switches. */
  .dialog {
    position: relative;
    display: grid;
    grid-template-columns: 13.5rem 1fr;
    width: min(72rem, 100%);
    height: min(50rem, 100%);
    overflow: hidden;
    border-radius: calc(var(--radius) + 2px);
    /* Opaque: settings text must stay readable over anything (a "96 %" surface
       let the mail behind show through clearly in WebKit). */
    background:
      linear-gradient(180deg, color-mix(in srgb, var(--accent) 5%, transparent), transparent 40%),
      var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg), inset 0 1px 0 rgba(255, 255, 255, 0.06);
    animation: fade-in 0.22s var(--ease);
    outline: none;
  }
  nav {
    display: flex;
    flex-direction: column;
    gap: 3px;
    padding: 1.4rem 0.75rem;
    border-right: 1px solid var(--border);
    background: color-mix(in srgb, var(--fg) 3%, transparent);
  }
  nav h2 {
    margin: 0 0 1rem 0.75rem;
    font-size: 1.25rem;
    font-weight: 750;
    letter-spacing: -0.01em;
  }
  .tab {
    justify-content: flex-start;
    gap: 0.65rem;
    background: transparent;
    color: var(--muted);
    font-weight: 500;
    padding: 0.55rem 0.75rem;
    border-radius: var(--radius-sm);
  }
  .tab:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .tab.active {
    background: var(--nav-selected-bg);
    color: var(--nav-selected-fg);
    box-shadow: var(--nav-selected-shadow);
    font-weight: 600;
  }
  .content {
    overflow-y: auto;
    padding: 0 2.2rem 2.2rem;
  }
  /* Pinned to the window (not the scrolling content), above the sticky title. */
  .close {
    position: absolute;
    z-index: 10;
    top: 1rem;
    right: 1rem;
    border-radius: 999px;
    color: var(--fg);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .close:hover {
    background: var(--hover);
  }
  /* The topic title stays at the top while the section scrolls, on a frosted strip. */
  .content > h3 {
    position: sticky;
    top: 0;
    z-index: 2;
    margin: 0 -2.2rem 0.6rem;
    padding: 1.6rem 4rem 0.9rem 2.2rem;
    font-size: 1.45rem;
    font-weight: 750;
    letter-spacing: -0.02em;
    background: color-mix(in srgb, var(--surface) 82%, transparent);
    backdrop-filter: blur(14px) saturate(140%);
    border-bottom: 1px solid color-mix(in srgb, var(--border) 60%, transparent);
  }
  /* Section headings, also in the settings components (delivery times, labels, …). */
  .content :global(h4) {
    margin: 2rem 0 0.4rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .label {
    color: var(--fg);
    font-weight: 550;
  }
  /* Checkbox rows: text on the left, a switch on the right, centred. Global
     within the page, so the settings components (delivery times, quick
     compose, invoices, …) look the same. */
  .content :global(label.check) {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-direction: row-reverse;
    gap: 1.2rem;
    padding: 0.7rem 0 0.25rem;
    font-weight: 550;
    cursor: pointer;
  }
  .content :global(:is(.row, .stack) label.check) {
    padding: 0;
    font-weight: 400;
    color: var(--muted);
  }
  /* A hint after a row explains that row's control: line it up under it. */
  .row + .hint {
    margin: 0.4rem 0 0.2rem calc(11rem + 1.2rem);
    font-size: 0.86em;
  }
  /* A second line under a row's explanation (lines up with it). */
  .hint.sub {
    margin: 0.2rem 0 0.2rem calc(11rem + 1.2rem);
    font-size: 0.86em;
  }
  /* An explanation under a switch, also in the settings components. */
  .content :global(label.check + p.hint) {
    padding-right: 3.8rem;
    font-size: 0.88em;
  }
  .content :global(input[type="checkbox"]) {
    -webkit-appearance: none;
    appearance: none;
    flex-shrink: 0;
    width: 2.6rem;
    height: 1.5rem;
    margin: 0;
    padding: 0;
    border: 0;
    border-radius: 999px;
    cursor: pointer;
    background:
      radial-gradient(circle, #fff 0 0.56rem, transparent 0.6rem) 0.15rem 50% / 1.2rem 1.2rem no-repeat,
      color-mix(in srgb, var(--fg) 20%, transparent);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--fg) 8%, transparent);
    transition:
      background-position 0.2s var(--ease),
      background-color 0.2s var(--ease);
  }
  .content :global(input[type="checkbox"]:checked) {
    background:
      radial-gradient(circle, #fff 0 0.56rem, transparent 0.6rem) calc(100% - 0.15rem) 50% / 1.2rem 1.2rem no-repeat,
      var(--accent);
  }
  .content :global(input[type="checkbox"]:focus-visible) {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }
  .content :global(input[type="checkbox"]:disabled) {
    opacity: 0.45;
    cursor: default;
  }
  .backdrop-choice {
    display: grid;
    gap: 0.5rem;
    justify-items: start;
  }
  .backdrop-choice .segmented {
    flex-wrap: wrap;
  }
  .backdrop-actions {
    display: flex;
    gap: 0.5rem;
  }
  .row .segmented {
    justify-self: start;
  }
  .segmented button {
    padding: 0.35rem 0.8rem;
  }
  .row select {
    justify-self: start;
    max-width: 100%;
  }
  .swatches {
    display: flex;
    gap: 0.5rem;
    align-items: center;
  }
  .swatch {
    position: relative;
    width: 1.9rem;
    height: 1.9rem;
    padding: 0;
    border-radius: 50%;
    background: var(--c);
    color: #fff;
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 3px transparent;
  }
  .swatch:hover {
    background: var(--c);
    transform: scale(1.08);
  }
  .swatch[aria-checked="true"] {
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 4px var(--c);
  }
  .custom {
    display: grid;
    place-items: center;
    background: conic-gradient(from 0deg, #ef4444, #f59e0b, #22c55e, #06b6d4, #6366f1, #d946ef, #ef4444);
    font-weight: 700;
    cursor: pointer;
  }
  .custom input {
    position: absolute;
    inset: 0;
    opacity: 0;
    cursor: pointer;
  }
  .inline {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    color: var(--muted);
  }
  .inline input {
    width: 4.5rem;
  }
  .check {
    display: flex;
    align-items: center;
  }
  .hint,
  .empty,
  .muted {
    color: var(--muted);
    margin: 0 0 0.6rem;
  }
  .empty {
    font-style: italic;
  }
  .list {
    list-style: none;
    margin: 0;
    padding: 0;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  .list li {
    display: flex;
    align-items: center;
    padding: 0.3rem 0.4rem 0.3rem 0.8rem;
    border-bottom: 1px solid var(--border);
  }
  .list li:last-child {
    border-bottom: 0;
  }
  .list span {
    flex: 1;
    overflow-wrap: anywhere;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
  }
  .identity {
    margin-bottom: 0.6rem;
  }
  .sig-editor {
    display: flex;
    flex-direction: column;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    overflow: hidden;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem;
    margin-top: 0.8rem;
  }
  .actions .ok {
    margin: 0;
  }
  .account-card {
    display: grid;
    gap: 0.7rem;
    margin-bottom: 0.8rem;
    padding: 1rem;
    border: 1px solid var(--border);
    border-left: 4px solid var(--acc);
    border-radius: var(--radius);
    background: var(--surface-2);
  }
  .account-top {
    display: flex;
    align-items: center;
    gap: 0.9rem;
  }
  .grow {
    flex: 1;
    min-width: 0;
  }
  .small-text {
    margin: 0;
    font-size: 0.85em;
    overflow-wrap: anywhere;
  }
  .order {
    display: grid;
  }
  .tiny {
    padding: 0 0.35rem;
    font-size: 0.7em;
  }
  .small-swatches .swatch {
    width: 1.35rem;
    height: 1.35rem;
  }
  .account-card .actions {
    margin-top: 0;
  }
  .confirm-text {
    flex-basis: 100%;
    font-weight: 500;
  }
  .add-hint {
    margin-top: 0.8rem;
    font-size: 0.85em;
  }
  .group {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0.8rem 0 0.35rem;
    font-weight: 600;
    font-size: 0.9em;
  }
  .dot {
    width: 0.55rem;
    height: 0.55rem;
    border-radius: 50%;
    background: var(--acc);
  }
  .pill.failed {
    background: color-mix(in srgb, var(--danger) 14%, transparent);
    color: var(--danger);
  }
  .pill {
    padding: 0.15rem 0.6rem;
    border-radius: 999px;
    font-size: 0.8em;
    font-weight: 600;
    background: var(--hover);
    color: var(--muted);
  }
  .pill.online {
    background: color-mix(in srgb, var(--ok) 15%, transparent);
    color: var(--ok);
  }
  .danger-text {
    color: var(--danger);
  }
  .error {
    margin-top: 1rem;
  }
  /* Theme previews: tiny three-pane sketches in each look's spirit. */
  .looks {
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    gap: 0.6rem;
  }
  .look {
    display: grid;
    gap: 0.4rem;
    padding: 0.45rem;
    border: 1px solid var(--border);
    border-radius: 12px;
    background: var(--surface);
    color: var(--fg);
    font-weight: 500;
  }
  .look:hover {
    background: var(--surface-2);
  }
  .look[aria-checked="true"] {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
  }
  .mini {
    display: grid;
    grid-template-columns: 1fr 1.4fr 2fr;
    gap: 3px;
    height: 3.4rem;
    padding: 4px;
    border-radius: 8px;
    overflow: hidden;
  }
  .mini > span {
    border-radius: 4px;
  }
  .look-glass .mini {
    background: linear-gradient(135deg, color-mix(in srgb, var(--accent) 35%, #eef0f7), #d9f3f8);
  }
  .look-glass .mini-list,
  .look-glass .mini-read {
    background: rgba(255, 255, 255, 0.85);
    box-shadow: 0 2px 6px rgba(30, 35, 60, 0.12);
  }
  .look-business .mini {
    background: linear-gradient(180deg, #121a2b, #0b111d);
  }
  .look-business .mini-side {
    background: transparent;
    box-shadow: inset 0 0.55rem 0 -0.35rem rgba(255, 255, 255, 0.35);
  }
  .look-business .mini-list,
  .look-business .mini-read {
    background: #ffffff;
    border: 0;
    border-radius: 0;
  }
  .look-business .mini-list {
    background: #f6f7f9;
    border-radius: 3px 0 0 3px;
    box-shadow: inset 2px 0.7rem 0 -0.45rem #2563eb;
  }
  .look-business .mini-read {
    border-left: 1px solid #e6e8ec;
    border-radius: 0 3px 3px 0;
  }
  .look-aurora .mini {
    background:
      radial-gradient(circle at 15% 10%, color-mix(in srgb, var(--accent) 80%, transparent), transparent 55%),
      radial-gradient(circle at 90% 95%, rgba(34, 211, 238, 0.7), transparent 55%),
      radial-gradient(circle at 85% 5%, rgba(232, 121, 249, 0.6), transparent 50%),
      #0b0c16;
  }
  .look-aurora .mini-side {
    background: rgba(255, 255, 255, 0.14);
    border-radius: 6px;
  }
  .look-aurora .mini-list,
  .look-aurora .mini-read {
    background: rgba(20, 22, 36, 0.6);
    border: 1px solid rgba(255, 255, 255, 0.22);
  }
  .look-classic .mini {
    gap: 0;
    background: #eceef2;
  }
  .look-classic .mini-side {
    background: #eceef2;
  }
  .look-classic .mini-list {
    background: #fff;
    border: 1px solid #dfe2e8;
    border-radius: 4px 0 0 4px;
  }
  .look-classic .mini-read {
    background: #f6f7f9;
    border: 1px solid #dfe2e8;
    border-left: 0;
    border-radius: 0 4px 4px 0;
  }
  .look-minimal .mini {
    gap: 0;
    background: #fff;
    border: 1px solid #e5e7eb;
  }
  .look-minimal .mini-list {
    border-left: 1px solid #e5e7eb;
    border-right: 1px solid #e5e7eb;
    border-radius: 0;
  }
  .mica-status {
    margin-top: -0.3rem;
    font-weight: 600;
  }
  .mica-status.ok {
    color: var(--ok, #16a34a);
  }
  .clock-box {
    max-width: 18rem;
  }
  .inline-time {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0.4rem 0 0;
    color: var(--muted);
  }
  /* Phone layout: full screen; the sections are a row that scrolls sideways. */
  :global(:root[data-compact]) .backdrop {
    padding: var(--safe-top, 0px) 0 var(--safe-bottom, 0px);
    backdrop-filter: none;
    /* A page, not a dialog: solid at once (fading in showed the mail behind it). */
    background: var(--surface);
    animation: none;
  }
  :global(:root[data-compact]) .dialog {
    animation: phone-page-in 0.18s var(--ease);
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: auto auto minmax(0, 1fr);
    width: 100%;
    height: 100%;
    border-radius: 0;
  }
  :global(:root[data-compact]) nav {
    flex-direction: row;
    overflow-x: auto;
    padding: 0.4rem 0.6rem 0.6rem;
    border-right: 0;
    border-bottom: 1px solid var(--border);
  }
  :global(:root[data-compact]) nav h2 {
    display: none;
  }
  :global(:root[data-compact]) .tab {
    flex: none;
    white-space: nowrap;
  }
  :global(:root[data-compact]) .content {
    padding: 0 1rem 1.5rem;
  }
  :global(:root[data-compact]) .close {
    display: none;
  }
  :global(:root[data-compact]) nav {
    padding-right: 0.6rem;
  }
  .phone-title {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.5rem 0.6rem 0.1rem;
  }
  .phone-title h2 {
    margin: 0;
    font-size: 1.2rem;
    font-weight: 750;
  }
  /* Label above its control; wide controls (segments, looks, colours) scroll
     sideways rather than leave the screen. */
  :global(:root[data-compact]) :is(.row + .hint, .hint.sub) {
    margin-left: 0;
  }
  :global(:root[data-compact]) .row {
    grid-template-columns: minmax(0, 1fr);
    gap: 0.45rem;
  }
  :global(:root[data-compact]) .row > :not(.label) {
    max-width: 100%;
    overflow-x: auto;
  }
  :global(:root[data-compact]) .row :is(.segmented, .looks, .swatches) {
    flex-wrap: nowrap;
    justify-self: start;
  }
  /* Phone: Settings slides in like an Android page; never see-through. */
  @keyframes phone-page-in {
    from {
      transform: translateX(28px);
    }
    to {
      transform: none;
    }
  }
</style>
