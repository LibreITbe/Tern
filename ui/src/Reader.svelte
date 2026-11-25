<script lang="ts" module>
  export type ReaderAction =
    | { kind: "compose"; compose: "reply" | "replyAll" | "forward"; emailId: string }
    | { kind: "editDraft"; emailId: string }
    | { kind: "archive" }
    | { kind: "delete" }
    | { kind: "unread" }
    | { kind: "flag"; flagged: boolean }
    | { kind: "move"; to: string };
</script>

<script lang="ts">
  import {
    allowRemoteContent,
    saveAttachment,
    toCommandError,
    type Attachment,
    type EmailView,
    type Mailbox,
  } from "./api";
  import { flattenMailboxes } from "./mailboxTree";


  import { addressList, displayName, fileSize, longDate, shortDate } from "./format";

  let {
    emails,
    mailboxes,
    mailbox,
    onRemoteAllowed,
    onAction,
  }: {
    emails: EmailView[];
    mailboxes: Mailbox[];
    mailbox: Mailbox | null;
    onRemoteAllowed: () => void;
    onAction: (a: ReaderAction) => void;
  } = $props();

  let flagged = $derived(emails.some((e) => e.flagged));
  let inTrash = $derived(mailbox?.role === "trash");
  let inArchive = $derived(mailbox?.role === "archive");
  let inDrafts = $derived(mailbox?.role === "drafts");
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

  let openIndex = $derived(emails.findIndex((e) => e.id === openId));
  let before = $derived(emails.slice(0, Math.max(openIndex, 0)));
  let open = $derived(openIndex >= 0 ? emails[openIndex] : null);
  let after = $derived(openIndex >= 0 ? emails.slice(openIndex + 1) : []);

  async function allowRemote(e: EmailView, sender: string | null) {
    notice = null;
    try {
      await allowRemoteContent(e.id, sender);
      onRemoteAllowed();
    } catch (err) {
      notice = toCommandError(err).message;
    }
  }

  async function save(a: Attachment) {
    notice = null;
    try {
      const path = await saveAttachment(a.blobId, a.name);
      if (path) notice = `Saved to ${path}`;
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }
</script>

{#snippet collapsed(e: EmailView)}
  <button class="collapsed" onclick={() => (openId = e.id)}>
    <span class="who" class:unread={!e.seen}>{e.from.map(displayName).join(", ")}</span>
    <span class="snippet">{e.preview}</span>
    <time>{shortDate(e.receivedAt)}</time>
  </button>
{/snippet}

<article class="reader">
  <div class="toolbar" role="toolbar" aria-label="Conversation actions">
    {#if inDrafts && open}
      <button class="small" onclick={() => onAction({ kind: "editDraft", emailId: open!.id })}>Edit draft</button>
    {/if}
    {#if !inArchive}
      <button class="secondary small" onclick={() => onAction({ kind: "archive" })}>Archive</button>
    {/if}
    {#if inTrash}
      {#if confirmDelete}
        <button class="danger small" onclick={() => onAction({ kind: "delete" })}>Delete forever?</button>
        <button class="secondary small" onclick={() => (confirmDelete = false)}>Cancel</button>
      {:else}
        <button class="secondary small" onclick={() => (confirmDelete = true)}>Delete forever</button>
      {/if}
    {:else}
      <button class="secondary small" onclick={() => onAction({ kind: "delete" })}>Delete</button>
    {/if}
    <button class="secondary small" onclick={() => onAction({ kind: "unread" })}>Mark unread</button>
    <button
      class="secondary small"
      aria-pressed={flagged}
      onclick={() => onAction({ kind: "flag", flagged: !flagged })}>{flagged ? "★ Unflag" : "☆ Flag"}</button
    >
    <select class="small" aria-label="Move to folder" onchange={onMove}>
      <option value="">Move to…</option>
      {#each moveTargets as { mailbox: m, depth } (m.id)}
        <option value={m.id}>{"  ".repeat(depth)}{m.name}</option>
      {/each}
    </select>
  </div>
  <h2>{emails[0]?.subject || "(no subject)"}</h2>

  {#if before.length}
    <div class="others">
      {#each before as e (e.id)}{@render collapsed(e)}{/each}
    </div>
  {/if}

  {#if open}
    <section class="message" aria-label="Message from {open.from.map(displayName).join(', ')}">
      <header>
        <div class="msg-actions">
          <button class="secondary small" onclick={() => onAction({ kind: "compose", compose: "reply", emailId: open!.id })}>Reply</button>
          <button class="secondary small" onclick={() => onAction({ kind: "compose", compose: "replyAll", emailId: open!.id })}>Reply all</button>
          <button class="secondary small" onclick={() => onAction({ kind: "compose", compose: "forward", emailId: open!.id })}>Forward</button>
        </div>
        <div class="from">{addressList(open.from)}</div>
        <dl>
          {#if open.to.length}<dt>To</dt><dd>{addressList(open.to)}</dd>{/if}
          {#if open.cc.length}<dt>Cc</dt><dd>{addressList(open.cc)}</dd>{/if}
          <dt>Date</dt><dd>{longDate(open.sentAt ?? open.receivedAt)}</dd>
        </dl>
      </header>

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
              Always load from {sender}
            </button>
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
                📎 {a.name ?? "attachment"} <span class="size">{fileSize(a.size)}</span>
              </button>
            </li>
          {/each}
        </ul>
      {/if}
      {#if notice}<p class="notice" role="status">{notice}</p>{/if}
    </section>
  {/if}

  {#if after.length}
    <div class="others">
      {#each after as e (e.id)}{@render collapsed(e)}{/each}
    </div>
  {/if}
</article>

<style>
  .reader {
    display: flex;
    flex-direction: column;
    height: 100%;
    min-height: 0;
  }
  h2 {
    margin: 0;
    padding: 0.5rem 1.1rem 0.6rem;
    font-size: 1.2rem;
  }
  .toolbar {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
    padding: 0.6rem 1.1rem 0;
  }
  select.small {
    font: inherit;
    font-size: 0.85em;
    padding: 0.2rem 0.4rem;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: transparent;
    color: var(--fg);
  }
  .danger {
    background: var(--danger);
    border-color: var(--danger);
    color: var(--surface);
  }
  .others {
    max-height: 30%;
    overflow-y: auto;
    flex-shrink: 0;
  }
  .collapsed {
    display: flex;
    gap: 0.6rem;
    width: 100%;
    padding: 0.5rem 1.1rem;
    border: 0;
    border-top: 1px solid var(--border);
    border-radius: 0;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .collapsed:hover {
    background: var(--hover);
  }
  .who {
    flex-shrink: 0;
    max-width: 30%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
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
    color: var(--muted);
    font-size: 0.85em;
  }
  .message {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-height: 0;
    border-top: 1px solid var(--border);
  }
  header {
    padding: 0.6rem 1.1rem;
  }
  .msg-actions {
    float: right;
    display: flex;
    gap: 0.3rem;
  }
  .from {
    font-weight: 600;
    overflow-wrap: anywhere;
  }
  dl {
    display: grid;
    grid-template-columns: max-content 1fr;
    gap: 0.1rem 0.6rem;
    margin: 0.3rem 0 0;
    font-size: 0.85em;
  }
  dt {
    color: var(--muted);
  }
  dd {
    margin: 0;
    overflow-wrap: anywhere;
  }
  .banner {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    margin: 0 1.1rem 0.5rem;
    padding: 0.4rem 0.7rem;
    border-radius: 6px;
    background: var(--hover);
    font-size: 0.85em;
  }
  .banner span {
    flex: 1;
  }
  button.small {
    padding: 0.2rem 0.55rem;
    font-size: 0.9em;
    font-weight: normal;
  }
  iframe {
    flex: 1;
    min-height: 12rem;
    width: 100%;
    border: 0;
    background: #fff;
  }
  .attachments {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
    margin: 0;
    padding: 0.6rem 1.1rem;
    list-style: none;
    border-top: 1px solid var(--border);
  }
  .attachments button {
    font-weight: normal;
    padding: 0.3rem 0.6rem;
  }
  .notice {
    margin: 0;
    padding: 0 1.1rem 0.6rem;
    font-size: 0.85em;
    color: var(--muted);
  }
</style>
