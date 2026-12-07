<script lang="ts">
  // Today's "Arriving today": parcels and orders due today, and trips that start
  // today (flight, train, bus, hotel check-in, car pick-up, restaurant, event),
  // from Orders & trips (`list_orders`, cached; the list refreshes itself).
  import { onDestroy } from "svelte";
  import { listOrders, onAppEvent, type CardKind, type OrderRow, type SmartCard } from "./api";
  import { t } from "./i18n.svelte";
  import TodayCard from "./TodayCard.svelte";

  let {
    count = $bindable(0),
    onOpen,
  }: {
    count?: number;
    onOpen: (to: { account: string; emailId: string; threadId: string }) => void;
  } = $props();

  let rows = $state<OrderRow[]>([]);
  // The cached list at once; `list_orders` then refreshes in the background and
  // says so with `ordersChanged`.
  const load = () =>
    void listOrders()
      .then((r) => (rows = r))
      .catch(() => {});
  load();
  const unlisten = onAppEvent((e) => {
    if (e.type === "ordersChanged") load();
  });
  onDestroy(() => void unlisten.then((f) => f()));

  const ymd = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  const today = ymd(new Date());
  /** The card's local day ("YYYY-MM-DD"): a date as written, a time in this computer's zone. */
  function dayOf(iso: string | null): string | null {
    if (!iso) return null;
    if (!iso.includes("T")) return iso.slice(0, 10);
    const ms = Date.parse(iso);
    return Number.isNaN(ms) ? null : ymd(new Date(ms));
  }
  const timeOf = (iso: string | null) =>
    iso && iso.includes("T") && !Number.isNaN(Date.parse(iso))
      ? new Date(Date.parse(iso)).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
      : "";

  interface Item {
    row: OrderRow;
    card: SmartCard;
    what: string;
    checkout: boolean;
  }
  const items = $derived.by((): Item[] => {
    const out: Item[] = [];
    for (const row of rows)
      for (const card of row.cards) {
        // Deliveries come as a window (expected from / until): today inside it counts.
        const delivery = card.kind === "parcel" || card.kind === "order";
        const from = dayOf(card.start) ?? (delivery ? dayOf(card.end) : null);
        const until = delivery ? (dayOf(card.end) ?? from) : from;
        if (from && until && from <= today && today <= until) out.push({ row, card, what: label(card.kind, false), checkout: false });
        else if ((card.kind === "hotel" || card.kind === "rentalCar") && dayOf(card.end) === today)
          out.push({ row, card, what: label(card.kind, true), checkout: true });
      }
    const at = (i: Item) => (i.checkout ? i.card.end : (i.card.start ?? i.card.end)) ?? "";
    return out.sort((a, b) => at(a).localeCompare(at(b))).slice(0, 8);
  });
  $effect(() => {
    count = items.length;
  });

  function label(kind: CardKind | null, end: boolean): string {
    switch (kind) {
      case "parcel":
        return t("Parcel arrives");
      case "order":
        return t("Delivery");
      case "flight":
        return t("Flight");
      case "train":
        return t("Train");
      case "bus":
        return t("Bus");
      case "hotel":
        return end ? t("Hotel check-out") : t("Hotel check-in");
      case "rentalCar":
        return end ? t("Return the car") : t("Pick up the car");
      case "restaurant":
        return t("Restaurant");
      case "event":
        return t("Event");
      default:
        return t("Today");
    }
  }
  const route = (c: SmartCard) => (c.from && c.to ? `${c.from} → ${c.to}` : (c.location ?? c.provider ?? ""));
</script>

{#if items.length}
  <TodayCard icon="truck" title={t("Arriving today")}>
    {#each items as i (i.row.account + i.row.emailId + i.what + (i.card.reference ?? i.card.trackingNumber ?? i.card.title ?? ""))}
      <li>
        <button class="tc-row" onclick={() => onOpen(i.row)} title={i.row.subject}>
          <span class="tc-top">
            <span class="tc-title">{i.what}{i.card.title ? ` · ${i.card.title}` : ""}</span>
            <span class="tc-side">{timeOf(i.checkout || !i.card.start ? i.card.end : i.card.start)}</span>
          </span>
          <span class="tc-sub">{[route(i.card), i.card.reference ?? i.card.trackingNumber].filter(Boolean).join(" · ") || i.row.subject}</span>
        </button>
        {#if i.card.trackingUrl}
          <button class="track" title={i.card.trackingUrl} onclick={() => window.open(i.card.trackingUrl!, "_blank", "noopener,noreferrer")}>{t("Track")}</button>
        {/if}
      </li>
    {/each}
  </TodayCard>
{/if}

<style>
  .track {
    flex: none;
    padding: 0.15rem 0.55rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 14%, transparent);
    color: var(--accent);
    font-size: 0.8em;
    font-weight: 600;
  }
</style>
