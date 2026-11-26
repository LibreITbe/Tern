<script lang="ts" module>
  export type SenderRuleKind = "move" | "markRead" | "delete";
</script>

<script lang="ts">
  // "Always move / mark read / delete mail from {sender}": makes a filter rule
  // on the server (Settings › Filters shows it), optionally also for the
  // sender's mail already here.
  import { modal } from "./dialog";
  import { ruleFromSender, toCommandError, type FilterAction, type Mailbox } from "./api";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { t, tn } from "./i18n.svelte";

  let {
    account,
    sender,
    kind,
    mailboxes,
    onDone,
    onClose,
  }: {
    account: string;
    /** The sender's address. */
    sender: string;
    kind: SenderRuleKind;
    /** The account's folders (for "move"). */
    mailboxes: Mailbox[];
    /** The rule was saved: a confirmation to show. */
    onDone: (message: string) => void;
    onClose: () => void;
  } = $props();

  // Folders mail can be filed into (not Inbox itself, nor the special ones).
  const targets = $derived(
    flattenMailboxes(mailboxes).filter(
      (n) => !["inbox", "drafts", "sent", "scheduled", "snoozed", "outbox"].includes(n.mailbox.role ?? ""),
    ),
  );
  let folder = $state("");
  let existing = $state(true);
  let busy = $state(false);
  let error = $state<string | null>(null);

  const title = $derived(
    kind === "move"
      ? t("Always move mail from {sender}", { sender })
      : kind === "markRead"
        ? t("Always mark mail from {sender} as read", { sender })
        : t("Always delete mail from {sender}", { sender }),
  );

  async function submit(e: SubmitEvent) {
    e.preventDefault();
    if (busy || (kind === "move" && !folder)) return;
    const box = mailboxes.find((m) => m.id === folder);
    const action: FilterAction =
      kind === "move" && box
        ? { type: "move", mailboxId: box.id, mailboxName: box.name }
        : kind === "markRead"
          ? { type: "markRead" }
          : { type: "delete" };
    busy = true;
    error = null;
    try {
      const name = box ? t("Mail from {sender} to {folder}", { sender, folder: mailboxName(box) }) : title;
      const r = await ruleFromSender(account, sender, name, action, existing);
      const what = r.added ? t("Rule created.") : t("This rule already exists.");
      onDone(
        r.applied > 0
          ? `${what} ${tn("{n} existing message updated.", "{n} existing messages updated.", r.applied)}`
          : what,
      );
      onClose();
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<!-- Keys stay in the dialog: app shortcuts must not act behind it. -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && !busy && onClose()} onkeydown={(e) => e.stopPropagation()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="sender-rule-title" use:modal={{ onClose: () => !busy && onClose() }}>
    <form onsubmit={submit}>
      <h2 id="sender-rule-title">{title}</h2>
      <p>{t("Your mail server does this for new mail, on all your devices. You can change it in Settings › Filters.")}</p>
      {#if kind === "move"}
        <label>
          <span>{t("Folder")}</span>
          <select bind:value={folder} required>
            <option value="" disabled>{t("Choose a folder…")}</option>
            {#each targets as { mailbox: m, depth } (m.id)}
              <option value={m.id}>{"  ".repeat(depth)}{mailboxName(m)}</option>
            {/each}
          </select>
        </label>
      {/if}
      <label class="check">
        <input type="checkbox" bind:checked={existing} />
        <span>
          {kind === "markRead" ? t("Also mark their unread mail as read") : t("Also apply to their mail in the Inbox")}
        </span>
      </label>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button type="submit" class:danger={kind === "delete"} disabled={busy || (kind === "move" && !folder)}>
          {busy ? t("One moment…") : t("Create rule")}
        </button>
        <button type="button" class="secondary" disabled={busy} onclick={onClose}>{t("Cancel")}</button>
      </div>
    </form>
  </div>
</div>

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
  form {
    display: grid;
    gap: 0.8rem;
  }
  .box {
    width: min(28rem, 92vw);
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
    overflow-wrap: anywhere;
  }
  p {
    margin: 0;
    color: var(--muted);
  }
  p.error {
    color: var(--danger);
  }
  label {
    display: grid;
    gap: 0.3rem;
  }
  label.check {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .actions {
    display: flex;
    gap: 0.5rem;
    justify-content: flex-end;
  }
</style>
