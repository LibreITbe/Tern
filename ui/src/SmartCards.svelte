<script lang="ts">
  // Smart cards above a message: the reservations, parcels and events the sender
  // described in schema.org data (read in Rust, tern_core::smart_cards). Nothing is
  // looked up; "Track parcel" opens the sender's https link in the browser.
  import type { CardKind, EventHint, SmartCard } from "./api";
  import Icon, { type IconName } from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let {
    cards,
    subject,
    sender,
    onEvent,
  }: {
    cards: SmartCard[];
    subject: string;
    sender: string;
    /** Opens the event editor prefilled (absent without a calendar). */
    onEvent?: (title: string, description: string, when: EventHint) => void;
  } = $props();

  const icons: Record<CardKind, IconName> = {
    flight: "sent",
    train: "right",
    bus: "right",
    hotel: "inbox",
    restaurant: "star",
    event: "calendar",
    rentalCar: "right",
    parcel: "archive",
    order: "tag",
  } as Record<CardKind, IconName>;

  function kindLabel(k: CardKind | null): string {
    switch (k) {
      case "flight":
        return t("Flight");
      case "train":
        return t("Train");
      case "bus":
        return t("Bus");
      case "hotel":
        return t("Hotel");
      case "restaurant":
        return t("Table booked");
      case "rentalCar":
        return t("Rental car");
      case "parcel":
        return t("Parcel");
      case "order":
        return t("Order");
      default:
        return t("Event");
    }
  }

  function statusLabel(s: string | null): string | null {
    if (s === "Ordered") return t("Ordered");
    switch (s?.replace(/^(Reservation|Order)/, "")) {
      case "Confirmed":
        return t("Confirmed");
      case "Cancelled":
        return t("Cancelled");
      case "Pending":
      case "Hold":
        return t("Not confirmed yet");
      case "InTransit":
        return t("On its way");
      case "OutForDelivery":
        return t("Arrives today");
      case "Delivered":
        return t("Delivered");
      case "PickupAvailable":
        return t("Ready for pickup");
      case "Processing":
        return t("Being prepared");
      case "Problem":
        return t("Delivery problem");
      default:
        return null;
    }
  }

  /** A date-only value is a whole day (local); others are an instant or local wall time. */
  function parse(iso: string | null): { at: Date; day: boolean } | null {
    if (!iso) return null;
    if (/^\d{4}-\d{2}-\d{2}$/.test(iso)) {
      const [y, m, d] = iso.split("-").map(Number);
      return { at: new Date(y, m - 1, d), day: true };
    }
    const at = new Date(iso);
    return isNaN(at.getTime()) ? null : { at, day: false };
  }

  function when(c: SmartCard): string | null {
    const a = parse(c.start);
    const b = parse(c.end);
    const day = dateFormat({ weekday: "short", day: "numeric", month: "short", year: "numeric" });
    const full = dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
    const time = dateFormat({ hour: "2-digit", minute: "2-digit" });
    const fmt = (p: { at: Date; day: boolean }) => (p.day ? day : full).format(p.at);
    if (c.kind === "parcel") {
      if (!b && !a) return null;
      return t("Expected {when}", { when: day.format((b ?? a)!.at) });
    }
    if (c.kind === "order") {
      if (!a) return null;
      const short = dateFormat({ weekday: "short", day: "numeric", month: "short" });
      return t("Expected {when}", { when: b ? `${short.format(a.at)} – ${short.format(b.at)}` : short.format(a.at) });
    }
    if (a && b) {
      const sameDay = a.at.toDateString() === b.at.toDateString();
      return sameDay && !a.day ? `${full.format(a.at)} – ${time.format(b.at)}` : `${fmt(a)} – ${fmt(b)}`;
    }
    return a ? fmt(a) : b ? fmt(b) : null;
  }

  function heading(c: SmartCard): string {
    if (!c.title) return kindLabel(c.kind);
    const more = c.moreItems ? ` ${t("+{n} more", { n: c.moreItems })}` : "";
    return `${kindLabel(c.kind)} · ${c.title}${more}`;
  }

  /** Orders: the shop's link is the order page, or tracking once it's on its way. */
  function linkLabel(c: SmartCard): string {
    if (c.kind !== "order" || /InTransit|OutForDelivery/.test(c.status ?? "")) return t("Track parcel");
    return t("View order");
  }

  function addToCalendar(c: SmartCard) {
    const a = parse(c.start);
    if (!a || !onEvent) return;
    const b = parse(c.end);
    const route = c.from && c.to ? `${c.from} → ${c.to}` : null;
    const title = [kindLabel(c.kind), c.title, route].filter(Boolean).join(" · ");
    const lines = [`Email: "${subject.replace(/"/g, "'")}" from ${sender}`];
    if (c.reference) lines.push(t("Booking {ref}", { ref: c.reference }));
    if (c.provider) lines.push(c.provider);
    onEvent(title, lines.join("\n"), {
      start: a.at,
      end: b?.at,
      allDay: a.day,
      location: c.location ?? c.from ?? undefined,
    });
  }
</script>

<div class="cards">
  {#each cards as c, i (i)}
    {@const status = statusLabel(c.status)}
    {@const time = when(c)}
    <div class="card" class:cancelled={c.status?.endsWith("Cancelled")}>
      <span class="badge"><Icon name={icons[c.kind ?? "event"] ?? "calendar"} size={18} /></span>
      <div class="body">
        <strong>{heading(c)}</strong>
        {#if c.from && c.to}<span class="route">{c.from} → {c.to}</span>{/if}
        {#if time}<span>{time}</span>{/if}
        {#if c.location}<span class="muted">{c.location}</span>{/if}
        <span class="muted small">
          {[c.provider, c.reference ? (c.kind === "order" ? t("Order {ref}", { ref: c.reference }) : t("Booking {ref}", { ref: c.reference })) : null, c.partySize ? t("{n} people", { n: c.partySize }) : null, c.trackingNumber ? t("Tracking number {number}", { number: c.trackingNumber }) : null].filter(Boolean).join(" · ")}
        </span>
      </div>
      <div class="actions">
        {#if status}<span class="status">{status}</span>{/if}
        {#if c.kind !== "parcel" && c.kind !== "order" && c.start && onEvent && !c.status?.endsWith("Cancelled")}
          <button class="small secondary" onclick={() => addToCalendar(c)}><Icon name="calendar" size={14} />{t("Add to calendar")}</button>
        {/if}
        {#if c.trackingUrl}
          <!-- A new window is refused and the link handed to the system browser (windows.rs). -->
          <button class="small secondary" title={c.trackingUrl} onclick={() => window.open(c.trackingUrl!, "_blank", "noopener,noreferrer")}>{linkLabel(c)}</button>
        {/if}
      </div>
    </div>
  {/each}
</div>

<style>
  .cards {
    display: grid;
    gap: 0.5rem;
    margin: 0 1.1rem 0.8rem;
  }
  .card {
    display: flex;
    flex-wrap: wrap;
    align-items: flex-start;
    gap: 0.6rem 0.8rem;
    padding: 0.75rem 0.9rem;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border);
    background: color-mix(in srgb, var(--accent) 7%, var(--surface, transparent));
  }
  .card.cancelled {
    opacity: 0.7;
  }
  .card.cancelled strong {
    text-decoration: line-through;
  }
  .badge {
    display: grid;
    place-items: center;
    flex-shrink: 0;
    width: 2.2rem;
    height: 2.2rem;
    border-radius: 50%;
    background: var(--accent);
    color: var(--accent-fg, #fff);
  }
  .body {
    display: grid;
    gap: 0.1rem;
    flex: 1 1 12rem;
    min-width: 0;
  }
  .body > * {
    overflow-wrap: break-word;
  }
  .route {
    font-weight: 600;
  }
  .muted {
    color: var(--muted);
  }
  .small {
    font-size: 0.85em;
  }
  .small:empty {
    display: none;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: flex-end;
    gap: 0.35rem;
    margin-left: auto;
  }
  .status {
    font-size: 0.78em;
    font-weight: 600;
    padding: 0.05rem 0.5rem;
    border-radius: 999px;
    border: 1px solid var(--accent);
  }
</style>
