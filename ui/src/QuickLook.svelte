<script lang="ts" module>
  import type { Attachment } from "./api";

  const TEXT_EXT = /\.(txt|md|csv|tsv|log|json|xml|ya?ml|toml|ini|conf|ics|vcf|eml|html?|css|rs|py|js|ts|sh)$/i;
  const DOC_EXT = /\.(docx|docm|dotx|xlsx|xlsm|pptx|pptm|odt|ods|odp|ott)$/i;

  /** Shown by a quick look in the app (Rust decides finally; PDFs have their viewer). */
  export function canQuickLook(a: Attachment): boolean {
    const type = a.mimeType.toLowerCase();
    const name = a.name ?? "";
    return (
      type.startsWith("image/") ||
      type.startsWith("text/") ||
      TEXT_EXT.test(name) ||
      DOC_EXT.test(name) ||
      type.includes("officedocument") ||
      type.startsWith("application/vnd.oasis.opendocument.")
    );
  }
</script>

<script lang="ts">
  // Quick look at a message's attachments (Space on an attachment, or its eye
  // button): images, text files, and the text of office documents, from Rust
  // (`attachment_preview`; nothing runs). ←/→ go through the attachments,
  // Space or Esc closes, like the Finder's Quick Look.
  import { attachmentPreview, toCommandError, type FilePreview } from "./api";
  import { modal } from "./dialog";
  import { fileSize } from "./format";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let {
    account,
    items,
    start,
    isRisky,
    isPdf,
    onSave,
    onPdf,
    onClose,
  }: {
    account: string;
    items: Attachment[];
    start: number;
    isRisky: (a: Attachment) => boolean;
    isPdf: (a: Attachment) => boolean;
    onSave: (a: Attachment) => void;
    onPdf: (a: Attachment) => void;
    onClose: () => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let at = $state(start);
  let cache = $state<Record<string, FilePreview | { kind: "error"; message: string } | null>>({});
  const a = $derived(items[at]);
  const shown = $derived(a ? cache[a.blobId] : undefined);

  $effect(() => {
    const cur = a;
    if (!cur || cur.blobId in cache || isRisky(cur) || isPdf(cur) || !canQuickLook(cur)) return;
    cache[cur.blobId] = null;
    attachmentPreview(account, cur.blobId, cur.name, cur.mimeType, cur.size)
      .then((p) => (cache[cur.blobId] = p))
      .catch((e) => (cache[cur.blobId] = { kind: "error", message: toCommandError(e).message }));
  });

  /** The dialog itself takes focus (not its first button), so Space closes it. */
  function focusSelf(node: HTMLElement) {
    node.focus();
  }

  function key(e: KeyboardEvent) {
    if (e.key === "ArrowRight" && items.length > 1) at = (at + 1) % items.length;
    else if (e.key === "ArrowLeft" && items.length > 1) at = (at - 1 + items.length) % items.length;
    else if (e.key === " " && !(e.target instanceof HTMLButtonElement)) onClose();
    else return;
    e.preventDefault();
  }
</script>

<svelte:window onkeydown={key} />

{#if a}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="viewer" onclick={(e) => e.target === e.currentTarget && onClose()}>
    <div class="frame" role="dialog" aria-modal="true" tabindex="-1" aria-label={a.name ?? t("attachment")} use:modal={{ onClose }} use:focusSelf>
      <div class="content" class:paper={shown?.kind === "text" || shown?.kind === "document"}>
        {#if isRisky(a)}
          <div class="empty"><Icon name="shieldAlert" size={40} /><p>{t("This file can run programs, so Tern doesn't open it.")}</p></div>
        {:else if isPdf(a)}
          <div class="empty">
            <Icon name="file" size={40} />
            <button class="primary" onclick={() => onPdf(a)}><Icon name="eye" size={16} />{t("View in Tern")}</button>
          </div>
        {:else if !canQuickLook(a) || shown?.kind === "none"}
          <div class="empty"><Icon name="file" size={40} /><p>{t("There's no preview for this kind of file.")}</p></div>
        {:else if !shown}
          <div class="empty"><p class="muted">{t("Loading preview…")}</p></div>
        {:else if shown.kind === "error"}
          <div class="empty"><p>{shown.message}</p></div>
        {:else if shown.kind === "image"}
          <img src={shown.dataUrl} alt={a.name ?? ""} />
        {:else}
          {#if shown.kind === "document"}<p class="note">{t("Only the text is shown; open the file for its layout.")}</p>{/if}
          <pre>{shown.text}</pre>
        {/if}
      </div>
      <div class="bar">
        <span class="name">{a.name ?? t("attachment")} · {fileSize(a.size)}</span>
        {#if items.length > 1}
          <button class="ghost" aria-label={t("Previous")} onclick={() => (at = (at - 1 + items.length) % items.length)}><Icon name="left" /></button>
          <span class="count">{at + 1} / {items.length}</span>
          <button class="ghost" aria-label={t("Next")} onclick={() => (at = (at + 1) % items.length)}><Icon name="right" /></button>
        {/if}
        <button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => onSave(a)}><Icon name="download" /></button>
        <button class="ghost" aria-label={t("Close")} onclick={onClose}><Icon name="close" /></button>
      </div>
    </div>
  </div>
{/if}

<style>
  .viewer {
    position: fixed;
    inset: 0;
    z-index: 90;
    display: grid;
    place-items: center;
    padding: 2rem;
    background: rgba(0, 0, 0, 0.75);
  }
  .frame {
    outline: none;
    display: grid;
    gap: 0.5rem;
    width: min(58rem, 100%);
    max-height: 100%;
  }
  .content {
    display: grid;
    place-items: center;
    min-height: 12rem;
    max-height: calc(var(--app-h, 100vh) - 8rem);
    overflow: auto;
    border-radius: var(--radius-sm);
  }
  .content.paper {
    display: block;
    /* WebKitGTK applies place-items to block layout too (shrink-wraps the text). */
    place-items: normal;
    background: var(--surface);
    color: var(--fg);
    border: 1px solid var(--border);
  }
  img {
    max-width: 100%;
    max-height: calc(var(--app-h, 100vh) - 8rem);
    object-fit: contain;
    border-radius: var(--radius-sm);
    background: #fff;
  }
  pre {
    margin: 0;
    padding: 1rem 1.2rem;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    font-size: 0.85rem;
    line-height: 1.5;
  }
  .note {
    margin: 0;
    padding: 0.5rem 1.2rem;
    border-bottom: 1px solid var(--border);
    color: var(--muted);
    font-size: 0.82rem;
  }
  .empty {
    display: grid;
    justify-items: center;
    gap: 0.8rem;
    padding: 2rem;
    border-radius: var(--radius-sm);
    background: var(--surface);
    color: var(--fg);
    text-align: center;
  }
  .empty p {
    margin: 0;
    max-width: 26rem;
  }
  .empty .primary {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.3rem 0.5rem;
    border-radius: 999px;
    background: var(--surface);
    color: var(--fg);
  }
  .name {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    padding: 0 0.4rem;
  }
  .count {
    color: var(--muted);
    font-variant-numeric: tabular-nums;
  }
  .muted {
    color: var(--muted);
  }
</style>
