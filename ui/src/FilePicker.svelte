<script lang="ts">
  import { modal } from "./dialog";
  // Choose files from Files (for "Attach from Files" in the composer).
  import { FILES_CAPABILITY, listFiles, toCommandError, type FileNode, type FolderView } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { fileSize } from "./format";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let {
    initialAccount,
    onPick,
    onCancel,
  }: {
    /** Start in this account's files (the draft's), if it has any. */
    initialAccount: string;
    onPick: (account: string, ids: string[]) => void;
    onCancel: () => void;
  } = $props();

  const fileAccounts = $derived(accounts.list.filter((a) => a.capabilities.includes(FILES_CAPABILITY)));
  // svelte-ignore state_referenced_locally
  let account = $state(
    accounts.list.find((a) => a.key === initialAccount && a.capabilities.includes(FILES_CAPABILITY))?.key ??
      accounts.list.find((a) => a.capabilities.includes(FILES_CAPABILITY))?.key ??
      "",
  );
  let folder = $state<string | null>(null);
  let view = $state<FolderView>({ path: [], items: [] });
  let chosen = $state<FileNode[]>([]);
  let error = $state<string | null>(null);

  async function load() {
    try {
      view = await listFiles(account, folder);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  $effect(() => {
    void account;
    void folder;
    void load();
  });

  function toggle(n: FileNode) {
    chosen = chosen.some((c) => c.id === n.id) ? chosen.filter((c) => c.id !== n.id) : [...chosen, n];
  }

  function switchAccount(key: string) {
    account = key;
    folder = null;
    chosen = [];
  }

  const total = $derived(chosen.reduce((s, n) => s + n.size, 0));
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onCancel()}>
  <div class="picker" role="dialog" aria-modal="true" use:modal={{ onClose: onCancel }} aria-label={t("Attach from Files")}>
    <h2>{t("Attach from Files")}</h2>
    {#if fileAccounts.length > 1}
      <select aria-label={t("Account")} value={account} onchange={(e) => switchAccount(e.currentTarget.value)}>
        {#each fileAccounts as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
      </select>
    {/if}
    <nav class="crumbs" aria-label={t("Folder path")}>
      <button class="crumb" onclick={() => (folder = null)}><Icon name="cloud" size={15} />{t("Files")}</button>
      {#each view.path as p (p.id)}
        <span class="sep">/</span>
        <button class="crumb" onclick={() => (folder = p.id)}>{p.name}</button>
      {/each}
    </nav>
    <ul>
      {#each view.items as n (n.id)}
        <li>
          {#if n.isFolder}
            <button class="item" onclick={() => (folder = n.id)}>
              <span class="box spacer"></span><Icon name="folder" size={17} /><span class="name">{n.name}</span>
            </button>
          {:else}
            {@const on = chosen.some((c) => c.id === n.id)}
            <button class="item" class:on role="checkbox" aria-checked={on} onclick={() => toggle(n)}>
              <span class="box">{#if on}<Icon name="check" size={13} />{/if}</span>
              <Icon name="file" size={17} /><span class="name">{n.name}</span><span class="size">{fileSize(n.size)}</span>
            </button>
          {/if}
        </li>
      {:else}
        <li class="empty">{folder ? t("This folder is empty.") : t("No files yet.")}</li>
      {/each}
    </ul>
    {#if error}<p class="error">{error}</p>{/if}
    <div class="actions">
      <button disabled={!chosen.length} onclick={() => onPick(account, chosen.map((c) => c.id))}>
        {chosen.length ? t("Attach {n} ({size})", { n: chosen.length, size: fileSize(total) }) : t("Attach")}
      </button>
      <button class="secondary" onclick={onCancel}>{t("Cancel")}</button>
    </div>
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
  .picker {
    display: flex;
    flex-direction: column;
    gap: 0.6rem;
    width: min(30rem, 92vw);
    height: min(34rem, 85vh);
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
  select {
    align-self: flex-start;
  }
  .crumbs {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.1rem;
  }
  .crumb {
    padding: 0.25rem 0.45rem;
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
  ul {
    flex: 1;
    overflow-y: auto;
    list-style: none;
    margin: 0;
    padding: 0.3rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  .item {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.55rem;
    width: 100%;
    padding: 0.4rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .item:hover {
    background: var(--hover);
  }
  .item.on {
    background: var(--accent-soft);
  }
  .box {
    display: grid;
    place-items: center;
    width: 1rem;
    height: 1rem;
    flex-shrink: 0;
    border: 1px solid var(--border);
    border-radius: 4px;
    color: var(--accent);
  }
  .box.spacer {
    visibility: hidden;
  }
  .name {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .size {
    color: var(--muted);
    font-size: 0.85em;
  }
  .empty {
    padding: 2rem;
    text-align: center;
    color: var(--muted);
  }
  .actions {
    display: flex;
    gap: 0.5rem;
  }
</style>
