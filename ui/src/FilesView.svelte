<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    createFileFolder,
    deleteFiles,
    downloadFile,
    FILES_CAPABILITY,
    listFiles,
    moveFiles,
    onAppEvent,
    previewFile,
    renameFile,
    toCommandError,
    uploadFileBytes,
    uploadFiles,
    type FileNode,
    type FilePreview,
    type FolderView,
  } from "./api";
  import { accountLabel, accounts, refreshQuota } from "./accounts.svelte";
  import FolderPicker from "./FolderPicker.svelte";
  import { fileSize, shortDate, usage } from "./format";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import { backLayer, compact } from "./compact.svelte";

  let { active }: { active: boolean } = $props();

  /** Dropped files bigger than this go through "Upload" (read from disk in Rust). */
  const MAX_DROP = 25 * 1024 * 1024;

  const fileAccounts = $derived(accounts.list.filter((a) => a.capabilities.includes(FILES_CAPABILITY)));
  const several = $derived(fileAccounts.length > 1);

  let account = $state<string>("");
  let folder = $state<string | null>(null);
  let view = $state<FolderView>({ path: [], items: [] });
  let selectedId = $state<string | null>(null);
  let preview = $state<FilePreview | null>(null);
  let previewing = $state(false);
  let renaming = $state<{ id: string; name: string } | null>(null);
  let newFolder = $state<string | null>(null);
  let confirmDelete = $state(false);
  let moving = $state(false);
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let dragging = $state(false);
  let token = 0;

  const online = $derived(accounts.statuses[account]?.state === "online");
  const selected = $derived(view.items.find((n) => n.id === selectedId) ?? null);

  // Phone layout: accounts in a drawer; a file's details cover the list.
  let drawer = $state(false);
  backLayer(() => selected && "details", () => {
    selectedId = null;
  });
  backLayer(() => drawer && "drawer", () => (drawer = false));
  const quota = $derived(accounts.quotas[account]);

  async function load() {
    if (!account) return;
    const req = ++token;
    try {
      const v = await listFiles(account, folder);
      if (req !== token) return;
      view = v;
      if (selectedId && !v.items.some((n) => n.id === selectedId)) selectedId = null;
    } catch (e) {
      // The folder may be gone (deleted elsewhere): back to the top.
      if (req === token && folder) {
        folder = null;
        void load();
      } else if (req === token) error = toCommandError(e).message;
    }
  }

  $effect(() => {
    // Pick the first account with files when shown (or when the list changes).
    if (active && (!account || !fileAccounts.some((a) => a.key === account))) {
      account = fileAccounts[0]?.key ?? "";
      folder = null;
      void load();
    }
  });

  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.files && e.account === account) void load();
  });
  onDestroy(() => {
    unlisten.then((f) => f());
  });

  function open(id: string | null, acc = account) {
    account = acc;
    folder = id;
    selectedId = null;
    preview = null;
    renaming = null;
    confirmDelete = false;
    notice = null;
    error = null;
    void load();
  }

  /** Show a file or folder (from the palette): its folder, with it selected. */
  export async function reveal(acc: string, parentId: string | null, id: string, isFolder: boolean) {
    if (isFolder) return open(id, acc);
    open(parentId, acc);
    // After the folder is listed: select the file (preview).
    for (let i = 0; i < 20 && !view.items.some((n) => n.id === id); i++) await new Promise((r) => setTimeout(r, 100));
    const node = view.items.find((n) => n.id === id);
    if (node) await select(node);
  }

  async function select(n: FileNode) {
    if (selectedId === n.id) return;
    selectedId = n.id;
    preview = null;
    confirmDelete = false;
    error = null;
    if (n.isFolder || !online) return;
    previewing = true;
    const id = n.id;
    try {
      const p = await previewFile(account, id);
      if (selectedId === id) preview = p;
    } catch {
      if (selectedId === id) preview = { kind: "none" };
    } finally {
      previewing = false;
    }
  }

  async function run(label: string, f: () => Promise<unknown>, done?: string) {
    busy = label;
    error = null;
    notice = null;
    try {
      await f();
      if (done) notice = done;
      void refreshQuota(account);
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = null;
    }
  }

  const upload = () =>
    run(t("Uploading…"), async () => {
      const names = await uploadFiles(account, folder);
      if (names.length) notice = names.length === 1 ? t("Uploaded {name}.", { name: names[0] }) : tn("Uploaded {n} file.", "Uploaded {n} files.", names.length);
    });

  function onDrop(e: DragEvent) {
    e.preventDefault();
    dragging = false;
    const files = [...(e.dataTransfer?.files ?? [])];
    if (!files.length || !online) return;
    void run(t("Uploading…"), async () => {
      for (const f of files) {
        if (f.size > MAX_DROP) throw { kind: "invalidInput", message: t("{name} is large: use Upload for files over 25 MB.", { name: f.name }) };
        await uploadFileBytes(account, folder, f.name, new Uint8Array(await f.arrayBuffer()));
      }
      notice = files.length === 1 ? t("Uploaded {name}.", { name: files[0].name }) : tn("Uploaded {n} file.", "Uploaded {n} files.", files.length);
    });
  }

  const createFolder = () => {
    const name = newFolder ?? "";
    newFolder = null;
    void run(t("Creating…"), () => createFileFolder(account, folder, name));
  };

  const commitRename = () => {
    if (!renaming) return;
    const { id, name } = renaming;
    renaming = null;
    if (name.trim() && name.trim() !== view.items.find((n) => n.id === id)?.name) void run(t("Renaming…"), () => renameFile(account, id, name));
  };

  const remove = () => {
    if (!selected) return;
    const n = selected;
    confirmDelete = false;
    selectedId = null;
    void run(t("Deleting…"), () => deleteFiles(account, [n.id]), t("{name} was deleted.", { name: n.name }));
  };

  const download = () => {
    if (!selected) return;
    const n = selected;
    void run(t("Downloading…"), async () => {
      const path = await downloadFile(account, n.id);
      if (path) notice = t("Saved to {path}", { path });
    });
  };

  function moveTo(parent: string | null) {
    moving = false;
    if (!selected) return;
    const n = selected;
    void run(t("Moving…"), () => moveFiles(account, [n.id], parent), t("{name} was moved.", { name: n.name }));
  }

  function onKeydown(e: KeyboardEvent) {
    if (!active || renaming || newFolder !== null || moving) return;
    const el = e.target as HTMLElement;
    if (el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName)) return;
    if (e.key === "Backspace" && view.path.length) {
      e.preventDefault();
      open(view.path.at(-2)?.id ?? null);
    } else if (e.key === "Enter" && selected?.isFolder) {
      e.preventDefault();
      open(selected.id);
    } else if (e.key === "Delete" && selected) {
      e.preventDefault();
      confirmDelete = true;
    } else if (e.key === "F2" && selected) {
      e.preventDefault();
      renaming = { id: selected.id, name: selected.name };
    }
  }

  // One Tab stop for the list (the selected row, else the first); arrows move.
  const focusIndex = $derived(Math.max(0, view.items.findIndex((n) => n.id === selectedId)));

  function onGridKey(e: KeyboardEvent) {
    if (renaming || !["ArrowDown", "ArrowUp", "Home", "End"].includes(e.key)) return;
    const rows = [...(e.currentTarget as HTMLElement).querySelectorAll<HTMLElement>(".row.item")];
    const at = rows.indexOf(document.activeElement as HTMLElement);
    const from = at < 0 ? focusIndex : at;
    const next =
      e.key === "Home" ? 0 : e.key === "End" ? rows.length - 1 : Math.min(Math.max(from + (e.key === "ArrowDown" ? 1 : -1), 0), rows.length - 1);
    if (next === at) return;
    e.preventDefault();
    rows[next]?.focus(); // selects it (onfocus)
  }

  function kind(n: FileNode): string {
    if (n.isFolder) return t("Folder");
    const ext = n.name.includes(".") ? n.name.split(".").pop()!.toUpperCase() : "";
    return ext ? t("{ext} file", { ext }) : (n.mediaType ?? t("File"));
  }

  function focusInput(el: HTMLInputElement) {
    el.focus();
    // Select the name without the extension.
    const dot = el.value.lastIndexOf(".");
    el.setSelectionRange(0, dot > 0 ? dot : el.value.length);
  }
</script>

<svelte:window onkeydown={onKeydown} />

<div class="layout" class:single={!several} class:drawer-open={compact.on && drawer} class:details-open={!!selected}>
  {#if compact.on && drawer}
    <button class="drawer-backdrop" aria-label={t("Close the list of accounts")} onclick={() => (drawer = false)}></button>
  {/if}
  {#if several}
    <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_noninteractive_element_interactions -->
    <aside class="accounts" onclick={(e) => (e.target as Element).closest("button") && (drawer = false)}>
      <h2>{t("Files")}</h2>
      {#each fileAccounts as a (a.key)}
        <button class="acc" class:selected={a.key === account} style:--acc={a.color} onclick={() => open(null, a.key)}>
          <span class="dot"></span>
          <span class="who">
            <span>{accountLabel(a)}</span>
            {#if accounts.quotas[a.key]}<small>{usage(accounts.quotas[a.key]!.used, accounts.quotas[a.key]!.limit)}</small>{/if}
          </span>
        </button>
      {/each}
    </aside>
  {/if}

  <section
    class="main"
    class:dragging
    aria-label={t("Files")}
    ondragover={(e) => {
      e.preventDefault();
      dragging = online;
    }}
    ondragleave={(e) => {
      if (e.currentTarget === e.target) dragging = false;
    }}
    ondrop={onDrop}
  >
    <header class="bar">
      {#if compact.on && several}
        <button class="ghost drawer-button" aria-label={t("Accounts")} title={t("Accounts")} onclick={() => (drawer = true)}>
          <Icon name="menu" size={20} />
        </button>
      {/if}
      <nav class="crumbs" aria-label={t("Folder path")}>
        <button class="crumb" onclick={() => open(null)}><Icon name="cloud" size={16} />{several ? accountLabel(accounts.list.find((a) => a.key === account)) : t("Files")}</button>
        {#each view.path as p (p.id)}
          <span class="sep">/</span>
          <button class="crumb" onclick={() => open(p.id)}>{p.name}</button>
        {/each}
      </nav>
      <span class="spacer"></span>
      {#if busy}<span class="busy" role="status">{busy}</span>{/if}
      <button class="secondary" disabled={!online} title={online ? t("New folder") : t("Connect to change files")} onclick={() => (newFolder = "")}>
        <Icon name="folderPlus" size={16} />{t("New folder")}
      </button>
      <button disabled={!online} title={online ? t("Upload files (or drop them here)") : t("Connect to upload")} onclick={upload}>
        <Icon name="upload" size={16} />{t("Upload")}
      </button>
    </header>

    {#if !online && account}
      <p class="status" role="status"><Icon name="offline" size={14} /> {t("Offline: showing the saved list. Changes and downloads need a connection.")}</p>
    {/if}
    {#if error}<p class="error pad" role="alert">{error}</p>{/if}
    {#if notice}<p class="ok pad" role="status">{notice}</p>{/if}

    <!-- svelte-ignore a11y_interactive_supports_focus -->
    <div class="table" role="grid" aria-label={t("Folder contents")} onkeydown={onGridKey}>
      <div class="row head" role="row">
        <span role="columnheader">{t("Name")}</span><span role="columnheader">{t("Size")}</span><span role="columnheader">{t("Modified")}</span>
      </div>
      {#if newFolder !== null}
        <div class="row" role="row">
          <span class="name"><Icon name="folder" size={18} />
            <!-- svelte-ignore a11y_autofocus -->
            <input
              bind:value={newFolder}
              autofocus
              placeholder={t("Folder name")}
              aria-label={t("New folder name")}
              onkeydown={(e) => {
                if (e.key === "Enter") createFolder();
                if (e.key === "Escape") newFolder = null;
              }}
              onblur={() => (newFolder?.trim() ? createFolder() : (newFolder = null))}
            />
          </span>
          <span></span><span></span>
        </div>
      {/if}
      {#each view.items as n, i (n.id)}
        <!-- svelte-ignore a11y_click_events_have_key_events -->
        <div
          class="row item"
          class:selected={n.id === selectedId}
          role="row"
          tabindex={i === focusIndex ? 0 : -1}
          onfocus={() => selectedId !== n.id && select(n)}
          aria-selected={n.id === selectedId}
          onclick={() => select(n)}
          ondblclick={() => n.isFolder && open(n.id)}
        >
          <span class="name" role="gridcell" class:folder={n.isFolder}>
            <Icon name={n.isFolder ? "folder" : "file"} size={18} />
            {#if renaming?.id === n.id}
              <input
                bind:value={renaming.name}
                use:focusInput
                aria-label={t("New name")}
                onclick={(e) => e.stopPropagation()}
                onkeydown={(e) => {
                  if (e.key === "Enter") commitRename();
                  if (e.key === "Escape") renaming = null;
                }}
                onblur={commitRename}
              />
            {:else}
              <span class="label">{n.name}</span>
            {/if}
          </span>
          <span class="muted" role="gridcell">{n.isFolder ? "" : fileSize(n.size)}</span>
          <span class="muted" role="gridcell">{n.modified ? shortDate(n.modified) : ""}</span>
        </div>
      {:else}
        {#if newFolder === null}
          <div class="empty">
            <Icon name="cloud" size={44} />
            <p>{folder ? t("This folder is empty.") : t("No files yet.")}</p>
            {#if online}<p class="tip">{t("Drop files here, or use Upload.")}</p>{/if}
          </div>
        {/if}
      {/each}
    </div>
    {#if dragging}<div class="drop-hint">{t("Drop to upload into {folder}", { folder: view.path.at(-1)?.name ?? t("Files") })}</div>{/if}
    {#if quota && !several}
      <footer class="quota">{t("{usage} used", { usage: usage(quota.used, quota.limit) })}</footer>
    {/if}
  </section>

  <aside class="details">
    {#if compact.on && selected}
      <div class="phone-back">
        <button class="ghost" onclick={() => (selectedId = null)}><Icon name="left" size={16} /><span>{t("Back to the list")}</span></button>
      </div>
    {/if}
    {#if selected}
      {@const n = selected}
      <div class="info">
        <div class="preview">
          {#if n.isFolder}
            <Icon name="folder" size={64} />
          {:else if previewing}
            <span class="muted">{t("Loading preview…")}</span>
          {:else if preview?.kind === "image"}
            <img src={preview.dataUrl} alt={t("Preview of {name}", { name: n.name })} />
          {:else if preview?.kind === "text"}
            <pre>{preview.text}</pre>
          {:else}
            <Icon name="file" size={64} />
          {/if}
        </div>
        <h3 title={n.name}>{n.name}</h3>
        <dl>
          <dt>{t("Kind")}</dt><dd>{kind(n)}</dd>
          {#if !n.isFolder}<dt>{t("Size")}</dt><dd>{fileSize(n.size)}</dd>{/if}
          {#if n.modified}<dt>{t("Modified")}</dt><dd>{shortDate(n.modified)}</dd>{/if}
        </dl>
        <div class="actions">
          {#if n.isFolder}
            <button onclick={() => open(n.id)}>{t("Open")}</button>
          {:else}
            <button disabled={!online} onclick={download}><Icon name="download" size={16} />{t("Download")}</button>
          {/if}
          <button class="secondary" disabled={!online} onclick={() => (renaming = { id: n.id, name: n.name })}>{t("Rename")}</button>
          <button class="secondary" disabled={!online} onclick={() => (moving = true)}>{t("Move…")}</button>
          {#if confirmDelete}
            <button class="danger" onclick={remove}>{n.isFolder ? t("Delete folder and contents?") : t("Delete for good?")}</button>
            <button class="secondary" onclick={() => (confirmDelete = false)}>{t("Cancel")}</button>
          {:else}
            <button class="ghost" aria-label={t("Delete")} title={t("Delete")} disabled={!online} onclick={() => (confirmDelete = true)}><Icon name="trash" size={18} /></button>
          {/if}
        </div>
        {#if confirmDelete}<p class="warn">{t("Files have no trash: this can't be undone.")}</p>{/if}
      </div>
    {:else}
      <div class="placeholder">
        <Icon name="file" size={48} />
        <p>{t("Select a file to see it here.")}</p>
      </div>
    {/if}
  </aside>
</div>

{#if moving && selected}
  <FolderPicker
    {account}
    title={t("Move {name}", { name: selected.name })}
    action={t("Move here")}
    exclude={selected.isFolder ? [selected.id] : []}
    onPick={moveTo}
    onCancel={() => (moving = false)}
  />
{/if}

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(11rem, 14rem) 1fr minmax(16rem, 22rem);
    height: var(--app-h, 100vh);
    background: var(--bg);
  }
  .layout.single {
    grid-template-columns: 1fr minmax(16rem, 22rem);
  }
  .accounts {
    display: flex;
    flex-direction: column;
    gap: 2px;
    padding: 0 0.6rem;
    background: var(--sidebar);
  }
  .accounts h2 {
    margin: 0;
    padding: 1.1rem 0.5rem 0.8rem;
    font-size: 1.1rem;
  }
  .acc {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.6rem;
    padding: 0.5rem 0.7rem;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: left;
  }
  .acc:hover {
    background: var(--hover);
  }
  .acc.selected {
    background: var(--accent-soft);
    font-weight: 600;
  }
  .dot {
    width: 0.55rem;
    height: 0.55rem;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--acc);
  }
  .who {
    display: grid;
    min-width: 0;
  }
  .who span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who small {
    color: var(--faint);
    font-weight: normal;
  }
  .main {
    position: relative;
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
    margin: 0.5rem 0;
    border: 1px solid var(--pane-border);
    border-right: 0;
    border-radius: var(--radius) 0 0 var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
  }
  .layout.single .main {
    margin-left: 0.5rem;
  }
  .main.dragging {
    box-shadow: inset 0 0 0 2px var(--accent);
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.7rem 0.9rem;
    border-bottom: 1px solid var(--border);
  }
  .crumbs {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.1rem;
    min-width: 0;
  }
  .crumb {
    padding: 0.3rem 0.5rem;
    background: transparent;
    color: var(--fg);
    font-weight: 600;
  }
  .crumb:hover {
    background: var(--hover);
  }
  .sep {
    color: var(--faint);
  }
  .spacer {
    flex: 1;
  }
  .busy {
    color: var(--muted);
    font-size: 0.88em;
  }
  .status {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin: 0.5rem 0.9rem 0;
    padding: 0.45rem 0.75rem;
    border-radius: var(--radius-sm);
    background: var(--surface-2);
    border: 1px solid var(--border);
    color: var(--muted);
    font-size: 0.85em;
  }
  .pad {
    margin: 0.5rem 0.9rem 0;
  }
  .table {
    flex: 1;
    overflow-y: auto;
    padding: 0.4rem 0.5rem 1rem;
  }
  .row {
    display: grid;
    grid-template-columns: minmax(0, 1fr) 6rem 7rem;
    align-items: center;
    gap: 0.8rem;
    padding: 0.45rem 0.6rem;
    border-radius: var(--radius-sm);
  }
  .row.head {
    color: var(--faint);
    font-size: 0.78em;
    font-weight: 600;
    letter-spacing: 0.03em;
    text-transform: uppercase;
  }
  .row.item {
    cursor: default;
    user-select: none;
  }
  .row.item:hover {
    background: var(--hover);
  }
  .row.item.selected {
    background: var(--selected);
  }
  .name {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    min-width: 0;
    color: var(--muted);
  }
  .name.folder {
    color: var(--accent);
  }
  .label {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--fg);
  }
  .name input {
    flex: 1;
    padding: 0.2rem 0.45rem;
  }
  .muted {
    color: var(--muted);
    font-size: 0.88em;
  }
  .empty {
    display: grid;
    justify-items: center;
    gap: 0.2rem;
    padding: 4rem 1rem;
    color: var(--faint);
  }
  .empty p {
    margin: 0;
    color: var(--muted);
  }
  .empty .tip {
    font-size: 0.85em;
    color: var(--faint);
  }
  .drop-hint {
    position: absolute;
    left: 50%;
    bottom: 1.5rem;
    transform: translateX(-50%);
    padding: 0.5rem 1rem;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-fg);
    font-weight: 600;
    pointer-events: none;
  }
  .quota {
    padding: 0.5rem 1rem;
    border-top: 1px solid var(--border);
    color: var(--faint);
    font-size: 0.8em;
  }
  .details {
    min-width: 0;
    min-height: 0;
    overflow-y: auto;
    margin: 0.5rem 0.5rem 0.5rem 0;
    border: 1px solid var(--pane-border);
    border-radius: 0 var(--radius) var(--radius) 0;
    background: var(--well);
    box-shadow: var(--pane-shadow);
  }
  .info {
    padding: 1.1rem;
  }
  .preview {
    display: grid;
    place-items: center;
    min-height: 9rem;
    max-height: 22rem;
    overflow: hidden;
    border-radius: var(--radius-sm);
    background: var(--surface);
    border: 1px solid var(--border);
    color: var(--faint);
  }
  .preview img {
    max-width: 100%;
    max-height: 22rem;
    object-fit: contain;
  }
  .preview pre {
    align-self: start;
    justify-self: stretch;
    margin: 0;
    padding: 0.7rem;
    overflow: auto;
    max-height: 22rem;
    font-size: 0.8em;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    color: var(--fg);
    user-select: text;
  }
  h3 {
    margin: 0.9rem 0 0.4rem;
    font-size: 1.05rem;
    overflow-wrap: anywhere;
  }
  dl {
    display: grid;
    grid-template-columns: max-content 1fr;
    gap: 0.25rem 0.8rem;
    margin: 0 0 0.9rem;
    font-size: 0.88em;
  }
  dt {
    color: var(--muted);
  }
  dd {
    margin: 0;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .warn {
    margin: 0.6rem 0 0;
    color: var(--danger);
    font-size: 0.85em;
  }
  .placeholder {
    display: grid;
    place-items: center;
    align-content: center;
    gap: 0.3rem;
    height: 100%;
    color: var(--faint);
  }
  .placeholder p {
    margin: 0;
    color: var(--muted);
  }
  /* Phone layout: the folder or a file's details, one at a time; no date column. */
  :global(:root[data-compact]) .layout > .main,
  :global(:root[data-compact]) .layout > .details {
    grid-area: 1 / 1;
    min-height: 0;
  }
  :global(:root[data-compact]) .layout.details-open > .main,
  :global(:root[data-compact]) .layout:not(.details-open) > .details {
    display: none;
  }
  :global(:root[data-compact]) .row {
    grid-template-columns: minmax(0, 1fr) 5rem;
  }
  :global(:root[data-compact]) .row > :nth-child(3) {
    display: none;
  }
  :global(:root[data-compact]) .bar {
    flex-wrap: wrap;
  }
</style>
