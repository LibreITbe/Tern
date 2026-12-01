<script lang="ts">
  // An image attachment full size, with previous / next over a list (arrow keys)
  // and Esc; used by the Attachments view. Pictures come from Rust as checked
  // raster `data:` URLs (`galleryImage`, ≤ 10 MB), like in the reader's gallery.
  import { galleryImage } from "./api";
  import { modal } from "./dialog";
  import { fileSize } from "./format";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  type Item = { account: string; blobId: string; mediaType: string; size: number; name: string | null };
  let {
    items,
    index,
    onClose,
    onSave,
  }: {
    items: Item[];
    index: number;
    onClose: () => void;
    onSave?: (i: Item) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let at = $state(index);
  let url = $state<string | null | undefined>(undefined);
  const item = $derived(items[at]);
  $effect(() => {
    const i = item;
    url = undefined;
    if (!i) return;
    void galleryImage(i.account, i.blobId, i.mediaType, i.size)
      .then((u) => {
        if (items[at] === i) url = u;
      })
      .catch(() => (url = null));
  });
  const step = (by: number) => (at = (at + by + items.length) % items.length);
  function key(e: KeyboardEvent) {
    if (e.key === "ArrowRight") step(1);
    else if (e.key === "ArrowLeft") step(-1);
  }
</script>

{#if item}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="viewer" onclick={(e) => e.target === e.currentTarget && onClose()} onkeydown={key}>
    <div class="frame" role="dialog" aria-modal="true" aria-label={item.name ?? t("image")} use:modal={{ onClose }}>
      {#if url}
        <img src={url} alt={item.name ?? ""} />
      {:else}
        <p class="wait">{url === null ? t("This image can't be shown.") : t("Loading…")}</p>
      {/if}
      <div class="bar">
        <span class="name">{item.name ?? t("image")} · {fileSize(item.size)}</span>
        {#if items.length > 1}
          <button class="ghost" aria-label={t("Previous")} onclick={() => step(-1)}><Icon name="left" /></button>
          <span class="count">{at + 1} / {items.length}</span>
          <button class="ghost" aria-label={t("Next")} onclick={() => step(1)}><Icon name="right" /></button>
        {/if}
        {#if onSave}<button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => onSave(item)}><Icon name="download" /></button>{/if}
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
    display: grid;
    justify-items: center;
    gap: 0.5rem;
    max-width: 100%;
    max-height: 100%;
  }
  .frame img {
    max-width: min(90vw, 100%);
    max-height: calc(var(--app-h, 100vh) - 8rem);
    object-fit: contain;
    border-radius: var(--radius-sm);
    background: #fff;
  }
  .wait {
    padding: 3rem;
    color: #fff;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.3rem;
    min-width: 18rem;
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
