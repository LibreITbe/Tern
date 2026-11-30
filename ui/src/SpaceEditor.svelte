<script lang="ts">
  // New / edit a space: its name and colour, who belongs to it (domains and single
  // addresses) and an optional folder in Files. Saved by the caller into the synced
  // preferences (Rust normalizes and drops what identifies nobody).
  import { FILES_CAPABILITY, listFileFolders, type FolderChoice, type Space } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { modal } from "./dialog";
  import { t } from "./i18n.svelte";
  import { CADENCES, cadenceLabel } from "./cadence";

  let {
    space,
    onSave,
    onDelete,
    onClose,
  }: {
    /** The space to edit (a new one has no `created` yet). */
    space: Space;
    onSave: (space: Space) => void;
    onDelete?: () => void;
    onClose: () => void;
  } = $props();

  const COLORS = ["#4f46e5", "#0d9488", "#e11d48", "#d97706", "#2563eb", "#16a34a", "#9333ea", "#64748b"];
  const FREE = ["gmail.com", "googlemail.com", "outlook.com", "hotmail.com", "live.com", "yahoo.com", "icloud.com", "proton.me", "protonmail.com", "gmx.com", "telenet.be", "skynet.be"];

  // svelte-ignore state_referenced_locally
  let name = $state(space.name);
  // svelte-ignore state_referenced_locally
  let color = $state(space.color || COLORS[0]);
  // svelte-ignore state_referenced_locally
  let domains = $state(space.domains.join("\n"));
  // svelte-ignore state_referenced_locally
  let addresses = $state(space.addresses.join("\n"));
  // svelte-ignore state_referenced_locally
  let folder = $state(space.folder);
  // svelte-ignore state_referenced_locally
  let cadence = $state(space.cadenceDays ?? 0);
  let confirmDelete = $state(false);
  let error = $state<string | null>(null);

  /** Own accounts with Files: where the space's folder can live. */
  const fileAccounts = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(FILES_CAPABILITY)));
  // svelte-ignore state_referenced_locally
  let folderAccount = $state(space.folder?.account ?? fileAccounts[0]?.key ?? "");
  let folders = $state<FolderChoice[]>([]);
  $effect(() => {
    const a = folderAccount;
    if (!a) return;
    listFileFolders(a)
      .then((f) => a === folderAccount && (folders = f))
      .catch(() => (folders = []));
  });

  const lines = (s: string) =>
    s
      .split(/[\n,;]+/)
      .map((x) => x.trim())
      .filter(Boolean);
  const domainList = $derived(lines(domains).map((d) => d.replace(/^@/, "").toLowerCase()));
  const freeTyped = $derived(domainList.filter((d) => FREE.includes(d)));

  function save(e: SubmitEvent) {
    e.preventDefault();
    error = null;
    if (!name.trim()) return void (error = t("Give the space a name."));
    if (!domainList.length && !lines(addresses).length) return void (error = t("Add at least one domain or address: that's how Tern knows who belongs to it."));
    onSave({
      ...space,
      name: name.trim(),
      color,
      domains: domainList.filter((d) => !FREE.includes(d)),
      // Shared mail domains (gmail.com …) are left out: they'd pull in strangers.
      addresses: lines(addresses).map((a) => a.toLowerCase()),
      folder,
      cadenceDays: cadence,
      created: space.created || Math.floor(Date.now() / 1000),
    });
  }

  function pickFolder(id: string) {
    if (!id) return void (folder = null);
    const f = folders.find((x) => x.id === id);
    folder = { account: folderAccount, id, name: f?.path.split("/").pop() || f?.path || id };
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="space-editor-title" use:modal={{ onClose }}>
   <form class="form" onsubmit={save}>
    <h2 id="space-editor-title">{space.created ? t("Edit space") : t("New space")}</h2>
    <label class="field">
      <span>{t("Name")}</span>
      <!-- svelte-ignore a11y_autofocus -->
      <input bind:value={name} placeholder={t("A client or project, e.g. Acme")} autofocus />
    </label>
    <div class="field">
      <span id="space-colour">{t("Colour")}</span>
      <div class="swatches" role="radiogroup" aria-labelledby="space-colour">
        {#each COLORS as c (c)}
          <button type="button" class="swatch" role="radio" aria-checked={color === c} aria-label={c} style:--c={c} onclick={() => (color = c)}></button>
        {/each}
      </div>
    </div>
    <label class="field">
      <span>{t("Domains")}</span>
      <textarea rows="2" bind:value={domains} placeholder="acme.com" spellcheck="false"></textarea>
      <small>{t("Everyone with an address at these domains belongs to the space (one per line).")}</small>
    </label>
    {#if freeTyped.length}
      <p class="warn">{t("{domain} is used by many unrelated people: add the person's address below instead.", { domain: freeTyped.join(", ") })}</p>
    {/if}
    <label class="field">
      <span>{t("Single addresses")}</span>
      <textarea rows="2" bind:value={addresses} placeholder="jan.peeters@gmail.com" spellcheck="false"></textarea>
      <small>{t("People who belong to it but write from another domain, e.g. a personal address.")}</small>
    </label>
    {#if fileAccounts.length}
      <div class="field">
        <span>{t("Folder in Files")}</span>
        <div class="row">
          {#if fileAccounts.length > 1}
            <select aria-label={t("Account")} bind:value={folderAccount} onchange={() => (folder = null)}>
              {#each fileAccounts as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
            </select>
          {/if}
          <select aria-label={t("Folder in Files")} value={folder?.account === folderAccount ? folder.id : ""} onchange={(e) => pickFolder(e.currentTarget.value)}>
            <option value="">{t("None")}</option>
            {#each folders.filter((f) => !f.path.startsWith(".tern")) as f (f.id)}<option value={f.id}>{f.path}</option>{/each}
          </select>
        </div>
        <small>{t("Its files show on the space's page.")}</small>
      </div>
    {/if}
    <label class="field">
      <span>{t("Keep in touch")}</span>
      <select bind:value={cadence}>
        {#each CADENCES as d (d)}<option value={d}>{cadenceLabel(d)}</option>{/each}
      </select>
      <small>{t("Today reminds you when there's been no mail with them for that long.")}</small>
    </label>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="actions">
      {#if onDelete}
        {#if confirmDelete}
          <button type="button" class="danger" onclick={onDelete}>{t("Delete space")}</button>
          <button type="button" class="secondary" onclick={() => (confirmDelete = false)}>{t("Cancel")}</button>
        {:else}
          <button type="button" class="ghost danger-text" onclick={() => (confirmDelete = true)}>{t("Delete…")}</button>
        {/if}
      {/if}
      <span class="spacer"></span>
      <button type="button" class="secondary" onclick={onClose}>{t("Cancel")}</button>
      <button type="submit">{t("Save")}</button>
    </div>
    {#if confirmDelete}<p class="hint">{t("Only the space goes; mail, files and contacts stay as they are.")}</p>{/if}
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
    padding: 1rem;
    background: rgba(8, 10, 18, 0.5);
  }
  .form {
    display: grid;
    gap: 0.8rem;
  }
  .box {
    width: min(34rem, 100%);
    max-height: 100%;
    overflow-y: auto;
    padding: 1.3rem 1.4rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  h2 {
    margin: 0;
    font-size: 1.2rem;
  }
  .field {
    display: grid;
    gap: 0.3rem;
  }
  .field > span {
    font-weight: 600;
    font-size: 0.92em;
  }
  small,
  .hint {
    color: var(--muted);
    font-size: 0.82em;
  }
  .hint {
    margin: 0;
  }
  textarea {
    font: inherit;
    resize: vertical;
  }
  .row {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .row select {
    flex: 1;
    min-width: 10rem;
  }
  .swatches {
    display: flex;
    flex-wrap: wrap;
    gap: 0.45rem;
  }
  .swatch {
    width: 1.6rem;
    height: 1.6rem;
    padding: 0;
    border-radius: 50%;
    background: var(--c);
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 3px transparent;
  }
  .swatch:hover {
    background: var(--c);
  }
  .swatch[aria-checked="true"] {
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 4px var(--c);
  }
  .warn {
    margin: 0;
    color: var(--danger);
    font-size: 0.88em;
  }
  .error {
    margin: 0;
    color: var(--danger);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
  }
  .spacer {
    flex: 1;
  }
</style>
