<script lang="ts">
  // A space's money: their bills and renewals from Bills & renewals (Rust
  // `money`, cache only), filtered to mail from the space's people. A line with
  // the year's total and what's still open, then the open bills and renewals.
  import { money, type BillRow, type Money, type RenewalRow, type Row, type Space } from "./api";
  import { dateFormat, lang, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { inSpace } from "./spacematch";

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
    rows: Row[];
    onOpen: (row: Row) => void;
    onSearch: (query: string, title: string) => void;
  } = $props();

  let data = $state<Money | null>(null);
  $effect(() => {
    void version;
    void money()
      .then((m) => (data = m))
      .catch(() => (data ??= { bills: [], renewals: [], unread: 0 }));
  });

  const theirs = <T extends BillRow | RenewalRow>(list: T[]) => list.filter((r) => r.from && inSpace(space, r.from.email));
  const bills = $derived(theirs(data?.bills ?? []).sort((a, b) => b.receivedAt - a.receivedAt));
  const renewals = $derived(theirs(data?.renewals ?? []));
  const year = new Date().getFullYear();
  const thisYear = $derived(bills.filter((b) => new Date(b.receivedAt * 1000).getFullYear() === year));
  const open = $derived(bills.filter((b) => !b.paid && b.amount !== null));
  /** Sums per currency ("€4,210 · $120"). */
  function sum(list: BillRow[]): string {
    const by = new Map<string, number>();
    for (const b of list) if (b.amount !== null) by.set(b.currency, (by.get(b.currency) ?? 0) + b.amount);
    return [...by].map(([c, n]) => fmt(n, c)).join(" · ");
  }
  const fmt = (cents: number, currency: string) =>
    new Intl.NumberFormat(lang.value === "nl" ? "nl-BE" : "en-GB", { style: "currency", currency }).format(cents / 100);
  const day = (s: string) => dateFormat({ day: "numeric", month: "short" }).format(new Date(s + "T12:00:00"));
  const today = new Date().toISOString().slice(0, 10);

  function openMail(r: BillRow | RenewalRow) {
    const row = rows.find((x) => x.account === r.account && x.threadId === r.threadId);
    if (row) onOpen(row);
    else onSearch(`subject:"${r.subject.replace(/"/g, "")}"`, r.subject);
  }
</script>

{#if data && (bills.length || renewals.length)}
  <article class="card">
    <h2><Icon name="wallet" size={15} />{t("Money with them")}</h2>
    <p class="sum">
      {#if thisYear.length}
        {tn("{n} bill this year", "{n} bills this year", thisYear.length)}{sum(thisYear) ? ` · ${sum(thisYear)}` : ""}
      {:else}
        {tn("{n} bill", "{n} bills", bills.length)}
      {/if}
    </p>
    {#if open.length}
      <p class="open">{tn("{n} still open", "{n} still open", open.length)} · {sum(open)}</p>
    {/if}
    <ul>
      {#each open.slice(0, 4) as b (b.account + b.emailId)}
        <li>
          <button onclick={() => openMail(b)} title={b.subject}>
            <span class="what">{b.invoiceNumber ?? b.subject}</span>
            <span class="amount">{b.amount !== null ? fmt(b.amount, b.currency) : ""}</span>
            {#if b.due}<span class="due" class:late={b.due < today}>{b.due < today ? t("was due {date}", { date: day(b.due) }) : t("due {date}", { date: day(b.due) })}</span>{/if}
          </button>
        </li>
      {/each}
      {#each renewals.slice(0, 3) as r (r.account + r.emailId)}
        <li>
          <button onclick={() => openMail(r)} title={r.subject}>
            <span class="what">{r.subject}</span>
            <span class="due">{r.cancelBy ? t("Cancel by {date}", { date: day(r.cancelBy) }) : r.automatic ? t("renews {date}", { date: day(r.date) }) : t("ends {date}", { date: day(r.date) })}</span>
          </button>
        </li>
      {/each}
    </ul>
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
  .sum {
    margin: 0;
    font-weight: 600;
  }
  .open {
    margin: 0.1rem 0 0.3rem;
    color: color-mix(in srgb, #d97706 85%, var(--fg));
    font-size: 0.88em;
    font-weight: 600;
  }
  ul {
    display: grid;
    gap: 0.1rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li button {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 0 0.5rem;
    width: 100%;
    padding: 0.3rem 0.4rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: left;
  }
  li button:hover {
    background: var(--hover);
  }
  .what {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .amount {
    font-weight: 600;
  }
  .due {
    grid-column: 1 / -1;
    color: var(--muted);
    font-size: 0.8em;
  }
  .due.late {
    color: var(--danger);
    font-weight: 600;
  }
</style>
