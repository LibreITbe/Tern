<script lang="ts">
  // Agreements in mail with a space: sentences that record what was settled
  // ("As agreed, the price is €4,200", "Zoals afgesproken leveren we op 12
  // januari"), from the mail text on this device (`space_agreements`, last year).
  // Newest first; a search narrows them; clicking opens the conversation.
  import { spaceAgreements, type Row, type Space, type SpaceAgreement } from "./api";
  import { displayName, shortDate } from "./format";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    space,
    rows,
    onOpen,
    onSearch,
    version = "",
  }: {
    space: Space;
    /** Changes when the space's mail changes (reloads). */
    version?: string;
    /** The space's conversations (to open the agreement's one). */
    rows: Row[];
    onOpen: (row: Row) => void;
    onSearch: (query: string, title: string) => void;
  } = $props();

  let list = $state<SpaceAgreement[] | null>(null);
  let filter = $state("");
  let all = $state(false);

  let shownFor = "";
  $effect(() => {
    const s = $state.snapshot(space) as Space;
    void version;
    // A new space starts empty; the same one reloads quietly.
    if (shownFor !== s.id) {
      list = null;
      all = false;
    }
    shownFor = s.id;
    void spaceAgreements(s)
      .then((a) => s.id === space.id && (list = a))
      .catch(() => (list = []));
  });

  const fold = (s: string) => s.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase();
  const matching = $derived.by(() => {
    const words = fold(filter).split(/\s+/).filter(Boolean);
    return (list ?? []).filter((a) => words.every((w) => fold(`${a.text} ${a.subject}`).includes(w)));
  });
  const shown = $derived(all || filter.trim() ? matching : matching.slice(0, 5));

  function openMail(a: SpaceAgreement) {
    const row = rows.find((r) => r.account === a.account && r.threadId === a.threadId);
    if (row) onOpen(row);
    else onSearch(`subject:"${a.subject.replace(/"/g, "")}"`, a.subject);
  }
</script>

{#if list === null || list.length}
  <article class="card">
    <h2>
      <Icon name="handshake" size={15} />{t("Agreements")}
      {#if list && list.length > 5}
        <input class="find" type="search" bind:value={filter} placeholder={t("Find")} aria-label={t("Find an agreement")} />
      {/if}
    </h2>
    {#if list === null}
      <p class="muted">{t("Loading…")}</p>
    {:else}
      {#if !matching.length}<p class="muted">{t("Nothing found.")}</p>{/if}
      <ul>
        {#each shown as a (a.account + a.emailId + a.text)}
          <li class:mine={a.mine}>
            <p class="who">
              {a.mine ? t("You") : a.from ? displayName(a.from) : t("They")}
              <span class="muted">· {shortDate(a.at)}</span>
            </p>
            <button class="text" onclick={() => openMail(a)} title={a.subject}>“{a.text}”</button>
          </li>
        {/each}
      </ul>
      {#if !filter.trim() && matching.length > 5}
        <button class="link more" onclick={() => (all = !all)}>{all ? t("Show fewer") : t("Show all {n}", { n: matching.length })}</button>
      {/if}
    {/if}
  </article>
{/if}

<style>
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card h2 {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 0 0.5rem;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .find {
    width: 12rem;
    margin-left: auto;
    padding: 0.2rem 0.5rem;
    font-size: 0.95em;
    letter-spacing: 0;
    text-transform: none;
  }
  ul {
    display: grid;
    gap: 0.2rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li {
    display: grid;
    gap: 0.1rem;
    padding: 0.4rem 0.55rem;
    border-left: 3px solid color-mix(in srgb, #0d9488 60%, transparent);
    border-radius: var(--radius-sm);
  }
  li.mine {
    border-left-color: var(--accent);
  }
  .who {
    margin: 0;
    font-size: 0.82em;
    font-weight: 600;
  }
  .muted {
    margin: 0;
    color: var(--muted);
    font-weight: 400;
  }
  .text {
    justify-content: flex-start;
    padding: 0;
    background: none;
    color: var(--fg);
    font-style: italic;
    font-weight: 400;
    text-align: left;
    white-space: normal;
  }
  .text:hover {
    text-decoration: underline;
  }
  .link {
    padding: 0;
    background: none;
    color: var(--accent);
  }
  .more {
    margin-top: 0.4rem;
  }
</style>
