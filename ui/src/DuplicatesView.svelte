<script lang="ts">
  // Contacts › Duplicates: cards that are probably the same person, side by
  // side; pick the one to keep and merge (the others' details are added).
  import { mergeContacts, toCommandError, translateMessage, type Contact, type DuplicateGroup } from "./api";
  import { accountLabel, accountOf } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let { groups, several, onChanged }: { groups: DuplicateGroup[]; several: boolean; onChanged: () => void } = $props();

  const DISMISSED = "tern.notDuplicates";
  let dismissed = $state<string[]>(JSON.parse(localStorage.getItem(DISMISSED) ?? "[]"));
  const keyOf = (g: DuplicateGroup) => `${g.account}|${g.contacts.map((c) => c.id).sort().join(",")}`;
  const shown = $derived(groups.filter((g) => !dismissed.includes(keyOf(g))));

  /** The most complete card is kept unless the user picks another. */
  const score = (c: Contact) =>
    c.emails.length * 2 + c.phones.length * 2 + (c.organization ? 1 : 0) + (c.title ? 1 : 0) + (c.photo ? 2 : 0) + (c.birthday ? 1 : 0) + (c.note ? 1 : 0);
  let keep = $state<Record<string, string>>({});
  const kept = (g: DuplicateGroup) => keep[keyOf(g)] ?? [...g.contacts].sort((a, b) => score(b) - score(a))[0].id;

  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);

  async function merge(g: DuplicateGroup) {
    const k = keyOf(g);
    busy = k;
    error = null;
    try {
      const main = kept(g);
      await mergeContacts(
        g.account,
        main,
        g.contacts.map((c) => c.id).filter((id) => id !== main),
      );
      onChanged();
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = null;
    }
  }

  function notSame(g: DuplicateGroup) {
    dismissed = [...dismissed, keyOf(g)];
    localStorage.setItem(DISMISSED, JSON.stringify(dismissed));
  }

  const REASON: Record<DuplicateGroup["reason"], string> = {
    email: "Same email address",
    phone: "Same phone number",
    name: "Same name",
  };
</script>

<div class="dupes">
  <h1>{t("Duplicates")}</h1>
  <p class="hint">{t("Contacts that are probably the same person. Merging keeps one card and adds every address, number and detail of the others to it.")}</p>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  {#each shown as g (keyOf(g))}
    {@const k = keyOf(g)}
    <article class="group">
      <header>
        <strong>{t(REASON[g.reason])}</strong>
        {#if several}<span class="acc">· {accountLabel(accountOf(g.account))}</span>{/if}
      </header>
      <div class="cards" role="radiogroup" aria-label={t("Keep")}>
        {#each g.contacts as c (c.id)}
          <label class="card" class:kept={kept(g) === c.id}>
            <input type="radio" name={k} checked={kept(g) === c.id} onchange={() => (keep[k] = c.id)} />
            <span class="who">
              <Avatar address={{ name: c.displayName, email: c.emails[0]?.value || c.displayName }} size={32} />
              <strong>{c.displayName}</strong>
            </span>
            {#each c.emails as e (e.value)}<span class="line">{e.value}</span>{/each}
            {#each c.phones as p (p.value)}<span class="line">{p.value}</span>{/each}
            {#if c.title || c.organization}<span class="line">{[c.title, c.organization].filter(Boolean).join(" · ")}</span>{/if}
            {#if kept(g) === c.id}<span class="keep-tag">{t("Kept")}</span>{/if}
          </label>
        {/each}
      </div>
      <footer>
        <button disabled={busy !== null} onclick={() => void merge(g)}>
          <Icon name="contacts" size={15} />{busy === k ? t("Merging…") : tn("Merge {n} contact", "Merge {n} contacts", g.contacts.length)}
        </button>
        <button class="secondary" disabled={busy !== null} onclick={() => notSame(g)}>{t("Not the same person")}</button>
      </footer>
    </article>
  {:else}
    <p class="empty">{t("No duplicates found.")}</p>
  {/each}
</div>

<style>
  .dupes {
    display: grid;
    gap: 0.9rem;
    align-content: start;
    padding: 1.2rem 1.4rem;
    overflow-y: auto;
    height: 100%;
    box-sizing: border-box;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint,
  .empty {
    margin: 0;
    color: var(--muted);
  }
  .error {
    margin: 0;
    color: var(--danger, #dc2626);
  }
  .group {
    display: grid;
    gap: 0.6rem;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
  }
  .acc {
    color: var(--muted);
  }
  .cards {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(13rem, 1fr));
    gap: 0.5rem;
  }
  .card {
    position: relative;
    display: grid;
    gap: 0.2rem;
    align-content: start;
    padding: 0.6rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    cursor: pointer;
    font-size: 0.9em;
  }
  .card.kept {
    border-color: var(--accent);
    background: color-mix(in srgb, var(--accent) 8%, transparent);
  }
  .card input {
    position: absolute;
    opacity: 0;
    pointer-events: none;
  }
  .card:focus-within {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }
  .who {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin-bottom: 0.2rem;
  }
  .line {
    color: var(--muted);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .keep-tag {
    position: absolute;
    top: 0.5rem;
    right: 0.6rem;
    color: var(--accent);
    font-size: 0.8em;
    font-weight: 600;
  }
  footer {
    display: flex;
    gap: 0.5rem;
  }
  footer button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
</style>
