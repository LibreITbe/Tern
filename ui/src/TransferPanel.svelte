<script lang="ts">
  // Import dialog + progress of import/export jobs (bottom corner). Mounted
  // once in the main window; Sidebar, Settings and the reader start jobs via
  // transfer.svelte.ts.
  import { onDestroy } from "svelte";
  import { modal } from "./dialog";
  import { toCommandError, translateMessage } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import {
    cancelTransfer,
    dismissTransfer,
    finished,
    listenTransfers,
    startImport,
    transfers,
    type TransferProgress,
  } from "./transfer.svelte";

  const unlisten = listenTransfers();
  onDestroy(() => void unlisten.then((f) => f()));

  // --- Import dialog -----------------------------------------------------------

  let target = $state<string>("");
  let subfolders = $state(true);
  let busy = $state(false);
  let error = $state<string | null>(null);

  const imp = $derived(transfers.importing);
  const folders = $derived(imp ? flattenMailboxes(accounts.mailboxes[imp.account] ?? []) : []);
  const account = $derived(imp ? accounts.list.find((a) => a.key === imp.account) : undefined);

  $effect(() => {
    // A new dialog: start on the folder it was opened for.
    if (imp) {
      target = imp.mailboxId ?? "";
      subfolders = imp.mailboxId == null;
      error = null;
    }
  });

  function close() {
    if (!busy) transfers.importing = null;
  }

  async function choose(directory: boolean) {
    if (!imp || busy) return;
    busy = true;
    error = null;
    try {
      const started = await startImport(imp.account, target || null, subfolders, directory);
      if (started) transfers.importing = null;
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  // --- Jobs --------------------------------------------------------------------

  function title(p: TransferProgress): string {
    if (p.kind === "backup") return t("Backup");
    if (p.kind === "export") return p.file ? t("Exporting to {file}", { file: p.file }) : t("Exporting mail");
    return t("Importing mail");
  }

  function status(p: TransferProgress): string {
    if (p.kind === "backup") {
      switch (p.phase) {
        case "counting":
          return t("Writing contacts and calendars…");
        case "running":
        case "waiting":
          return t("{item} · {n} messages so far", { item: p.file ?? "", n: p.done });
        case "done":
          return t("Done: everything is in the folder {folder} ({n} messages).", { folder: p.file ?? "", n: p.done });
        case "cancelled":
          return t("Cancelled. What was written so far stays in the folder.");
        case "failed":
          return p.message ? translateMessage(p.message) : t("It stopped because of an error.");
      }
    }
    switch (p.phase) {
      case "counting":
        return p.kind === "import" ? t("Counting messages…") : t("Listing messages…");
      case "waiting":
        return t("Waiting for the server's upload limit to free up (it allows a certain amount per hour)…");
      case "running":
        return p.total
          ? t("{done} of {total}", { done: p.done + p.existing + p.failed + p.skipped, total: p.total })
          : tn("{n} message", "{n} messages", p.done);
      case "done":
        return p.kind === "import"
          ? tn("{n} message imported.", "{n} messages imported.", p.done)
          : tn("{n} message exported.", "{n} messages exported.", p.done);
      case "cancelled":
        return p.kind === "import"
          ? tn("Cancelled after {n} message. What was imported stays.", "Cancelled after {n} messages. What was imported stays.", p.done)
          : t("Cancelled: no file was written.");
      case "failed":
        return p.message ? translateMessage(p.message) : t("It stopped because of an error.");
    }
  }

  const fraction = (p: TransferProgress) =>
    p.total ? Math.min(1, (p.done + p.existing + p.failed + p.skipped) / p.total) : 0;
</script>

{#if imp}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && close()} onkeydown={(e) => e.stopPropagation()}>
    <div class="box" role="dialog" aria-modal="true" aria-labelledby="import-title" use:modal={{ onClose: close }}>
      <h2 id="import-title">{t("Import mail")}</h2>
      {#if account && accounts.list.length > 1}<p class="who">{accountLabel(account)}</p>{/if}
      <p>
        {t("Choose .mbox or .eml files, or a whole Thunderbird folder (Local Folders, or a profile's Mail or ImapMail folder: Thunderbird keeps each folder as a file without extension).")}
      </p>
      <label>
        <span>{t("Into")}</span>
        <select bind:value={target} disabled={busy}>
          <option value="">{t("New top-level folders (single messages into the Inbox)")}</option>
          {#each folders as { mailbox: m, depth } (m.id)}
            <option value={m.id}>{"  ".repeat(depth)}{mailboxName(m)}</option>
          {/each}
        </select>
      </label>
      <label class="check">
        <input type="checkbox" bind:checked={subfolders} disabled={busy} />
        <span>{t("Put each mbox file into a new subfolder named after the file")}</span>
      </label>
      <p class="note">
        {t("Read, answered and flagged states are kept where the files record them; other messages are imported as read. A folder tree always becomes new folders.")}
      </p>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button disabled={busy} onclick={() => choose(false)}><Icon name="upload" size={16} />{t("Choose files…")}</button>
        <button class="secondary" disabled={busy} onclick={() => choose(true)}><Icon name="folder" size={16} />{t("Choose a folder…")}</button>
        <button class="secondary" disabled={busy} onclick={close}>{t("Cancel")}</button>
      </div>
    </div>
  </div>
{/if}

{#if transfers.jobs.length || transfers.error}
  <section class="jobs" aria-label={t("Import and export")}>
    {#if transfers.error}
      <div class="job" role="alert">
        <div class="head">
          <strong>{t("Couldn't export the folder")}</strong>
          <button class="ghost" aria-label={t("Close")} onclick={() => (transfers.error = null)}><Icon name="close" size={16} /></button>
        </div>
        <p class="status error">{transfers.error}</p>
      </div>
    {/if}
    {#each transfers.jobs as p (p.job)}
      {@const acc = accounts.list.find((a) => a.key === p.account)}
      <div class="job" role="status">
        <div class="head">
          <strong>{title(p)}</strong>
          {#if finished(p)}
            <button class="ghost" aria-label={t("Close")} onclick={() => dismissTransfer(p.job)}><Icon name="close" size={16} /></button>
          {/if}
        </div>
        {#if acc && accounts.list.length > 1}<span class="who">{accountLabel(acc)}</span>{/if}
        {#if !finished(p)}
          <div class="bar" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow={Math.round(fraction(p) * 100)} class:indeterminate={!p.total}>
            <span style:width={`${fraction(p) * 100}%`}></span>
          </div>
          {#if p.kind === "import" && p.file}<span class="file">{p.file}</span>{/if}
        {/if}
        <p class="status" class:error={p.phase === "failed"}>{status(p)}</p>
        {#if p.existing}<p class="status">{tn("{n} was already there.", "{n} were already there.", p.existing)}</p>{/if}
        {#if p.skipped && p.kind === "import"}<p class="status">{tn("{n} deleted message skipped.", "{n} deleted messages skipped.", p.skipped)}</p>{/if}
        {#if p.failed}
          <p class="status error">{tn("{n} message failed.", "{n} messages failed.", p.failed)}</p>
        {/if}
        {#if p.errors.length}
          <details>
            <summary>{t("Details")}</summary>
            <ul>
              {#each p.errors as e, i (i)}<li>{e}</li>{/each}
            </ul>
          </details>
        {/if}
        {#if !finished(p)}
          <div class="actions">
            <button class="secondary small" onclick={() => cancelTransfer(p.job)}>{t("Cancel")}</button>
          </div>
        {/if}
      </div>
    {/each}
  </section>
{/if}

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .box {
    display: grid;
    gap: 0.8rem;
    width: min(30rem, 92vw);
    padding: 1.3rem 1.4rem;
    border-radius: 16px;
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
  }
  p {
    margin: 0;
    color: var(--muted);
  }
  .note {
    font-size: 0.85em;
  }
  .error {
    color: var(--danger);
  }
  .who {
    font-size: 0.85em;
    color: var(--muted);
  }
  label {
    display: grid;
    gap: 0.3rem;
    font-size: 0.9em;
    font-weight: 500;
  }
  label.check {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    font-weight: normal;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
  .actions button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .jobs {
    position: fixed;
    right: 1rem;
    bottom: 1rem;
    z-index: 55;
    display: grid;
    gap: 0.6rem;
    width: min(22rem, calc(100vw - 2rem));
    max-height: 60vh;
    overflow-y: auto;
  }
  .job {
    display: grid;
    gap: 0.4rem;
    padding: 0.8rem 0.9rem;
    border-radius: 12px;
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
  }
  .head strong {
    font-size: 0.95em;
    overflow-wrap: anywhere;
  }
  .status {
    font-size: 0.85em;
  }
  .file {
    font-size: 0.8em;
    color: var(--muted);
    overflow-wrap: anywhere;
  }
  .bar {
    height: 6px;
    border-radius: 3px;
    background-color: var(--border);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    background-color: var(--accent);
    transition: width 0.2s;
  }
  .bar.indeterminate span {
    width: 30% !important;
    animation: slide 1.2s ease-in-out infinite alternate;
  }
  @keyframes slide {
    from {
      transform: translateX(-10%);
    }
    to {
      transform: translateX(240%);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bar.indeterminate span {
      animation: none;
    }
  }
  details {
    font-size: 0.8em;
  }
  details ul {
    margin: 0.3rem 0 0;
    padding-left: 1.1rem;
    max-height: 10rem;
    overflow-y: auto;
    overflow-wrap: anywhere;
  }
</style>
