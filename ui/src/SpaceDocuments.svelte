<script lang="ts">
  // A space's documents: their attachments with the versions of one document
  // stacked ("Offerte v1", "Offerte v2", "offerte_final"), newest on top, so
  // "which version did we agree on?" has an answer. The newest versions can go
  // to the space's folder in Files (the same blob, nothing uploaded again).
  import { saveAttachment, saveAttachmentToFiles, toCommandError, type AttachmentRow, type Space } from "./api";
  import { fileSize, shortDate, displayName } from "./format";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { groupDocuments, spaceAttachments, type DocumentGroup } from "./spacematch";

  let {
    space,
    onOpenAttachment,
  }: {
    space: Space;
    onOpenAttachment: (row: AttachmentRow) => void;
  } = $props();

  let groups = $state<DocumentGroup[] | null>(null);
  let open = $state<Set<string>>(new Set());
  let filter = $state("");
  let notice = $state<string | null>(null);
  let busy = $state(false);

  $effect(() => {
    const s = $state.snapshot(space) as Space;
    groups = null;
    void spaceAttachments(s).then((rows) => {
      if (s.id === space.id) groups = groupDocuments(rows);
    });
  });

  const shown = $derived(
    (groups ?? []).filter((g) => !filter.trim() || g.versions.some((v) => (v.name ?? "").toLowerCase().includes(filter.trim().toLowerCase()))),
  );
  const folder = $derived(space.folder);

  function toggle(key: string) {
    const next = new Set(open);
    if (next.has(key)) next.delete(key);
    else next.add(key);
    open = next;
  }

  async function save(r: AttachmentRow) {
    notice = null;
    try {
      const path = await saveAttachment(r.account, r.blobId, r.name);
      if (path) notice = t("Saved to {path}", { path });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  /** The newest version of every document into the space's folder (same account only). */
  async function saveAllToFolder() {
    if (!folder || !groups) return;
    busy = true;
    notice = null;
    let saved = 0;
    let skipped = 0;
    for (const g of groups) {
      const r = g.versions[0];
      if (r.account !== folder.account) {
        skipped++;
        continue;
      }
      try {
        await saveAttachmentToFiles(r.account, r.blobId, r.name, r.mediaType, folder.id);
        saved++;
      } catch {
        skipped++;
      }
    }
    busy = false;
    notice = skipped
      ? t("{saved} saved to {folder}; {skipped} couldn't be (another account, or offline).", { saved, folder: folder.name, skipped })
      : tn("{n} document saved to {folder}.", "{n} documents saved to {folder}.", saved).replace("{folder}", folder.name);
  }
</script>

<div class="docs">
  <div class="bar">
    <input type="search" bind:value={filter} placeholder={t("Find a document")} aria-label={t("Find a document")} />
    {#if folder}
      <button class="secondary" disabled={busy || !groups?.length} onclick={() => void saveAllToFolder()}>
        <Icon name="cloud" size={15} />{t("Save the newest versions to {folder}", { folder: folder.name })}
      </button>
    {/if}
  </div>
  {#if notice}<p class="notice" role="status">{notice}</p>{/if}
  {#if groups === null}
    <p class="muted">{t("Loading…")}</p>
  {:else if !groups.length}
    <p class="muted">{t("No attachments from them in the mail saved on this device yet.")}</p>
  {:else}
    <p class="muted small">
      {tn("{n} document", "{n} documents", groups.length)} · {t("Versions of one document are stacked, the newest on top.")}
    </p>
    <ul class="list">
      {#each shown as g (g.key)}
        {@const top = g.versions[0]}
        <li class="doc" class:stacked={g.versions.length > 1}>
          <div class="main">
            <span class="ic"><Icon name="file" size={18} /></span>
            <button class="name" onclick={() => onOpenAttachment(top)} title={top.subject}>
              <strong>{top.name}</strong>
              <span class="muted small">
                {top.from ? displayName(top.from) : ""} · {shortDate(top.receivedAt)} · {fileSize(top.size)}
              </span>
            </button>
            {#if g.versions.length > 1}
              <button class="versions" aria-expanded={open.has(g.key)} onclick={() => toggle(g.key)}>
                {tn("{n} version", "{n} versions", g.versions.length)}<span class="chev" class:open={open.has(g.key)}><Icon name="chevron" size={13} /></span>
              </button>
              <span class="latest">{t("Latest")}</span>
            {/if}
            <button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => void save(top)}><Icon name="download" size={16} /></button>
          </div>
          {#if open.has(g.key)}
            <ol class="older">
              {#each g.versions.slice(1) as v (v.account + v.blobId)}
                <li>
                  <button class="name" onclick={() => onOpenAttachment(v)} title={v.subject}>
                    <span>{v.name}</span>
                    <span class="muted small">{v.from ? displayName(v.from) : ""} · {shortDate(v.receivedAt)} · {fileSize(v.size)}</span>
                  </button>
                  <button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => void save(v)}><Icon name="download" size={15} /></button>
                </li>
              {/each}
            </ol>
          {/if}
        </li>
      {/each}
    </ul>
  {/if}
</div>

<style>
  .docs {
    display: grid;
    gap: 0.7rem;
  }
  .bar {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
  .bar input {
    flex: 1;
    min-width: 12rem;
    max-width: 36rem;
  }
  .bar button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .muted {
    margin: 0;
    color: var(--muted);
  }
  .small {
    font-size: 0.82em;
  }
  .notice {
    margin: 0;
    color: var(--accent);
  }
  .list {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(24rem, 1fr));
    align-items: start;
    gap: 0.6rem 0.8rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .doc {
    position: relative;
    padding: 0.55rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 75%, transparent);
  }
  /* A stack: two paper edges peeking out below. */
  .doc.stacked {
    margin-bottom: 6px;
    box-shadow:
      0 3px 0 -1px color-mix(in srgb, var(--surface) 90%, var(--fg) 4%),
      0 3px 0 0 var(--border),
      0 6px 0 -1px color-mix(in srgb, var(--surface) 85%, var(--fg) 6%),
      0 6px 0 0 var(--border);
  }
  .main,
  .older li {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .ic {
    display: grid;
    place-items: center;
    flex: none;
    width: 2.1rem;
    height: 2.1rem;
    border-radius: 8px;
    background: color-mix(in srgb, var(--accent) 13%, transparent);
    color: var(--accent);
  }
  .name {
    display: grid;
    flex: 1;
    min-width: 0;
    padding: 0.1rem 0.3rem;
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: start;
  }
  .name > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .name:hover strong,
  .name:hover > span:first-child {
    text-decoration: underline;
  }
  .versions {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    padding: 0.15rem 0.55rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--fg);
    font-size: 0.8em;
    font-weight: 600;
  }
  .chev {
    display: inline-grid;
    transition: transform 0.15s;
  }
  .chev.open {
    transform: rotate(180deg);
  }
  .latest {
    padding: 0.1rem 0.5rem;
    border-radius: 999px;
    background: color-mix(in srgb, #16a34a 16%, transparent);
    color: color-mix(in srgb, #16a34a 75%, var(--fg));
    font-size: 0.75em;
    font-weight: 700;
  }
  .older {
    display: grid;
    gap: 0.15rem;
    margin: 0.45rem 0 0 2.7rem;
    padding: 0.4rem 0 0;
    border-top: 1px dashed var(--border);
    list-style: none;
  }
</style>
