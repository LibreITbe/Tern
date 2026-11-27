<script lang="ts">
  // A private note on the open conversation (only you see it; synced through
  // your Files). Shown under the subject; edited in place.
  import { toCommandError, translateMessage } from "./api";
  import { shortDate } from "./format";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { noteFor, setNote, startNotes } from "./notes.svelte";

  let {
    account,
    threadId,
    subject,
    emailId,
    editing = $bindable(false),
  }: { account: string; threadId: string; subject: string; emailId: string; editing?: boolean } = $props();

  startNotes();
  const note = $derived(noteFor(account, threadId));
  let text = $state("");
  let error = $state<string | null>(null);
  let area = $state<HTMLTextAreaElement | null>(null);

  $effect(() => {
    if (editing) {
      text = note?.text ?? "";
      requestAnimationFrame(() => area?.focus());
    }
  });

  async function save(value: string) {
    error = null;
    try {
      await setNote(account, threadId, value, subject, emailId);
      editing = false;
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    }
  }
</script>

{#if editing}
  <div class="note editing">
    <textarea
      bind:this={area}
      bind:value={text}
      rows="3"
      maxlength="4000"
      placeholder={t("A note for yourself about this conversation…")}
      aria-label={t("Note")}
      onkeydown={(e) => {
        if (e.key === "Escape") {
          e.stopPropagation();
          editing = false;
        } else if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
          e.preventDefault();
          void save(text);
        }
      }}
    ></textarea>
    <div class="actions">
      <button class="small" onclick={() => void save(text)}>{t("Save")}</button>
      <button class="small secondary" onclick={() => (editing = false)}>{t("Cancel")}</button>
      {#if note}
        <button class="small secondary note-delete" onclick={() => void save("")}>{t("Delete note")}</button>
      {/if}
      <span class="hint">{t("Only you see this. It's kept in your Files, so your other devices have it too.")}</span>
    </div>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
  </div>
{:else if note}
  <button class="note" title={t("Edit note")} onclick={() => (editing = true)}>
    <Icon name="note" size={15} />
    <span class="text">{note.text}</span>
    <small>{shortDate(Math.floor(note.updated / 1000))}</small>
  </button>
{/if}

<style>
  .note {
    display: flex;
    align-items: flex-start;
    gap: 0.5rem;
    width: 100%;
    margin: 0 0 0.8rem;
    padding: 0.55rem 0.75rem;
    border: 1px solid color-mix(in srgb, #eab308 45%, transparent);
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #eab308 12%, transparent);
    color: var(--fg);
    box-shadow: none;
    font-weight: normal;
    text-align: left;
  }
  button.note:hover {
    background: color-mix(in srgb, #eab308 18%, transparent);
  }
  .note :global(svg) {
    flex: none;
    margin-top: 0.15rem;
    color: #ca8a04;
  }
  .text {
    flex: 1;
    min-width: 0;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
  }
  small {
    flex: none;
    color: var(--muted);
  }
  .editing {
    display: grid;
    gap: 0.5rem;
  }
  textarea {
    width: 100%;
    resize: vertical;
    background-color: transparent;
  }
  .actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .hint {
    color: var(--muted);
    font-size: 0.82em;
  }
  .error {
    margin: 0;
    color: var(--danger, #dc2626);
  }
  .note-delete {
    color: var(--danger, #dc2626);
  }
</style>
