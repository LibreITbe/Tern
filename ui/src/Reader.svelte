<script lang="ts" module>
  export type ReaderAction =
    | { kind: "compose"; compose: "reply" | "replyAll" | "forward"; emailId: string }
    | { kind: "editDraft"; emailId: string }
    | { kind: "archive" }
    | { kind: "delete" }
    | { kind: "unread" }
    | { kind: "read" }
    | { kind: "flag"; flagged: boolean }
    | { kind: "move"; to: string }
    | { kind: "snooze"; until: number }
    | { kind: "cancelScheduled"; emailId: string };
</script>

<script lang="ts">
  import {
    addToContacts,
    answerInvitation,
    readInvitation,
    answerReceipt,
    readReceipt,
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
    type Attachment,
    type EmailView,
    type Mailbox,
  } from "./api";
  import Avatar from "./Avatar.svelte";
  import { addressList, displayName, fileSize, longDate, shortDate } from "./format";
  import { prefs } from "./settings.svelte";
  import Icon from "./Icon.svelte";
  import WhenMenu from "./WhenMenu.svelte";
  import { flattenMailboxes } from "./mailboxTree";
  import { accounts } from "./accounts.svelte";
  import { lookUp, people } from "./people.svelte";
  import FolderPicker from "./FolderPicker.svelte";

  let {
    account,
    emails,
    mailboxes,
    mailbox,
    onRemoteAllowed,
    onAction,
  }: {
    /** The account the conversation belongs to. */
    account: string;
    emails: EmailView[];
    mailboxes: Mailbox[];
    mailbox: Mailbox | null;
    onRemoteAllowed: () => void;
    onAction: (a: ReaderAction) => void;
  } = $props();

  let flagged = $derived(emails.some((e) => e.flagged));
  let anyUnread = $derived(emails.some((e) => !e.seen));
  /** Someone else's mail shared with you: no Archive / Snooze, deleting is for good. */
  const shared = $derived(!!accounts.list.find((a) => a.key === account)?.sharedFrom);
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
      .then((t) => {
        if (open?.id === id) sendAt = t;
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

  // Open the oldest unread message, or else the newest one.
  function initialOpen(list: EmailView[]): string | null {
    return (list.find((e) => !e.seen) ?? list.at(-1))?.id ?? null;
  }
  // svelte-ignore state_referenced_locally
  let openId = $state<string | null>(initialOpen(emails));
  let notice = $state<string | null>(null);

  // If the open message left the conversation (e.g. a discarded reply draft),
  // fall back to the default one instead of showing nothing.
  let openIndex = $derived.by(() => {
    const i = emails.findIndex((e) => e.id === openId);
    if (i >= 0) return i;
    const fallback = initialOpen(emails);
    return emails.findIndex((e) => e.id === fallback);
  });
  let before = $derived(emails.slice(0, Math.max(openIndex, 0)));
  let open = $derived(openIndex >= 0 ? emails[openIndex] : null);
  let after = $derived(openIndex >= 0 ? emails.slice(openIndex + 1) : []);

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
      notice = `Saved to Files as ${used}.`;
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
      notice = status === "accepted" ? "You're going. The organizer was told." : status === "declined" ? "You declined. The organizer was told." : "Answered maybe. The organizer was told.";
    } catch (e) {
      notice = toCommandError(e).message;
    } finally {
      answering = false;
    }
  }

  const inviteWhen = (i: Invitation) => {
    const s = new Date(i.startUtc * 1000);
    const e = new Date(i.endUtc * 1000);
    const day = new Intl.DateTimeFormat(undefined, { weekday: "long", day: "numeric", month: "long", year: "numeric" });
    const time = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
    return i.allDay ? `${day.format(s)} · all day` : `${day.format(s)} · ${time.format(s)} – ${time.format(e)}`;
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

  async function answerAsked(send: boolean) {
    if (!open || !receiptAsked) return;
    receiptBusy = true;
    try {
      await answerReceipt(account, open.id, send);
      receiptAsked = null;
      if (send) notice = "Read receipt sent.";
    } catch (e) {
      notice = toCommandError(e).message;
    } finally {
      receiptBusy = false;
    }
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

  async function addSender() {
    if (!sender || !contactAccount) return;
    notice = null;
    try {
      await addToContacts(contactAccount.key, sender.name, sender.email);
      delete people.byEmail[senderKey];
      lookUp([senderKey]);
      notice = `${sender.name ?? sender.email} was added to your contacts.`;
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  /** The message shown expanded (keyboard reply/forward act on it). */
  export function openEmailId(): string | null {
    return open?.id ?? null;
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

  async function save(a: Attachment) {
    notice = null;
    try {
      const path = await saveAttachment(account, a.blobId, a.name);
      if (path) notice = `Saved to ${path}`;
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }
</script>

{#snippet collapsed(e: EmailView)}
  <button class="collapsed" onclick={() => (openId = e.id)}>
    <Avatar address={e.from[0]} size={28} />
    <span class="who" class:unread={!e.seen}>{e.from.map(displayName).join(", ")}</span>
    <span class="snippet">{e.preview}</span>
    <time>{shortDate(e.receivedAt)}</time>
  </button>
{/snippet}

{#if snoozing}
  <WhenMenu
    title="Snooze until"
    pickLabel="Snooze"
    onPick={(until) => {
      snoozing = false;
      onAction({ kind: "snooze", until });
    }}
    onCancel={() => (snoozing = false)}
  />
{/if}

<article class="reader">
  <div class="toolbar" role="toolbar" aria-label="Conversation actions">
    {#if inDrafts && open}
      <button class="small" onclick={() => onAction({ kind: "editDraft", emailId: open!.id })}>
        <Icon name="drafts" size={16} />Edit draft
      </button>
    {/if}
    {#if !inScheduled && !inDrafts && !shared}
      <button class="ghost" title="Snooze (b)" aria-label="Snooze" onclick={() => (snoozing = true)}>
        <Icon name="snooze" />
      </button>
    {/if}
    {#if inSnoozed && inboxId}
      <button class="small secondary" onclick={() => onAction({ kind: "move", to: inboxId! })}>
        <Icon name="inbox" size={16} />Back to Inbox
      </button>
    {/if}
    {#if inScheduled}
      <!-- Moving it wouldn't stop it from going out: "Cancel sending" does. -->
    {:else}
    {#if !inArchive && !shared}
      <button class="ghost" title="Archive (e)" aria-label="Archive" onclick={() => onAction({ kind: "archive" })}>
        <Icon name="archive" />
      </button>
    {/if}
    {#if inTrash}
      {#if confirmDelete}
        <button class="danger small" onclick={() => onAction({ kind: "delete" })}>Delete forever?</button>
        <button class="secondary small" onclick={() => (confirmDelete = false)}>Cancel</button>
      {:else}
        <button class="ghost" title="Delete forever" aria-label="Delete forever" onclick={() => (confirmDelete = true)}>
          <Icon name="trash" />
        </button>
      {/if}
    {:else}
      <button class="ghost" title="Delete (#)" aria-label="Delete" onclick={() => onAction({ kind: "delete" })}>
        <Icon name="trash" />
      </button>
    {/if}
    <label class="move ghost-like" title="Move to folder">
      <Icon name="move" />
      <select aria-label="Move to folder" onchange={onMove}>
        <option value="">Move to…</option>
        {#each moveTargets as { mailbox: m, depth } (m.id)}
          <option value={m.id}>{"\u00a0\u00a0".repeat(depth)}{m.name}</option>
        {/each}
      </select>
    </label>
    {/if}
    <span class="sep"></span>
    {#if anyUnread}
      <button class="ghost" title="Mark read" aria-label="Mark read" onclick={() => onAction({ kind: "read" })}>
        <Icon name="check" />
      </button>
    {:else}
      <button class="ghost" title="Mark unread (u)" aria-label="Mark unread" onclick={() => onAction({ kind: "unread" })}>
        <Icon name="mail" />
      </button>
    {/if}
    <button
      class="ghost"
      class:flagged
      title={flagged ? "Unflag (s)" : "Flag (s)"}
      aria-label={flagged ? "Unflag" : "Flag"}
      aria-pressed={flagged}
      onclick={() => onAction({ kind: "flag", flagged: !flagged })}><Icon name="star" filled={flagged} /></button
    >
  </div>

  <div class="scroll">
    <h2>{emails[0]?.subject || "(no subject)"}</h2>

    {#if before.length}
      <div class="others">
        {#each before as e (e.id)}{@render collapsed(e)}{/each}
      </div>
    {/if}

    {#if open}
      <section class="message" aria-label="Message from {open.from.map(displayName).join(', ')}">
        <header>
          <Avatar address={open.from[0]} size={40} />
          <div class="meta">
            <div class="from">
              <strong>{open.from[0] ? displayName(open.from[0]) : "(no sender)"}</strong>
              {#if open.from[0]?.name}<span class="addr">{open.from[0].email}</span>{/if}
              {#if open.senderCheck}
                {@const c = open.senderCheck}
                <button
                  class="ghost check {c.verdict}"
                  aria-expanded={showCheck}
                  aria-label={CHECK_LABEL[c.verdict]}
                  title={CHECK_LABEL[c.verdict]}
                  onclick={() => (showCheck = !showCheck)}
                >
                  <Icon name={c.verdict === "verified" ? "shieldCheck" : c.verdict === "failed" ? "shieldAlert" : "shield"} size={15} />
                  {#if c.verdict === "verified"}<span>Verified</span>{/if}
                </button>
              {/if}
              {#if senderContact === null && contactAccount}
                <button class="ghost add-contact" title="Add to contacts" aria-label="Add {open.from[0]?.name ?? open.from[0]?.email} to contacts" onclick={addSender}>
                  <Icon name="userPlus" size={15} />
                </button>
              {:else if senderContact}
                <span class="in-contacts" title="In your contacts as {senderContact.name}"><Icon name="contacts" size={14} /></span>
              {/if}
            </div>
            <div class="recipients">
              {#if open.to.length}to {addressList(open.to)}{/if}{#if open.cc.length}, cc {addressList(open.cc)}{/if}
            </div>
          </div>
          <time title={longDate(open.sentAt ?? open.receivedAt)}>{longDate(open.sentAt ?? open.receivedAt)}</time>
        </header>

        {#if receiptAsked === open.id && open.receiptRequested}
          <div class="banner" role="status">
            <Icon name="check" size={18} />
            <span>{displayName(open.from[0] ?? open.receiptRequested)} asked to be told when you've read this.</span>
            <button class="small" disabled={receiptBusy} onclick={() => answerAsked(true)}>Send receipt</button>
            <button class="small secondary" disabled={receiptBusy} onclick={() => answerAsked(false)}>Don't send</button>
          </div>
        {/if}
        {#if receipt}
          <div class="invite" role="status">
            <Icon name="check" size={22} />
            <div class="inv-text">
              <strong>{receipt.kind === "displayed" ? `${receipt.reader} opened your message` : `${receipt.reader}: ${receipt.kind}`}</strong>
              {#if receipt.subject}<span class="muted-small">{receipt.subject.replace(/^Read:\s*/i, "")}</span>{/if}
            </div>
          </div>
        {/if}
        {#if inScheduled}
          <div class="banner" role="status">
            <Icon name="clock" size={18} />
            <span>
              {#if sendAt}Will be sent {new Intl.DateTimeFormat(undefined, { dateStyle: "full", timeStyle: "short" }).format(new Date(sendAt * 1000))}.
              {:else}Scheduled to be sent.{/if}
            </span>
            <button class="small secondary" onclick={() => onAction({ kind: "cancelScheduled", emailId: open!.id })}>Cancel sending</button>
          </div>
        {/if}
        {#if open.senderCheck?.verdict === "failed" && !showCheck}
          <div class="banner danger" role="alert">
            <Icon name="shieldAlert" size={18} />
            <span>
              Be careful: this message says it's from <strong>{open.senderCheck.fromDomain ?? "this sender"}</strong>, but that
              domain didn't confirm it. It may be forged; don't trust its links or requests.
            </span>
            <button class="ghost small" onclick={() => (showCheck = true)}>Details</button>
          </div>
        {/if}
        {#if showCheck && open.senderCheck}
          {@const c = open.senderCheck}
          <div class="checks" role="region" aria-label="Sender checks">
            <p>
              {#if c.verdict === "verified"}<strong>{c.fromDomain}</strong> confirmed that it sent this message.
              {:else if c.verdict === "failed"}<strong>{c.fromDomain}</strong> did not confirm this message: it may be forged.
              {:else}Nothing confirms that <strong>{c.fromDomain ?? "the sender"}</strong> sent this message. Many legitimate senders look like this, but be careful with requests for money or passwords.{/if}
            </p>
            <dl>
              {#each [["DMARC", c.dmarc, "the domain's policy for its From address"], ["DKIM", c.dkim, "a cryptographic signature"], ["SPF", c.spf, "the sending server is allowed"]] as [name, r, what] (name)}
                {@const res = r as CheckResult | null}
                <dt>{name}</dt>
                <dd class={res?.result === "pass" ? "ok" : res && ["fail", "softfail", "permerror"].includes(res.result) ? "bad" : ""}>
                  {res ? RESULT_LABEL[res.result] ?? res.result : "not checked"}{res?.domain ? ` · ${res.domain}` : ""}
                  <small>{what}</small>
                </dd>
              {/each}
            </dl>
            <small class="muted-small">As checked by your mail server on arrival.</small>
          </div>
        {/if}
        {#if open.remoteBlocked > 0 && !open.remoteAllowed}
          {@const sender = open.from[0]?.email ?? null}
          <div class="banner" role="status">
            <span>
              {open.remoteBlocked} remote {open.remoteBlocked === 1 ? "image was" : "images were"} blocked
              to protect your privacy.
            </span>
            <button class="secondary small" onclick={() => allowRemote(open!, null)}>Load images</button>
            {#if sender}
              <button class="secondary small" onclick={() => allowRemote(open!, sender)}>
                Always from {sender}
              </button>
            {/if}
          </div>
        {/if}
        {#if invite}
          <div class="invite" role="region" aria-label="Invitation">
            <Icon name="calendar" size={22} />
            <div class="inv-text">
              <strong>{invite.method === "cancel" ? "Cancelled: " : ""}{invite.title || "(no title)"}</strong>
              <span>{inviteWhen(invite)}{invite.location ? ` · ${invite.location}` : ""}</span>
              {#if invite.method === "reply"}<span class="muted-small">An answer to your invitation (your calendar is updated).</span>
              {:else if invite.method === "cancel"}<span class="muted-small">The organizer cancelled this event.</span>
              {:else if invite.organizer}<span class="muted-small">From {invite.organizer}</span>{/if}
            </div>
            {#if invite.invited && invite.method === "request"}
              <div class="inv-actions" role="group" aria-label="Going?">
                {#each [["accepted", "Yes"], ["tentative", "Maybe"], ["declined", "No"]] as [s, l] (s)}
                  <button
                    class="small"
                    class:secondary={invite.myStatus !== s}
                    aria-pressed={invite.myStatus === s}
                    disabled={answering}
                    onclick={() => answer(s as ParticipationStatus)}>{l}</button
                  >
                {/each}
              </div>
            {/if}
          </div>
        {/if}
        {#if open.truncated}
          <p class="banner" role="status">This message is very large and was shortened.</p>
        {/if}

        <!-- No allow-scripts and no allow-same-origin: mail can't run code or reach the app.
             allow-popups only lets link clicks reach Rust, which opens them in the browser. -->
        <iframe
          title="Message body"
          sandbox="allow-popups"
          referrerpolicy="no-referrer"
          srcdoc={open.bodyDocument}
        ></iframe>

        {#if open.attachments.length}
          <ul class="attachments" aria-label="Attachments">
            {#each open.attachments as a (a.blobId)}
              <li>
                <button class="secondary" onclick={() => save(a)} title="Save {a.name ?? 'attachment'}…">
                  <Icon name="paperclip" size={15} />
                  {a.name ?? "attachment"} <span class="size">{fileSize(a.size)}</span>
                </button>
                {#if filesHere}
                  <button class="ghost to-files" title="Save to Files" aria-label="Save {a.name ?? 'attachment'} to Files" onclick={() => (savingToFiles = a)}>
                    <Icon name="cloud" size={16} />
                  </button>
                {/if}
              </li>
            {/each}
          </ul>
        {/if}
        {#if notice}<p class="notice" role="status">{notice}</p>{/if}

        <div class="reply-bar">
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "reply", emailId: open!.id })} title="Reply (r)">
            <Icon name="reply" size={16} />Reply
          </button>
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "replyAll", emailId: open!.id })} title="Reply all (a)">
            <Icon name="replyAll" size={16} />Reply all
          </button>
          <button class="secondary pill" onclick={() => onAction({ kind: "compose", compose: "forward", emailId: open!.id })} title="Forward (f)">
            <Icon name="forward" size={16} />Forward
          </button>
        </div>
      </section>
    {/if}

    {#if after.length}
      <div class="others">
        {#each after as e (e.id)}{@render collapsed(e)}{/each}
      </div>
    {/if}
  </div>
</article>

{#if savingToFiles}
  <FolderPicker
    {account}
    title="Save {savingToFiles.name ?? 'attachment'} to Files"
    action="Save here"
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
  .others {
    display: grid;
    gap: 0.4rem;
    margin-bottom: 0.4rem;
  }
  .others:last-child {
    margin: 0.4rem 0 0;
  }
  .collapsed {
    display: flex;
    align-items: center;
    gap: 0.7rem;
    width: 100%;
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
    margin-left: 0.35rem;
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
  .banner.danger {
    border: 1px solid color-mix(in srgb, var(--danger) 45%, var(--border));
    background: color-mix(in srgb, var(--danger) 10%, var(--surface));
    color: var(--fg);
  }
  .banner.danger :global(svg) {
    flex-shrink: 0;
    color: var(--danger);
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
  .banner span {
    flex: 1;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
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
    padding: 0.8rem 1.1rem;
    border-top: 1px solid var(--border);
    background: var(--surface-2);
  }
  .pill {
    border-radius: 999px;
    padding: 0.4rem 0.95rem;
  }
</style>
