<script lang="ts">
  // Asks for an OpenPGP key's passphrase. Rust checks it and keeps it in
  // memory only: for this session if asked, otherwise for a minute.
  import { modal } from "./dialog";
  import { toCommandError } from "./api";
  import { groupedFingerprint, pgpUnlock } from "./pgp";
  import { t } from "./i18n.svelte";

  let {
    account,
    fingerprint,
    userId = "",
    reason = "",
    onDone,
  }: {
    account: string;
    fingerprint: string;
    userId?: string;
    /** Why it's needed (e.g. "to read this message"). */
    reason?: string;
    /** True once unlocked, false when cancelled. */
    onDone: (unlocked: boolean) => void;
  } = $props();

  let value = $state("");
  let remember = $state(true);
  let busy = $state(false);
  let error = $state<string | null>(null);

  async function submit(e: SubmitEvent) {
    e.preventDefault();
    if (!value || busy) return;
    busy = true;
    error = null;
    try {
      await pgpUnlock(account, fingerprint, value, remember);
      value = "";
      onDone(true);
    } catch (err) {
      error = toCommandError(err).message;
      busy = false;
    }
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && !busy && onDone(false)} onkeydown={(e) => e.stopPropagation()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="pgp-pass-title" use:modal={{ onClose: () => !busy && onDone(false) }}>
    <form onsubmit={submit}>
      <h2 id="pgp-pass-title">{t("Passphrase for your key")}</h2>
      {#if reason}<p>{reason}</p>{/if}
      <p class="key">
        {#if userId}<strong>{userId}</strong><br />{/if}
        <code>{groupedFingerprint(fingerprint)}</code>
      </p>
      <label>
        <span>{t("Passphrase")}</span>
        <!-- svelte-ignore a11y_autofocus -->
        <input type="password" bind:value autocomplete="off" autofocus />
      </label>
      <label class="check">
        <input type="checkbox" bind:checked={remember} />
        <span>{t("Remember until Tern closes")}</span>
      </label>
      <p class="hint">{t("Tern never saves your passphrase. It is kept in memory only.")}</p>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button type="submit" disabled={busy || !value}>{busy ? t("One moment…") : t("Unlock")}</button>
        <button type="button" class="secondary" disabled={busy} onclick={() => onDone(false)}>{t("Cancel")}</button>
      </div>
    </form>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 70;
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
  }
  p {
    margin: 0;
    color: var(--muted);
  }
  p.error {
    color: var(--danger);
  }
  .hint {
    font-size: 0.85em;
  }
  code {
    font-size: 0.9em;
    overflow-wrap: anywhere;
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
