<script lang="ts" module>
  import type { Address as Recipient } from "./api";
  export type ReaderAction =
    | { kind: "compose"; compose: "reply" | "replyAll" | "forward"; emailId: string; intro?: string }
    | { kind: "editDraft"; emailId: string }
    | { kind: "resend"; emailId: string; threadId: string; to: Recipient[] }
    | { kind: "openEmail"; emailId: string; threadId: string; role: string }
    | { kind: "archive" }
    | { kind: "delete" }
    | { kind: "unread" }
    | { kind: "read" }
    | { kind: "flag"; flagged: boolean }
    | { kind: "move"; to: string }
    | { kind: "snooze"; until: number }
    | { kind: "cancelScheduled"; emailId: string }
    | { kind: "label"; keyword: string; value: boolean }
    | { kind: "spam"; spam: boolean }
    | { kind: "mute"; muted: boolean }
    | { kind: "assign"; to: string | null };
</script>

<script lang="ts">
  import { PINNED, REPLY_LATER, assigneeOf, isMuted, isPinned, isReplyLater, labelDef, labelName, replyingBy, shownLabels } from "./labels.svelte";
  import { spaceFor } from "./spacematch";
  import ThreadDigest from "./ThreadDigest.svelte";
  import ThreadMap from "./ThreadMap.svelte";
  import { modal } from "./dialog";
  import TeamBar from "./TeamBar.svelte";
  import ImageGallery from "./ImageGallery.svelte";
  import QuickLook, { canQuickLook } from "./QuickLook.svelte";
  import PollCard from "./PollCard.svelte";
  import SmartReply from "./SmartReply.svelte";
  import {
    addToContacts,
    getContact,
    saveContact,
    answerInvitation,
    readInvitation,
    answerReceipt,
    readReceipt,
    unsubscribe,
    searchMail,
    emailAction,
    type Receipt,
    scheduledSend,
    type CheckResult,
    type Invitation,
    type ParticipationStatus,
    FILES_CAPABILITY,
    saveAttachmentToFiles,
    allowRemoteContent,
    CONTACTS_CAPABILITY,
    saveAttachment,
    toCommandError,
    translateMessage,
    updateMasked,
    updateServerMasked,
    type Attachment,
    type EmailView,
    type MailDate,
    type Address,
    viewPdf,
    type Mailbox,
    brandDomain,
  } from "./api";
  import Avatar from "./Avatar.svelte";
  import PgpBadge from "./PgpBadge.svelte";
  import { isDecryptedPart } from "./pgp";
  import { addressList, displayName, fileSize, longDate, shortDate } from "./format";
  import { prefs, theme } from "./prefs.svelte";
  import JoinButton from "./JoinButton.svelte";
  import NoteBox from "./NoteBox.svelte";
  import { maskedEntry, remember, rememberServer, serverMaskedFor } from "./masked.svelte";
  import Icon from "./Icon.svelte";
  import BounceNotice from "./BounceNotice.svelte";
  import SmartCards from "./SmartCards.svelte";
  import SourceDialog from "./SourceDialog.svelte";
  import { markMatches } from "./findmarks";
  import type { EventHint } from "./api";
  import WhenMenu from "./WhenMenu.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { accounts } from "./accounts.svelte";
  import { lookUp, people } from "./people.svelte";
  import FolderPicker from "./FolderPicker.svelte";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import MoreMenu from "./MoreMenu.svelte";
  import { printMessages, saveEml } from "./transfer.svelte";
  import type { SenderRuleKind } from "./SenderRuleDialog.svelte";
  import { dateFormat, t, tn, lang } from "./i18n.svelte";
  import { compact, isAndroid } from "./compact.svelte";
  import { FIT_CSS, fitZoom } from "./fitwidth";
  import { openWithApp } from "./android.svelte";
  import { onDestroy } from "svelte";

  /** A translated sentence split around one placeholder (shown emphasized between the parts). */
  function around(text: string, placeholder: string): [string, string] {
    const i = text.indexOf(placeholder);
    return i < 0 ? [text, ""] : [text.slice(0, i), text.slice(i + placeholder.length)];
  }

  let {
    account,
    emails,
    mailboxes,
    mailbox,
    onRemoteAllowed,
    onAction,
    labels = [],
    onLabels,
    onEventFrom,
    onPerson,
    onPopOut,
    onSenderRule,
    onOpenSpace,
    onBack,
    onBodyLoad,
    backLabel,
    smartReplies = true,
  }: {
    /** The account the conversation belongs to. */
    account: string;
    emails: EmailView[];
    mailboxes: Mailbox[];
    mailbox: Mailbox | null;
    onRemoteAllowed: () => void;
    onAction: (a: ReaderAction) => void;
    /** Label keywords of the conversation (its list row). */
    labels?: string[];
    /** Open the label picker at a point. */
    onLabels?: (x: number, y: number) => void;
    /** A smart card's "Add to calendar" (absent without a calendar). */
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
    /** Open the person card of a sender. */
    onPerson?: (who: Address) => void;
    /** Show this conversation in a window of its own; no button when absent. */
    onPopOut?: () => void;
    /** "Always move / mark read / delete mail from {sender}" (no button when absent). */
    onSenderRule?: (kind: SenderRuleKind, sender: string) => void;
    /** The conversation's space chip opens the space; no chip when absent. */
    onOpenSpace?: (id: string) => void;
    /** Phone: back to the list, as the toolbar's first button. */
    onBack?: () => void;
    /** The open message's body has loaded (the swipe shows the next message then). */
    onBodyLoad?: () => void;
    backLabel?: string;
    /** Offer "Draft a reply" (smart reply drafts); off where replies open elsewhere. */
    smartReplies?: boolean;
  } = $props();
  /** Phone layout: no card around the message, reply buttons in a bar at the bottom,
      fewer toolbar buttons (the rest go to the "…" menu). */
  const phone = $derived(compact.on);
  /** Thread Map: shown on conversations of 3+ messages when switched on (remembered). */
  let mapOn = $state(localStorage.getItem("tern.threadMap") === "1");
  let mapBig = $state(false);
  function toggleMap() {
    mapOn = !mapOn;
    localStorage.setItem("tern.threadMap", mapOn ? "1" : "0");
  }
  const space = $derived(onOpenSpace ? spaceFor(emails.flatMap((e) => [...e.from, ...e.to])) : null);

  let flagged = $derived(emails.some((e) => e.flagged));
  let anyUnread = $derived(emails.some((e) => !e.seen));
  /** Someone else's mail shared with you: no Archive / Snooze, deleting is for good. */
  const shared = $derived(!!accounts.list.find((a) => a.key === account)?.sharedFrom);

  /** "Thu 3 Dec, 15:00" / "Tue 1 Dec" for a date found in the mail. */
  const dateChip = (d: MailDate) =>
    dateFormat(
      d.allDay ? { weekday: "short", day: "numeric", month: "short" } : { weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" },
    ).format(new Date(d.startUtc * 1000));

  // Masked addresses: switch one off from a message sent to it.
  let maskBusy = $state(false);
  let maskError = $state<string | null>(null);
  /** The Stalwart masked address a message was sent to, if any. */
  const serverMaskedOf = (m: { to: { email: string }[]; cc: { email: string }[] }) =>
    shared ? undefined : serverMaskedFor(account, [...m.to, ...m.cc].map((a) => a.email));

  async function switchOffServerMasked(id: string) {
    maskBusy = true;
    maskError = null;
    try {
      rememberServer(account, await updateServerMasked(account, id, { enabled: false }));
    } catch (e) {
      maskError = translateMessage(toCommandError(e).message);
    } finally {
      maskBusy = false;
    }
  }

  async function switchOffMasked(tag: string) {
    maskBusy = true;
    maskError = null;
    try {
      remember(account, await updateMasked(account, tag, { blocked: true }));
    } catch (e) {
      maskError = translateMessage(toCommandError(e).message);
    } finally {
      maskBusy = false;
    }
  }
  let inTrash = $derived(mailbox?.role === "trash" || shared);
  let inArchive = $derived(mailbox?.role === "archive");
  let inDrafts = $derived(mailbox?.role === "drafts");
  let inScheduled = $derived(mailbox?.role === "scheduled");
  let inSnoozed = $derived(mailbox?.role === "snoozed");
  let snoozing = $state(false);
  /** Open the snooze menu (shortcut b). */
  export function snooze() {
    if (!inScheduled && !inDrafts && !shared) snoozing = true;
  }
  const inboxId = $derived(mailboxes.find((m) => m.role === "inbox")?.id);

  // When a scheduled message goes out.
  let sendAt = $state<number | null>(null);
  $effect(() => {
    sendAt = null;
    const id = open?.id;
    if (!inScheduled || !id) return;
    scheduledSend(account, id)
      .then((when) => {
        if (open?.id === id) sendAt = when;
      })
      .catch(() => {});
  });
  let confirmDelete = $state(false);
  let moveTargets = $derived(flattenMailboxes(mailboxes).filter((n) => n.mailbox.id !== mailbox?.id));

  function onMove(event: Event) {
    const select = event.currentTarget as HTMLSelectElement;
    if (select.value) onAction({ kind: "move", to: select.value });
    select.value = "";
  }

  // Unsent replies (drafts) aren't part of the conversation: they show as a
  // "continue" note instead. In Drafts itself they are the point.
  const shown = $derived(inDrafts ? emails : emails.filter((e) => !e.isDraft && !e.teamNote));
  /** Internal team notes (shown as notes, not as messages). */
  const teamNotes = $derived(emails.filter((e) => e.teamNote));
  // Team inbox: in shared accounts, or wherever a conversation is assigned.
  const assignee = $derived(assigneeOf(labels));
  /** Own login addresses ("is replying" marks of mine aren't shown). */
  const ownLogins = $derived(accounts.list.filter((a) => !a.sharedFrom).map((a) => a.username.toLowerCase()));
  const myAddress = $derived.by(() => {
    const a = accounts.list.find((x) => x.key === account);
    const parent = a?.sharedFrom ? accounts.list.find((x) => x.key === a.sharedFrom) : a;
    return parent?.username ?? "";
  });
  const teamHere = $derived(!!accounts.list.find((x) => x.key === account)?.sharedFrom || !!assignee || teamNotes.length > 0);
  const drafts = $derived(inDrafts ? [] : emails.filter((e) => e.isDraft));

  // Open the oldest unread message, or else the newest one.
  function initialOpen(list: EmailView[]): string | null {
    return (list.find((e) => !e.seen) ?? list.at(-1))?.id ?? null;
  }
  // svelte-ignore state_referenced_locally
  let openId = $state<string | null>(initialOpen(inDrafts ? emails : emails.filter((e) => !e.isDraft)));
  let notice = $state<string | null>(null);
  /** Follow-up marks dismissed here (until the list catches up). */
  let followUpDone = $state<string[]>([]);
  async function dismissFollowUp(e: EmailView) {
    followUpDone = [...followUpDone, e.id];
    try {
      await emailAction(account, { type: "followUpDone", threadIds: [e.threadId], mailboxId: mailbox?.id ?? "" }, [e.id]);
    } catch (err) {
      followUpDone = followUpDone.filter((id) => id !== e.id);
      notice = toCommandError(err).message;
    }
  }

  // If the open message left the conversation (e.g. a discarded reply draft),
  // fall back to the default one instead of showing nothing.
  const open = $derived(shown.find((e) => e.id === openId) ?? shown.find((e) => e.id === initialOpen(shown)) ?? null);

  /** "Copy code" was used for the open message (then "Delete message" is offered). */
  let codeCopiedFor = $state<string | null>(null);
  const codeCopied = $derived(!!open && codeCopiedFor === open.id);
  async function copyCode(code: string) {
    try {
      await navigator.clipboard.writeText(code);
      codeCopiedFor = open?.id ?? null;
    } catch {
      // No clipboard access: the code is selectable (user-select: all).
    }
  }

  /** Reply tree: a message's parent is the last of its References in this conversation;
   *  `parent` only holds the indented (branching) links that get a connector. */
  const tree = $derived.by(() => {
    const byMessageId = new Map(shown.filter((e) => e.messageId).map((e) => [e.messageId!, e.id]));
    const parentOf = new Map<string, string>();
    const answers = new Map<string, number>();
    for (const e of shown) {
      const p = [...e.references].reverse().map((r) => byMessageId.get(r)).find((id) => id && id !== e.id);
      if (!p) continue;
      parentOf.set(e.id, p);
      answers.set(p, (answers.get(p) ?? 0) + 1);
    }
    // A plain back-and-forth (each reply right above the message it answers)
    // stays one straight column. A reply is indented (with a connector) when its message
    // has several answers or isn't directly below it.
    const depth = new Map<string, number>();
    const parent = new Map<string, string>();
    for (const [i, e] of shown.entries()) {
      const p = parentOf.get(e.id);
      const base = p ? (depth.get(p) ?? 0) : 0;
      const adjacent = p !== undefined && shown[i - 1]?.id === p;
      if (p && ((answers.get(p) ?? 0) > 1 || !adjacent)) {
        parent.set(e.id, p);
        depth.set(e.id, Math.min(base + 1, MAX_DEPTH));
      } else depth.set(e.id, base);
    }
    return { depth, parent };
  });
  const MAX_DEPTH = 4;
  /** Newest first. */
  const ordered = $derived([...shown].reverse());
  /** Per message: connector levels that pass by it (a reply above, its parent below). */
  const passing = $derived.by(() => {
    const index = new Map(ordered.map((e, i) => [e.id, i]));
    const out = new Map<string, number[]>();
    for (const [child, p] of tree.parent) {
      const [from, to] = [index.get(child), index.get(p)];
      if (from === undefined || to === undefined || to <= from) continue;
      const level = (tree.depth.get(child) ?? 1) - 1;
      for (let i = from + 1; i < to; i++) {
        const id = ordered[i].id;
        const list = out.get(id) ?? [];
        if (!list.includes(level)) list.push(level);
        out.set(id, list);
      }
    }
    return out;
  });
  /** A reply whose parent is further down: its connector runs on below it. */
  const hasParentBelow = (id: string) => tree.parent.has(id) && ordered.findIndex((e) => e.id === tree.parent.get(id)) > ordered.findIndex((e) => e.id === id);

  // "Add to contacts" for the sender of the open message.
  const sender = $derived(open?.from[0]);
  const senderKey = $derived(sender?.email.toLowerCase() ?? "");
  $effect(() => {
    if (senderKey) lookUp([senderKey]);
  });
  /** undefined: not known yet; null: not a contact. */
  const senderContact = $derived(senderKey ? people.byEmail[senderKey] : undefined);
  const contactAccount = $derived(
    accounts.list.find((a) => a.key === account && a.capabilities.includes(CONTACTS_CAPABILITY)) ??
      accounts.list.find((a) => a.capabilities.includes(CONTACTS_CAPABILITY)),
  );

  // "Save to Files": the attachment's blob is reused, so only within this account.
  const filesHere = $derived(accounts.list.find((x) => x.key === account)?.capabilities.includes(FILES_CAPABILITY) ?? false);
  let savingToFiles = $state<Attachment | null>(null);

  async function saveToFiles(parent: string | null) {
    const a = savingToFiles;
    savingToFiles = null;
    if (!a) return;
    notice = null;
    try {
      const used = await saveAttachmentToFiles(account, a.blobId, a.name, a.mimeType, parent);
      notice = t("Saved to Files as {name}.", { name: used });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  // An invitation (calendar attachment) in the open message.
  let invite = $state<Invitation | null>(null);
  let inviteBlob = $state<string | null>(null);
  let answering = $state(false);
  $effect(() => {
    const ics = open?.attachments.find(
      (a) => a.mimeType === "text/calendar" || a.mimeType === "application/ics" || a.name?.toLowerCase().endsWith(".ics"),
    );
    invite = null;
    inviteBlob = ics?.blobId ?? null;
    if (!ics) return;
    const blob = ics.blobId;
    // Needs the server to read it; offline it's just an attachment.
    readInvitation(account, blob)
      .then((i) => {
        if (inviteBlob === blob) invite = i;
      })
      .catch(() => {});
  });

  async function answer(status: ParticipationStatus) {
    if (!inviteBlob || !invite) return;
    answering = true;
    notice = null;
    try {
      await answerInvitation(account, inviteBlob, status);
      invite = { ...invite, myStatus: status };
      notice =
        status === "accepted"
          ? t("You're going. The organizer was told.")
          : status === "declined"
            ? t("You declined. The organizer was told.")
            : t("Answered maybe. The organizer was told.");
    } catch (e) {
      notice = toCommandError(e).message;
    } finally {
      answering = false;
    }
  }

  const inviteWhen = (i: Invitation) => {
    const s = new Date(i.startUtc * 1000);
    const e = new Date(i.endUtc * 1000);
    const day = dateFormat({ weekday: "long", day: "numeric", month: "long", year: "numeric" });
    const time = dateFormat({ hour: "numeric", minute: "2-digit" });
    return i.allDay ? t("{day} · all day", { day: day.format(s) }) : `${day.format(s)} · ${time.format(s)} – ${time.format(e)}`;
  };

  // Read receipts: asked for (answer per settings), or one that came back.
  let receiptAsked = $state<string | null>(null); // the open email it's for
  let receiptBusy = $state(false);
  let receipt = $state<Receipt | null>(null);
  $effect(() => {
    const e = open;
    receiptAsked = null;
    receipt = null;
    if (!e) return;
    if (e.isReceipt) {
      readReceipt(account, e.id)
        .then((r) => {
          if (open?.id === e.id) receipt = r;
        })
        .catch(() => {});
    }
    if (!e.receiptRequested) return;
    const policy = prefs.value.readReceipts;
    // Never answer automatically for junk: that would confirm the address to a spammer.
    if (policy === "never" || (policy === "always" && mailbox?.role !== "junk")) {
      void answerReceipt(account, e.id, policy === "always").catch(() => {});
    } else {
      receiptAsked = e.id;
    }
  });

  // --- unsubscribe (List-Unsubscribe): always asked first, done in Rust ---
  /** Per message: asking for confirmation, busy, done (the list was told / its page opened). */
  let unsub = $state<{ id: string; step: "confirm" | "busy" | "done" | "opened" | "cleaned" } | null>(null);
  const unsubStep = $derived(unsub && open && unsub.id === open.id ? unsub.step : null);

  async function doUnsubscribe() {
    if (!open?.unsubscribe) return;
    const id = open.id;
    unsub = { id, step: "busy" };
    try {
      const r = await unsubscribe(account, id);
      unsub = { id, step: r === "pageOpened" ? "opened" : "done" };
    } catch (e) {
      unsub = null;
      notice = toCommandError(e).message;
    }
  }

  /** After unsubscribing: the sender's other mail in the Inbox to Trash or Archive. */
  async function clearSender(kind: "delete" | "archive") {
    const sender = open?.from[0]?.email;
    if (!open || !sender || !inboxId) return;
    const id = open.id;
    unsub = { id, step: "busy" };
    try {
      const found = await searchMail(account, `from:${sender}`, inboxId, 0, 200);
      const threadIds = [...new Set(found.items.filter((e) => e.from[0]?.email.toLowerCase() === sender.toLowerCase()).map((e) => e.threadId))];
      if (threadIds.length) await emailAction(account, { type: kind, threadIds, mailboxId: inboxId });
      unsub = { id, step: "cleaned" };
      notice = tn("{n} conversation moved.", "{n} conversations moved.", threadIds.length);
    } catch (e) {
      unsub = { id, step: "done" };
      notice = toCommandError(e).message;
    }
  }

  async function answerAsked(send: boolean) {
    if (!open || !receiptAsked) return;
    receiptBusy = true;
    try {
      await answerReceipt(account, open.id, send);
      receiptAsked = null;
      if (send) notice = t("Read receipt sent.");
    } catch (e) {
      notice = toCommandError(e).message;
    } finally {
      receiptBusy = false;
    }
  }

  /** The message document at the chosen text size (it is its own page). */
  // Dark theme: messages without colours of their own (plain text, simple HTML)
  // are shown dark too; designed mail keeps its look on white. Per message,
  // the reader can switch (kept for this session).
  let lightOverride = $state<Record<string, boolean>>({});
  const canDarken = $derived(theme.dark && prefs.value.darkMessages && !!open && !open.ownColors);
  const darkBody = $derived(canDarken && !lightOverride[open?.id ?? ""]);
  // Aurora: a simple message's body is see-through, so it sits on the glass
  // instead of being a block of its own (not when shown on white on purpose).
  const glassBody = $derived(
    prefs.value.style === "aurora" && !!open && !open.ownColors && (theme.dark ? darkBody : !lightOverride[open.id]),
  );
  // Same colours as the dark theme's tokens (--surface, --fg, ...): the iframe can't read them.
  const DARK_BODY =
    "html{color-scheme:dark}body{background:#171a21;color:#e7e9ee}a{color:#a5b4fc}" +
    "blockquote{border-color:#3a404c!important;color:#b4bac5}hr{border-color:#3a404c}" +
    "::-webkit-scrollbar{width:10px;height:10px;background:transparent}" +
    "::-webkit-scrollbar-thumb{background:rgba(255,255,255,.18);border:3px solid transparent;border-radius:9px;background-clip:padding-box}";

  /** Phone: the frame's width (the reader spans the screen). */
  let screenWidth = $state(window.innerWidth);

  // Phone: pinching zooms the open message, from fitting the screen (1) up to 3×.
  // The frame can't see gestures (Android reports them, MailView passes them on).
  // While the fingers move, the frame is only stretched (a GPU transform: no
  // re-layout, so it keeps up with the fingers); on letting go, CSS zoom on the frame
  // itself lays the content out at that size (no reload: the place in the message
  // stays, and it scrolls sideways while zoomed). Both grow from the frame's top-left
  // corner, so letting go doesn't jump.
  const MAX_ZOOM = 3;
  /** The laid-out zoom (after the last pinch). */
  let pinchZoom = $state(1);
  let pinchWanted = 1;
  let pinchFrame = 0;
  let pinchOn = false;
  $effect(() => {
    void open?.id;
    pinchZoom = 1;
    pinchOn = false;
  });
  function inBody(x: number, y: number): boolean {
    const f = bodyFrame?.getBoundingClientRect();
    return !!f && x >= f.left && x <= f.right && y >= f.top && y <= f.bottom;
  }
  /** A pinch phase from Android: `scale` is relative to where the fingers started. */
  export function pinch(phase: "start" | "move" | "end", scale: number, x: number, y: number): boolean {
    const f = bodyFrame;
    if (!phone || !f) return false;
    if (phase === "start") {
      pinchOn = inBody(x, y);
      if (pinchOn) {
        f.style.transformOrigin = "0 0";
        f.style.willChange = "transform";
      }
      return pinchOn;
    }
    if (!pinchOn) return false;
    pinchWanted = Math.min(MAX_ZOOM, Math.max(1, pinchZoom * scale));
    if (phase === "move") {
      // At most one update per screen refresh.
      if (!pinchFrame)
        pinchFrame = requestAnimationFrame(() => {
          pinchFrame = 0;
          if (pinchOn) f.style.transform = `scale(${pinchWanted / pinchZoom})`;
        });
      return true;
    }
    // Let go: lay the content out at the new size, in the same frame as the stretch ends.
    pinchOn = false;
    cancelAnimationFrame(pinchFrame);
    pinchFrame = 0;
    const final = pinchWanted < 1.05 ? 1 : Math.round(pinchWanted * 100) / 100;
    f.style.zoom = final === 1 ? "" : String(final);
    f.style.transform = "";
    f.style.willChange = "";
    pinchZoom = final;
    return true;
  }
  /** Phone: may a sideways swipe at (x, y) change the message? Not on a zoomed-in
      body: there a sideways move pans the message. */
  export function swipeAllowedAt(x: number, y: number): boolean {
    return !(pinchZoom > 1 && inBody(x, y));
  }

  /** The message document at the chosen text size (it is its own page), dark if wanted.
      On the phone, mail laid out wider than the screen is zoomed out to fit. */
  function scaled(doc: string, dark = false, glass = false): string {
    const z = ((prefs.value.textScale || 100) / 100) * (phone ? fitZoom(doc, screenWidth) : 1);
    const style =
      (z === 1 ? "" : `html{zoom:${z}}`) +
      (phone ? FIT_CSS : "") +
      (dark ? DARK_BODY : "") +
      (glass ? "html,body{background:transparent!important}" : "");
    if (!style) return doc;
    const tag = `<style>${style}</style>`;
    return doc.includes("</head>") ? doc.replace("</head>", `${tag}</head>`) : tag + doc;
  }

  let showCheck = $state(false);
  $effect(() => {
    void open?.id;
    showCheck = false;
  });
  const CHECK_LABEL = {
    verified: "Sender verified (DMARC / DKIM)",
    failed: "Sender could not be verified: possibly forged",
    unverified: "Sender not verified",
  } as const;
  const RESULT_LABEL: Record<string, string> = {
    pass: "pass",
    fail: "failed",
    softfail: "soft fail",
    none: "none",
    neutral: "neutral",
    temperror: "temporary error",
    permerror: "error",
    policy: "policy",
  };

  // A private note on the conversation (own accounts only).
  let noteEditing = $state(false);
  const notesHere = $derived(!!accounts.list.find((a) => a.key === account && !a.sharedFrom));
  $effect(() => {
    void emails[0]?.threadId;
    noteEditing = false;
  });

  // Details from the sender's signature for their contact (this account only).
  const contactsHere = $derived(!!accounts.list.find((a) => a.key === account && !a.sharedFrom)?.capabilities.includes(CONTACTS_CAPABILITY));
  let signatureDone = $state<string[]>([]);
  let signatureBusy = $state(false);
  async function applySignature(mail: EmailView) {
    const offer = mail.signature;
    const who = mail.from[0];
    if (!offer || !who) return;
    signatureBusy = true;
    notice = null;
    try {
      const c = offer.contactId ? await getContact(account, offer.contactId) : await addToContacts(account, who.name, who.email);
      if (!c) return;
      await saveContact(account, {
        ...c,
        phones: [...c.phones, ...offer.phones],
        title: c.title || offer.title || "",
        organization: c.organization || offer.organization || "",
      });
      signatureDone = [...signatureDone, mail.id];
      delete people.byEmail[who.email.toLowerCase()];
      lookUp([who.email.toLowerCase()]);
      notice = offer.contactId
        ? t("Added to {name}'s contact.", { name: who.name ?? who.email })
        : t("{name} was added to your contacts.", { name: who.name ?? who.email });
    } catch (e) {
      notice = translateMessage(toCommandError(e).message);
    } finally {
      signatureBusy = false;
    }
  }

  async function addSender() {
    if (!sender || !contactAccount) return;
    notice = null;
    try {
      await addToContacts(contactAccount.key, sender.name, sender.email);
      delete people.byEmail[senderKey];
      lookUp([senderKey]);
      notice = t("{name} was added to your contacts.", { name: sender.name ?? sender.email });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  /** The message shown expanded (keyboard reply/forward act on it). */
  export function openEmailId(): string | null {
    return open?.id ?? null;
  }

  /** "to …, cc …" under the sender. */
  function recipientsLine(e: EmailView): string {
    const to = addressList(e.to);
    const cc = addressList(e.cc);
    if (e.to.length && e.cc.length) return t("to {to}, cc {cc}", { to, cc });
    if (e.to.length) return t("to {to}", { to });
    if (e.cc.length) return t("cc {cc}", { cc });
    return "";
  }

  async function allowRemote(e: EmailView, sender: string | null) {
    notice = null;
    try {
      await allowRemoteContent(account, e.id, sender);
      onRemoteAllowed();
    } catch (err) {
      notice = toCommandError(err).message;
    }
  }

  // Rules from a message: a menu next to the sender.
  let ruleMenu = $state<{ x: number; y: number; items: MenuItem[] } | null>(null);
  function openRuleMenu(e: MouseEvent, sender: string) {
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
    const go = (kind: SenderRuleKind) => () => onSenderRule?.(kind, sender);
    ruleMenu = {
      x: r.left,
      y: r.bottom + 4,
      items: [
        { label: t("Rule: always move to…"), title: t("Always move mail from {sender} to…", { sender }), icon: "move", onSelect: go("move") },
        { label: t("Rule: always mark as read"), title: t("Always mark mail from {sender} as read", { sender }), icon: "check", onSelect: go("markRead") },
        { label: t("Rule: always delete"), title: t("Always delete mail from {sender}", { sender }), icon: "trash", danger: true, onSelect: go("delete") },
      ],
    };
  }

  // The same choices in the toolbar's "…" menu.
  const ruleSender = $derived(onSenderRule && !shared && !inDrafts && !inScheduled ? (open?.from[0]?.email ?? null) : null);
  const ruleItems = $derived<MenuItem[]>(
    ruleSender
      ? [
          { label: t("Rule: always move to…"), title: t("Always move mail from {sender} to…", { sender: ruleSender }), icon: "filter", onSelect: () => onSenderRule?.("move", ruleSender) },
          { label: t("Rule: always mark as read"), title: t("Always mark mail from {sender} as read", { sender: ruleSender }), icon: "filter", onSelect: () => onSenderRule?.("markRead", ruleSender) },
          { label: t("Rule: always delete"), title: t("Always delete mail from {sender}", { sender: ruleSender }), icon: "filter", onSelect: () => onSenderRule?.("delete", ruleSender) },
        ]
      : [],
  );

  /** Programs, scripts and macro documents: saving them is confirmed first. */
  let riskySave = $state<Attachment | null>(null);
  const isRisky = (a: Attachment) => !!open?.riskyAttachments?.includes(a.blobId);

  async function save(a: Attachment) {
    if (isRisky(a) && riskySave?.blobId !== a.blobId) {
      riskySave = a;
      return;
    }
    riskySave = null;
    notice = null;
    try {
      const path = await saveAttachment(account, a.blobId, a.name);
      if (path) notice = t("Saved to {path}", { path });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  // Android: tapping an attachment opens it in another app ("Open with…"); saving
  // is the button beside it. Risky ones (programs, macros) are only ever saved.
  async function openWith(a: Attachment) {
    if (isRisky(a)) return save(a);
    notice = t("Opening {name}…", { name: a.name ?? t("attachment") });
    try {
      const ok = await openWithApp(account, a.blobId, a.name, a.mimeType);
      notice = ok ? null : t("Couldn't open {name}.", { name: a.name ?? t("attachment") });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }
  function onOpenFailed() {
    notice = t("No app on this phone opens this kind of file. Save it instead.");
  }
  if (isAndroid) {
    addEventListener("tern-open-failed", onOpenFailed);
    onDestroy(() => removeEventListener("tern-open-failed", onOpenFailed));
  }

  // --- More actions (MoreMenu in the toolbar): print, save as .eml ---------------
  let readerEl = $state<HTMLElement>();

  async function print(only: EmailView | null) {
    const list = only ? [only] : shown;
    if (!list.length) return;
    notice = null;
    try {
      await printMessages({
        account,
        threadId: list[0].threadId,
        emailIds: list.map((e) => e.id),
        labels: { from: t("From"), to: t("To"), cc: t("Cc"), date: t("Date") },
        dates: Object.fromEntries(list.map((e) => [e.id, longDate(e.sentAt ?? e.receivedAt)])),
      });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  /** "Show original" of this message. */
  let sourceOf = $state<EmailView | null>(null);

  async function saveAsEml(e: EmailView) {
    notice = null;
    try {
      const name = await saveEml(account, e.id);
      if (name) notice = t("Saved to {path}", { path: name });
    } catch (err) {
      notice = toCommandError(err).message;
    }
  }

  /** The attachment open in the quick look (index into the open message's). */
  let quickLook = $state<number | null>(null);
  const isPdf = (a: Attachment) => a.mimeType.toLowerCase() === "application/pdf" || !!a.name?.toLowerCase().endsWith(".pdf");
  async function openPdf(a: Attachment) {
    try {
      await viewPdf(account, a.blobId, a.name, a.size, theme.dark, lang.value, open ? { emailId: open.id, threadId: open.threadId } : undefined);
    } catch (err) {
      notice = toCommandError(err).message;
    }
  }

  const moreItems = $derived<MenuItem[]>([
    ...(phone && onLabels && !inDrafts && !inScheduled
      ? [
          isReplyLater(labels)
            ? { label: t("Remove from Reply later"), icon: "clock", onSelect: () => onAction({ kind: "label", keyword: REPLY_LATER, value: false }) }
            : { label: t("Reply later"), icon: "clock", onSelect: () => onAction({ kind: "label", keyword: REPLY_LATER, value: true }) },
        ]
      : []),
    ...(phone && notesHere && emails[0] ? [{ label: t("Note"), icon: "note", onSelect: () => (noteEditing = true) }] : []),
    ...(phone && shown.length >= 3 ? [{ label: t("Thread map"), icon: "branches", onSelect: toggleMap }] : []),
    // Android's webview can't print.
    ...(open && !isAndroid ? [{ label: t("Print…"), icon: "print", onSelect: () => void print(open) }] : []),
    ...(shown.length > 1 && !isAndroid
      ? [{ label: t("Print conversation…") + " (Ctrl+Shift+P)", icon: "print", onSelect: () => void print(null) }]
      : []),
    ...(open ? [{ label: t("Save as .eml…"), icon: "download", onSelect: () => void saveAsEml(open) }] : []),
    ...(open ? [{ label: t("Show original"), icon: "file", onSelect: () => (sourceOf = open) }] : []),
    ...(shared || inDrafts || inScheduled || mailbox?.role === "sent"
      ? []
      : mailbox?.role === "junk"
        ? [{ label: t("Not spam"), icon: "inbox", onSelect: () => onAction({ kind: "spam", spam: false }) }]
        : [{ label: t("Report spam"), icon: "spam", onSelect: () => onAction({ kind: "spam", spam: true }) }]),
    ...(onLabels && !inDrafts && !inScheduled
      ? [
          isPinned(labels)
            ? { label: t("Unpin"), icon: "pushpin", onSelect: () => onAction({ kind: "label", keyword: PINNED, value: false }) }
            : { label: t("Pin to the top"), icon: "pushpin", onSelect: () => onAction({ kind: "label", keyword: PINNED, value: true }) },
        ]
      : []),
    ...(onLabels && !inDrafts && !inScheduled && !["sent", "trash", "junk"].includes(mailbox?.role ?? "")
      ? [
          isMuted(labels)
            ? { label: t("Unmute conversation"), icon: "bell", onSelect: () => onAction({ kind: "mute", muted: false }) }
            : { label: t("Mute conversation"), icon: "bell", onSelect: () => onAction({ kind: "mute", muted: true }) },
        ]
      : []),
  ]);

  /** Ctrl+Shift+P prints the conversation (Ctrl+P is the command palette). */
  // --- Find in the message (Ctrl+F; findmarks.ts) -------------------------------------
  let finding = $state(false);
  let findQuery = $state("");
  /** The query the document was marked with (typing settles first). */
  let findTerm = $state("");
  let findAt = $state(0);
  let findInput = $state<HTMLInputElement>();
  let bodyFrame = $state<HTMLIFrameElement>();
  let findTimer: ReturnType<typeof setTimeout> | undefined;
  const found = $derived(finding && open && findTerm ? markMatches(open.bodyDocument, findTerm) : null);
  $effect(() => {
    void open?.id;
    finding = false;
    findQuery = "";
    findTerm = "";
  });

  function openFind() {
    finding = true;
    void Promise.resolve().then(() => findInput?.select());
  }
  function closeFind() {
    finding = false;
    findTerm = "";
  }
  function typed() {
    clearTimeout(findTimer);
    findTimer = setTimeout(() => {
      findTerm = findQuery;
      findAt = 0;
    }, 180);
  }
  /** Point the (script-free) frame at hit `i`: it scrolls there, `:target` marks it. */
  function jump(i: number) {
    if (!found?.count || !bodyFrame?.contentWindow) return;
    findAt = ((i % found.count) + found.count) % found.count;
    try {
      bodyFrame.contentWindow.location.href = `about:srcdoc#tern-find-${findAt}`;
    } catch {
      // The marks still show where the hits are.
    }
  }
  function findKey(e: KeyboardEvent) {
    if (e.key === "Enter") {
      e.preventDefault();
      if (findTerm !== findQuery) {
        clearTimeout(findTimer);
        findTerm = findQuery;
        findAt = 0;
      } else jump(findAt + (e.shiftKey ? -1 : 1));
    } else if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closeFind();
    }
  }

  function onPrintKey(e: KeyboardEvent) {
    if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === "f" && open) {
      const typingElsewhere = e.target instanceof HTMLElement && (e.target.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(e.target.tagName)) && e.target !== findInput;
      if (!readerEl || readerEl.offsetParent === null || typingElsewhere || document.querySelector('[aria-modal="true"]')) return;
      e.preventDefault();
      openFind();
      return;
    }
    if (!(e.ctrlKey || e.metaKey) || !e.shiftKey || e.altKey || e.key.toLowerCase() !== "p") return;
    if (!readerEl || readerEl.offsetParent === null || document.querySelector('[aria-modal="true"]')) return;
    e.preventDefault();
    void print(shown.length > 1 ? null : open);
  }
</script>

<svelte:window onkeydown={onPrintKey} bind:innerWidth={screenWidth} />

{#if sourceOf}
  {@const src = sourceOf}
  <SourceDialog account={account} emailId={src.id} subject={src.subject} onSave={() => void saveAsEml(src)} onClose={() => (sourceOf = null)} />
{/if}

{#snippet collapsed(e: EmailView)}
  <button class="collapsed" onclick={() => (openId = e.id)}>
    <Avatar address={e.from[0]} size={28} brand={brandDomain(e.senderCheck)} />
    <span class="who" class:unread={!e.seen}>{e.from.map(displayName).join(", ")}</span>
    <span class="snippet">{e.preview}</span>
    <time>{shortDate(e.receivedAt)}</time>
  </button>
{/snippet}

{#if snoozing}
  <WhenMenu
    title={t("Snooze until")}
    pickLabel={t("Snooze")}
    onPick={(until) => {
      snoozing = false;
      onAction({ kind: "snooze", until });
    }}
    onCancel={() => (snoozing = false)}
  />
{/if}

<article class="reader" bind:this={readerEl}>
  <div class="toolbar" role="toolbar" aria-label={t("Conversation actions")}>
    {#if onBack}
      <button class="ghost back" title={backLabel} aria-label={backLabel ?? t("Back to the list")} onclick={onBack}><Icon name="left" /></button>
    {/if}
    {#if inDrafts && open}
      <button class="small" onclick={() => onAction({ kind: "editDraft", emailId: open!.id })}>
        <Icon name="drafts" size={16} />{t("Edit draft")}
      </button>
    {/if}
    {#if !inScheduled && !inDrafts && !shared}
      <button class="ghost" title={t("Snooze (b)")} aria-label={t("Snooze")} onclick={() => (snoozing = true)}>
        <Icon name="snooze" />
      </button>
    {/if}
    {#if inSnoozed && inboxId}
      <button class="small secondary" onclick={() => onAction({ kind: "move", to: inboxId! })}>
        <Icon name="inbox" size={16} />{t("Back to Inbox")}
      </button>
    {/if}
    {#if inScheduled}
      <!-- Moving it wouldn't stop it from going out: "Cancel sending" does. -->
    {:else}
    {#if !inArchive && !shared}
      <button class="ghost" title={t("Archive (e)")} aria-label={t("Archive")} onclick={() => onAction({ kind: "archive" })}>
        <Icon name="archive" />
      </button>
    {/if}
    {#if inTrash}
      {#if confirmDelete}
        <button class="danger small" onclick={() => onAction({ kind: "delete" })}>{t("Delete forever?")}</button>
        <button class="secondary small" onclick={() => (confirmDelete = false)}>{t("Cancel")}</button>
      {:else}
        <button class="ghost" title={t("Delete forever")} aria-label={t("Delete forever")} onclick={() => (confirmDelete = true)}>
          <Icon name="trash" />
        </button>
      {/if}
    {:else}
      <button class="ghost" title={t("Delete (#)")} aria-label={t("Delete")} onclick={() => onAction({ kind: "delete" })}>
        <Icon name="trash" />
      </button>
    {/if}
    <label class="move ghost-like" title={t("Move to folder")}>
      <Icon name="move" />
      <select aria-label={t("Move to folder")} onchange={onMove}>
        <option value="">{t("Move to…")}</option>
        {#each moveTargets as { mailbox: m, depth } (m.id)}
          <option value={m.id}>{"\u00a0\u00a0".repeat(depth)}{mailboxName(m)}</option>
        {/each}
      </select>
    </label>
    {/if}
    <span class="sep"></span>
    {#if anyUnread}
      <button class="ghost" title={t("Mark read")} aria-label={t("Mark read")} onclick={() => onAction({ kind: "read" })}>
        <Icon name="check" />
      </button>
    {:else}
      <button class="ghost" title={t("Mark unread (u)")} aria-label={t("Mark unread")} onclick={() => onAction({ kind: "unread" })}>
        <Icon name="mail" />
      </button>
    {/if}
    <button
      class="ghost"
      class:flagged
      title={flagged ? t("Unflag (s)") : t("Flag (s)")}
      aria-label={flagged ? t("Unflag") : t("Flag")}
      aria-pressed={flagged}
      onclick={() => onAction({ kind: "flag", flagged: !flagged })}><Icon name="star" filled={flagged} /></button
    >
    {#if onLabels && !inDrafts && !inScheduled}
      {@const later = isReplyLater(labels)}
      {#if !phone}
      <button
        class="ghost"
        class:flagged={later}
        aria-pressed={later}
        title={later ? t("Remove from Reply later (h)") : t("Reply later (h)")}
        aria-label={t("Reply later")}
        onclick={() => onAction({ kind: "label", keyword: REPLY_LATER, value: !later })}><Icon name="clock" /></button
      >
      {/if}
      <button
        class="ghost"
        title={t("Labels (l)")}
        aria-label={t("Labels")}
        onclick={(ev) => {
          const r = (ev.currentTarget as HTMLElement).getBoundingClientRect();
          onLabels(r.left, r.bottom + 4);
        }}><Icon name="tag" /></button
      >
    {/if}
    {#if notesHere && emails[0] && !phone}
      <button class="ghost" title={t("Note")} aria-label={t("Note")} onclick={() => (noteEditing = true)}><Icon name="note" /></button>
    {/if}
    {#if shown.length >= 3 && !phone}
      <button class="ghost" class:on={mapOn} title={t("Thread map")} aria-label={t("Thread map")} aria-pressed={mapOn} onclick={toggleMap}><Icon name="branches" /></button>
    {/if}
    {#if onPopOut}
      <button class="ghost" title={t("Open in new window (Shift+Enter)")} aria-label={t("Open in new window")} onclick={onPopOut}>
        <Icon name="popOut" />
      </button>
    {/if}
    <MoreMenu items={[...moreItems, ...ruleItems]} />
  </div>

  <div class="scroll">
    <h2>{(shown[0] ?? emails[0])?.subject || t("(no subject)")}</h2>
    {#if emails[0] && teamHere && mailbox}
      <TeamBar
        {account}
        threadId={emails[0].threadId}
        mailboxId={mailbox.id}
        {assignee}
        me={myAddress}
        onAssign={(to) => onAction({ kind: "assign", to })}
      />
    {/if}
    {#if replyingBy(labels, ownLogins)}
      {@const r = replyingBy(labels, ownLogins)!}
      <div class="replying-line" role="status">
        <Icon name="compose" size={15} />
        {t("{name} started replying {n} minutes ago.", { name: r.who, n: Math.max(1, Math.round((Date.now() / 1000 - r.at) / 60)) })}
      </div>
    {/if}
    {#each teamNotes as n (n.id)}
      <div class="team-note" role="note">
        <Icon name="note" size={15} />
        <span class="tn-text"><strong>{t("Team note by {name}", { name: displayName(n.from[0] ?? { name: null, email: "" }) })}</strong> {n.preview}</span>
        <small>{shortDate(n.sentAt ?? n.receivedAt)}</small>
      </div>
    {/each}
    {#if emails[0] && notesHere}
      <NoteBox account={account} threadId={emails[0].threadId} subject={emails[0].subject} emailId={emails[0].id} bind:editing={noteEditing} />
    {/if}
    {#if isMuted(labels)}
      <p class="muted-line">
        <Icon name="bell" size={14} />{t("Muted: new replies skip your inbox.")}
        <button class="link" onclick={() => onAction({ kind: "mute", muted: false })}>{t("Unmute")}</button>
      </p>
    {/if}
    {#if shownLabels(labels).length || space}
      <div class="labels">
        {#if space && onOpenSpace}
          {@const sp = space}
          <button class="space-chip" style:--lc={sp.color || "var(--accent)"} title={t("Open the space")} onclick={() => onOpenSpace(sp.id)}>
            <Icon name="compass" size={12} />{sp.name}
          </button>
        {/if}
        {#each shownLabels(labels) as k (k)}
          {@const d = labelDef(k)}
          <span class="label-chip" style:--lc={d.color}>{labelName(d)}</span>
        {/each}
      </div>
    {/if}

    {#if emails.some((e) => e.poll) && emails[0]}
      <PollCard {account} threadId={emails[0].threadId} version={emails.length} {onEventFrom} />
    {/if}
    {#if shown.length >= 6 && emails[0]}
      <ThreadDigest {account} threadId={emails[0].threadId} emails={shown} onJump={(id) => (openId = id)} {onEventFrom} />
    {/if}
    {#if mapOn && shown.length >= 3}
      <ThreadMap {account} emails={shown} openId={open?.id ?? null} onOpen={(id) => (openId = id)} onExpand={() => (mapBig = true)} onClose={toggleMap} />
    {/if}
    {#if mapBig}
      <div class="map-backdrop" role="presentation" onclick={(e) => e.target === e.currentTarget && (mapBig = false)}>
        <div class="map-dialog" role="dialog" aria-modal="true" aria-label={t("Thread map")} use:modal={{ onClose: () => (mapBig = false) }}>
          <ThreadMap big {account} emails={shown} openId={open?.id ?? null} onOpen={(id) => ((openId = id), (mapBig = false))} onClose={() => (mapBig = false)} />
        </div>
      </div>
    {/if}

    {#each drafts as d (d.id)}
      <div class="draft-note" role="status">
        <Icon name="drafts" size={16} />
        <span>{t("You have an unsent reply in this conversation.")}</span>
        <button class="small secondary" onclick={() => onAction({ kind: "editDraft", emailId: d.id })}>{t("Continue writing")}</button>
      </div>
    {/each}

    <div class="thread">
    {#each ordered as e (e.id)}
      {@const d = tree.depth.get(e.id) ?? 0}
      <div class="item" class:open-item={e.id === open?.id} style:--depth={d}>
        {#each passing.get(e.id) ?? [] as level (level)}<span class="guide" style:--level={level} aria-hidden="true"></span>{/each}
        {#if d > 0 && hasParentBelow(e.id)}<span class="elbow" aria-hidden="true"></span>{/if}
    {#if e.id !== open?.id}
      {@render collapsed(e)}
    {:else if open}
      <section class="message" aria-label={t("Message from {name}", { name: open.from.map(displayName).join(", ") })}>
        <header>
          {#if onPerson && open.from[0]}
            {@const sender = open.from[0]}
            <button class="person-ava" aria-label={t("About {name}", { name: displayName(sender) })} onclick={() => onPerson(sender)}><Avatar address={sender} size={40} brand={brandDomain(open.senderCheck)} /></button>
          {:else}
            <Avatar address={open.from[0]} size={40} brand={brandDomain(open.senderCheck)} />
          {/if}
          <div class="meta">
            <div class="from">
              {#if onPerson && open.from[0]}
                {@const sender = open.from[0]}
                <button class="person-name" title={t("About {name}", { name: displayName(sender) })} onclick={() => onPerson(sender)}>{displayName(sender)}</button>
              {:else}
                <strong>{open.from[0] ? displayName(open.from[0]) : t("(no sender)")}</strong>
              {/if}
              {#if open.from[0]?.name}<span class="addr" title={open.from[0].email}>{open.from[0].email}</span>{/if}
              {#if open.senderCheck}
                {@const c = open.senderCheck}
                <button
                  class="ghost check {c.verdict}"
                  aria-expanded={showCheck}
                  aria-label={t(CHECK_LABEL[c.verdict])}
                  title={t(CHECK_LABEL[c.verdict])}
                  onclick={() => (showCheck = !showCheck)}
                >
                  <Icon name={c.verdict === "verified" ? "shieldCheck" : c.verdict === "failed" ? "shieldAlert" : "shield"} size={15} />
                  {#if c.verdict === "verified"}<span>{t("Verified")}</span>{/if}
                </button>
              {/if}
              {#if senderContact === null && contactAccount}
                <button class="ghost add-contact" title={t("Add to contacts")} aria-label={t("Add {name} to contacts", { name: open.from[0]?.name ?? open.from[0]?.email ?? "" })} onclick={addSender}>
                  <Icon name="userPlus" size={15} />
                </button>
              {:else if senderContact}
                <span class="in-contacts" title={t("In your contacts as {name}", { name: senderContact.name })}><Icon name="contacts" size={14} /></span>
              {/if}
              {#if onSenderRule && open.from[0]?.email && !shared && !inDrafts && !inScheduled}
                {@const sender = open.from[0].email}
                <button
                  class="ghost add-contact"
                  title={t("Rules for mail from {sender}", { sender })}
                  aria-label={t("Rules for mail from {sender}", { sender })}
                  aria-haspopup="menu"
                  onclick={(e) => openRuleMenu(e, sender)}
                >
                  <Icon name="filter" size={15} />
                </button>
              {/if}
            </div>
            <div class="recipients">
              {recipientsLine(open)}
            </div>
          </div>
          <time title={longDate(open.sentAt ?? open.receivedAt)}>{phone ? shortDate(open.sentAt ?? open.receivedAt) : longDate(open.sentAt ?? open.receivedAt)}</time>
          {#if phone && canDarken}
            <button
              class="ghost body-theme"
              aria-pressed={!darkBody}
              title={darkBody ? t("Show this message on a light background") : t("Show this message in dark colours")}
              aria-label={darkBody ? t("Show this message on a light background") : t("Show this message in dark colours")}
              onclick={() => (lightOverride[open!.id] = darkBody)}><Icon name={darkBody ? "sun" : "moon"} size={16} /></button
            >
          {/if}
        </header>
        {#if !phone}
        <div class="reply-bar">
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "reply", emailId: open!.id })} title={t("Reply (r)")}>
            <Icon name="reply" size={16} />{t("Reply")}
          </button>
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "replyAll", emailId: open!.id })} title={t("Reply all (a)")}>
            <Icon name="replyAll" size={16} />{t("Reply all")}
          </button>
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "forward", emailId: open!.id })} title={t("Forward (f)")}>
            <Icon name="forward" size={16} />{t("Forward")}
          </button>
          {#if canDarken}
            <button
              class="ghost body-theme"
              aria-pressed={!darkBody}
              title={darkBody ? t("Show this message on a light background") : t("Show this message in dark colours")}
              aria-label={darkBody ? t("Show this message on a light background") : t("Show this message in dark colours")}
              onclick={() => (lightOverride[open!.id] = darkBody)}><Icon name={darkBody ? "sun" : "moon"} size={16} /></button
            >
          {/if}
        </div>
        {/if}

        <!-- 1. Warnings -->
        {#if open.senderCheck?.verdict === "failed" && !showCheck}
        {@const [b1, b2] = around(t("Be careful: this message says it's from {domain}, but that domain didn't confirm it. It may be forged; don't trust its links or requests."), "{domain}")}
          <div class="banner danger" role="alert">
            <Icon name="shieldAlert" size={18} />
            <span>{b1}<strong>{open.senderCheck.fromDomain ?? t("this sender")}</strong>{b2}
              {#if open.linkWarnings}<br />{t("It also has links that don't go where they say (marked in the message).")}{/if}</span>
            <button class="ghost small" onclick={() => (showCheck = true)}>{t("Details")}</button>
          </div>
        {:else if open.linkWarnings}
          <div class="banner warning" role="alert">
            <Icon name="shieldAlert" size={18} />
            <span>
              <strong>{t("This message has links that don't go where they say.")}</strong>
              {t("They're marked with the site they really open. Don't enter passwords or payment details there.")}
            </span>
          </div>
        {/if}
        {#if open.pgp}<PgpBadge {account} view={open.pgp} onChanged={onRemoteAllowed} />{/if}
        {#if showCheck && open.senderCheck}
          {@const c = open.senderCheck}
          <div class="checks" role="region" aria-label={t("Sender checks")}>
            <p>
              {#if c.verdict === "verified"}
                {@const [p1, p2] = around(t("{domain} confirmed that it sent this message."), "{domain}")}
                {p1}<strong>{c.fromDomain}</strong>{p2}
              {:else if c.verdict === "failed"}
                {@const [p1, p2] = around(t("{domain} did not confirm this message: it may be forged."), "{domain}")}
                {p1}<strong>{c.fromDomain}</strong>{p2}
              {:else}
                {@const [p1, p2] = around(t("Nothing confirms that {domain} sent this message. Many legitimate senders look like this, but be careful with requests for money or passwords."), "{domain}")}
                {p1}<strong>{c.fromDomain ?? t("the sender")}</strong>{p2}
              {/if}
            </p>
            <dl>
              {#each [["DMARC", c.dmarc, "the domain's policy for its From address"], ["DKIM", c.dkim, "a cryptographic signature"], ["SPF", c.spf, "the sending server is allowed"]] as [name, r, what] (name)}
                {@const res = r as CheckResult | null}
                <dt>{name}</dt>
                <dd class={res?.result === "pass" ? "ok" : res && ["fail", "softfail", "permerror"].includes(res.result) ? "bad" : ""}>
                  {res ? (RESULT_LABEL[res.result] ? t(RESULT_LABEL[res.result]) : res.result) : t("not checked")}{res?.domain ? ` · ${res.domain}` : ""}
                  <small>{t(what as string)}</small>
                </dd>
              {/each}
            </dl>
            {#if open.spam}
              {@const sp = open.spam}
              <p class="spam-line">
                <strong>{t("Spam filter")}</strong>
                {sp.spam ? t("Marked as spam") : t("Not spam")}{sp.score ? ` · ${t("score {score}", { score: sp.score })}` : ""}
              </p>
              {#if sp.rules.length}
                <ul class="spam-rules">
                  {#each sp.rules as [rule, points] (rule)}
                    <li><code>{rule}</code><span>{points}</span></li>
                  {/each}
                </ul>
              {/if}
            {/if}
            <small class="muted-small">{t("As checked by your mail server on arrival.")}</small>
          </div>
        {/if}
        <!-- 2. Things to decide or act on -->
        {#if inScheduled}
          <div class="banner" role="status">
            <Icon name="clock" size={18} />
            <span>
              {#if sendAt}{t("Will be sent {when}.", { when: dateFormat({ dateStyle: "full", timeStyle: "short" }).format(new Date(sendAt * 1000)) })}
              {:else}{t("Scheduled to be sent.")}{/if}
            </span>
            <button class="small secondary" onclick={() => onAction({ kind: "cancelScheduled", emailId: open!.id })}>{t("Cancel sending")}</button>
          </div>
        {/if}
        {#if invite}
          <div class="invite" role="region" aria-label={t("Invitation")}>
            <Icon name="calendar" size={22} />
            <div class="inv-text">
              <strong>{invite.method === "cancel" ? t("Cancelled: {title}", { title: invite.title || t("(no title)") }) : invite.title || t("(no title)")}</strong>
              <span>{inviteWhen(invite)}{invite.location ? ` · ${invite.location}` : ""}</span>
              {#if invite.meeting && invite.method !== "cancel"}<span class="inv-call"><JoinButton meeting={invite.meeting} small /></span>{/if}
              {#if invite.method === "reply"}<span class="muted-small">{t("An answer to your invitation (your calendar is updated).")}</span>
              {:else if invite.method === "cancel"}<span class="muted-small">{t("The organizer cancelled this event.")}</span>
              {:else if invite.organizer}<span class="muted-small">{t("From {name}", { name: invite.organizer })}</span>{/if}
            </div>
            {#if invite.invited && invite.method === "request"}
              <div class="inv-actions" role="group" aria-label={t("Going?")}>
                {#each [["accepted", "Yes"], ["tentative", "Maybe"], ["declined", "No"]] as [s, l] (s)}
                  <button
                    class="small"
                    class:secondary={invite.myStatus !== s}
                    aria-pressed={invite.myStatus === s}
                    disabled={answering}
                    onclick={() => answer(s as ParticipationStatus)}>{t(l)}</button
                  >
                {/each}
              </div>
            {/if}
          </div>
        {/if}
        {#if open.bounce}
          {@const b = open.bounce}
          <BounceNotice
            bounce={b}
            onOpenOriginal={b.originalEmailId && b.originalThreadId ? () => onAction({ kind: "openEmail", emailId: b.originalEmailId!, threadId: b.originalThreadId!, role: "sent" }) : undefined}
            onResend={b.originalEmailId && b.originalThreadId && !shared ? (to) => onAction({ kind: "resend", emailId: b.originalEmailId!, threadId: b.originalThreadId!, to }) : undefined}
          />
        {/if}
        {#if receipt}
          <div class="invite" role="status">
            <Icon name="check" size={22} />
            <div class="inv-text">
              <strong>{receipt.kind === "displayed" ? t("{name} opened your message", { name: receipt.reader }) : `${receipt.reader}: ${receipt.kind}`}</strong>
              {#if receipt.subject}<span class="muted-small">{receipt.subject.replace(/^Read:\s*/i, "")}</span>{/if}
            </div>
          </div>
        {/if}
        {#if open.code}
          <div class="otp" role="region" aria-label={t("One-time code")}>
            <Icon name="key" size={18} />
            <span class="otp-label">{t("Code")}</span>
            <code>{open.code}</code>
            <button class="small" onclick={() => void copyCode(open!.code!)}>
              <Icon name={codeCopied ? "check" : "file"} size={14} />{codeCopied ? t("Copied") : t("Copy code")}
            </button>
            {#if codeCopied && !shared}
              <button class="small secondary" onclick={() => onAction({ kind: "delete" })}>{t("Delete message")}</button>
            {/if}
          </div>
        {/if}
        {#if receiptAsked === open.id && open.receiptRequested}
          <div class="banner" role="status">
            <Icon name="check" size={18} />
            <span>{t("{name} asked to be told when you've read this.", { name: displayName(open.from[0] ?? open.receiptRequested) })}</span>
            <button class="small" disabled={receiptBusy} onclick={() => answerAsked(true)}>{t("Send receipt")}</button>
            <button class="small secondary" disabled={receiptBusy} onclick={() => answerAsked(false)}>{t("Don't send")}</button>
          </div>
        {/if}
        {#if open.followUp && !followUpDone.includes(open.id)}
          <div class="banner" role="status">
            <Icon name="bell" size={18} />
            <span>{t("No reply yet — sent {date}.", { date: longDate(open.sentAt ?? open.receivedAt) })}</span>
            <button class="small secondary" onclick={() => dismissFollowUp(open!)}>{t("Done")}</button>
          </div>
        {/if}
        {#if open.unsubscribe && !inDrafts && !inScheduled && unsubStep}
          {@const page = open.unsubscribe.kind === "openPage"}
          <div class="banner" role="status">
            <Icon name="mail" size={18} />
            {#if unsubStep === "confirm"}
              <span>{page ? t("Open this list's unsubscribe page in your browser?") : t("Unsubscribe from this mailing list?")}</span>
              <button class="small" onclick={doUnsubscribe}>{page ? t("Open unsubscribe page") : t("Unsubscribe")}</button>
              <button class="small secondary" onclick={() => (unsub = null)}>{t("Cancel")}</button>
            {:else if unsubStep === "busy"}
              <span>{t("One moment…")}</span>
            {:else if unsubStep === "opened"}
              <span>{t("Finish unsubscribing on the page in your browser.")}</span>
            {:else if unsubStep === "done" || unsubStep === "cleaned"}
              <span>{t("Unsubscribed.")}</span>
              {#if unsubStep === "done" && inboxId && !shared}
                <button class="small secondary" onclick={() => clearSender("archive")}>{t("Archive their mail")}</button>
                <button class="small secondary" onclick={() => clearSender("delete")}>{t("Move their mail to Trash")}</button>
              {/if}
            {/if}
          </div>
        {/if}
        {#if open.remoteBlocked > 0 && !open.remoteAllowed}
          {@const sender = open.from[0]?.email ?? null}
          <div class="banner" role="status">
            <span>
              {tn(
                "{n} remote image was blocked to protect your privacy.",
                "{n} remote images were blocked to protect your privacy.",
                open.remoteBlocked,
              )}
            </span>
            <button class="secondary small" onclick={() => allowRemote(open!, null)}>{t("Load images")}</button>
            {#if sender}
              <button class="secondary small" onclick={() => allowRemote(open!, sender)}>
                {t("Always from {sender}", { sender })}
              </button>
            {/if}
          </div>
        {/if}
        <!-- 3. About the content -->
        {#if open.cards?.length}
          <SmartCards cards={open.cards} subject={open.subject} sender={open.from[0]?.email ?? ""} onEvent={onEventFrom} />
        {/if}
        {#if open.dates?.length && onEventFrom && !inDrafts && !open.unsubscribe}
          {@const mail = open}
          <div class="mail-dates" role="group" aria-label={t("Dates in this message")}>
            <Icon name="calendar" size={15} />
            {#each mail.dates as d (d.startUtc + d.phrase)}
              <button
                class="date-chip"
                title={t("Add “{phrase}” to your calendar", { phrase: d.phrase })}
                onclick={() =>
                  onEventFrom!(mail.subject, `Email: "${mail.subject.replace(/"/g, "'")}" from ${mail.from[0]?.email ?? ""}`, {
                    start: new Date(d.startUtc * 1000),
                    end: new Date(d.endUtc * 1000),
                    allDay: d.allDay,
                  })}
              >
                {dateChip(d)}<Icon name="plus" size={13} />
              </button>
            {/each}
          </div>
        {/if}
        <!-- 4. Quiet information, one line each -->
        <!-- Never offered on suspicious mail (failed sender check, misleading links, spam):
             Tern shouldn't suggest answering a phishing message. -->
        {#if smartReplies && !inDrafts && !inScheduled && !open.isDraft && !open.teamNote && !open.unsubscribe && !open.code && !open.bounce && !open.isReceipt && open.senderCheck?.verdict !== "failed" && !open.linkWarnings && !open.spam?.spam}
          {@const mail = open}
          <SmartReply {account} email={mail} onWrite={(html) => onAction({ kind: "compose", compose: "reply", emailId: mail.id, intro: html })} />
        {/if}
        {#if open.unsubscribe && !inDrafts && !inScheduled && !unsubStep}
          <div class="quiet-line" role="status">
            <Icon name="mail" size={15} />
            <span>{t("From a mailing list.")}</span>
            <button class="ghost small" onclick={() => (unsub = { id: open!.id, step: "confirm" })}>
              {open.unsubscribe.kind === "openPage" ? t("Open unsubscribe page") : t("Unsubscribe")}
            </button>
          </div>
        {/if}
        {#if open.trackers?.length}
          <p class="quiet-line trackers" title={open.trackers.join(", ")}>
            <Icon name="shieldCheck" size={14} />
            {tn("Blocked a tracker from {names}: the sender can't see that you opened this.", "Blocked {n} trackers from {names}: the sender can't see that you opened this.", open.trackers.length, { names: open.trackers.slice(0, 3).join(", ") + (open.trackers.length > 3 ? "…" : "") })}
          </p>
        {/if}
        {#if open.maskedTag}
          {@const tag = open.maskedTag}
          {@const m = maskedEntry(account, tag)}
          <div class="quiet-line" role="status">
            <Icon name="shield" size={15} />
            <span>
              {m?.note ? t("Sent to your masked address for {what}", { what: m.note }) : t("Sent to your masked address +{tag}", { tag })}
              {#if m?.blocked}· {t("switched off")}{/if}
            </span>
            {#if !m?.blocked && !shared}
              <button class="ghost small" disabled={maskBusy} onclick={() => void switchOffMasked(tag)}>{t("Switch it off")}</button>
            {/if}
            {#if maskError}<span class="error">{maskError}</span>{/if}
          </div>
        {:else if serverMaskedOf(open)}
          {@const m = serverMaskedOf(open)!}
          <div class="quiet-line" role="status">
            <Icon name="shield" size={15} />
            <span>
              {m.description ? t("Sent to your masked address for {what}", { what: m.description }) : t("Sent to your masked address {address}", { address: m.email })}
              {#if !m.enabled}· {t("switched off")}{/if}
            </span>
            {#if m.enabled}
              <button class="ghost small" disabled={maskBusy} onclick={() => void switchOffServerMasked(m.id)}>{t("Switch it off")}</button>
            {/if}
            {#if maskError}<span class="error">{maskError}</span>{/if}
          </div>
        {/if}
        {#if open.signature && contactsHere && !open.unsubscribe && !signatureDone.includes(open.id)}
          {@const mail = open}
          {@const sig = open.signature}
          <div class="quiet-line" role="status">
            <Icon name="contacts" size={15} />
            <span>{t("In the signature: {details}", { details: [...sig.phones.map((p) => p.value), sig.title, sig.organization].filter(Boolean).join(" · ") })}</span>
            <button class="ghost small" disabled={signatureBusy} onclick={() => void applySignature(mail)}
              >{sig.contactId ? t("Add to contact") : t("Save as contact")}</button
            >
            <button class="ghost tiny" aria-label={t("Dismiss")} title={t("Dismiss")} onclick={() => (signatureDone = [...signatureDone, mail.id])}
              ><Icon name="close" size={12} /></button
            >
          </div>
        {/if}
        {#if open.truncated}
          <p class="banner" role="status">{t("This message is very large and was shortened.")}</p>
        {/if}

        {#if finding}
          <div class="find" role="search">
            <Icon name="search" size={15} />
            <input bind:this={findInput} bind:value={findQuery} oninput={typed} onkeydown={findKey} placeholder={t("Find in message")} aria-label={t("Find in message")} />
            <span class="find-count" aria-live="polite">
              {#if findTerm && found}{found.count ? t("{at} of {n}", { at: findAt + 1, n: found.count }) : t("No matches")}{/if}
            </span>
            <button class="ghost tiny" aria-label={t("Previous match")} title={t("Previous match") + " (Shift+Enter)"} disabled={!found?.count} onclick={() => jump(findAt - 1)}><Icon name="chevron" size={14} /></button>
            <button class="ghost tiny down" aria-label={t("Next match")} title={t("Next match") + " (Enter)"} disabled={!found?.count} onclick={() => jump(findAt + 1)}><Icon name="chevron" size={14} /></button>
            <button class="ghost tiny" aria-label={t("Close")} onclick={closeFind}><Icon name="close" size={14} /></button>
          </div>
        {/if}
        <!-- No allow-scripts and no allow-same-origin: mail can't run code or reach the app.
             allow-popups only lets link clicks reach Rust, which opens them in the browser. -->
        <iframe
          title={t("Message body")}
          sandbox="allow-popups"
          referrerpolicy="no-referrer"
          class:dark={darkBody}
          class:glass={glassBody}
          srcdoc={scaled(found?.html ?? open.bodyDocument, darkBody, glassBody)}
          bind:this={bodyFrame}
          onload={() => {
            if (found?.count) jump(findAt);
            onBodyLoad?.();
          }}
        ></iframe>

        {#if open.attachments.some((a) => a.mimeType.toLowerCase().startsWith("image/") && !isRisky(a))}
          <ImageGallery {account} images={open.attachments.filter((a) => a.mimeType.toLowerCase().startsWith("image/") && !isRisky(a))} onSave={(a) => save(a)} />
        {/if}
        {#if quickLook !== null && open.attachments[quickLook]}
          <QuickLook
            {account}
            items={open.attachments}
            start={quickLook}
            {isRisky}
            {isPdf}
            onSave={(a) => save(a)}
            onPdf={(a) => {
              quickLook = null;
              void openPdf(a);
            }}
            onClose={() => (quickLook = null)}
          />
        {/if}
        {#if open.attachments.length}
          <ul class="attachments" aria-label={t("Attachments")}>
            {#each open.attachments as a (a.blobId)}
              <li>
                <button
                  class="secondary"
                  class:risky={isRisky(a)}
                  onclick={() => (isAndroid ? void openWith(a) : save(a))}
                  onkeydown={(e) => {
                    // Space = quick look (Enter still saves), like the Finder.
                    if (e.key !== " " || isAndroid) return;
                    e.preventDefault();
                    if (isPdf(a) && !isRisky(a)) void openPdf(a);
                    else quickLook = open!.attachments.indexOf(a);
                  }}
                  title={isAndroid && !isRisky(a) ? t("Open {name}", { name: a.name ?? t("attachment") }) : t("Save {name}…", { name: a.name ?? t("attachment") })}
                >
                  <Icon name={isRisky(a) ? "shieldAlert" : "paperclip"} size={15} />
                  {a.name ?? t("attachment")} <span class="size">{fileSize(a.size)}</span>
                  {#if isRisky(a)}<span class="risk-chip">{t("Can run programs")}</span>{/if}
                </button>
                {#if isAndroid && !isRisky(a)}
                  <button class="ghost to-files" title={t("Save to this phone")} aria-label={t("Save {name}…", { name: a.name ?? t("attachment") })} onclick={() => save(a)}>
                    <Icon name="download" size={16} />
                  </button>
                {/if}
                {#if !isAndroid && !isRisky(a) && !isPdf(a) && canQuickLook(a)}
                  <button class="ghost to-files" title={t("Quick look (Space)")} aria-label={t("View {name}", { name: a.name ?? t("attachment") })} onclick={() => (quickLook = open!.attachments.indexOf(a))}>
                    <Icon name="eye" size={16} />
                  </button>
                {/if}
                {#if isPdf(a)}
                  <button class="ghost to-files" title={t("View in Tern")} aria-label={t("View {name}", { name: a.name ?? t("attachment") })} onclick={() => void openPdf(a)}>
                    <Icon name="eye" size={16} />
                  </button>
                {/if}
                {#if filesHere && !isDecryptedPart(a.blobId)}
                  <button class="ghost to-files" title={t("Save to Files")} aria-label={t("Save {name} to Files", { name: a.name ?? t("attachment") })} onclick={() => (savingToFiles = a)}>
                    <Icon name="cloud" size={16} />
                  </button>
                {/if}
              </li>
            {/each}
          </ul>
        {/if}
        {#if riskySave}
          {@const name = riskySave.name ?? t("attachment")}
          <div class="banner danger" role="alert">
            <Icon name="shieldAlert" size={18} />
            <span
              >{isAndroid
                ? t("{name} can run programs. Only save it if you were expecting it from this sender.", { name })
                : t("{name} can run programs on your computer. Only save it if you were expecting it from this sender.", { name })}</span
            >
            <button class="small danger" onclick={() => riskySave && save(riskySave)}>{t("Save anyway")}</button>
            <button class="small secondary" onclick={() => (riskySave = null)}>{t("Cancel")}</button>
          </div>
        {/if}
        {#if notice}<p class="notice" role="status">{notice}</p>{/if}


      </section>
    {/if}
      </div>
    {/each}
    </div>
  </div>
  {#if phone && open}
    <!-- Phone: the answers sit at the bottom, where the thumb is. -->
    <div class="phone-replies" role="group" aria-label={t("Reply")}>
      <button class="ghost" onclick={() => onAction({ kind: "compose", compose: "reply", emailId: open!.id })}>
        <Icon name="reply" size={17} /><span>{t("Reply")}</span>
      </button>
      <button class="ghost" onclick={() => onAction({ kind: "compose", compose: "replyAll", emailId: open!.id })}>
        <Icon name="replyAll" size={17} /><span>{t("Reply all")}</span>
      </button>
      <button class="ghost" onclick={() => onAction({ kind: "compose", compose: "forward", emailId: open!.id })}>
        <Icon name="forward" size={17} /><span>{t("Forward")}</span>
      </button>
    </div>
  {/if}
</article>

{#if ruleMenu}
  <ContextMenu x={ruleMenu.x} y={ruleMenu.y} items={ruleMenu.items} label={t("Rules")} onClose={() => (ruleMenu = null)} />
{/if}

{#if savingToFiles}
  <FolderPicker
    {account}
    title={t("Save {name} to Files", { name: savingToFiles.name ?? t("attachment") })}
    action={t("Save here")}
    onPick={saveToFiles}
    onCancel={() => (savingToFiles = null)}
  />
{/if}

<style>
  .reader {
    display: flex;
    flex-direction: column;
    height: 100%;
    min-height: 0;
    animation: fade-in 0.18s var(--ease);
  }
  .toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.15rem;
    padding: 0.55rem 1rem;
    border-bottom: 1px solid var(--border);
  }
  .sep {
    width: 1px;
    height: 1.3rem;
    margin: 0 0.35rem;
    background: var(--border);
  }
  .flagged {
    color: #f59e0b;
  }
  .move {
    position: relative;
    display: inline-flex;
    align-items: center;
    padding: 0.4rem 0.55rem;
    border-radius: var(--radius-sm);
    color: var(--muted);
    cursor: pointer;
  }
  .move:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .move select {
    position: absolute;
    inset: 0;
    opacity: 0;
    cursor: pointer;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-x: hidden;
    overflow-y: auto;
    padding: 0 1.5rem 1.5rem;
    display: flex;
    flex-direction: column;
  }
  h2 {
    margin: 1.2rem 0 1rem;
    font-size: 1.4rem;
    letter-spacing: -0.01em;
    line-height: 1.25;
    overflow-wrap: anywhere;
  }
  /* Newest first. A reply is indented one step further than the message it
     answers and hooks into a line that runs down to it (the reply tree). */
  .thread {
    --step: 1.6rem;
    --gap: 0.45rem;
    --line: color-mix(in srgb, var(--accent) 45%, var(--border));
    display: flex;
    flex-direction: column;
    gap: var(--gap);
    flex: 1 0 auto;
  }
  .item {
    position: relative;
    display: flex;
    flex-direction: column;
    min-width: 0;
    padding-left: calc(var(--depth) * var(--step));
  }
  /* The connector of a reply further up, passing by on its way to its parent. */
  .guide {
    position: absolute;
    top: calc(-1 * var(--gap));
    bottom: calc(-1 * var(--gap));
    left: calc(var(--level) * var(--step) + 0.7rem);
    border-left: 2px solid var(--line);
  }
  /* This reply's own hook: from its sender row down towards its parent. */
  .elbow {
    position: absolute;
    top: 1.35rem;
    bottom: calc(-1 * var(--gap));
    left: calc((var(--depth) - 1) * var(--step) + 0.7rem);
    width: calc(var(--step) - 0.7rem);
    border-top: 2px solid var(--line);
    border-left: 2px solid var(--line);
    border-top-left-radius: 0.7rem;
  }
  .item.open-item .elbow {
    top: 2.3rem;
  }
  /* The open message fills the visible height: its body scrolls inside. */
  .scroll {
    container-type: size;
  }
  .item.open-item {
    flex: 1 0 auto;
  }
  .item.open-item .message {
    min-height: max(24rem, calc(100cqh - 5rem));
  }
  .draft-note {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    margin-bottom: 0.6rem;
    padding: 0.5rem 0.9rem;
    border: 1px dashed var(--border);
    border-radius: var(--radius);
    color: var(--muted);
  }
  .draft-note span {
    flex: 1;
  }
  .collapsed {
    position: relative;
    display: flex;
    align-items: center;
    gap: 0.7rem;
    width: 100%;
    min-width: 0;
    padding: 0.55rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .collapsed:hover {
    background: var(--surface-2);
  }
  .who {
    flex-shrink: 0;
    max-width: 30%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-weight: 500;
  }
  .who.unread {
    font-weight: 700;
  }
  .snippet {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
  }
  time,
  .size {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.82em;
  }
  .message {
    display: flex;
    flex-direction: column;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow);
    overflow: hidden;
    flex: 1 0 auto;
    min-height: 24rem;
  }
  header {
    display: flex;
    align-items: flex-start;
    gap: 0.75rem;
    padding: 1rem 1.1rem 0.8rem;
  }
  .meta {
    flex: 1;
    min-width: 0;
  }
  .from {
    overflow-wrap: anywhere;
  }
  .add-contact {
    padding: 0.1rem 0.3rem;
    margin-left: 0.2rem;
    vertical-align: middle;
  }
  .in-contacts {
    display: inline-flex;
    margin-left: 0.35rem;
    color: var(--faint);
    vertical-align: middle;
  }
  .addr {
    min-width: 0;
    margin-left: 0.35rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.88em;
  }
  .recipients {
    color: var(--muted);
    font-size: 0.85em;
    overflow-wrap: anywhere;
  }
  header time {
    max-width: 40%;
    text-align: right;
  }
  .check {
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
    padding: 0.1rem 0.35rem;
    font-size: 0.78em;
    font-weight: 600;
    color: var(--faint);
  }
  .check.verified {
    color: var(--ok);
  }
  .check.failed {
    color: var(--danger);
  }
  .replying-line {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0 1.1rem 0.6rem;
    padding: 0.4rem 0.8rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #d97706 12%, var(--surface));
    font-size: 0.87em;
  }
  .replying-line :global(svg) {
    color: #d97706;
  }
  .banner.danger {
    border: 1px solid color-mix(in srgb, var(--danger) 45%, var(--border));
    background: color-mix(in srgb, var(--danger) 10%, var(--surface));
    color: var(--fg);
  }
  .banner.danger :global(svg) {
    flex-shrink: 0;
    color: var(--danger);
  }
  /* Suspicious links: amber, the text keeps the normal colour (contrast). */
  .banner.warning {
    --amber: #d97706;
    border: 1px solid color-mix(in srgb, var(--amber) 50%, var(--border));
    background: color-mix(in srgb, var(--amber) 12%, var(--surface));
    color: var(--fg);
  }
  .banner.warning :global(svg) {
    flex-shrink: 0;
    color: var(--amber);
  }
  .attachments button.risky {
    border-color: color-mix(in srgb, var(--danger) 55%, var(--border));
  }
  .attachments button.risky :global(svg) {
    color: var(--danger);
  }
  .risk-chip {
    margin-left: 0.2rem;
    padding: 0 0.45rem;
    border-radius: 999px;
    background-color: var(--danger);
    /* Light text on the light theme's red, dark text on the dark theme's (AA both ways). */
    color: var(--surface);
    font-size: 0.75em;
    font-weight: 600;
    line-height: 1.6;
  }
  .checks {
    margin: 0 1.1rem 0.8rem;
    padding: 0.7rem 0.9rem;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border);
    background: var(--surface-2);
    font-size: 0.9em;
  }
  .checks p {
    margin: 0 0 0.5rem;
  }
  .checks dl {
    display: grid;
    grid-template-columns: auto 1fr;
    gap: 0.25rem 0.9rem;
    margin: 0 0 0.4rem;
  }
  .checks dt {
    font-weight: 600;
  }
  .checks dd {
    margin: 0;
  }
  .checks dd small {
    margin-left: 0.4rem;
    color: var(--muted);
  }
  .checks dd.ok {
    color: var(--ok);
  }
  .checks dd.bad {
    color: var(--danger);
  }
  .invite {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.8rem;
    margin: 0 1.1rem 0.8rem;
    padding: 0.7rem 0.9rem;
    border-radius: var(--radius-sm);
    border: 1px solid color-mix(in srgb, var(--accent) 35%, var(--border));
    background: color-mix(in srgb, var(--accent) 8%, var(--surface));
    color: var(--accent);
  }
  .inv-text {
    display: grid;
    flex: 1;
    min-width: 12rem;
    color: var(--fg);
  }
  .inv-text span {
    font-size: 0.88em;
  }
  .muted-small {
    color: var(--muted);
  }
  .inv-actions {
    display: flex;
    gap: 0.35rem;
  }
  .banner {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    margin: 0 1.1rem 0.8rem;
    padding: 0.5rem 0.8rem;
    border-radius: var(--radius-sm);
    background: var(--accent-soft);
    font-size: 0.87em;
  }
  /* The text keeps a readable width; on a narrow reader the buttons go below it. */
  .banner span {
    flex: 1 1 14rem;
  }
  button.small {
    max-width: 100%;
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  iframe {
    display: block;
    width: 100%;
    flex: 1;
    min-height: 14rem;
    border: 0;
    border-top: 1px solid var(--border);
    background: #fff;
  }
  iframe.dark {
    background: var(--surface);
  }
  iframe.glass {
    background: transparent;
  }
  .attachments {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin: 0;
    padding: 0.8rem 1.1rem;
    list-style: none;
    border-top: 1px solid var(--border);
  }
  .attachments li {
    display: flex;
    align-items: center;
    gap: 0.1rem;
  }
  .to-files {
    padding: 0.35rem 0.45rem;
  }
  .attachments button {
    font-weight: normal;
    padding: 0.35rem 0.7rem;
  }
  .notice {
    margin: 0;
    padding: 0 1.1rem 0.6rem;
    font-size: 0.85em;
    color: var(--muted);
  }
  .reply-bar {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    padding: 0 1.1rem 0.8rem;
  }
  .body-theme {
    margin-left: auto;
  }
  .pill {
    border-radius: 999px;
    padding: 0.4rem 0.95rem;
  }
  /* Phone: the message is the page, not a card on it; the reply buttons are a
     bar at the bottom. */
  :global(:root[data-compact]) .toolbar {
    flex-wrap: nowrap;
    gap: 0;
    padding: 0.3rem 0.4rem;
  }
  :global(:root[data-compact]) .toolbar .sep {
    margin: 0 0.15rem;
  }
  :global(:root[data-compact]) .toolbar > :global(:last-child) {
    margin-left: auto;
  }
  :global(:root[data-compact]) .scroll {
    padding: 0 1rem; /* the mail body runs down to the reply bar */
  }
  :global(:root[data-compact]) h2 {
    margin: 0.9rem 0 0.4rem;
    font-size: 1.25rem;
  }
  :global(:root[data-compact]) .message {
    margin: 0 -1rem;
    border: 0;
    border-radius: 0;
    background: transparent;
    box-shadow: none;
  }
  :global(:root[data-compact]) header {
    flex-wrap: nowrap;
    align-items: center;
    padding: 0.5rem 1rem 0.6rem;
  }
  :global(:root[data-compact]) header time {
    order: 0;
    flex-basis: auto;
    align-self: flex-start;
    margin-top: 0.15rem;
    white-space: nowrap;
    text-align: right;
  }
  :global(:root[data-compact]) header .body-theme {
    align-self: flex-start;
    margin: -0.25rem -0.4rem 0 0;
  }
  /* One slim row (icon beside the label): the message keeps the screen. */
  .phone-replies {
    flex: none;
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    border-top: 1px solid var(--border);
    padding: 0.1rem 0.4rem;
  }
  .phone-replies button {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 0.35rem;
    min-width: 0;
    padding: 0.4rem 0.2rem;
    font-size: 0.82rem;
    font-weight: 500;
  }
  .phone-replies span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  /* Narrow reader (e.g. next to the side panel): tighter tree, simpler rows. */
  @container (max-width: 30rem) {
    .thread {
      --step: 1rem;
    }
    .guide,
    .elbow {
      margin-left: -0.35rem;
    }
    .elbow {
      width: calc(var(--step) - 0.35rem);
    }
    .snippet {
      display: none;
    }
    .who {
      flex: 1;
      max-width: none;
    }
    header {
      flex-wrap: wrap;
    }
    header time {
      order: 3;
      flex-basis: 100%;
      max-width: none;
      text-align: left;
    }
    .addr {
      display: none;
    }
  }
  .muted-line {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin: 0 1.1rem 0.5rem;
    color: var(--muted);
    font-size: 0.85em;
  }
  .muted-line .link {
    background: none;
    border: 0;
    padding: 0;
    color: var(--accent);
    cursor: pointer;
    font: inherit;
    text-decoration: underline;
  }
  .labels {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
    margin: -0.4rem 0 0.8rem;
  }
  .toolbar .on {
    color: var(--accent);
    background: color-mix(in srgb, var(--accent) 14%, transparent);
  }
  .map-backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    padding: 2rem;
    background: rgb(0 0 0 / 0.45);
  }
  .map-dialog {
    width: min(96vw, 1500px);
    max-height: 90vh;
    overflow: auto;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  .space-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.05rem 0.6rem;
    border: 1px solid color-mix(in srgb, var(--lc) 50%, transparent);
    border-radius: 999px;
    background: color-mix(in srgb, var(--lc) 8%, transparent);
    color: color-mix(in srgb, var(--lc) 70%, var(--fg));
    font-size: 0.78em;
    font-weight: 650;
  }
  .space-chip:hover {
    background: color-mix(in srgb, var(--lc) 18%, transparent);
  }
  .label-chip {
    padding: 0.05rem 0.55rem;
    border-radius: 999px;
    font-size: 0.78em;
    font-weight: 600;
    background: color-mix(in srgb, var(--lc) 18%, transparent);
    color: color-mix(in srgb, var(--lc) 75%, var(--fg));
  }
  .otp {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem;
    margin: 0 1.1rem 0.7rem;
    padding: 0.55rem 0.8rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--accent) 10%, transparent);
  }
  .otp :global(svg) {
    color: var(--accent);
    flex-shrink: 0;
  }
  .otp-label {
    color: var(--muted);
  }
  .otp code {
    font-size: 1.35em;
    font-weight: 650;
    letter-spacing: 0.12em;
    font-variant-numeric: tabular-nums;
    user-select: all;
  }
  .find {
    position: sticky;
    top: 0;
    z-index: 2;
    display: flex;
    align-items: center;
    gap: 0.35rem;
    margin: 0 1.1rem 0.5rem;
    padding: 0.3rem 0.5rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--float-bg);
    box-shadow: 0 4px 14px rgba(0, 0, 0, 0.12);
  }
  .find input {
    flex: 1 1 8rem;
    width: auto;
    min-width: 4rem;
    border: 0;
    background: transparent;
    padding: 0.25rem;
  }
  .find-count {
    color: var(--muted);
    font-size: 0.85em;
    white-space: nowrap;
  }
  .find button:not(.down) :global(svg) {
    transform: rotate(180deg);
  }
  .find button:last-child :global(svg) {
    transform: none;
  }
  .trackers :global(svg) {
    flex-shrink: 0;
    color: var(--ok, #16a34a);
  }
  .spam-line {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin: 0.6rem 0 0.3rem;
  }
  .spam-rules {
    list-style: none;
    margin: 0 0 0.5rem;
    padding: 0;
    display: grid;
    gap: 0.15rem;
    font-size: 0.85em;
  }
  .spam-rules li {
    display: flex;
    justify-content: space-between;
    gap: 1rem;
    max-width: 24rem;
  }
  .spam-rules span {
    color: var(--muted);
    font-variant-numeric: tabular-nums;
  }
  .person-name {
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 700;
    font-size: inherit;
    text-align: left;
  }
  .person-name:hover {
    text-decoration: underline;
    text-underline-offset: 3px;
  }
  .person-ava {
    padding: 0;
    border-radius: 50%;
    background: none;
  }
  .inv-call {
    margin-top: 0.2rem;
  }
  /* Quiet information: one grey line each, in line with the banners. */
  .quiet-line {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 1.1rem 0.45rem;
    color: var(--muted);
    font-size: 0.84em;
  }
  .quiet-line > span {
    flex: 1 1 0;
    min-width: 0;
  }
  .quiet-line > :global(svg),
  .quiet-line > button {
    flex: none;
  }
  .quiet-line .error {
    color: var(--danger, #dc2626);
  }
  .mail-dates {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.4rem;
    margin: 0 1.1rem 0.8rem;
    color: var(--muted);
  }
  .date-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.2rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background-color: transparent;
    color: var(--fg);
    font-size: 0.85em;
    font-weight: 500;
  }
  .date-chip:hover {
    border-color: var(--accent);
    color: var(--accent);
  }
  .team-note {
    display: flex;
    align-items: flex-start;
    gap: 0.5rem;
    width: 100%;
    margin: 0 0 0.6rem;
    padding: 0.5rem 0.75rem;
    border: 1px dashed color-mix(in srgb, #eab308 55%, transparent);
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #eab308 8%, transparent);
    box-shadow: none;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .team-note :global(svg) {
    flex: none;
    margin-top: 0.15rem;
    color: #ca8a04;
  }
  .tn-text {
    flex: 1;
    min-width: 0;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
  }
  .team-note small {
    flex: none;
    color: var(--muted);
  }
</style>
