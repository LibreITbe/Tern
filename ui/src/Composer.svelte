<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import {
    addAttachmentBytes,
    addAttachments,
    attachFromFiles,
    FILES_CAPABILITY,
    discardDraft,
    listIdentities,
    moveDraft,
    onAppEvent,
    parseAddresses,
    removeAttachment,
    saveDraft,
    sendDraft,
    sendMerge,
    toCommandError,
    translateMessage,
    type Address,
    type ComposeContext,
    type ComposeKind,
    type Draft,
    type SendResult,
    type Identity,
    listTemplates,
    theirMorning,
  } from "./api";
  import { addressList, displayName, escapeHtml, fileSize, longDate } from "./format";
  import Icon from "./Icon.svelte";
  import { BIG_REPLY_ALL, checkBeforeSend, outsiders, type SendWarning } from "./sendcheck";
  import RichEditor from "./RichEditor.svelte";
  import ReplyCoach from "./ReplyCoach.svelte";
  import { covered, readReply } from "./coachmatch";
  import RecipientInput from "./RecipientInput.svelte";
  import FilePicker from "./FilePicker.svelte";
  import WhenMenu from "./WhenMenu.svelte";
  import FollowUpButton from "./FollowUpButton.svelte";
  import TemplatesMenu from "./TemplatesMenu.svelte";
  import PgpToggles from "./PgpToggles.svelte";
  import { prefs } from "./prefs.svelte";
  import { newMeetingUrl } from "./meeting";
  import ProposeTimes from "./ProposeTimes.svelte";
  import { CALENDARS_CAPABILITY, checkAddresses, replyAsks, type Ask } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { lang, t, tn } from "./i18n.svelte";
  import { compact } from "./compact.svelte";
  import SpaceHint from "./SpaceHint.svelte";

  let {
    account: initialAccount,
    initial,
    context = null,
    kind = null,
    intro = "",
    collision = null,
    online = true,
    canArchive = false,
    onClose,
    onPopOut,
    onOpenSpace,
  }: {
    /** The account the draft starts in (moves if the sender changes account). */
    account: string;
    initial: Draft;
    context?: ComposeContext | null;
    kind?: ComposeKind | null;
    /** Text to start a new message with, above the signature (escaped HTML, e.g. a mailto: link's body). */
    intro?: string;
    /** Team inbox: someone else is already writing a reply to this conversation. */
    collision?: { who: string; at: number } | null;
    online?: boolean;
    /** A reply whose conversation can be archived: offers "Send and archive". */
    canArchive?: boolean;
    /** The send result, or null when closed without sending; `archive`: also archive the conversation. */
    onClose: (sent: SendResult | null, archive?: boolean) => void;
    /** Move the (saved) draft into a window of its own; no button when absent. */
    onPopOut?: (account: string, draftId: string) => void;
    /** A recipient's space ("Acme: 2 waiting for your answer"); the name opens it. */
    onOpenSpace?: (id: string) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let draft = $state<Draft>(structuredClone($state.snapshot(initial)) as Draft);
  // Bound by the OpenPGP toggles: never undefined (drafts saved before they existed).
  draft.pgpSign ??= false;
  draft.pgpEncrypt ??= false;
  draft.smime ??= false;
  draft.merge ??= false;
  // svelte-ignore state_referenced_locally
  let toText = $state(addressList(initial.to));
  // svelte-ignore state_referenced_locally
  let ccText = $state(addressList(initial.cc));
  // svelte-ignore state_referenced_locally
  let bccText = $state(addressList(initial.bcc));
  // svelte-ignore state_referenced_locally
  let showCcBcc = $state(initial.cc.length > 0 || initial.bcc.length > 0);
  // svelte-ignore state_referenced_locally
  let account = $state(initialAccount);
  /** Sending addresses of all accounts. */
  let choices = $state<{ account: string; identity: Identity }[]>([]);
  const identities = $derived(choices.filter((c) => c.account === account).map((c) => c.identity));
  const several = $derived(accounts.list.length > 1);
  // svelte-ignore state_referenced_locally
  let fromValue = $state("");
  let toField = $state<RecipientInput | null>(null);
  let rich = $state<RichEditor | null>(null);

  // Reply coach: what the message being answered asks, and whether the reply covers it.
  let asks = $state<Ask[]>([]);
  let tickedAsks = $state<Record<string, boolean>>({});
  // svelte-ignore state_referenced_locally
  let liveHtml = $state(initial.html);
  let liveTimer: ReturnType<typeof setTimeout> | undefined;
  const reply = $derived(readReply(liveHtml));
  const askDone = (a: Ask) => tickedAsks[a.text] ?? covered(a, reply, asks.length === 1);
  const openAsks = $derived(asks.filter((a) => !askDone(a)));
  const asker = $derived(context?.originalFrom[0] ? displayName(context.originalFrom[0]) : t("They"));
  function answerHere(a: Ask) {
    void rich?.insertAtCaret(`<blockquote><p>${escapeHtml(a.text)}</p></blockquote><p><br></p>`).then(() => {
      liveHtml = rich?.getHtml() ?? liveHtml;
      changed();
    });
  }
  let status = $state<"idle" | "dirty" | "saving" | "saved" | "error">("idle");
  let message = $state<string | null>(null);
  let sending = $state(false);
  let confirmDiscard = $state(false);
  let pickingFiles = $state(false);
  let templatesMenu = $state<TemplatesMenu | null>(null);

  // Mail merge: offered with two or more people in To.
  const toCount = $derived((toText.match(/@/g) ?? []).length);
  function setMerge(on: boolean) {
    draft.merge = on;
    if (on) {
      ccText = "";
      bccText = "";
      showCcBcc = false;
      draft.pgpSign = false;
      draft.pgpEncrypt = false;
    }
    changed();
  }
  const FIELDS = $derived(
    lang.value === "nl"
      ? [
          ["{voornaam}", "First name"],
          ["{naam}", "Name"],
          ["{e-mail}", "Email address"],
        ]
      : [
          ["{first name}", "First name"],
          ["{name}", "Name"],
          ["{email}", "Email address"],
        ],
  );
  const insertField = (f: string) => void rich?.insertAtCaret(escapeHtml(f));

  let proposing = $state(false);
  const hasCalendar = $derived(accounts.list.some((a) => !a.sharedFrom && a.capabilities.includes(CALENDARS_CAPABILITY)));

  /** A new video call on the user's Jitsi server, as a line at the caret. */
  function insertCall() {
    const url = newMeetingUrl(prefs.value.videoServer);
    const [before, after = ""] = t("Join the video call: {url}", { url: "\u0000" }).split("\u0000");
    const link = `<a href="${escapeHtml(url)}">${escapeHtml(url)}</a>`;
    void rich?.insertAtCaret(`<p>${escapeHtml(before)}${link}${escapeHtml(after)}</p>`);
  }
  // Text shortcuts: `;name` + space becomes the template named "Name" (cached list, refreshed in the background).
  let templateShortcuts = $state<Record<string, string>>({});
  const shortcutName = (name: string) => name.trim().toLowerCase().replace(/\s+/g, "-").replace(/[^\p{L}\p{N}_-]/gu, "");
  $effect(() => {
    const acc = account;
    void listTemplates(acc)
      .then((list) => (templateShortcuts = Object.fromEntries(list.map((x) => [shortcutName(x.name), x.html]))))
      .catch(() => {});
  });
  let pgpBox = $state<PgpToggles | null>(null);
  // svelte-ignore state_referenced_locally
  const freshDraft = !initial.serverEmailId && !initial.html.trim() && !initial.pgpSign && !initial.pgpEncrypt;
  const fromAddress = $derived(identities.find((i) => i.id === draft.identityId)?.email ?? "");
  const hasFiles = $derived(accounts.list.some((a) => a.capabilities.includes(FILES_CAPABILITY)));

  async function attachPicked(filesAccount: string, ids: string[]) {
    pickingFiles = false;
    try {
      draft.attachments.push(...(await attachFromFiles(account, draft.id, filesAccount, ids)));
      changed();
    } catch (e) {
      message = toCommandError(e).message;
    }
  }
  let saveTimer: ReturnType<typeof setTimeout> | undefined;
  let saving: Promise<void> = Promise.resolve();

  const replyBelow = $derived(kind !== "forward" && context !== null && prefs.value.replyPosition === "below");

  function attribution(ctx: ComposeContext): string {
    const who = ctx.originalFrom.map((a) => a.name ?? a.email).join(", ") || t("someone");
    return t("On {date}, {name} wrote:", { date: escapeHtml(longDate(ctx.originalDate)), name: escapeHtml(who) });
  }

  function forwardHeader(ctx: ComposeContext): string {
    const row = (k: string, v: string) => `${k}: ${escapeHtml(v)}<br>`;
    return (
      `<p>${escapeHtml(t("---------- Forwarded message ----------"))}<br>` +
      row(t("From"), addressList(ctx.originalFrom)) +
      row(t("Date"), longDate(ctx.originalDate)) +
      row(t("Subject"), ctx.originalSubject) +
      row(t("To"), addressList(ctx.originalTo)) +
      "</p>"
    );
  }

  /** The signature's content ("-- " separator included), without the wrapper. */
  function signatureHtml(id: Identity | undefined): string {
    if (!id) return "";
    if (id.htmlSignature.trim()) return `<p>-- </p>${id.htmlSignature}`;
    if (id.textSignature.trim()) return `<p>-- <br>${escapeHtml(id.textSignature).replaceAll("\n", "<br>")}</p>`;
    return "";
  }

  function initialBody(): string {
    const sigContent = signatureHtml(identities.find((i) => i.id === draft.identityId));
    const sig = sigContent ? `<div class="tern-signature">${sigContent}</div>` : "";
    const blank = "<p><br></p>";
    if (!context) return (intro ? intro + blank : blank) + sig;
    if (kind === "forward") return `${blank}${sig}${blank}${forwardHeader(context)}${context.quotedHtml}`;
    // A reply can start with text too (e.g. a promise keeper's reminder).
    const lead = intro ? intro + blank : blank;
    if (!prefs.value.includeQuote) return lead + sig;
    const quote = `<p>${attribution(context)}</p><blockquote>${context.quotedHtml}</blockquote>`;
    return replyBelow ? `${quote}${lead}${sig}` : `${lead}${sig}${quote}`;
  }

  onMount(async () => {
    const lists = await Promise.all(
      accounts.list.map(async (a) => (await listIdentities(a.key).catch(() => [])).map((identity) => ({ account: a.key, identity }))),
    );
    choices = lists.flat();
    if (!draft.identityId) {
      const [prefAccount, prefId] = (prefs.value.defaultIdentity ?? "").split("|");
      const preferred = prefAccount === account ? identities.find((i) => i.id === prefId) : undefined;
      draft.identityId = (preferred ?? identities[0])?.id ?? draft.identityId;
    }
    fromValue = `${account}|${draft.identityId ?? ""}`;
    await rich?.setHtml(draft.html.trim() ? draft.html : initialBody());
    if (replyBelow && !draft.html.trim()) rich?.focusAfterQuote();
    // Nobody to write to yet (a new message, a forward): start in To.
    else if (!toText.trim()) toField?.focus();
    // Reply/forward drafts (and filled-in mailto: links) are worth keeping right away; blank ones only once edited.
    if (context || intro) changed();
    // Only fresh replies have the original at hand (a reopened draft has no context).
    if (context && kind !== "forward" && context.quotedHtml)
      void replyAsks(context.quotedHtml, context.originalSubject)
        .then((found) => (asks = found))
        .catch(() => {});
  });

  // A signature changed elsewhere (another app, or Settings): refresh the
  // sender list and, if this sender's signature is different, swap it in.
  const unlistenIdentities = onAppEvent(async (e) => {
    if (e.type !== "synced" || !e.identities) return;
    const fresh = await listIdentities(e.account).catch(() => null);
    if (!fresh) return;
    const before = choices.find((c) => c.account === e.account && c.identity.id === draft.identityId)?.identity;
    choices = [...choices.filter((c) => c.account !== e.account), ...fresh.map((identity) => ({ account: e.account, identity }))];
    const after = fresh.find((i) => i.id === draft.identityId);
    if (e.account === account && after && before && signatureHtml(after) !== signatureHtml(before)) {
      await rich?.replaceSignature(signatureHtml(after), replyBelow);
    }
  });

  onDestroy(() => {
    void unlistenIdentities.then((f) => f());
    clearTimeout(saveTimer);
    // Don't lose the last keystrokes when the composer closes.
    if (status === "dirty") void save();
  });

  const label = (i: Identity) => (i.name && i.name !== i.email ? `${i.name} <${i.email}>` : i.email);

  function changed() {
    clearTimeout(liveTimer);
    liveTimer = setTimeout(() => (liveHtml = rich?.getHtml() ?? liveHtml), 300);
    status = "dirty";
    clearTimeout(saveTimer);
    saveTimer = setTimeout(() => void save(true), 1200);
  }

  /** The user picked a sending address, possibly of another account. */
  async function senderChanged() {
    const [to, id] = fromValue.split("|");
    const identity = choices.find((c) => c.account === to && c.identity.id === id)?.identity;
    draft.identityId = id;
    void rich?.replaceSignature(signatureHtml(identity), replyBelow);
    if (to !== account) {
      // Flush pending edits, then move the draft (in the save queue, so no save races it).
      await save();
      const from = account;
      saving = saving.then(async () => {
        try {
          const moved = await moveDraft(from, to, $state.snapshot(draft) as Draft);
          account = to;
          draft.serverEmailId = moved.serverEmailId;
          draft.attachments = moved.attachments;
          status = "saved";
        } catch (e) {
          fromValue = `${from}|${draft.identityId ?? ""}`;
          message = toCommandError(e).message;
        }
      });
      await saving;
    } else {
      changed();
    }
  }

  async function parseField(text: string, label: string): Promise<Address[]> {
    try {
      return await parseAddresses(text);
    } catch (e) {
      throw new Error(`${label}: ${toCommandError(e).message}`);
    }
  }

  /** Save the current state (serialized: one save at a time). An autosave
   *  (`background`) runs while the user may still be typing an address: a
   *  field that doesn't parse yet keeps its last good value, without an error. */
  function save(background = false): Promise<void> {
    saving = saving.then(async () => {
      clearTimeout(saveTimer);
      status = "saving";
      const field = (text: string, label: string, last: Address[]) =>
        parseField(text, label).catch((e) => {
          if (background) return last;
          throw e;
        });
      try {
        draft.to = await field(toText, t("To"), draft.to);
        draft.cc = await field(ccText, t("Cc"), draft.cc);
        draft.bcc = await field(bccText, t("Bcc"), draft.bcc);
        draft.html = rich?.getHtml() ?? draft.html;
        const stored = await saveDraft(account, $state.snapshot(draft) as Draft);
        draft.updatedAt = stored.updatedAt;
        draft.serverEmailId = stored.serverEmailId;
        // Uploaded attachments: keep the blob ids the sync recorded.
        for (const a of draft.attachments) {
          const s = stored.attachments.find((x) => x.id === a.id);
          if (s?.blobId && !a.blobId) a.blobId = s.blobId;
        }
        status = "saved";
        message = null;
      } catch (e) {
        status = "error";
        message = e instanceof Error ? e.message : toCommandError(e).message;
      }
    });
    return saving;
  }

  let later = $state(false);
  /** "Their morning" for the first recipient, when they live in another timezone. */
  let morning = $state<{ label: string; when: Date; note: string } | null>(null);
  $effect(() => {
    if (!later) return;
    morning = null;
    const first = toText.split(/[,;]/)[0]?.match(/[^\s<>"]+@[^\s<>"]+/)?.[0];
    if (!first) return;
    void theirMorning(account, first)
      .then((m) => {
        // Only worth offering when their clock differs from ours.
        if (!m || m.offsetMinutes === -new Date().getTimezoneOffset()) return;
        const sign = m.offsetMinutes < 0 ? "−" : "+";
        const abs = Math.abs(m.offsetMinutes);
        const utc = `UTC${sign}${Math.floor(abs / 60)}${abs % 60 ? ":" + String(abs % 60).padStart(2, "0") : ""}`;
        morning = { label: t("Their morning"), when: new Date(m.at * 1000), note: t("09:00 for {who} ({zone})", { who: first, zone: utc }) };
      })
      .catch(() => {});
  });

  /** Asking "send anyway?" (a missing attachment, a greeting to someone else). */
  let warnings = $state<{ list: SendWarning[]; at: number | null; archive: boolean } | null>(null);

  /** A warning was dealt with: drop it, and the bar when none are left. */
  function settle(w: SendWarning) {
    if (!warnings) return;
    const list = warnings.list.filter((x) => x !== w);
    warnings = list.length ? { ...warnings, list } : null;
  }

  /** Replace a mistyped address in whichever field has it. */
  function useFix(w: Extract<SendWarning, { kind: "typo" }>) {
    const swap = (text: string) => text.replace(new RegExp(w.address.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"), "gi"), w.fix);
    toText = swap(toText);
    ccText = swap(ccText);
    bccText = swap(bccText);
    changed();
    settle(w);
  }

  /** Reply all → reply to the sender only. */
  function onlySender(w: SendWarning) {
    if (!context?.originalFrom.length) return;
    toText = addressList(context.originalFrom);
    ccText = "";
    changed();
    settle(w);
  }

  async function send(at: number | null = null, checked = false, archive = false) {
    later = false;
    warnings = null;
    sending = true;
    message = null;
    await save();
    if (status === "error") {
      sending = false;
      return;
    }
    if (!checked) {
      const list = checkBeforeSend(draft.html, draft.subject, draft.attachments.length, [...draft.to, ...draft.cc, ...draft.bcc]);
      liveHtml = draft.html;
      if (openAsks.length) list.push({ kind: "asks", asks: openAsks.map((a) => a.text) });
      const everyone = [...draft.to, ...draft.cc, ...draft.bcc];
      try {
        for (const [address, fix] of await checkAddresses(everyone.map((a) => a.email))) list.push({ kind: "typo", address, fix });
      } catch {
        // The check is a help, never a reason not to send.
      }
      const visible = draft.to.length + draft.cc.length;
      if (kind === "replyAll" && !draft.merge && visible >= BIG_REPLY_ALL) list.push({ kind: "big", count: visible });
      if (context) {
        const conversation = [...context.originalFrom, ...context.originalTo, ...context.to, ...context.cc];
        const out = outsiders(everyone, conversation, identities.map((i) => i.email));
        if (out.length) list.push({ kind: "external", addresses: out });
      }
      if (list.length) {
        warnings = { list, at, archive };
        sending = false;
        return;
      }
    }
    if (pgpBox && !(await pgpBox.beforeSend())) {
      sending = false;
      return;
    }
    try {
      if (draft.merge) {
        const m = await sendMerge(account, draft.id);
        if (m.stopped) {
          // Some went out; the draft keeps the people not reached yet.
          message = t("Sent to {sent} of {total}; {reason}", { sent: m.sent, total: m.total, reason: translateMessage(m.stopped) });
          sending = false;
          return;
        }
        onClose({ emailId: "", threadId: "", submissionId: "", sendAt: m.sendAt, merge: m });
        return;
      }
      onClose(await sendDraft(account, draft.id, at), archive && canArchive);
    } catch (e) {
      message = toCommandError(e).message;
      sending = false;
    }
  }

  /** Save and close (the close button on desktop). */
  export async function closeSaved() {
    await save();
    onClose(null);
  }

  // Phone layout: closing a message that has something in it asks whether to keep
  // it (the trash button is out of reach at the end of the action row there).
  let askClose = $state(false);
  /** Close, or first ask (phone). False: still open, the question shows. A second
   * back gesture while asking keeps the draft. */
  export function requestClose(): boolean {
    if (!compact.on || askClose) {
      askClose = false;
      void closeSaved();
      return true;
    }
    if (status === "idle") {
      // Never touched: nothing worth keeping.
      void discard();
      return true;
    }
    askClose = true;
    return false;
  }

  async function discard() {
    clearTimeout(saveTimer);
    await saving;
    status = "idle";
    await discardDraft(account, draft.id).catch(() => {});
    onClose(null);
  }

  async function attachFiles(files: File[]) {
    for (const file of files) {
      try {
        const data = new Uint8Array(await file.arrayBuffer());
        draft.attachments.push(await addAttachmentBytes(account, draft.id, file.name, data));
        changed();
      } catch (e) {
        message = toCommandError(e).message;
      }
    }
  }

  async function attach() {
    try {
      const added = await addAttachments(account, draft.id);
      if (added.length) {
        draft.attachments.push(...added);
        changed();
      }
    } catch (e) {
      message = toCommandError(e).message;
    }
  }

  async function detach(id: string) {
    await removeAttachment(account, draft.id, id).catch(() => {});
    draft.attachments = draft.attachments.filter((a) => a.id !== id);
    changed();
  }

  function onKeydown(e: KeyboardEvent) {
    if ((e.ctrlKey || e.metaKey) && e.key === "Enter" && !sending) {
      e.preventDefault();
      void send(null, false, e.shiftKey && canArchive && !draft.merge);
    }
    if ((e.ctrlKey || e.metaKey) && e.shiftKey && !e.altKey && e.key.toLowerCase() === "t") {
      e.preventDefault();
      void templatesMenu?.open();
    }
  }

  const statusText = $derived(
    {
      idle: "",
      dirty: t("Editing…"),
      saving: t("Saving…"),
      saved: online ? t("Saved") : t("Saved on this device (you're offline)"),
      error: t("Not saved"),
    }[status],
  );
</script>

<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
<section class="composer" aria-label={t("New message")} onkeydown={onKeydown}>
  {#if askClose}
    <div class="close-ask" role="alertdialog" aria-label={t("Keep this message as a draft?")}>
      <span>{t("Keep this message as a draft?")}</span>
      <div class="close-ask-buttons">
        <button onclick={() => requestClose()}>{t("Keep draft")}</button>
        <button class="danger" onclick={() => ((askClose = false), void discard())}>{t("Discard")}</button>
        <button class="secondary" onclick={() => (askClose = false)}>{t("Continue writing")}</button>
      </div>
    </div>
  {/if}
  <header class="head">
    <h2>{kind === "forward" ? t("Forward") : context || kind ? t("Reply") : t("New message")}</h2>
    <span class="status" role="status">{statusText}</span>
    {#if onPopOut}
      <button
        class="ghost"
        title={t("Open in new window")}
        aria-label={t("Open in new window")}
        disabled={sending}
        onclick={async () => {
          await save();
          if (status !== "error") onPopOut(account, draft.id);
        }}><Icon name="popOut" size={17} /></button
      >
    {/if}
    <button
      class="ghost"
      title={t("Close (saved as a draft)")}
      aria-label={t("Close")}
      onclick={() => requestClose()}><Icon name="close" size={18} /></button
    >
  </header>

  <div class="actions" role="toolbar" aria-label={t("Message actions")}>
    <div class="send-group">
      <button class="send" onclick={() => send()} disabled={sending} title={t("Send (Ctrl+Enter)")}>
        <Icon name="sent" size={16} />{sending ? t("Sending…") : t("Send")}
      </button>
      {#if canArchive && !draft.merge}
        <button
          class="send-more"
          disabled={sending}
          aria-label={t("Send and archive")}
          title={t("Send and archive (Ctrl+Shift+Enter)")}
          onclick={() => send(null, false, true)}><Icon name="archive" size={16} /></button
        >
      {/if}
      <button
        class="send-more"
        disabled={sending || !online}
        aria-label={t("Send later")}
        title={online ? t("Send later") : t("Send later needs a connection")}
        onclick={() => (later = true)}><Icon name="clock" size={16} /></button
      >
    </div>
    {#if compact.on}
      <!-- Phone: attaching next to Send (the formatting bar's own button is far to the right). -->
      <button class="ghost" title={t("Attach files")} aria-label={t("Attach files")} disabled={sending} onclick={attach}
        ><Icon name="paperclip" size={18} /></button
      >
    {/if}
    {#if toCount >= 2 || draft.merge}
      <label class="receipt" title={t("Each person in To gets a copy of their own, with their name filled in")}>
        <input type="checkbox" checked={!!draft.merge} disabled={sending} onchange={(e) => setMerge(e.currentTarget.checked)} />
        {t("Send individually")}
      </label>
    {/if}
    <label class="receipt" title={t("Ask the recipients to confirm when they've opened it (they may decline)")}>
      <input type="checkbox" checked={!!draft.requestReceipt} onchange={(e) => ((draft.requestReceipt = e.currentTarget.checked), changed())} />
      {t("Read receipt")}
    </label>
    <PgpToggles
      bind:this={pgpBox}
      {account}
      from={fromAddress}
      recipients={[toText, ccText, bccText]}
      bind:sign={draft.pgpSign}
      bind:smime={draft.smime}
      bind:encrypt={draft.pgpEncrypt}
      fresh={freshDraft}
      onChange={changed}
    />
    <FollowUpButton value={draft.followUpAt} disabled={sending} onChange={(at) => ((draft.followUpAt = at), changed())} />
    <TemplatesMenu
      bind:this={templatesMenu}
      {account}
      {online}
      subject={draft.subject}
      getHtml={() => rich?.getHtml() ?? ""}
      onInsert={(html) => void rich?.insertAtCaret(html)}
      onError={(m) => (message = m)}
    />
    {#if hasCalendar}
      <button class="ghost" title={t("Propose times")} aria-label={t("Propose times")} disabled={sending} onclick={() => (proposing = true)}
        ><Icon name="calendar" size={17} /></button
      >
    {/if}
    <button class="ghost" title={t("Insert a video call link")} aria-label={t("Insert a video call link")} disabled={sending} onclick={insertCall}
      ><Icon name="video" size={17} /></button
    >
    {#if hasFiles}
      <button class="ghost" title={t("Attach from Files")} onclick={() => (pickingFiles = true)}><Icon name="cloud" size={17} />{t("From Files")}</button>
    {/if}
    {#if message}<span class="error" role="alert">{message}</span>{/if}
    <span class="spacer"></span>
    {#if confirmDiscard}
      <button class="danger" onclick={discard}>{t("Discard draft?")}</button>
      <button class="secondary" onclick={() => (confirmDiscard = false)}>{t("Keep")}</button>
    {:else}
      <button class="ghost" title={t("Discard draft")} aria-label={t("Discard draft")} onclick={() => (confirmDiscard = true)}
        ><Icon name="trash" size={18} /></button
      >
    {/if}
  </div>

  {#if proposing}
    <ProposeTimes
      onInsert={(html, poll) => {
        void rich?.insertAtCaret(html);
        if (poll) {
          draft.poll = poll;
          changed();
        }
      }}
      onClose={() => (proposing = false)}
    />
  {/if}

  {#if collision}
    <div class="collision" role="alert">
      <Icon name="contacts" size={17} />
      <span>
        {t("{name} started replying to this {n} minutes ago. Check with them before you send.", {
          name: collision.who,
          n: Math.max(1, Math.round((Date.now() / 1000 - collision.at) / 60)),
        })}
      </span>
    </div>
  {/if}

  {#if warnings}
    <div class="send-check" role="alert">
      <Icon
        name={warnings.list.every((w) => w.kind === "asks")
          ? "reply"
          : warnings.list.some((w) => w.kind === "typo" || w.kind === "big" || w.kind === "external")
            ? "contacts"
            : "paperclip"}
        size={17}
      />
      <div>
        {#each warnings.list as w, i (i)}
          <p>
            {#if w.kind === "attachment"}
              {t("You mention an attachment, but nothing is attached.")}
            {:else if w.kind === "typo"}
              {t("“{address}” looks like a typo.", { address: w.address })}
              <button class="ghost small" onclick={() => useFix(w)}>{t("Use {address}", { address: w.fix })}</button>
            {:else if w.kind === "big"}
              {t("You're replying to all {n} people.", { n: w.count })}
              {#if context?.originalFrom[0]}
                <button class="ghost small" onclick={() => onlySender(w)}>{t("Reply to {name} only", { name: displayName(context.originalFrom[0]) })}</button>
              {/if}
            {:else if w.kind === "external"}
              {tn(
                "{address} is outside your organisation, and this conversation was internal so far.",
                "{n} people are outside your organisation, like {address}, and this conversation was internal so far.",
                w.addresses.length,
                { address: w.addresses[0] },
              )}
            {:else if w.kind === "asks"}
              {tn("You haven't answered: “{ask}”", "You haven't answered {n} things, like “{ask}”", w.asks.length, { ask: w.asks[0] })}
            {:else}
              {t("You greet {name}, but {name} isn't among the recipients.", { name: w.name })}
            {/if}
          </p>
        {/each}
      </div>
      <span class="spacer"></span>
      <button class="secondary small" onclick={() => (warnings = null)}>{t("Go back")}</button>
      <button class="small" onclick={() => warnings && void send(warnings.at, true, warnings.archive)}>{t("Send anyway")}</button>
    </div>
  {/if}

  <div class="fields">
    <label>
      <span>{t("From")}</span>
      <select bind:value={fromValue} onchange={senderChanged} disabled={sending}>
        {#each accounts.list as a (a.key)}
          {@const mine = choices.filter((c) => c.account === a.key)}
          {#if several && mine.length}
            <optgroup label={accountLabel(a)}>
              {#each mine as c (c.identity.id)}
                <option value="{a.key}|{c.identity.id}">{label(c.identity)}</option>
              {/each}
            </optgroup>
          {:else}
            {#each mine as c (c.identity.id)}
              <option value="{a.key}|{c.identity.id}">{label(c.identity)}</option>
            {/each}
          {/if}
        {/each}
      </select>
    </label>
    <label>
      <span>{t("To")}</span>
      <RecipientInput bind:this={toField} bind:value={toText} label={t("To")} onchange={changed} />
      {#if !showCcBcc && !draft.merge}
        <button class="ghost small" onclick={() => (showCcBcc = true)}>Cc / Bcc</button>
      {/if}
    </label>
    {#if draft.merge}
      <div class="merge-bar" role="note">
        <span>{tn("{n} personal copy: insert", "{n} personal copies: insert", toCount)}</span>
        {#each FIELDS as [f, label] (f)}
          <button class="ghost small" title={t(label)} onclick={() => insertField(f)}>{f}</button>
        {/each}
        <span class="merge-hint">{t("First names come from your contacts or the name in the address; when unknown, the placeholder stays empty.")}</span>
      </div>
    {/if}
    {#if showCcBcc && !draft.merge}
      <!-- svelte-ignore a11y_label_has_associated_control -->
      <label><span>{t("Cc")}</span><RecipientInput bind:value={ccText} label={t("Cc")} onchange={changed} /></label>
      <!-- svelte-ignore a11y_label_has_associated_control -->
      <label><span>{t("Bcc")}</span><RecipientInput bind:value={bccText} label={t("Bcc")} onchange={changed} /></label>
    {/if}
    <label>
      <span>{t("Subject")}</span>
      <input bind:value={draft.subject} oninput={changed} />
    </label>
    {#if !draft.merge}<SpaceHint text={`${toText}, ${ccText}`} {onOpenSpace} />{/if}
  </div>

  {#if draft.attachments.length}
    <ul class="attachments" aria-label={t("Attachments")}>
      {#each draft.attachments as a (a.id)}
        <li>
          <Icon name="paperclip" size={14} />
          {a.name} <span class="size">{fileSize(a.size)}</span>
          <button class="ghost x" aria-label={t("Remove {name}", { name: a.name })} onclick={() => detach(a.id)}><Icon name="close" size={13} /></button>
        </li>
      {/each}
    </ul>
  {/if}

  {#if asks.length}
    <ReplyCoach {asks} done={askDone} who={asker} onAnswerHere={answerHere} onToggle={(a) => (tickedAsks = { ...tickedAsks, [a.text]: !askDone(a) })} />
  {/if}

  <RichEditor
    bind:this={rich}
    compact={compact.on}
    onChange={changed}
    onFiles={attachFiles}
    onAttach={attach}
    onError={(m) => (message = m)}
    shortcuts={() => templateShortcuts}
  />


  {#if later}
    <WhenMenu title={t("Send later")} pickLabel={t("Schedule")} extra={morning} onPick={(at) => send(at)} onCancel={() => (later = false)} />
  {/if}
</section>

{#if pickingFiles}
  <FilePicker initialAccount={account} onPick={attachPicked} onCancel={() => (pickingFiles = false)} />
{/if}

<style>
  .composer {
    display: flex;
    flex-direction: column;
    height: 100%;
    min-height: 0;
    background: var(--surface);
    animation: fade-in 0.2s var(--ease);
  }
  .head {
    display: flex;
    align-items: center;
    gap: 0.75rem;
    padding: 0.7rem 0.8rem 0.4rem 1.25rem;
  }
  .head h2 {
    margin: 0;
    font-size: 1.05rem;
    flex: 1;
  }
  .fields {
    padding: 0 1.25rem 0.3rem;
    border-bottom: 1px solid var(--border);
  }
  .fields label {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    border-bottom: 1px solid var(--border);
  }
  .fields label:last-child {
    border-bottom: 0;
  }
  .fields label > span {
    flex: none;
    width: 5.5rem;
    color: var(--muted);
    font-size: 0.9em;
  }
  .fields input,
  .fields select {
    flex: 1;
    border: 0;
    border-radius: 0;
    background-color: transparent;
    padding: 0.55rem 0.2rem;
  }
  .fields input:focus,
  .fields select:focus {
    box-shadow: none;
  }
  .fields label:focus-within {
    border-bottom-color: var(--accent);
  }
  .collision {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    margin: 0 1rem 0.5rem;
    padding: 0.5rem 0.8rem;
    border: 1px solid color-mix(in srgb, #d97706 50%, var(--border));
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #d97706 12%, var(--surface));
    font-size: 0.9em;
  }
  .collision :global(svg) {
    flex: none;
    color: #d97706;
  }
  .send-check {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    margin: 0 0.8rem 0.4rem;
    padding: 0.5rem 0.7rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--accent) 12%, transparent);
  }
  .send-check p {
    margin: 0;
  }
  .send-check .spacer {
    flex: 1;
  }
  .attachments {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin: 0;
    padding: 0.6rem 1.25rem;
    list-style: none;
    border-bottom: 1px solid var(--border);
    font-size: 0.9em;
  }
  .attachments li {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    padding: 0.25rem 0.3rem 0.25rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background: var(--surface-2);
  }
  .x {
    padding: 0.15rem;
  }
  .size,
  .status {
    color: var(--muted);
    font-size: 0.85em;
  }
  .receipt {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    font-size: 0.88em;
    color: var(--muted);
    white-space: nowrap;
  }
  .send-group {
    display: flex;
  }
  .send-group .send {
    border-top-right-radius: 0;
    border-bottom-right-radius: 0;
  }
  .send-group .send-more:not(:last-child) {
    border-top-right-radius: 0;
    border-bottom-right-radius: 0;
  }
  .send-group .send-more {
    padding-inline: 0.55rem;
    border-left: 1px solid color-mix(in srgb, var(--accent-fg) 25%, transparent);
    border-top-left-radius: 0;
    border-bottom-left-radius: 0;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem;
    padding: 0.3rem 1.25rem 0.6rem;
  }
  .actions > button:first-child {
    padding: 0.55rem 1.3rem;
    border-radius: 999px;
  }
  .spacer {
    flex: 1;
  }
  button.small {
    padding: 0.2rem 0.5rem;
    font-size: 0.85em;
  }
  .merge-bar {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.3rem;
    padding: 0.35rem 0;
    color: var(--muted);
    font-size: 0.88em;
  }
  .merge-hint {
    flex-basis: 100%;
    font-size: 0.92em;
  }
  .merge-bar button {
    font-family: var(--mono, ui-monospace, monospace);
  }
  /* Phone layout: the action row scrolls sideways instead of wrapping. */
  :global(:root[data-compact]) .actions {
    flex-wrap: nowrap;
    overflow-x: auto;
    scrollbar-width: none;
  }
  :global(:root[data-compact]) .actions > :global(*) {
    flex: none;
  }
  .close-ask {
    display: grid;
    gap: 0.6rem;
    margin: 0.6rem 0.9rem 0;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface-2);
    font-weight: 600;
  }
  .close-ask-buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
</style>
