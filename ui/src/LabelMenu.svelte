<script lang="ts">
  // Pick labels for a conversation: every label with a check mark, plus a new one.
  // Toggling acts at once (queued, works offline); the menu stays open.
  import { untrack } from "svelte";
  import { modal } from "./dialog";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";
  import { LABEL_COLORS, keywordFor, labelName } from "./labels.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";

  let {
    x,
    y,
    active,
    onToggle,
    onClose,
  }: {
    x: number;
    y: number;
    /** Label keywords the conversation has now. */
    active: string[];
    onToggle: (keyword: string, value: boolean) => void;
    onClose: () => void;
  } = $props();

  // Local copy so the check marks follow the clicks before the list refreshes.
  let on = $state(new Set(untrack(() => active).map((k) => k.toLowerCase())));
  let naming = $state(false);
  let name = $state("");
  let el = $state<HTMLDivElement>();

  // Keep the menu inside the window.
  const left = $derived(Math.max(8, Math.min(x, window.innerWidth - 260)));
  const top = $derived(Math.max(8, Math.min(y, window.innerHeight - 60 - 36 * (prefs.value.labels.length + 2))));

  function toggle(keyword: string) {
    const value = !on.has(keyword);
    const next = new Set(on);
    if (value) next.add(keyword);
    else next.delete(keyword);
    on = next;
    onToggle(keyword, value);
  }

  async function create(ev: SubmitEvent) {
    ev.preventDefault();
    const n = name.trim();
    if (!n) return;
    const existing = prefs.value.labels.find((l) => l.name.toLowerCase() === n.toLowerCase());
    let keyword = existing?.keyword;
    if (!keyword) {
      keyword = keywordFor(n);
      const used = prefs.value.labels.length;
      const color = LABEL_COLORS[used % LABEL_COLORS.length];
      await updatePrefs({ labels: [...prefs.value.labels, { keyword, name: n, color }] });
    }
    naming = false;
    name = "";
    if (!on.has(keyword)) toggle(keyword);
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="catcher" onclick={onClose}></div>
<div class="label-menu" role="dialog" aria-label={t("Labels")} bind:this={el} style:left="{left}px" style:top="{top}px" use:modal={{ onClose }}>
  <div class="head">{t("Labels")}</div>
  {#each prefs.value.labels as l (l.keyword)}
    <button role="menuitemcheckbox" aria-checked={on.has(l.keyword)} onclick={() => toggle(l.keyword)}>
      <span class="swatch" style:--lc={l.color}></span>
      <span class="name">{labelName(l)}</span>
      {#if on.has(l.keyword)}<Icon name="check" size={15} />{/if}
    </button>
  {/each}
  <hr />
  {#if naming}
    <form onsubmit={create}>
      <!-- svelte-ignore a11y_autofocus -->
      <input bind:value={name} placeholder={t("Label name")} aria-label={t("Label name")} maxlength="40" autofocus />
      <button class="primary small" disabled={!name.trim()}>{t("Add")}</button>
    </form>
  {:else}
    <button onclick={() => (naming = true)}><Icon name="plus" size={15} /><span class="name">{t("New label…")}</span></button>
  {/if}
</div>

<style>
  .catcher {
    position: fixed;
    inset: 0;
    z-index: 70;
  }
  .label-menu {
    position: fixed;
    z-index: 71;
    display: grid;
    width: 15rem;
    max-height: calc(100vh - 1rem);
    overflow-y: auto;
    padding: 0.35rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background-color: var(--float-bg, var(--surface));
    backdrop-filter: blur(24px) saturate(1.4);
    box-shadow: var(--shadow-lg);
    color: var(--fg);
  }
  .head {
    padding: 0.35rem 0.55rem 0.2rem;
    color: var(--muted);
    font-size: 0.72em;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
  }
  button {
    justify-content: flex-start;
    gap: 0.6rem;
    min-width: 0;
    padding: 0.45rem 0.55rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 500;
  }
  button:hover,
  button:focus-visible {
    background: var(--hover);
  }
  .name {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: left;
  }
  .swatch {
    flex-shrink: 0;
    width: 0.7rem;
    height: 0.7rem;
    border-radius: 50%;
    background: var(--lc);
  }
  hr {
    width: 100%;
    margin: 0.25rem 0;
    border: 0;
    border-top: 1px solid var(--border);
  }
  form {
    display: flex;
    gap: 0.35rem;
    padding: 0.2rem;
  }
  form input {
    flex: 1;
    min-width: 0;
  }
  form button {
    justify-content: center;
    background: var(--primary-bg, var(--accent));
    color: #fff;
  }
</style>
