<script lang="ts">
  // Mail › Orders & trips: the smart cards of recent order, delivery and
  // booking mail in one place: what's coming up first, then recent parcels
  // and orders, then the rest. Cached in Rust, refreshed in the background.
  import { onDestroy } from "svelte";
  import { listOrders, onAppEvent, type EventHint, type OrderRow } from "./api";
  import { shortDate } from "./format";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import SmartCards from "./SmartCards.svelte";

  let {
    onOpen,
    onEventFrom,
  }: {
    onOpen: (r: OrderRow) => void;
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
  } = $props();

  let rows = $state<OrderRow[] | null>(null);
  const load = () =>
    void listOrders()
      .then((r) => (rows = r))
      .catch(() => (rows = rows ?? []));
  load();
  const unlisten = onAppEvent((e) => {
    if (e.type === "ordersChanged") load();
  });
  onDestroy(() => void unlisten.then((f) => f()));

  const now = Date.now();
  const startOf = (r: OrderRow) =>
    Math.min(...r.cards.map((c) => (c.start ? Date.parse(c.start) : NaN)).filter((x) => !Number.isNaN(x)), Infinity);
  const sections = $derived.by(() => {
    const list = rows ?? [];
    const upcoming = list
      .filter((r) => startOf(r) !== Infinity && startOf(r) > now - 12 * 3600_000)
      .sort((a, b) => startOf(a) - startOf(b));
    const rest = list.filter((r) => !upcoming.includes(r));
    const recent = rest.filter((r) => r.receivedAt * 1000 > now - 45 * 86_400_000);
    const earlier = rest.filter((r) => !recent.includes(r));
    return [
      { title: "Coming up", rows: upcoming },
      { title: "Recent orders and parcels", rows: recent },
      { title: "Earlier", rows: earlier },
    ].filter((s) => s.rows.length);
  });
</script>

<section class="wide-view orders" aria-label={t("Orders & trips")}>
  <header class="bar">
    <div>
      <h1>{t("Orders & trips")}</h1>
      <p class="hint">{t("Bookings, orders and parcels from your mail, as the senders describe them. Not every shop includes this information.")}</p>
    </div>
  </header>
  <div class="scroll">
    {#if rows === null}
      <p class="placeholder">{t("Looking through your mail…")}</p>
    {:else if !rows.length}
      <p class="placeholder">{t("No orders, parcels or bookings found in the last six months. New ones show up here as they arrive.")}</p>
    {:else}
      {#each sections as s (s.title)}
        <h2>{t(s.title)}</h2>
        {#each s.rows as r (r.account + r.emailId)}
          <article class="entry">
            <div class="head">
              <span class="subject">{r.subject || t("(no subject)")}</span>
              <span class="meta">{r.from?.name ?? r.from?.email ?? ""} · {shortDate(r.receivedAt)}</span>
              <button class="ghost small" onclick={() => onOpen(r)}><Icon name="mail" size={14} />{t("Open message")}</button>
            </div>
            <SmartCards cards={r.cards} subject={r.subject} sender={r.from?.email ?? ""} onEvent={onEventFrom} />
          </article>
        {/each}
      {/each}
    {/if}
  </div>
</section>

<style>
  .bar {
    padding: 1.1rem 1.3rem 0.6rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint {
    margin: 0.2rem 0 0;
    color: var(--muted);
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 0.3rem 0.2rem 1.2rem;
  }
  .placeholder {
    margin: 2rem 1.3rem;
    color: var(--muted);
  }
  h2 {
    margin: 1rem 1.3rem 0.4rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  .entry {
    margin-bottom: 0.4rem;
  }
  .head {
    display: flex;
    align-items: baseline;
    gap: 0.6rem;
    margin: 0 1.1rem 0.35rem;
    min-width: 0;
  }
  .subject {
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    min-width: 0;
  }
  .meta {
    flex: none;
    color: var(--muted);
    font-size: 0.85em;
  }
  .head button {
    margin-left: auto;
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  /* Phone layout: the title is in the bar above (MailView). */
  :global(:root[data-compact]) h1 {
    display: none;
  }
</style>
