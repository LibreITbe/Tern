<script module lang="ts">
  // The last answer, kept for the app's run (and the next start), so Today
  // shows the radar at once and refreshes it quietly.
  const CACHE_KEY = "tern.radarCache";
  let cached: import("./api").Blip[] | null = (() => {
    try {
      const v = JSON.parse(localStorage.getItem(CACHE_KEY) ?? "null");
      return Array.isArray(v) ? v : null;
    } catch {
      return null;
    }
  })();
</script>

<script lang="ts">
  // Inbox radar (Today): everything that needs you on one round screen. The
  // closer to the centre, the more urgent (`spaces::radar` scores it); each kind
  // has its own sector: questions to you, mail to you alone, invitations, your
  // promises, promises to you, and sent mail nobody answered. VIPs get a gold
  // ring, Reply later is faded. Hover says why it's there, click opens it. The
  // list beside it is the same in order of urgency (and the keyboard way in).
  import { onDestroy } from "svelte";
  import { onAppEvent, radar, type Blip, type OccurrenceRow, type RadarKind, type Row } from "./api";
  import { displayName } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { lookUp, photoForEmail } from "./people.svelte";
  import { isKept } from "./promisekeep.svelte";

  let {
    count = $bindable(0),
    onOpen,
    onOpenMail,
    onMeeting,
  }: {
    count?: number;
    onOpen: (row: Row) => void;
    onOpenMail: (to: { account: string; emailId: string; threadId: string }) => void;
    onMeeting?: (row: OccurrenceRow) => void;
  } = $props();

  const SECTORS: { kind: RadarKind; label: () => string; color: string }[] = [
    { kind: "question", label: () => t("Questions"), color: "#d97706" },
    { kind: "forYou", label: () => t("For you"), color: "#2563eb" },
    { kind: "invite", label: () => t("Invitations"), color: "#7c3aed" },
    { kind: "myPromise", label: () => t("Your promises"), color: "#e11d48" },
    { kind: "theirPromise", label: () => t("Promised to you"), color: "#0d9488" },
    { kind: "noReply", label: () => t("No reply"), color: "#64748b" },
  ];
  const SPAN = 360 / SECTORS.length;
  const colorOf = (k: RadarKind) => SECTORS.find((s) => s.kind === k)!.color;

  // --- data ---------------------------------------------------------------------

  let blips = $state<Blip[]>(cached ?? []);
  let loaded = $state(cached !== null);
  const DISMISSED_KEY = "tern.radarDismissed";
  let dismissed = $state<string[]>(JSON.parse(localStorage.getItem(DISMISSED_KEY) ?? "[]"));

  function keyOf(b: Blip): string {
    if (b.row) return `${b.kind}|${b.row.account}|${b.row.id}`;
    if (b.promise) return `${b.kind}|${b.promise.account}|${b.promise.emailId}|${b.promise.text.slice(0, 60)}`;
    if (b.meeting) return `${b.kind}|${b.meeting.account}|${b.meeting.eventId}|${b.meeting.recurrenceId ?? ""}`;
    return `${b.kind}|${b.subject}`;
  }
  function dismiss(b: Blip) {
    dismissed = [...dismissed, keyOf(b)].slice(-300);
    localStorage.setItem(DISMISSED_KEY, JSON.stringify(dismissed));
    if (hot === keyOf(b)) hot = null;
  }

  const shown = $derived(blips.filter((b) => !dismissed.includes(keyOf(b)) && !(b.promise && isKept(b.promise))));
  $effect(() => {
    count = shown.length;
  });

  let lastLoad = 0;
  async function load() {
    lastLoad = Date.now();
    try {
      blips = await radar();
      cached = blips;
      try {
        localStorage.setItem(CACHE_KEY, JSON.stringify(blips));
      } catch {
        /* full: the next start just waits */
      }
    } catch {
      blips = cached ?? [];
    }
    lookUp(blips.flatMap((b) => (b.who ? [b.who.email] : [])));
    loaded = true;
  }
  if (cached) lookUp(cached.flatMap((b) => (b.who ? [b.who.email] : [])));
  void load();
  // Scoring reads whole conversations: after a sync at most once a minute.
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && Date.now() - lastLoad > 60_000) void load();
  });
  const ticker = setInterval(() => void load(), 5 * 60_000);
  onDestroy(() => {
    clearInterval(ticker);
    unlisten.then((f) => f());
  });

  // --- layout -------------------------------------------------------------------

  const R = 170; // outer ring
  const R0 = 28; // the centre (you)
  const radiusOf = (u: number) => R0 + (1 - u) * (R - R0);
  const RINGS = [
    { u: 0.8, label: () => t("Now") },
    { u: 0.55, label: () => t("Soon") },
    { u: 0, label: () => t("Later") },
  ];
  const rad = (deg: number) => (deg * Math.PI) / 180;
  const point = (r: number, deg: number) => ({ x: r * Math.sin(rad(deg)), y: -r * Math.cos(rad(deg)) });

  interface Placed {
    b: Blip;
    key: string;
    x: number;
    y: number;
    size: number;
    color: string;
  }

  /** Spread each sector's blips over its angle (oldest first), then push
   * overlapping ones apart along the ring, staying inside the sector. */
  const placed = $derived.by((): Placed[] => {
    const out: (Placed & { angle: number; r: number; lo: number; hi: number })[] = [];
    SECTORS.forEach((s, i) => {
      const items = shown.filter((b) => b.kind === s.kind).sort((a, b) => a.at - b.at);
      const lo = i * SPAN + 6;
      const hi = (i + 1) * SPAN - 6;
      items.forEach((b, j) => {
        const angle = items.length === 1 ? (lo + hi) / 2 : lo + ((hi - lo) * j) / (items.length - 1);
        out.push({ b, key: keyOf(b), angle, r: radiusOf(b.urgency), lo, hi, x: 0, y: 0, size: b.vip ? 13 : 11, color: s.color });
      });
    });
    for (let round = 0; round < 40; round++) {
      let moved = false;
      for (let i = 0; i < out.length; i++)
        for (let j = i + 1; j < out.length; j++) {
          const a = out[i];
          const c = out[j];
          const pa = point(a.r, a.angle);
          const pc = point(c.r, c.angle);
          const need = a.size + c.size + 3;
          const d = Math.hypot(pa.x - pc.x, pa.y - pc.y);
          if (d >= need) continue;
          moved = true;
          // Apart along the ring (degrees at their radius), a little apart in radius.
          const step = ((need - d) / 2 / Math.max(a.r, c.r, 40)) * (180 / Math.PI) + 0.5;
          const dir = a.angle <= c.angle ? -1 : 1;
          a.angle = Math.min(a.hi, Math.max(a.lo, a.angle + dir * step));
          c.angle = Math.min(c.hi, Math.max(c.lo, c.angle - dir * step));
          const rdir = a.r <= c.r ? -1 : 1;
          a.r = Math.min(R, Math.max(R0 + a.size, a.r + rdir * 1.5));
          c.r = Math.min(R, Math.max(R0 + c.size, c.r - rdir * 1.5));
        }
      if (!moved) break;
    }
    return out.map((p) => ({ ...p, ...point(p.r, p.angle) }));
  });

  /** The path of a sector's wedge. */
  function wedge(i: number): string {
    const a = point(R, i * SPAN);
    const b = point(R, (i + 1) * SPAN);
    return `M0 0 L${a.x} ${a.y} A${R} ${R} 0 0 1 ${b.x} ${b.y} Z`;
  }

  function initials(b: Blip): string {
    const a = b.who;
    if (!a) return "?";
    const name = a.name && !a.name.includes("@") ? a.name : a.email.split("@")[0];
    const parts = name.split(/[\s._-]+/).filter((p) => /\p{L}|\p{N}/u.test(p));
    if (!parts.length) return "?";
    return (parts.length > 1 ? parts[0][0] + parts[parts.length - 1][0] : parts[0][0]).toUpperCase();
  }

  // --- words --------------------------------------------------------------------

  const DAY = 86_400;
  const nowSec = () => Date.now() / 1000;
  const dayNum = (unix: number) => {
    const d = new Date(unix * 1000);
    return Math.floor(new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime() / (DAY * 1000));
  };
  /** today / tomorrow / in 3 days / 2 days late (calendar days). */
  function relative(unix: number): string {
    const diff = dayNum(unix) - dayNum(nowSec());
    if (diff === 0) return t("today");
    if (diff === 1) return t("tomorrow");
    if (diff === -1) return t("yesterday");
    if (diff > 1) return tn("in {n} day", "in {n} days", diff);
    return tn("{n} day late", "{n} days late", -diff);
  }
  const age = (unix: number) => Math.max(0, Math.floor((nowSec() - unix) / DAY));
  const who = (b: Blip) => (b.who ? displayName(b.who) : t("(no sender)"));

  /** Why it's on the radar, in one line. */
  function why(b: Blip): string {
    switch (b.kind) {
      case "question":
        return b.detail ? t("Asked you: “{question}”", { question: b.detail }) : t("Asked you a question");
      case "forYou":
        return age(b.at) ? tn("Waiting for your answer for {n} day", "Waiting for your answer for {n} days", age(b.at)) : t("Waiting for your answer since today");
      case "noReply":
        return tn("Nobody replied to your mail in {n} day", "Nobody replied to your mail in {n} days", Math.max(1, age(b.at)));
      case "myPromise":
        return t("You promised: “{promise}”", { promise: b.detail ?? "" });
      case "theirPromise":
        return t("{name} promised: “{promise}”", { name: who(b), promise: b.detail ?? "" });
      case "invite":
        return t("You haven't answered this invitation");
    }
  }
  /** When: a due date, a meeting's start, or how long it has waited. */
  function when(b: Blip): string {
    if (b.kind === "invite" && b.due) return dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" }).format(new Date(b.due * 1000));
    if ((b.kind === "myPromise" || b.kind === "theirPromise") && b.due) return t("due {when}", { when: relative(b.due) });
    const n = age(b.at);
    return n ? tn("{n} day", "{n} days", n) : t("today");
  }
  const late = (b: Blip) => (b.kind === "myPromise" || b.kind === "theirPromise") && !!b.due && dayNum(b.due) < dayNum(nowSec());

  function open(b: Blip) {
    if (b.row) onOpen(b.row);
    else if (b.promise) onOpenMail({ account: b.promise.account, emailId: b.promise.emailId, threadId: b.promise.threadId });
    else if (b.meeting) onMeeting?.(b.meeting);
  }

  // --- interaction ----------------------------------------------------------------

  let hot = $state<string | null>(null);
  const hotBlip = $derived(placed.find((p) => p.key === hot) ?? null);
  let all = $state(false);
  const listed = $derived(all ? shown : shown.slice(0, 8));
  const nowCount = $derived(shown.filter((b) => b.urgency >= 0.8).length);
</script>

{#if loaded && shown.length}
  <article class="radar-card">
    <h2><Icon name="radar" size={16} />{t("Inbox radar")}<span class="sub">{t("The closer to the centre, the sooner it needs you")}</span></h2>
    <div class="body">
      <div class="scope">
        <svg viewBox="-275 -218 550 436" aria-hidden="true" onmouseleave={() => (hot = null)}>
          <defs>
            <radialGradient id="radar-glow">
              <stop offset="0%" stop-color="var(--accent)" stop-opacity="0.22" />
              <stop offset="100%" stop-color="var(--accent)" stop-opacity="0" />
            </radialGradient>
            <linearGradient id="radar-sweep" x1="0" y1="0" x2="1" y2="0">
              <stop offset="0%" stop-color="var(--accent)" stop-opacity="0" />
              <stop offset="100%" stop-color="var(--accent)" stop-opacity="0.14" />
            </linearGradient>
            {#each placed as p (p.key)}
              {#if p.b.who && photoForEmail(p.b.who.email)}
                <clipPath id={"rc-" + p.key.replace(/[^\w-]/g, "_")}><circle cx={p.x} cy={p.y} r={p.size} /></clipPath>
              {/if}
            {/each}
          </defs>
          {#each SECTORS as s, i (s.kind)}
            {@const has = shown.some((b) => b.kind === s.kind)}
            <path d={wedge(i)} class="wedge" style:--c={s.color} class:empty={!has} />
            {@const mid = point(R + 24, (i + 0.5) * SPAN)}
            <text class="sector-label" class:empty={!has} x={mid.x} y={mid.y} text-anchor={Math.abs(mid.x) < 20 ? "middle" : mid.x > 0 ? "start" : "end"} dominant-baseline="middle" style:--c={s.color}>{s.label()}</text>
          {/each}
          <!-- A still sweep, for the look of a radar (no motion: Tern is open all day). -->
          <path d={`M0 0 L${point(R, 300).x} ${point(R, 300).y} A${R} ${R} 0 0 1 0 ${-R} Z`} fill="url(#radar-sweep)" />
          {#each RINGS as ring (ring.u)}
            {@const r = radiusOf(ring.u)}
            <circle class="ring" r={r} />
            <text class="ring-label" x={4} y={-r + 11}>{ring.label()}</text>
          {/each}
          {#each SECTORS as _, i (i)}
            {@const e = point(R, i * SPAN)}
            <line class="spoke" x1="0" y1="0" x2={e.x} y2={e.y} />
          {/each}
          <circle r={R0 + 30} fill="url(#radar-glow)" />
          <circle class="me" r={R0 - 6} />
          {#if nowCount}<text class="me-count" dominant-baseline="central" text-anchor="middle">{nowCount}</text>{/if}

          {#each placed as p (p.key)}
            {@const photo = p.b.who ? photoForEmail(p.b.who.email) : null}
            <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions (the list beside it is the keyboard way) -->
            <g class="blip" class:hot={hot === p.key} class:parked={p.b.parked} onmouseenter={() => (hot = p.key)} onclick={() => open(p.b)}>
              {#if p.b.urgency >= 0.8}<circle class="halo" cx={p.x} cy={p.y} r={p.size + 6} style:--c={p.color} />{/if}
              {#if photo}
                <image href={photo} x={p.x - p.size} y={p.y - p.size} width={p.size * 2} height={p.size * 2} clip-path={`url(#rc-${p.key.replace(/[^\w-]/g, "_")})`} preserveAspectRatio="xMidYMid slice" />
                <circle class="rim" cx={p.x} cy={p.y} r={p.size} style:--c={p.color} />
              {:else}
                <circle class="dot" cx={p.x} cy={p.y} r={p.size} style:--c={p.color} />
                <text class="initials" x={p.x} y={p.y} dominant-baseline="central" text-anchor="middle" font-size={p.size * 0.85}>{initials(p.b)}</text>
              {/if}
              {#if p.b.vip}<circle class="vip" cx={p.x} cy={p.y} r={p.size + 2.5} />{/if}
            </g>
          {/each}
        </svg>
        {#if hotBlip}
          {@const b = hotBlip.b}
          <div class="tip" style:left={`${((hotBlip.x + 275) / 550) * 100}%`} style:top={`${((hotBlip.y + 218) / 436) * 100}%`} class:below={hotBlip.y < -60}>
            <span class="tip-top"><span class="kind" style:--c={hotBlip.color}>{SECTORS.find((s) => s.kind === b.kind)!.label()}</span><span class="tip-when" class:late={late(b)}>{when(b)}</span></span>
            <strong>{b.kind === "myPromise" ? b.subject || t("(no subject)") : who(b)}</strong>
            {#if b.kind !== "myPromise"}<span class="tip-subject">{b.subject || t("(no subject)")}</span>{/if}
            <span class="tip-why">{why(b)}</span>
            {#if b.vip}<span class="tip-flag">{t("VIP")}</span>{/if}
            {#if b.parked}<span class="tip-flag">{t("Reply later")}</span>{/if}
          </div>
        {/if}
      </div>

      <div class="side">
        <ol class="list" style:--cols={Math.max(1, Math.ceil(listed.length / 4))}>
          {#each listed as b (keyOf(b))}
            {@const k = keyOf(b)}
            <li class:hot={hot === k} onmouseenter={() => (hot = k)} onmouseleave={() => hot === k && (hot = null)}>
              <button class="item" onclick={() => open(b)} onfocus={() => (hot = k)} onblur={() => hot === k && (hot = null)}>
                <span class="swatch" style:--c={colorOf(b.kind)}></span>
                <span class="text">
                  <span class="top">
                    <strong>{b.kind === "myPromise" ? b.subject || t("(no subject)") : who(b)}</strong>
                    {#if b.vip}<Icon name="star" size={12} />{/if}
                    <span class="when" class:late={late(b)}>{when(b)}</span>
                  </span>
                  <span class="why">{why(b)}</span>
                </span>
              </button>
              <button class="ghost dismiss" aria-label={t("Not needed")} title={t("Not needed")} onclick={() => dismiss(b)}><Icon name="close" size={14} /></button>
            </li>
          {/each}
        </ol>
        {#if shown.length > 8}
          <button class="more" onclick={() => (all = !all)}>{all ? t("Show fewer") : t("Show all {n}", { n: shown.length })}</button>
        {/if}
      </div>
    </div>
  </article>
{/if}

<style>
  .radar-card {
    container-type: inline-size;
    margin-bottom: 1rem;
    padding: 0.9rem 1rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  h2 {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem;
    margin: 0 0 0.4rem;
    font-size: 0.82rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .sub {
    font-weight: 400;
    letter-spacing: 0;
    text-transform: none;
    color: var(--muted);
  }
  .body {
    display: grid;
    grid-template-columns: minmax(0, 31rem) minmax(0, 1fr);
    gap: 1.2rem;
    align-items: center;
  }
  @container (max-width: 44rem) {
    .body {
      grid-template-columns: minmax(0, 1fr);
    }
    .scope {
      max-width: 31rem;
      justify-self: center;
      width: 100%;
    }
  }
  .scope {
    position: relative;
  }
  svg {
    display: block;
    width: 100%;
    height: auto;
    overflow: visible;
  }
  .wedge {
    fill: color-mix(in srgb, var(--c) 6%, transparent);
    stroke: none;
  }
  .wedge.empty {
    fill: transparent;
  }
  .sector-label {
    fill: var(--c);
    font-size: 12px;
    font-weight: 700;
  }
  .sector-label.empty {
    fill: var(--faint);
    font-weight: 500;
  }
  .ring {
    fill: none;
    stroke: var(--border);
    stroke-width: 1;
  }
  .ring-label {
    fill: var(--faint);
    font-size: 10px;
  }
  .spoke {
    stroke: var(--border);
    stroke-dasharray: 2 4;
  }
  .me {
    fill: var(--accent);
  }
  .me-count {
    fill: #fff;
    font-size: 15px;
    font-weight: 700;
  }
  .blip {
    cursor: pointer;
  }
  .dot {
    fill: var(--c);
    stroke: var(--surface);
    stroke-width: 1.5;
  }
  .rim {
    fill: none;
    stroke: var(--c);
    stroke-width: 2;
  }
  .initials {
    fill: #fff;
    font-weight: 700;
    pointer-events: none;
  }
  .halo {
    fill: color-mix(in srgb, var(--c) 22%, transparent);
  }
  .vip {
    fill: none;
    stroke: #eab308;
    stroke-width: 2;
  }
  .parked {
    opacity: 0.55;
  }
  .blip.hot .dot,
  .blip.hot .rim {
    stroke: var(--text);
    stroke-width: 2.5;
  }
  .tip {
    position: absolute;
    z-index: 3;
    display: grid;
    gap: 0.2rem;
    width: 260px;
    padding: 0.5rem 0.65rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    font-size: 0.82em;
    pointer-events: none;
    transform: translate(-50%, calc(-100% - 18px));
  }
  .tip.below {
    transform: translate(-50%, 18px);
  }
  .tip-top {
    display: flex;
    justify-content: space-between;
    gap: 0.5rem;
  }
  .kind {
    color: var(--c);
    font-weight: 700;
  }
  .tip-when,
  .tip-subject {
    color: var(--muted);
  }
  .tip-subject {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .late {
    color: #dc2626;
    font-weight: 600;
  }
  .tip-flag {
    justify-self: start;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--muted);
    font-size: 0.9em;
  }
  .side {
    min-width: 0;
  }
  .list {
    display: grid;
    /* A column of up to five; more columns only for more items, and only when they fit. */
    grid-template-columns: repeat(auto-fill, minmax(max(17rem, calc((100% - (var(--cols) - 1) * 0.8rem) / var(--cols))), 1fr));
    gap: 0.1rem 0.8rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .list li {
    display: flex;
    align-items: center;
    gap: 0.2rem;
    border-radius: var(--radius-sm);
  }
  .list li.hot {
    background: var(--hover);
  }
  .item {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: flex-start;
    justify-content: flex-start;
    gap: 0.6rem;
    padding: 0.45rem 0.5rem;
    border: none;
    background: none;
    color: inherit;
    text-align: left;
    cursor: pointer;
  }
  .swatch {
    flex: none;
    width: 0.6rem;
    height: 0.6rem;
    margin-top: 0.35rem;
    border-radius: 50%;
    background: var(--c);
  }
  .text {
    flex: 1;
    min-width: 0;
    display: grid;
    gap: 0.1rem;
  }
  .top {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    min-width: 0;
  }
  .top strong {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .top :global(svg) {
    flex: none;
    color: #eab308;
  }
  .when {
    margin-left: auto;
    flex: none;
    color: var(--muted);
    font-size: 0.85em;
  }
  .why {
    overflow: hidden;
    color: var(--muted);
    font-size: 0.9em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .dismiss {
    flex: none;
    opacity: 0;
  }
  .list li:hover .dismiss,
  .dismiss:focus-visible {
    opacity: 1;
  }
  .more {
    margin: 0.3rem 0 0 0.5rem;
    padding: 0;
    border: none;
    background: none;
    color: var(--accent);
    cursor: pointer;
  }
</style>
