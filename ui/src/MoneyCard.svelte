<script lang="ts">
  // Today's "Bills & renewals": unpaid bills due within a week (or overdue up to
  // two months) and contracts to cancel within 30 days. From the cache only
  // (Rust `money`); the Bills & renewals page reads new mail.
  import { onDestroy } from "svelte";
  import { money, onAppEvent, type BillRow, type Money, type RenewalRow } from "./api";
  import Avatar from "./Avatar.svelte";
  import { displayName } from "./format";
  import { dateFormat, lang, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    count = $bindable(0),
    onOpen,
    onAll,
  }: {
    count?: number;
    onOpen: (to: { account: string; emailId: string; threadId: string }) => void;
    onAll: () => void;
  } = $props();

  let data = $state<Money | null>(null);
  const load = async () => (data = await money().catch(() => null));
  void load();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const unlisten = onAppEvent((e) => {
    if (e.type !== "synced" || !e.emails) return;
    clearTimeout(timer);
    timer = setTimeout(() => void load(), 5000);
  });
  onDestroy(() => {
    clearTimeout(timer);
    void unlisten.then((f) => f());
  });

  const hidden: string[] = JSON.parse(localStorage.getItem("tern.moneyHidden") ?? "[]");
  const today = new Date();
  const ymd = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  const plus = (days: number) => ymd(new Date(today.getTime() + days * 86_400_000));
  const days = (s: string) => Math.round((new Date(s + "T12:00:00").getTime() - new Date(ymd(today) + "T12:00:00").getTime()) / 86_400_000);
  const shownKey = (r: { account: string; emailId: string }) => `${r.account}|${r.emailId}`;
  const bills = $derived(
    (data?.bills ?? []).filter((b) => !b.paid && b.due && b.due <= plus(7) && b.due >= plus(-60) && !hidden.includes(shownKey(b))),
  );
  const renewals = $derived(
    (data?.renewals ?? []).filter((r) => (r.cancelBy ?? r.date) <= plus(30) && (r.cancelBy ?? r.date) >= plus(-7) && !hidden.includes(shownKey(r))),
  );
  $effect(() => {
    count = bills.length + renewals.length;
  });
  const total = $derived(bills.filter((b) => b.currency === "EUR").reduce((n, b) => n + (b.amount ?? 0), 0));
  const fmt = (cents: number, currency: string) =>
    new Intl.NumberFormat(lang.value === "nl" ? "nl-BE" : "en-GB", { style: "currency", currency }).format(cents / 100);
  const day = (s: string) => dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(s + "T12:00:00"));
  const when = (s: string) => {
    const n = days(s);
    return n < 0 ? tn("{n} day overdue", "{n} days overdue", -n) : n === 0 ? t("due today") : day(s);
  };
</script>

{#snippet row(r: BillRow | RenewalRow, main: string, sub: string, late: boolean)}
  <li>
    <Avatar address={r.from ?? undefined} size={28} />
    <button class="body" onclick={() => onOpen(r)}>
      <span class="top"><strong>{r.from ? displayName(r.from) : r.subject}</strong><span class="main">{main}</span></span>
      <span class="sub" class:late>{sub}</span>
    </button>
  </li>
{/snippet}

{#if count}
  <article class="card money">
    <h2>
      <Icon name="file" size={16} />{t("Bills & renewals")}
      <button class="ghost small all" onclick={onAll}>{t("All")}</button>
    </h2>
    {#if bills.length}
      <p class="sum">{tn("{n} bill due this week", "{n} bills due this week", bills.length)}{#if total} · {fmt(total, "EUR")}{/if}</p>
    {/if}
    <ul>
      {#each bills as b (shownKey(b))}
        {@render row(b, b.amount !== null ? fmt(b.amount, b.currency) : "", when(b.due!), days(b.due!) < 0)}
      {/each}
      {#each renewals as r (shownKey(r))}
        {@render row(
          r,
          r.automatic ? t("renews") : t("ends"),
          r.cancelBy ? t("Cancel by {date}", { date: day(r.cancelBy) }) : t("Ends {date}", { date: day(r.date) }),
          days(r.cancelBy ?? r.date) <= 7,
        )}
      {/each}
    </ul>
  </article>
{/if}

<style>
  .card {
    min-width: 0;
    padding: 0.9rem 1rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0 0 0.6rem;
    color: var(--muted);
    font-size: 0.8rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
  }
  h2 .all {
    margin-left: auto;
    text-transform: none;
    letter-spacing: 0;
  }
  .sum {
    margin: 0 0 0.4rem;
    font-weight: 600;
  }
  ul {
    display: grid;
    gap: 0.2rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    min-width: 0;
  }
  .body {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    flex: 1;
    min-width: 0;
    padding: 0.3rem 0.4rem;
    border: none;
    border-radius: var(--radius-sm);
    background: none;
    color: inherit;
    text-align: left;
    cursor: pointer;
  }
  .body:hover {
    background: var(--hover);
  }
  .top {
    display: flex;
    gap: 0.5rem;
    min-width: 0;
  }
  .top strong {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .main {
    flex: none;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
  .sub {
    color: var(--muted);
    font-size: 0.85em;
  }
  .sub.late {
    color: var(--danger);
    font-weight: 600;
  }
</style>
