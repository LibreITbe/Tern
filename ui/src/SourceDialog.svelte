<script lang="ts">
  // "Show original": a message's headers and raw text, read-only, as plain text
  // (never rendered). Fetched from the server (transfer.rs `email_source`).
  import { emailSource, toCommandError, type EmailSource } from "./api";
  import { modal } from "./dialog";
  import { fileSize } from "./format";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let { account, emailId, subject, onSave, onClose }: { account: string; emailId: string; subject: string; onSave: () => void; onClose: () => void } =
    $props();

  let source = $state<EmailSource | null>(null);
  let error = $state<string | null>(null);
  let whole = $state(false);
  let copied = $state(false);

  $effect(() => {
    void emailSource(account, emailId)
      .then((s) => (source = s))
      .catch((e) => (error = toCommandError(e).message));
  });

  async function copy() {
    if (!source) return;
    await navigator.clipboard.writeText(whole ? source.text : source.headers).catch(() => {});
    copied = true;
    setTimeout(() => (copied = false), 1500);
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()} onkeydown={(e) => e.stopPropagation()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="source-title" use:modal={{ onClose }}>
    <header>
      <h2 id="source-title">{t("Original message")}<span>{subject || t("(no subject)")}</span></h2>
      <button class="ghost" aria-label={t("Close")} onclick={onClose}><Icon name="close" size={18} /></button>
    </header>
    <div class="bar">
      <div class="segmented" role="group" aria-label={t("Show")}>
        <button aria-pressed={!whole} onclick={() => (whole = false)}>{t("Headers")}</button>
        <button aria-pressed={whole} onclick={() => (whole = true)}>{t("Whole message")}</button>
      </div>
      {#if source}<span class="size">{fileSize(source.size)}</span>{/if}
      <span class="spacer"></span>
      <button class="secondary small" disabled={!source} onclick={() => void copy()}><Icon name={copied ? "check" : "file"} size={14} />{copied ? t("Copied") : t("Copy")}</button>
      <button class="secondary small" onclick={onSave}><Icon name="download" size={14} />{t("Save as .eml…")}</button>
    </div>
    {#if error}
      <p class="error" role="alert">{error}</p>
    {:else if !source}
      <p class="muted">{t("Loading…")}</p>
    {:else}
      {#if whole && source.truncated}<p class="muted">{t("Only the first 2 MB are shown. Save the message to see all of it.")}</p>{/if}
      <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
      <pre tabindex="0">{whole ? source.text : source.headers}</pre>
    {/if}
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
  .box {
    display: flex;
    flex-direction: column;
    gap: 0.7rem;
    width: min(60rem, 94vw);
    height: min(44rem, 88vh);
    padding: 1.1rem 1.2rem;
    border-radius: 16px;
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 1rem;
  }
  h2 {
    display: grid;
    margin: 0;
    font-size: 1.1rem;
    min-width: 0;
  }
  h2 span {
    color: var(--muted);
    font-size: 0.8em;
    font-weight: 400;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    flex-wrap: wrap;
  }
  .bar button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .spacer {
    flex: 1;
  }
  .size,
  .muted {
    color: var(--muted);
    font-size: 0.88em;
    margin: 0;
  }
  pre {
    flex: 1;
    min-height: 0;
    margin: 0;
    padding: 0.8rem;
    overflow: auto;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--fg) 4%, transparent);
    font-size: 0.82em;
    line-height: 1.45;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    user-select: text;
  }
  .error {
    color: var(--danger, #dc2626);
  }
</style>
