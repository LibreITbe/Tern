<script lang="ts">
  // Settings › Reading: labels (name, colour, remove, add) and saved searches
  // (rename, remove). Both are synced preferences; the labels' keywords stay on
  // the mail, so removing a label here only hides its name and colour.
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";
  import { LABEL_COLORS, keywordFor, labelName } from "./labels.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import type { LabelDef, SavedSearch } from "./api";

  let newName = $state("");
  let colorFor = $state<string | null>(null);

  const setLabels = (labels: LabelDef[]) => void updatePrefs({ labels });
  const setSearches = (savedSearches: SavedSearch[]) => void updatePrefs({ savedSearches });

  function rename(l: LabelDef, name: string) {
    const n = name.trim();
    if (!n || n === l.name) return;
    setLabels(prefs.value.labels.map((x) => (x === l ? { ...x, name: n } : x)));
  }

  function recolor(l: LabelDef, color: string) {
    colorFor = null;
    setLabels(prefs.value.labels.map((x) => (x === l ? { ...x, color } : x)));
  }

  function add(ev: SubmitEvent) {
    ev.preventDefault();
    const n = newName.trim();
    if (!n) return;
    let keyword = keywordFor(n);
    const used = new Set(prefs.value.labels.map((l) => l.keyword));
    for (let i = 2; used.has(keyword); i++) keyword = `${keywordFor(n)}_${i}`;
    setLabels([...prefs.value.labels, { keyword, name: n, color: LABEL_COLORS[prefs.value.labels.length % LABEL_COLORS.length] }]);
    newName = "";
  }
</script>

<h4>{t("Labels")}</h4>
<p class="hint">{t("Labels are stored on your mail server, so other devices and Thunderbird see them too. Removing a label here keeps it on the mail.")}</p>
<ul class="list labels">
  {#each prefs.value.labels as l (l.keyword)}
    <li>
      <span class="pick">
        <button class="swatch" style:--c={l.color} aria-label={t("Colour of {label}", { label: labelName(l) })} onclick={() => (colorFor = colorFor === l.keyword ? null : l.keyword)}></button>
        {#if colorFor === l.keyword}
          <span class="palette" role="radiogroup" aria-label={t("Colour of {label}", { label: labelName(l) })}>
            {#each LABEL_COLORS as c (c)}
              <button class="swatch" role="radio" aria-checked={l.color === c} aria-label={c} style:--c={c} onclick={() => recolor(l, c)}></button>
            {/each}
          </span>
        {/if}
      </span>
      <input value={labelName(l)} aria-label={t("Name of {label}", { label: labelName(l) })} maxlength="40" onchange={(e) => rename(l, e.currentTarget.value)} />
      <button class="ghost" aria-label={t("Remove {label}", { label: labelName(l) })} title={t("Remove")} onclick={() => setLabels(prefs.value.labels.filter((x) => x !== l))}><Icon name="trash" size={15} /></button>
    </li>
  {/each}
</ul>
<form class="add" onsubmit={add}>
  <input bind:value={newName} placeholder={t("New label")} aria-label={t("New label")} maxlength="40" />
  <button class="secondary" disabled={!newName.trim()}><Icon name="plus" size={15} />{t("Add")}</button>
</form>

<h4>{t("Saved searches")}</h4>
{#if prefs.value.savedSearches.length}
  <ul class="list labels">
    {#each prefs.value.savedSearches as s, i (i)}
      <li>
        <Icon name="search" size={15} />
        <input
          value={s.name}
          aria-label={t("Name of {label}", { label: s.name })}
          maxlength="60"
          onchange={(e) => e.currentTarget.value.trim() && setSearches(prefs.value.savedSearches.map((x) => (x === s ? { ...x, name: e.currentTarget.value.trim() } : x)))}
        />
        <code title={s.query}>{s.query}</code>
        <button class="ghost" aria-label={t("Remove {label}", { label: s.name })} title={t("Remove")} onclick={() => setSearches(prefs.value.savedSearches.filter((x) => x !== s))}><Icon name="trash" size={15} /></button>
      </li>
    {/each}
  </ul>
{:else}
  <p class="hint">{t("Search for something, then use + next to Results to keep it in the sidebar.")}</p>
{/if}

<style>
  .labels li {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .labels input {
    flex: 1;
    min-width: 0;
  }
  .pick {
    position: relative;
  }
  .swatch {
    width: 1.2rem;
    height: 1.2rem;
    padding: 0;
    border-radius: 50%;
    border: 2px solid color-mix(in srgb, var(--fg) 15%, transparent);
    background: var(--c);
  }
  .swatch[aria-checked="true"] {
    outline: 2px solid var(--fg);
    outline-offset: 1px;
  }
  .palette {
    position: absolute;
    top: 1.6rem;
    left: 0;
    z-index: 5;
    display: grid;
    grid-template-columns: repeat(5, 1.2rem);
    gap: 0.35rem;
    padding: 0.5rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  code {
    max-width: 14rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.85em;
  }
  .add {
    display: flex;
    gap: 0.5rem;
    margin: 0.4rem 0 0.8rem;
  }
  .add input {
    flex: 1;
    max-width: 18rem;
  }
</style>
