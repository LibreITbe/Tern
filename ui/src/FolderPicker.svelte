<script lang="ts">
  import { modal } from "./dialog";
  // Pick a folder in an account's Files (for "Move to" and "Save to Files").
  import { onMount } from "svelte";
  import { listFileFolders, toCommandError, type FolderChoice } from "./api";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let {
    account,
    title,
    action,
    exclude = [],
    onPick,
    onCancel,
  }: {
    account: string;
    title: string;
    /** Button text, e.g. "Move here". */
    action: string;
    /** Folders that can't be chosen (e.g. the ones being moved). */
    exclude?: string[];
    onPick: (parent: string | null) => void;
    onCancel: () => void;
  } = $props();

  let folders = $state<FolderChoice[]>([]);
  let chosen = $state<string | null>(null);
  let error = $state<string | null>(null);

  onMount(async () => {
    try {
      folders = await listFileFolders(account);
    } catch (e) {
      error = toCommandError(e).message;
    }
  });

  // Excluded folders and everything inside them.
  const blocked = $derived(
    new Set(
      folders
        .filter((f) => exclude.some((x) => f.id === x || f.path.startsWith(folders.find((g) => g.id === x)?.path + " / ")))
        .map((f) => f.id),
    ),
  );
  const depth = (f: FolderChoice) => f.path.split(" / ").length - 1;
  const leaf = (f: FolderChoice) => f.path.split(" / ").at(-1);
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onCancel()}>
  <div class="picker" role="dialog" aria-modal="true" use:modal={{ onClose: onCancel }} aria-label={title}>
    <h2>{title}</h2>
    <ul role="listbox" aria-label={t("Folders")}>
      <li>
        <button class:selected={chosen === null} role="option" aria-selected={chosen === null} onclick={() => (chosen = null)}>
          <Icon name="cloud" size={17} /><span>{t("Files (top level)")}</span>
        </button>
      </li>
      {#each folders as f (f.id)}
        <li>
          <button
            class:selected={chosen === f.id}
            role="option"
            aria-selected={chosen === f.id}
            disabled={blocked.has(f.id)}
            style:padding-left="{0.7 + (depth(f) + 1) * 1.1}rem"
            title={f.path}
            onclick={() => (chosen = f.id)}
            ondblclick={() => onPick(f.id)}
          >
            <Icon name="folder" size={17} /><span>{leaf(f)}</span>
          </button>
        </li>
      {/each}
    </ul>
    {#if error}<p class="error">{error}</p>{/if}
    <div class="actions">
      <button onclick={() => onPick(chosen)}>{action}</button>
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
    width: min(26rem, 92vw);
    max-height: min(32rem, 85vh);
    padding: 1.3rem 1.4rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  h2 {
    margin: 0 0 0.8rem;
    font-size: 1.1rem;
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
  li button {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.55rem;
    width: 100%;
    padding: 0.4rem 0.7rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  li button span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  li button:hover:not(:disabled) {
    background: var(--hover);
  }
  li button.selected {
    background: var(--accent-soft);
    font-weight: 600;
  }
  .actions {
    display: flex;
    gap: 0.5rem;
    margin-top: 1rem;
  }
</style>
