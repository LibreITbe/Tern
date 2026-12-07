<script lang="ts" module>
  /** Own addresses per account (identities + login), asked once per run. */
  const ownCache = new Map<string, Promise<Set<string>>>();
</script>

<script lang="ts">
  // Thread Map: a conversation drawn as a map instead of a list. One lane per
  // person (you on top), time from left to right; each message is a dot in its
  // writer's lane with an arrow from the message it answers, so forks show where
  // a reply went back to an older message. Who was addressed shows as small marks
  // in their lanes (filled: To, hollow: Cc). Open questions are amber rings,
  // promises flags (green once the promiser wrote again), attachments clips,
  // mentioned dates pins. Lanes say who joined later and who went quiet.
  // Everything comes from the conversation on screen and its digest (cache only).
  import { listIdentities, threadDigest, type Address, type Digest, type EmailView } from "./api";
  import { accounts } from "./accounts.svelte";
  import { displayName, shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { documentKey } from "./spacematch";

  let {
    account,
    emails,
    openId = null,
    big = false,
    onOpen,
    onExpand,
    onClose,
  }: {
    account: string;
    /** The conversation, oldest first. */
    emails: EmailView[];
    openId?: string | null;
    /** In its own window-sized dialog: roomier lanes. */
    big?: boolean;
    onOpen: (emailId: string) => void;
    onExpand?: () => void;
    onClose?: () => void;
  } = $props();

  // --- who am I, and what the digest knows -----------------------------------------

  let own = $state<Set<string>>(new Set());
  $effect(() => {
    const a = account;
    let p = ownCache.get(a);
    if (!p) {
      p = listIdentities(a)
        .then((ids) => new Set(ids.map((i) => i.email.toLowerCase())))
        .catch(() => new Set<string>());
      ownCache.set(a, p);
    }
    void p.then((s) => {
      const login = accounts.list.find((x) => x.key === a)?.username.toLowerCase();
      own = login ? new Set([...s, login]) : s;
    });
  });
  let digest = $state<Digest | null>(null);
  $effect(() => {
    void emails.length;
    const [a, th] = [account, emails[0]?.threadId];
    if (!th) return;
    void threadDigest(a, th)
      .then((d) => (digest = d))
      .catch(() => (digest = null));
  });

  // --- lanes and dots --------------------------------------------------------------

  const ME = "\u0000me";
  const key = (a: Address) => (own.has(a.email.toLowerCase()) ? ME : a.email.toLowerCase());
  const hash = (s: string) => {
    let h = 2166136261;
    for (let i = 0; i < s.length; i++) h = Math.imul(h ^ s.charCodeAt(i), 16777619);
    return (h >>> 0) % 360;
  };

  type Lane = { id: string; name: string; color: string; count: number; first: number; last: number; wrote: boolean };
  const lanes = $derived.by((): Lane[] => {
    const map = new Map<string, Lane>();
    const add = (a: Address, i: number, wrote: boolean) => {
      const id = key(a);
      const l = map.get(id);
      if (l) {
        if (wrote) {
          l.count++;
          l.last = i;
          if (!l.wrote) l.first = i;
          l.wrote = true;
        }
        return;
      }
      map.set(id, {
        id,
        name: id === ME ? t("You") : displayName(a),
        color: id === ME ? "var(--accent)" : `hsl(${hash(id)} 58% 58%)`,
        count: wrote ? 1 : 0,
        first: i,
        last: wrote ? i : -1,
        wrote,
      });
    };
    emails.forEach((e, i) => {
      if (e.from[0]) add(e.from[0], i, true);
    });
    emails.forEach((e, i) => [...e.to, ...e.cc].forEach((a) => add(a, i, false)));
    const all = [...map.values()];
    // You first, then writers by first message, then people who were only addressed.
    all.sort((a, b) => (a.id === ME ? -1 : b.id === ME ? 1 : Number(b.wrote) - Number(a.wrote) || a.first - b.first));
    return all.slice(0, big ? 14 : 9);
  });
  const laneIndex = $derived(new Map(lanes.map((l, i) => [l.id, i])));

  const LANE = $derived(big ? 54 : 40);
  const LABEL = $derived(big ? 200 : 172);
  const TOP = 30;
  let viewWidth = $state(700);
  const step = $derived(Math.max(big ? 86 : 62, (viewWidth - LABEL - 70) / Math.max(1, emails.length - 1)));
  const width = $derived(Math.max(viewWidth, LABEL + 30 + step * Math.max(0, emails.length - 1) + 40));
  const height = $derived(TOP + lanes.length * LANE + 14);
  const xOf = (i: number) => LABEL + 30 + i * step;
  const yOf = (lane: number) => TOP + lane * LANE + LANE / 2;

  type Dot = { e: EmailView; i: number; lane: number; x: number; y: number; parent: number | null; fork: boolean };
  const dots = $derived.by((): Dot[] => {
    const byMessageId = new Map(emails.filter((e) => e.messageId).map((e, i) => [e.messageId!, i] as const));
    const indexOf = new Map(emails.map((e, i) => [e.id, i]));
    // A fork: a message that already had an answer gets another one (someone
    // went back to it), not just a reply with other mail in between.
    const answered = new Set<number>();
    const forks = new Set<number>();
    const parents = emails.map((e, i) => {
      const p = [...e.references].reverse().map((r) => byMessageId.get(r)).find((j) => j !== undefined && j !== indexOf.get(e.id));
      if (p !== undefined) {
        if (answered.has(p)) forks.add(i);
        answered.add(p);
      }
      return p ?? null;
    });
    return emails
      .map((e, i) => {
        const lane = e.from[0] ? laneIndex.get(key(e.from[0])) : undefined;
        if (lane === undefined) return null;
        const parent = parents[i];
        const fork = forks.has(i);
        return { e, i, lane, x: xOf(i), y: yOf(lane), parent, fork };
      })
      .filter((d): d is Dot => d !== null);
  });
  const dotAt = $derived(new Map(dots.map((d) => [d.i, d])));

  // --- markers from the digest and the attachments ----------------------------------

  const openQuestions = $derived(new Map<string, string[]>((digest?.questions ?? []).reduce((m, q) => m.set(q.emailId, [...(m.get(q.emailId) ?? []), q.text]), new Map<string, string[]>())));
  const promisesBy = $derived(new Map((digest?.promises ?? []).map((p) => [p.emailId, p])));
  const datesBy = $derived(new Set((digest?.dates ?? []).map((d) => d.emailId)));
  /** Attachments that are a newer version of one sent earlier in the conversation. */
  const versions = $derived.by(() => {
    const seen = new Map<string, number>();
    const out = new Map<string, number>();
    emails.forEach((e, i) => {
      for (const a of e.attachments) {
        if (!a.name) continue;
        const k = documentKey(a.name);
        if (seen.has(k)) out.set(e.id, seen.get(k)!);
        seen.set(k, i);
      }
    });
    return out;
  });
  const now = Date.now() / 1000;

  // --- lane notes -------------------------------------------------------------------

  function laneNote(l: Lane): { text: string; quiet: boolean } | null {
    if (!l.wrote) return { text: t("never wrote"), quiet: false };
    const n = emails.length;
    if (l.id !== ME && n >= 6 && l.last < n * 0.5) return { text: t("quiet since {date}", { date: shortDate(emails[l.last].receivedAt) }), quiet: true };
    if (l.id !== ME && l.first > 0) return { text: t("joined {date}", { date: shortDate(emails[l.first].receivedAt) }), quiet: false };
    return null;
  }
  const maxCount = $derived(Math.max(1, ...lanes.map((l) => l.count)));
  const initials = (name: string) =>
    name
      .split(/[\s.@_-]+/)
      .filter(Boolean)
      .slice(0, 2)
      .map((w) => w[0]!.toUpperCase())
      .join("");

  /** Day changes along the top. */
  const ticks = $derived.by(() => {
    const out: { x: number; label: string }[] = [];
    let last = "";
    emails.forEach((e, i) => {
      const day = dateFormat({ day: "numeric", month: "short" }).format(new Date(e.receivedAt * 1000));
      if (day !== last) out.push({ x: xOf(i), label: day });
      last = day;
    });
    return out;
  });

  // --- hover, scrolling, mini-map ---------------------------------------------------

  let hover = $state<Dot | null>(null);
  // The tip lives on <body> with fixed positioning: inside the map it was cut off by the
  // panel's edge. Below-right of the dot, else above; always inside the window.
  let anchor = $state<DOMRect | null>(null);
  let tipEl = $state<HTMLDivElement | null>(null);
  let tipPos = $state({ left: -9999, top: -9999 });
  function showTip(d: Dot, ev: Event) {
    hover = d;
    anchor = (ev.currentTarget as Element).getBoundingClientRect();
  }
  function hideTip() {
    hover = null;
    anchor = null;
  }
  $effect(() => {
    if (!tipEl || !anchor) return;
    void hover;
    const w = tipEl.offsetWidth, h = tipEl.offsetHeight, m = 8;
    let left = anchor.right + 6;
    if (left + w > window.innerWidth - m) left = anchor.left - w - 6;
    left = Math.max(m, Math.min(left, window.innerWidth - w - m));
    let top = anchor.bottom + 6;
    if (top + h > window.innerHeight - m) top = anchor.top - h - 6;
    top = Math.max(m, Math.min(top, window.innerHeight - h - m));
    tipPos = { left, top };
  });
  function portal(node: HTMLElement) {
    document.body.append(node);
    return { destroy: () => node.remove() };
  }
  let scroller = $state<HTMLDivElement | null>(null);
  let scrollLeft = $state(0);
  const overflow = $derived(width > viewWidth + 2);
  function jump(ev: MouseEvent) {
    const r = (ev.currentTarget as HTMLElement).getBoundingClientRect();
    const f = (ev.clientX - r.left) / r.width;
    scroller?.scrollTo({ left: Math.max(0, f * width - viewWidth / 2), behavior: "smooth" });
  }
  // Keep the open message in view.
  $effect(() => {
    const d = dots.find((x) => x.e.id === openId);
    if (d && scroller && (d.x < scroller.scrollLeft + LABEL || d.x > scroller.scrollLeft + viewWidth - 40)) {
      scroller.scrollTo({ left: Math.max(0, d.x - viewWidth / 2) });
    }
  });

  function arrow(from: Dot, to: Dot): string {
    const mx = (from.x + to.x) / 2;
    return `M ${from.x} ${from.y} C ${mx} ${from.y}, ${mx} ${to.y}, ${to.x} ${to.y}`;
  }
  const tipTitle = (d: Dot) =>
    `${d.e.from.map(displayName).join(", ")} · ${dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" }).format(new Date(d.e.receivedAt * 1000))}`;
</script>

<section class="map" class:big aria-label={t("Thread map")}>
  <header class="head">
    <Icon name="branches" size={15} />
    <strong>{t("Thread map")}</strong>
    <span class="sum">
      {tn("{n} message", "{n} messages", emails.length)} · {tn("{n} person", "{n} people", lanes.filter((l) => l.wrote).length)}
      {#if dots.some((d) => d.fork)} · {tn("{n} fork", "{n} forks", dots.filter((d) => d.fork).length)}{/if}
    </span>
    {#if onExpand}<button class="ghost small" title={t("Bigger")} aria-label={t("Bigger")} onclick={onExpand}><Icon name="popOut" size={14} /></button>{/if}
    {#if onClose}<button class="ghost small" title={t("Close")} aria-label={t("Close")} onclick={onClose}><Icon name="close" size={14} /></button>{/if}
  </header>

  <div class="canvas" bind:clientWidth={viewWidth}>
    <div class="scroller" bind:this={scroller} onscroll={() => ((scrollLeft = scroller?.scrollLeft ?? 0), hideTip())}>
      <svg width={width} height={height} role="img" aria-label={t("Who wrote when, and who answered whom")}>
        <!-- Lanes. -->
        {#each lanes as l, li (l.id)}
          <rect class="lane" class:alt={li % 2 === 1} x="0" y={TOP + li * LANE} width={width} height={LANE} />
          <line class="lane-line" x1={LABEL} x2={width - 20} y1={yOf(li)} y2={yOf(li)} stroke={l.color} />
        {/each}
        <!-- Day ticks. -->
        {#each ticks as tk (tk.x)}
          <line class="tick" x1={tk.x} x2={tk.x} y1={TOP - 4} y2={height - 10} />
          <text class="tick-label" x={tk.x} y={TOP - 10} text-anchor="middle">{tk.label}</text>
        {/each}
        <!-- Who was addressed: a stem from the writer to each recipient's lane. -->
        {#each dots as d (d.e.id)}
          {#each [...d.e.to.map((a) => [a, true] as const), ...d.e.cc.map((a) => [a, false] as const)] as [a, isTo] (a.email + isTo)}
            {@const li = laneIndex.get(key(a))}
            {#if li !== undefined && li !== d.lane}
              <line class="stem" x1={d.x} x2={d.x} y1={d.y} y2={yOf(li)} />
              <circle class="addressed" class:cc={!isTo} cx={d.x} cy={yOf(li)} r="3.2" />
            {/if}
          {/each}
        {/each}
        <!-- Who answered whom. -->
        {#each dots as d (d.e.id)}
          {#if d.parent !== null && dotAt.get(d.parent)}
            {@const p = dotAt.get(d.parent)!}
            <path class="reply" class:fork={d.fork} d={arrow(p, d)} stroke={lanes[d.lane]?.color} />
          {/if}
        {/each}
        <!-- Messages. -->
        {#each dots as d (d.e.id)}
          {@const q = openQuestions.get(d.e.id)}
          {@const pr = promisesBy.get(d.e.id)}
          <g
            class="msg"
            class:open={d.e.id === openId}
            class:unread={!d.e.seen}
            transform="translate({d.x} {d.y})"
            role="button"
            tabindex="0"
            aria-label={`${d.e.from.map(displayName).join(", ")}, ${shortDate(d.e.receivedAt)}`}
            onclick={() => onOpen(d.e.id)}
            onkeydown={(ev) => (ev.key === "Enter" || ev.key === " ") && (ev.preventDefault(), onOpen(d.e.id))}
            onpointerenter={(ev) => showTip(d, ev)}
            onpointerleave={hideTip}
            onfocus={(ev) => showTip(d, ev)}
            onblur={hideTip}
          >
            {#if q}<circle class="question" r="13" /><text class="q-mark" x="11" y="-9">?</text>{/if}
            <circle class="dot" r={big ? 8 : 7} fill={lanes[d.lane]?.color} />
            {#if d.e.attachments.length}
              <g class="clip" transform="translate(9 0)">
                <path d="M3 4.5v5a2 2 0 0 0 4 0V3.5a3 3 0 0 0-6 0V10" />
                {#if versions.has(d.e.id)}<text x="9" y="9">v</text>{/if}
              </g>
            {/if}
            {#if pr}
              <g class="flag" class:kept={!!pr.followed} class:late={!pr.followed && pr.due !== null && pr.due < now - 86_400} transform="translate(5 -20)">
                <line x1="0" y1="0" x2="0" y2="12" />
                <path d="M0 0 L9 3 L0 6 z" />
              </g>
            {/if}
            {#if datesBy.has(d.e.id)}
              <g class="pin" transform="translate(-14 -20)"><path d="M4 0a4 4 0 0 1 4 4c0 3-4 7-4 7S0 7 0 4a4 4 0 0 1 4-4z" /></g>
            {/if}
          </g>
        {/each}
      </svg>
    </div>

    <!-- Lane labels stay put while the map scrolls. -->
    <div class="labels" style:width="{LABEL}px">
      {#each lanes as l, li (l.id)}
        {@const note = laneNote(l)}
        <div class="label" style:top="{TOP + li * LANE}px" style:height="{LANE}px" style:--lc={l.color}>
          <span class="ini">{initials(l.name)}</span>
          <span class="who">
            <span class="name">{l.name}</span>
            {#if note}<span class="note" class:quiet={note.quiet}>{note.text}</span>{/if}
          </span>
          {#if l.wrote}<span class="bar" title={tn("{n} message", "{n} messages", l.count)}><i style:width="{(l.count / maxCount) * 100}%"></i></span>{/if}
        </div>
      {/each}
    </div>

    {#if hover}
      {@const h = hover}
      <div class="tip" use:portal bind:this={tipEl} style:left="{tipPos.left}px" style:top="{tipPos.top}px">
        <strong>{tipTitle(h)}</strong>
        <span class="preview">{h.e.preview}</span>
        {#each openQuestions.get(h.e.id) ?? [] as q (q)}<span class="t-q">? {q}</span>{/each}
        {#if promisesBy.get(h.e.id)}
          {@const p = promisesBy.get(h.e.id)!}
          <span class="t-p" class:kept={!!p.followed}>⚑ “{p.text}”{p.followed ? ` · ${t("wrote again {date}", { date: shortDate(p.followed) })}` : ""}</span>
        {/if}
        {#if h.e.attachments.length}<span class="t-a">📎 {h.e.attachments.map((a) => a.name).filter(Boolean).join(", ")}{versions.has(h.e.id) ? ` · ${t("a new version")}` : ""}</span>{/if}
      </div>
    {/if}
  </div>

  {#if overflow}
    <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
    <div class="mini" onclick={jump} title={t("Jump to a part of the conversation")}>
      <svg width="100%" height="26" viewBox="0 0 {width} {height}" preserveAspectRatio="none">
        {#each dots as d (d.e.id)}<circle cx={d.x} cy={d.y} r={LANE / 3} fill={lanes[d.lane]?.color} />{/each}
      </svg>
      <span class="viewport" style:left="{(scrollLeft / width) * 100}%" style:width="{(viewWidth / width) * 100}%"></span>
    </div>
  {/if}

  <ul class="legend">
    <li><span class="lg-dot"></span>{t("Message")}</li>
    <li><span class="lg-fork"></span>{t("Answers an older message (a fork)")}</li>
    <li><span class="lg-to"></span>{t("Addressed (hollow: Cc)")}</li>
    <li><span class="lg-q">?</span>{t("Open question to you")}</li>
    <li><span class="lg-flag"></span>{t("Promise (green: they wrote again)")}</li>
  </ul>
</section>

<style>
  .map {
    flex: none;
    margin: 0.4rem 1.1rem 0.6rem;
    border: 1px solid color-mix(in srgb, var(--accent) 25%, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 80%, transparent);
    overflow: hidden;
  }
  .map.big {
    margin: 0;
    border: 0;
    background: transparent;
  }
  .head {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.45rem 0.7rem;
    border-bottom: 1px solid var(--border);
  }
  .sum {
    flex: 1;
    color: var(--muted);
    font-size: 0.86em;
  }
  .canvas {
    position: relative;
  }
  .scroller {
    overflow-x: auto;
    overflow-y: hidden;
  }
  svg {
    display: block;
    color: var(--fg);
  }
  .lane {
    fill: transparent;
  }
  .lane.alt {
    fill: color-mix(in srgb, var(--fg) 3%, transparent);
  }
  .lane-line {
    stroke-opacity: 0.25;
    stroke-width: 1;
    stroke-dasharray: 2 5;
  }
  .tick {
    stroke: color-mix(in srgb, var(--fg) 8%, transparent);
  }
  .tick-label {
    fill: var(--muted);
    font-size: 0.68rem;
  }
  .stem {
    stroke: color-mix(in srgb, var(--fg) 14%, transparent);
    stroke-width: 1;
  }
  .addressed {
    fill: color-mix(in srgb, var(--fg) 45%, transparent);
  }
  .addressed.cc {
    fill: var(--surface);
    stroke: color-mix(in srgb, var(--fg) 45%, transparent);
    stroke-width: 1.2;
  }
  .reply {
    fill: none;
    stroke-width: 1.8;
    stroke-opacity: 0.75;
  }
  .reply.fork {
    stroke-dasharray: 5 4;
    stroke-width: 2.2;
    stroke-opacity: 0.95;
  }
  .msg {
    cursor: pointer;
    outline: none;
  }
  .dot {
    stroke: var(--surface);
    stroke-width: 2.5;
  }
  .msg.unread .dot {
    stroke: var(--fg);
    stroke-width: 1.5;
  }
  .msg:hover .dot,
  .msg:focus-visible .dot {
    stroke: var(--fg);
    stroke-width: 2.5;
  }
  .msg.open .dot {
    stroke: var(--fg);
    stroke-width: 3;
  }
  .question {
    fill: none;
    stroke: #f59e0b;
    stroke-width: 2;
    stroke-dasharray: 3 2;
  }
  .q-mark {
    fill: #f59e0b;
    font-size: 0.72rem;
    font-weight: 800;
  }
  .clip path {
    fill: none;
    stroke: var(--muted);
    stroke-width: 1.4;
    stroke-linecap: round;
  }
  .clip text {
    fill: var(--accent);
    font-size: 0.6rem;
    font-weight: 800;
  }
  .flag line {
    stroke: var(--muted);
    stroke-width: 1.4;
  }
  .flag path {
    fill: #f59e0b;
  }
  .flag.late path {
    fill: #ef4444;
  }
  .flag.kept path {
    fill: #16a34a;
  }
  .pin path {
    fill: color-mix(in srgb, var(--accent) 80%, transparent);
  }
  .labels {
    position: absolute;
    left: 0;
    top: 0;
    bottom: 0;
    pointer-events: none;
    background: linear-gradient(90deg, var(--surface) 82%, transparent);
  }
  .label {
    position: absolute;
    left: 0;
    right: 0;
    display: flex;
    align-items: center;
    gap: 0.45rem;
    padding: 0 0.6rem;
    box-sizing: border-box;
  }
  .ini {
    display: grid;
    place-items: center;
    flex: none;
    width: 1.5rem;
    height: 1.5rem;
    border-radius: 50%;
    background: var(--lc);
    color: #fff;
    font-size: 0.62rem;
    font-weight: 750;
  }
  .who {
    display: grid;
    flex: 1;
    min-width: 0;
    line-height: 1.15;
  }
  .name {
    overflow: hidden;
    font-size: 0.82em;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .note {
    overflow: hidden;
    color: var(--muted);
    font-size: 0.7em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .note.quiet {
    color: color-mix(in srgb, #d97706 85%, var(--fg));
  }
  .bar {
    flex: none;
    width: 1.6rem;
    height: 0.3rem;
    border-radius: 999px;
    background: var(--hover);
    overflow: hidden;
  }
  .bar i {
    display: block;
    height: 100%;
    background: var(--lc);
  }
  .tip {
    position: fixed;
    z-index: 1000;
    display: grid;
    gap: 0.2rem;
    width: 280px;
    padding: 0.5rem 0.65rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
    font-size: 0.82rem;
    line-height: 1.35;
    pointer-events: none;
  }
  .preview {
    display: -webkit-box;
    overflow: hidden;
    color: var(--muted);
    -webkit-line-clamp: 3;
    line-clamp: 3;
    -webkit-box-orient: vertical;
  }
  .t-q,
  .t-p {
    color: #b45309;
  }
  .t-p.kept {
    color: #15803d;
  }
  :global(:root[data-resolved-theme="dark"]) .t-q,
  :global(:root[data-resolved-theme="dark"]) .t-p {
    color: #fbbf24;
  }
  :global(:root[data-resolved-theme="dark"]) .t-p.kept {
    color: #4ade80;
  }
  .t-a {
    color: var(--muted);
  }
  .mini {
    position: relative;
    margin: 0.2rem 0.7rem 0;
    border-radius: 4px;
    background: color-mix(in srgb, var(--fg) 4%, transparent);
    cursor: pointer;
  }
  .mini svg {
    opacity: 0.8;
  }
  .viewport {
    position: absolute;
    top: 0;
    bottom: 0;
    border: 1.5px solid var(--accent);
    border-radius: 4px;
    background: color-mix(in srgb, var(--accent) 10%, transparent);
    pointer-events: none;
  }
  .legend {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem 1rem;
    margin: 0;
    padding: 0.45rem 0.8rem 0.55rem;
    list-style: none;
    color: var(--muted);
    font-size: 0.74em;
  }
  .legend li {
    display: flex;
    align-items: center;
    gap: 0.35rem;
  }
  .lg-dot {
    width: 0.6rem;
    height: 0.6rem;
    border-radius: 50%;
    background: var(--accent);
  }
  .lg-fork {
    width: 1.1rem;
    border-top: 2px dashed var(--muted);
  }
  .lg-to {
    width: 0.45rem;
    height: 0.45rem;
    border: 1.2px solid var(--muted);
    border-radius: 50%;
  }
  .lg-q {
    color: #f59e0b;
    font-weight: 800;
  }
  .lg-flag {
    width: 0;
    height: 0;
    border-top: 4px solid transparent;
    border-bottom: 4px solid transparent;
    border-left: 8px solid #16a34a;
  }
</style>
