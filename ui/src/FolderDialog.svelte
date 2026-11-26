<script lang="ts">
  // A small dialog for folder management: asks for a name (new folder,
  // rename) or for confirmation (delete). Errors from the action stay in
  // the dialog so the user can fix the name and try again.
  import { modal } from "./dialog";
  import { toCommandError } from "./api";
  import { t } from "./i18n.svelte";

  let {
    title,
    message,
    name: initial,
    action,
    danger = false,
    cancel = true,
    onSubmit,
    onClose,
  }: {
    title: string;
    message?: string;
    /** Show a name field with this initial value (undefined = no field). */
    name?: string;
    /** Button text. */
    action: string;
    danger?: boolean;
    /** Show a Cancel button (false for a plain message). */
    cancel?: boolean;
    /** Resolves when done (the dialog closes); throws to show an error. */
    onSubmit: (name: string) => Promise<void>;
    onClose: () => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let name = $state(initial ?? "");
  let busy = $state(false);
  let error = $state<string | null>(null);
  const withName = $derived(initial !== undefined);

  async function submit(e: SubmitEvent) {
    e.preventDefault();
    if (busy || (withName && !name.trim())) return;
    busy = true;
    error = null;
    try {
      await onSubmit(name.trim());
      onClose();
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<!-- Keys stay in the dialog: app shortcuts (Delete, e, …) must not act behind it. -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && !busy && onClose()} onkeydown={(e) => e.stopPropagation()}>
  <div
    class="box"
    role="dialog"
    aria-modal="true"
    aria-labelledby="folder-dialog-title"
    use:modal={{ onClose: () => !busy && onClose() }}
  >
    <form onsubmit={submit}>
      <h2 id="folder-dialog-title">{title}</h2>
      {#if message}<p>{message}</p>{/if}
      {#if withName}
        <label>
          <span>{t("Name")}</span>
          <!-- svelte-ignore a11y_autofocus -->
          <input bind:value={name} maxlength="255" autofocus onfocus={(e) => e.currentTarget.select()} />
        </label>
      {/if}
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button type="submit" class:danger disabled={busy || (withName && !name.trim())}>{action}</button>
        {#if cancel}
          <!-- Dangerous actions start on Cancel, so Enter doesn't delete. -->
          <!-- svelte-ignore a11y_autofocus -->
          <button type="button" class="secondary" disabled={busy} autofocus={danger} onclick={onClose}>{t("Cancel")}</button>
        {/if}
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
    width: min(24rem, 92vw);
    padding: 1.3rem 1.4rem;
    border-radius: 16px;
    background: var(--surface);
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
  p.error {
    color: var(--danger);
  }
  label {
    display: grid;
    gap: 0.3rem;
    font-size: 0.9em;
    font-weight: 500;
  }
  .actions {
    display: flex;
    gap: 0.5rem;
  }
</style>
