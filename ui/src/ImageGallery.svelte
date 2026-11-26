<script lang="ts">
  // Image attachments in the reader: a row of thumbnails and a viewer with
  // previous / next (arrow keys) and Esc. Images come from Rust as checked
  // raster `data:` URLs (≤ 10 MB each), like images in the mail itself.
  import { galleryImage, type Attachment } from "./api";
  import { modal } from "./dialog";
  import { fileSize } from "./format";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let { account, images, onSave }: { account: string; images: Attachment[]; onSave: (a: Attachment) => void } = $props();

  let urls = $state<Record<string, string | null>>({});
  let open = $state<number | null>(null);

  $effect(() => {
    for (const a of images.slice(0, 12)) {
      if (a.blobId in urls) continue;
      urls[a.blobId] = null;
      void galleryImage(account, a.blobId, a.mimeType, a.size)
        .then((u) => (urls[a.blobId] = u))
        .catch(() => {});
    }
  });

  const shown = $derived(images.slice(0, 12).filter((a) => urls[a.blobId] !== undefined));
  function key(e: KeyboardEvent) {
    if (open === null) return;
    if (e.key === "ArrowRight") open = (open + 1) % shown.length;
    else if (e.key === "ArrowLeft") open = (open - 1 + shown.length) % shown.length;
  }
</script>

{#if shown.some((a) => urls[a.blobId])}
  <ul class="gallery" aria-label={t("Images")}>
    {#each shown as a, i (a.blobId)}
      {#if urls[a.blobId]}
        <li>
          <button title={a.name ?? t("image")} aria-label={t("View {name}", { name: a.name ?? t("image") })} onclick={() => (open = i)}>
            <img src={urls[a.blobId]} alt="" />
          </button>
        </li>
      {/if}
    {/each}
  </ul>
{/if}

{#if open !== null && shown[open] && urls[shown[open].blobId]}
  {@const a = shown[open]}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="viewer" onclick={(e) => e.target === e.currentTarget && (open = null)} onkeydown={key}>
    <div class="frame" role="dialog" aria-modal="true" aria-label={a.name ?? t("image")} use:modal={{ onClose: () => (open = null) }}>
      <img src={urls[a.blobId]} alt={a.name ?? ""} />
      <div class="bar">
        <span class="name">{a.name ?? t("image")} · {fileSize(a.size)}</span>
        {#if shown.length > 1}
          <button class="ghost" aria-label={t("Previous")} onclick={() => (open = (open! - 1 + shown.length) % shown.length)}><Icon name="left" /></button>
          <span class="count">{open + 1} / {shown.length}</span>
          <button class="ghost" aria-label={t("Next")} onclick={() => (open = (open! + 1) % shown.length)}><Icon name="right" /></button>
        {/if}
        <button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => onSave(a)}><Icon name="download" /></button>
        <button class="ghost" aria-label={t("Close")} onclick={() => (open = null)}><Icon name="close" /></button>
      </div>
    </div>
  </div>
{/if}

<style>
  .gallery {
    list-style: none;
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin: 0.6rem 0 0.2rem;
    padding: 0;
  }
  .gallery button {
    display: block;
    width: 7.5rem;
    height: 5.5rem;
    padding: 0;
    overflow: hidden;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface-2);
  }
  .gallery img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    transition: transform 0.15s var(--ease);
  }
  .gallery button:hover img {
    transform: scale(1.04);
  }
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
    display: grid;
    gap: 0.5rem;
    max-width: 100%;
    max-height: 100%;
  }
  .frame img {
    max-width: min(90vw, 100%);
    max-height: calc(100vh - 8rem);
    object-fit: contain;
    border-radius: var(--radius-sm);
    background: #fff;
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
</style>
