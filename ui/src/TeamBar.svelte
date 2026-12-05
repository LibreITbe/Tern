<script lang="ts">
  // Team inbox, under the subject: who the conversation is assigned to
  // (`$assigned:<address>`, seen by everyone with access to the folder), and
  // internal team notes (messages Tern adds to the conversation).
  import { addTeamNote, toCommandError, translateMessage } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    account,
    threadId,
    mailboxId,
    assignee,
    me,
    onAssign,
  }: {
    account: string;
    threadId: string;
    mailboxId: string;
    assignee: string | null;
    /** My address (the one I signed in with). */
    me: string;
    onAssign: (to: string | null) => void;
  } = $props();

  let picking = $state(false);
  let who = $state("");
  let writing = $state(false);
  let note = $state("");
  let busy = $state(false);
  let error = $state<string | null>(null);

  /** Put the cursor in the note right away (typing must not hit the reader's shortcuts). */
  function focusNow(el: HTMLElement) {
    requestAnimationFrame(() => el.focus());
  }
  const mine = $derived(assignee?.toLowerCase() === me.toLowerCase());

  function assignTo(address: string) {
    const a = address.trim();
    if (!a.includes("@")) return;
    onAssign(a);
    picking = false;
    who = "";
  }

  async function saveNote() {
    if (!note.trim()) return;
    busy = true;
    error = null;
    try {
      await addTeamNote(account, threadId, mailboxId, note);
      note = "";
      writing = false;
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }
</script>

<div class="team">
  <div class="line">
    <Icon name="user" size={15} />
    <span class="who">
      {#if assignee}{mine ? t("Assigned to you") : t("Assigned to {name}", { name: assignee })}{:else}{t("Not assigned")}{/if}
    </span>
    {#if !mine}<button class="ghost small" onclick={() => onAssign(me)}>{t("Assign to me")}</button>{/if}
    <button class="ghost small" onclick={() => (picking = !picking)}>{t("Assign…")}</button>
    {#if assignee}<button class="ghost small" onclick={() => onAssign(null)}>{t("Unassign")}</button>{/if}
    <button class="ghost small" onclick={() => (writing = !writing)}><Icon name="note" size={14} />{t("Team note")}</button>
  </div>
  {#if picking}
    <form class="pick" onsubmit={(e) => (e.preventDefault(), assignTo(who))}>
      <input type="email" bind:value={who} use:focusNow placeholder={t("Colleague's address")} aria-label={t("Assign to")} />
      <button class="small" disabled={!who.includes("@")}>{t("Assign")}</button>
    </form>
  {/if}
  {#if writing}
    <div class="write">
      <textarea bind:value={note} rows="3" use:focusNow placeholder={t("A note for your team (everyone with access to this folder sees it)…")} aria-label={t("Team note")}></textarea>
      <div class="actions">
        <button class="small" disabled={busy || !note.trim()} onclick={() => void saveNote()}>{t("Add note")}</button>
        <button class="small secondary" onclick={() => ((writing = false), (note = ""))}>{t("Cancel")}</button>
        <span class="hint">{t("Other mail programs show it as a message from you.")}</span>
      </div>
    </div>
  {/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
</div>

<style>
  .team {
    margin: 0 0 0.8rem;
    display: grid;
    gap: 0.4rem;
  }
  .line {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
    color: var(--muted);
    font-size: 0.88em;
  }
  .who {
    margin-right: 0.3rem;
    color: var(--fg);
  }
  .line button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  .pick,
  .actions {
    display: flex;
    align-items: center;
    gap: 0.4rem;
  }
  .pick input {
    width: min(20rem, 100%);
  }
  textarea {
    width: 100%;
    resize: vertical;
  }
  .hint {
    color: var(--muted);
    font-size: 0.82em;
  }
  .error {
    margin: 0;
    color: var(--danger, #dc2626);
  }
</style>
