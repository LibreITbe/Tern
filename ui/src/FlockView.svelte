<script lang="ts">
  // Flock: everyone you mail with, as a sky. You in the middle; the more (and the more
  // recently) you talk, the closer someone is. Spaces are constellations in their own
  // colour; lines join people who share conversations; a halo marks who's waiting for
  // your answer. A slider looks back up to a year (each view is three months). People
  // you used to talk to but no longer do sit at the edge, and are listed as drifting.
  // Everything comes from the cache (`flock`, `nudges`); nothing moves on its own.
  import { onDestroy } from "svelte";
  import { flock, nudges, onAppEvent, type Address, type Flock, type FlockPerson, type Row, type Space } from "./api";
  import { accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { reducedMotion } from "./focus.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { CADENCES, cadenceLabel } from "./cadence";

  let {
    onWrite,
    onSearch,
    onOpenSpace,
    onOpen,
    space = null,
    onAddToSpace,
  }: {
    onWrite: (account: string, to: Address) => void;
    onSearch: (query: string, title: string) => void;
    onOpenSpace: (id: string) => void;
    onOpen: (row: Row) => void;
    /** One space's flock: its people grouped by where they work, others as bridges. */
    space?: Space | null;
    /** Add a bridge's address to the space. */
    onAddToSpace?: (email: string) => void;
  } = $props();

  const DAY = 86_400;
  const WINDOW = 91 * DAY;
  /** Weeks back from now that the period ends (the slider). */
  let weeksBack = $state(0);
  let data = $state<Flock | null>(null);
  let waiting = $state<Row[]>([]);
  let selected = $state<string | null>(null);
  let hovered = $state<string | null>(null);
  let width = $state(800);
  let height = $state(600);

  const until = $derived(Math.floor(Date.now() / 1000) - weeksBack * 7 * DAY);
  const from = $derived(until - WINDOW);
  const ownAccount = $derived(accounts.list.find((a) => !a.sharedFrom)?.key ?? "");

  let timer: ReturnType<typeof setTimeout> | undefined;
  let asked = 0;
  async function load() {
    const n = ++asked;
    const [f, w] = await Promise.all([flock(from, until, space ? $state.snapshot(space) : null), weeksBack === 0 ? nudges().catch(() => null) : Promise.resolve(null)]);
    if (n !== asked) return;
    data = f;
    waiting = w?.waiting ?? [];
  }
  $effect(() => {
    void from;
    void space?.id;
    void space?.domains.join();
    void space?.addresses.join();
    clearTimeout(timer);
    timer = setTimeout(() => void load(), data ? 120 : 0);
  });
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && weeksBack === 0) {
      clearTimeout(timer);
      timer = setTimeout(() => void load(), 2000);
    }
  });
  onDestroy(() => {
    clearTimeout(timer);
    void unlisten.then((f) => f());
  });

  // --- layout -------------------------------------------------------------------

  const spaces = $derived(prefs.value.spaces ?? []);
  const vips = $derived(new Set(prefs.value.vips ?? []));
  const waitingBy = $derived.by(() => {
    const m = new Map<string, Row[]>();
    for (const r of waiting) for (const a of r.from) m.set(a.email.toLowerCase(), [...(m.get(a.email.toLowerCase()) ?? []), r]);
    return m;
  });
  function spaceOf(email: string) {
    const host = email.split("@")[1] ?? "";
    return spaces.find((s) => s.addresses.includes(email) || s.domains.some((d) => host === d || host.endsWith("." + d))) ?? null;
  }
  /** A stable number in [0, 1) per string (for small, repeatable offsets). */
  function hash(s: string) {
    let h = 2166136261;
    for (let i = 0; i < s.length; i++) h = Math.imul(h ^ s.charCodeAt(i), 16777619);
    return ((h >>> 0) % 10000) / 10000;
  }
  const hue = (s: string) => Math.floor(hash(s) * 360);

  type Node = FlockPerson & { x: number; y: number; r: number; color: string; space: string | null; drifting: boolean; waiting: number; vip: boolean; fresh: boolean };

  /** In a space's flock: one of its people (else a bridge). */
  function inSpace(email: string) {
    if (!space) return false;
    const host = email.split("@")[1] ?? "";
    return space.addresses.includes(email) || space.domains.some((d) => host === d || host.endsWith("." + d));
  }
  /** The group (constellation) someone belongs to: a space, or in a space's flock the domain. */
  function groupOf(email: string): { id: string; name: string; color: string } | null {
    if (space) {
      if (!inSpace(email)) return null;
      const host = email.split("@")[1] ?? "";
      const d = space.domains.find((x) => host === x || host.endsWith("." + x)) ?? host;
      const several = space.domains.length + (space.addresses.length ? 1 : 0) > 1;
      return { id: "d:" + d, name: d, color: several ? `hsl(${hue(d)} 55% 50%)` : space.color || "var(--accent)" };
    }
    const s = spaceOf(email);
    return s ? { id: s.id, name: s.name, color: s.color || "var(--accent)" } : null;
  }
  type Group = { id: string | null; name: string; color: string; people: FlockPerson[]; angle: number; start: number; end: number };

  const cx = $derived(width / 2);
  const cy = $derived(height / 2);
  const outer = $derived(Math.max(120, Math.min(width, height) / 2 - 46));
  const inner = $derived(Math.min(110, outer * 0.32));

  const layout = $derived.by((): { nodes: Node[]; groups: Group[] } => {
    if (!data) return { nodes: [], groups: [] };
    const people = data.people;
    const maxConv = Math.max(1, ...people.map((p) => p.conversations));
    // Groups: each space with members, then everyone else.
    const byGroup = new Map<string, Group>();
    for (const p of people) {
      const g = groupOf(p.email);
      if (!g) continue;
      const known = byGroup.get(g.id);
      if (known) known.people.push(p);
      else byGroup.set(g.id, { id: g.id, name: g.name, color: g.color, people: [p], angle: 0, start: 0, end: 0 });
    }
    // Spaces in their own order; a space's domains biggest first.
    const groups: Group[] = space
      ? [...byGroup.values()].sort((a, b) => b.people.length - a.people.length || a.name.localeCompare(b.name))
      : spaces.flatMap((s) => byGroup.get(s.id) ?? []);
    const rest = people.filter((p) => !groupOf(p.email));
    if (rest.length) groups.push({ id: null, name: "", color: "", people: rest, angle: 0, start: 0, end: 0 });
    // Each group gets a share of the circle by size (at least a little), starting at the top.
    const total = groups.reduce((n, g) => n + Math.max(g.people.length, 3), 0);
    let a = -Math.PI / 2;
    const nodes: Node[] = [];
    for (const g of groups) {
      const share = (Math.max(g.people.length, 3) / total) * Math.PI * 2;
      g.angle = a + share / 2;
      g.start = a;
      g.end = a + share;
      const sorted = [...g.people].sort((x, y) => y.conversations - x.conversations || x.email.localeCompare(y.email));
      sorted.forEach((p, i) => {
        const drifting = p.conversations === 0;
        const recency = Math.max(0, Math.min(1, (until - p.last) / WINDOW));
        const strength = Math.log1p(p.conversations) / Math.log1p(maxConv);
        const closeness = drifting ? 0 : 0.65 * strength + 0.35 * (1 - recency);
        const d = drifting ? outer + 18 : inner + (1 - closeness) * (outer - inner);
        // Golden-ratio steps spread the closest people around the sector instead of
        // stacking them at its start (they're sorted by contact).
        const step = sorted.length > 1 ? (i * 0.6180339887) % 1 : 0.5;
        const angle = a + (0.04 + step * 0.92) * share + (hash(p.email) - 0.5) * (share / Math.max(sorted.length, 6)) * 0.5;
        const r = drifting ? 5 : Math.min(22, 6 + 3.2 * Math.sqrt(p.conversations));
        nodes.push({
          ...p,
          x: cx + Math.cos(angle) * d,
          y: cy + Math.sin(angle) * d,
          r,
          // People outside a space are calm, so constellations stand out (in a
          // space's flock the bridges are plain grey).
          color: g.id ? g.color : space ? "hsl(220 8% 62%)" : `hsl(${hue(p.email)} 22% 56%)`,
          space: g.id,
          drifting,
          waiting: waitingBy.get(p.email)?.length ?? 0,
          vip: vips.has(p.email),
          fresh: !drifting && p.previous === 0,
        });
      });
      a += share;
    }
    return { nodes, groups };
  });
  const byEmail = $derived(new Map(layout.nodes.map((n) => [n.email, n])));
  const focus = $derived(hovered ?? selected);
  const neighbours = $derived.by(() => {
    const s = new Set<string>();
    if (!focus || !data) return s;
    for (const l of data.links) {
      if (l.a === focus) s.add(l.b);
      if (l.b === focus) s.add(l.a);
    }
    return s;
  });
  const maxWeight = $derived(Math.max(1, ...(data?.links ?? []).map((l) => l.weight)));
  /** Names shown next to the biggest stars (and the one in focus). */
  const labelled = $derived(new Set([...layout.nodes].filter((n) => !n.drifting).sort((a, b) => b.conversations - a.conversations).slice(0, 14).map((n) => n.email)));
  const initials = (p: FlockPerson) =>
    (p.name ?? p.email)
      .split(/[\s.@_-]+/)
      .filter(Boolean)
      .slice(0, 2)
      .map((w) => w[0]!.toUpperCase())
      .join("");
  const short = (p: FlockPerson) => (p.name ?? p.email.split("@")[0]).split(/\s+/)[0];

  const person = $derived(selected ? (byEmail.get(selected) ?? null) : null);
  /** In a space's flock: the person you mail most there. */
  const keyPerson = $derived(space ? ([...layout.nodes].filter((n) => n.space && !n.drifting).sort((a, b) => b.conversations - a.conversations)[0]?.email ?? null) : null);
  const bridges = $derived(space ? layout.nodes.filter((n) => !n.space && !n.drifting) : []);
  const newFaces = $derived(space && weeksBack < 40 ? layout.nodes.filter((n) => n.space && n.fresh) : []);
  const drifting = $derived(layout.nodes.filter((n) => n.drifting));
  const active = $derived(layout.nodes.filter((n) => !n.drifting));
  const fmt = (s: number) => dateFormat({ day: "numeric", month: "short", year: "numeric" }).format(new Date(s * 1000));
  const ago = (at: number) => {
    const d = Math.max(0, Math.floor((Date.now() / 1000 - at) / DAY));
    return d === 0 ? t("today") : d === 1 ? t("yesterday") : tn("{n} day ago", "{n} days ago", d);
  };
  const moving = $derived(!reducedMotion());

  /** A person's keep-in-touch rhythm (synced setting `keepInTouch`). */
  const touchDays = (email: string) => (prefs.value.keepInTouch ?? []).find((k) => k.email === email)?.days ?? 0;
  function setTouch(p: FlockPerson, days: number) {
    const rest = (prefs.value.keepInTouch ?? []).filter((k) => k.email !== p.email);
    void updatePrefs({ keepInTouch: days ? [...rest, { email: p.email, name: p.name, days }] : rest });
  }

  function key(e: KeyboardEvent, email: string) {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      selected = selected === email ? null : email;
    }
  }
</script>

<svelte:window onkeydown={(e) => e.key === "Escape" && selected && !document.querySelector('[aria-modal="true"]') && (selected = null)} />
<div class="flock">
  <div class="sky" bind:clientWidth={width} bind:clientHeight={height}>
    <svg width={width} height={height} role="img" aria-label={t("Flock: the people you mail with")}>
      <defs>
        <radialGradient id="flock-glow">
          <stop offset="0%" stop-color="var(--accent)" stop-opacity="0.32" />
          <stop offset="100%" stop-color="var(--accent)" stop-opacity="0" />
        </radialGradient>
        <filter id="flock-halo" x="-100%" y="-100%" width="300%" height="300%"><feGaussianBlur stdDeviation="5" /></filter>
      </defs>
      <!-- Empty sky: a click lets go of the selection. -->
      <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
      <rect width={width} height={height} fill="transparent" onclick={() => (selected = null)} />
      <!-- Orbits: closer = more contact. -->
      {#each [0, 0.5, 1] as f (f)}
        <circle class="orbit" cx={cx} cy={cy} r={inner + f * (outer - inner)} />
      {/each}
      <circle class="orbit edge" cx={cx} cy={cy} r={outer + 18} />
      <circle cx={cx} cy={cy} r={inner * 0.9} fill="url(#flock-glow)" />
      <!-- Constellations: an arc in the space's colour along the edge of its sector. -->
      {#each layout.groups.filter((g) => g.id) as g (g.id)}
        {@const r = outer + 8}
        {@const s0 = g.start + 0.03}
        {@const s1 = g.end - 0.03}
        <path
          class="arc"
          stroke={g.color}
          d="M {cx + Math.cos(s0) * r} {cy + Math.sin(s0) * r} A {r} {r} 0 {s1 - s0 > Math.PI ? 1 : 0} 1 {cx + Math.cos(s1) * r} {cy + Math.sin(s1) * r}"
        />
        <path
          class="wedge"
          fill={g.color}
          d="M {cx} {cy} L {cx + Math.cos(s0) * r} {cy + Math.sin(s0) * r} A {r} {r} 0 {s1 - s0 > Math.PI ? 1 : 0} 1 {cx + Math.cos(s1) * r} {cy + Math.sin(s1) * r} Z"
        />
      {/each}
      <!-- Constellation names. -->
      {#each layout.groups.filter((g) => g.id) as g (g.id)}
        {@const c = Math.cos(g.angle)}
        {@const anchor = c > 0.3 ? "start" : c < -0.3 ? "end" : "middle"}
        {@const textW = g.name.length * 8.6}
        {@const rawX = cx + c * (outer + 34)}
        {@const lx =
          anchor === "start" ? Math.min(rawX, width - 10 - textW) : anchor === "end" ? Math.max(rawX, 10 + textW) : Math.max(10 + textW / 2, Math.min(rawX, width - 10 - textW / 2))}
        {@const ly = Math.max(16, Math.min(cy + Math.sin(g.angle) * (outer + 34), height - 96))}
        <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
        <text class="space-name" class:plain={!!space} x={lx} y={ly} fill={g.color} text-anchor={anchor} onclick={() => !space && onOpenSpace(g.id!)}>{g.name}</text>
      {/each}
      <!-- Lines between people in the same conversations. -->
      {#each data?.links ?? [] as l (l.a + l.b)}
        {@const a = byEmail.get(l.a)}
        {@const b = byEmail.get(l.b)}
        {#if a && b}
          {@const lit = focus && (l.a === focus || l.b === focus)}
          <line
            class="link"
            class:lit
            class:dim={focus && !lit}
            x1={a.x}
            y1={a.y}
            x2={b.x}
            y2={b.y}
            stroke={a.space && a.space === b.space ? a.color : "currentColor"}
            stroke-width={lit ? 1.6 : 0.6 + (l.weight / maxWeight) * 1.6}
          />
        {/if}
      {/each}
      <!-- Lines from you to whoever is in focus. -->
      {#if focus && byEmail.get(focus)}
        {@const f = byEmail.get(focus)!}
        <line class="link you" x1={cx} y1={cy} x2={f.x} y2={f.y} />
      {/if}
      <!-- You. -->
      <g class="me" transform="translate({cx} {cy})">
        <circle r="24" />
        <text dy="0.35em" text-anchor="middle">{t("You")}</text>
      </g>
      <!-- Everyone else. -->
      {#each layout.nodes as n (n.email)}
        {@const dim = focus && focus !== n.email && !neighbours.has(n.email)}
        <g
          class="star"
          class:drifting={n.drifting}
          class:dim
          class:picked={selected === n.email}
          class:moving
          style:transform="translate({n.x}px, {n.y}px)"
          role="button"
          tabindex="0"
          aria-label={`${n.name ?? n.email}: ${tn("{n} conversation", "{n} conversations", n.conversations)}`}
          aria-pressed={selected === n.email}
          onclick={() => (selected = selected === n.email ? null : n.email)}
          onkeydown={(e) => key(e, n.email)}
          onpointerenter={() => (hovered = n.email)}
          onpointerleave={() => (hovered = null)}
          onfocus={() => (hovered = n.email)}
          onblur={() => (hovered = null)}
        >
          {#if n.waiting}<circle class="halo" r={n.r + 7} filter="url(#flock-halo)" />{/if}
          {#if n.vip}<circle class="vip" r={n.r + 3.5} />{/if}
          {#if keyPerson === n.email}<circle class="key" r={n.r + 6} stroke={n.color} />{/if}
          <circle class="dot" r={n.r} fill={n.color} />
          {#if n.r >= 12}<text class="ini" dy="0.35em" text-anchor="middle" font-size={Math.round(n.r * 0.72)}>{initials(n)}</text>{/if}
          {#if space && n.fresh && n.space && weeksBack < 40}<text class="new" y={-n.r - 6} text-anchor="middle">{t("new")}</text>{/if}
          {#if labelled.has(n.email) || focus === n.email}
            <text class="name" y={n.r + 13} text-anchor="middle">{short(n)}</text>
          {/if}
        </g>
      {/each}
    </svg>

    <div class="time">
      <label class="slider">
        <span class="when">{weeksBack === 0 ? t("The last three months") : t("Three months up to {date}", { date: fmt(until) })}</span>
        <input type="range" min="0" max="52" step="1" value={52 - weeksBack} oninput={(e) => (weeksBack = 52 - Number(e.currentTarget.value))} aria-label={t("Look back in time")} />
        <span class="ends"><span>{t("A year ago")}</span><span>{t("Now")}</span></span>
      </label>
    </div>
  </div>

  <aside class="panel">
    {#if person}
      {@const p = person}
      <div class="card">
        <div class="who-head">
          <Avatar address={{ name: p.name, email: p.email }} size={44} />
          <div class="who-text">
            <strong>{p.name ?? p.email}</strong>
            {#if p.name}<span class="muted">{p.email}</span>{/if}
          </div>
          <button class="ghost" aria-label={t("Close")} onclick={() => (selected = null)}><Icon name="close" size={16} /></button>
        </div>
        <ul class="facts">
          <li>{tn("{n} conversation in this period", "{n} conversations in this period", p.conversations)}</li>
          {#if p.sent || p.received}<li>{t("You wrote {sent} · they wrote {received}", { sent: p.sent, received: p.received })}</li>{/if}
          <li>{t("Last contact {when}", { when: ago(p.last) })}</li>
          {#if p.previous && p.previous !== p.conversations}
            <li class:down={p.previous > p.conversations}>{t("{n} in the three months before", { n: p.previous })}</li>
          {/if}
        </ul>
        {#if space && !inSpace(p.email)}
          <p class="muted small">{t("Not in {space}, but in conversations with them.", { space: space.name })}</p>
          {#if onAddToSpace}
            <button class="secondary small-btn" onclick={() => onAddToSpace(p.email)}><Icon name="plus" size={13} />{t("Add to {space}", { space: space.name })}</button>
          {/if}
        {:else if !space && spaceOf(p.email)}
          {@const s = spaceOf(p.email)!}
          <button class="chip" style:--sc={s.color || "var(--accent)"} onclick={() => onOpenSpace(s.id)}><span class="dot-s"></span>{s.name}</button>
        {/if}
        {#each waitingBy.get(p.email) ?? [] as r (r.account + r.id)}
          <button class="waiting" onclick={() => onOpen(r)}><Icon name="reply" size={13} />{t("Waiting for your answer")}: {r.subject || t("(no subject)")}</button>
        {/each}
        <label class="touch">
          <span>{t("Keep in touch")}</span>
          <select value={touchDays(p.email)} onchange={(e) => setTouch(p, Number(e.currentTarget.value))}>
            {#each CADENCES as d (d)}<option value={d}>{cadenceLabel(d)}</option>{/each}
          </select>
        </label>
        <div class="buttons">
          <button disabled={!ownAccount} onclick={() => onWrite(ownAccount, { name: p.name, email: p.email })}><Icon name="compose" size={15} />{t("Write")}</button>
          <button class="secondary" onclick={() => onSearch(`from:${p.email}`, p.name ?? p.email)}><Icon name="mail" size={15} />{t("Their mail")}</button>
        </div>
      </div>
    {:else}
      <div class="card">
        <h2>{space ? t("Their flock") : t("Your flock")}</h2>
        <p class="muted">
          {#if data && space}
            {tn("{n} person", "{n} people", active.length - bridges.length)}{bridges.length ? ` · ${tn("{n} bridge", "{n} bridges", bridges.length)}` : ""}
          {:else if data}
            {tn("{n} person", "{n} people", active.length)}{layout.groups.filter((g) => g.id).length ? ` · ${tn("{n} constellation", "{n} constellations", layout.groups.filter((g) => g.id).length)}` : ""}
          {:else}{t("Loading…")}{/if}
        </p>
        <ul class="legend">
          <li><span class="l-dot"></span>{t("Closer to you: more, and more recent, mail")}</li>
          <li><span class="l-line"></span>{t("Lines: in the same conversations")}</li>
          <li><span class="l-halo"></span>{t("Halo: waiting for your answer")}</li>
          {#if space}
            <li><span class="l-key"></span>{t("Ring: the person you mail most")}</li>
            <li><span class="l-space"></span>{t("Colours: where they work")}</li>
            <li><span class="l-bridge"></span>{t("Grey: others in their conversations (bridges)")}</li>
          {:else}
            <li><span class="l-vip"></span>{t("Ring: a VIP")}</li>
            <li><span class="l-space"></span>{t("Colours: your spaces")}</li>
          {/if}
        </ul>
        <p class="muted small">{t("Made from the mail on this device; nothing leaves your computer.")}</p>
      </div>
      {#if newFaces.length}
        <div class="card">
          <h2><Icon name="sparkle" size={14} />{t("New faces")}</h2>
          <p class="muted small">{t("No mail with them in the three months before.")}</p>
          {#each newFaces as d (d.email)}
            <button class="row" onclick={() => (selected = d.email)}>
              <Avatar address={{ name: d.name, email: d.email }} size={26} />
              <span class="row-text"><span>{d.name ?? d.email}</span><span class="muted small">{d.email}</span></span>
            </button>
          {/each}
        </div>
      {/if}
      {#if bridges.length}
        <div class="card">
          <h2><Icon name="contacts" size={14} />{t("Bridges")}</h2>
          <p class="muted small">{t("Not in this space, but in its conversations: colleagues, partners, advisers.")}</p>
          {#each bridges.slice(0, 8) as d (d.email)}
            <button class="row" onclick={() => (selected = d.email)}>
              <Avatar address={{ name: d.name, email: d.email }} size={26} />
              <span class="row-text"><span>{d.name ?? d.email}</span><span class="muted small">{tn("{n} conversation", "{n} conversations", d.conversations)}</span></span>
            </button>
          {/each}
        </div>
      {/if}
      {#if drifting.length}
        <div class="card">
          <h2><Icon name="clock" size={14} />{t("Drifting away")}</h2>
          <p class="muted small">{t("You mailed a lot before, but not in this period.")}</p>
          {#each drifting as d (d.email)}
            <button class="row" onclick={() => (selected = d.email)}>
              <Avatar address={{ name: d.name, email: d.email }} size={26} />
              <span class="row-text"><span>{d.name ?? d.email}</span><span class="muted small">{t("Last contact {when}", { when: ago(d.last) })}</span></span>
            </button>
          {/each}
        </div>
      {/if}
      {#if waiting.length}
        <div class="card">
          <h2><Icon name="reply" size={14} />{t("Waiting for your answer")}</h2>
          {#each [...waitingBy.keys()].filter((e) => byEmail.has(e)).slice(0, 6) as e (e)}
            {@const n = byEmail.get(e)!}
            <button class="row" onclick={() => (selected = e)}>
              <Avatar address={{ name: n.name, email: n.email }} size={26} />
              <span class="row-text"><span>{n.name ?? n.email}</span><span class="muted small">{waitingBy.get(e)![0].subject}</span></span>
            </button>
          {/each}
        </div>
      {/if}
    {/if}
  </aside>
</div>

<style>
  .flock {
    display: flex;
    flex: 1;
    min-height: 0;
    min-width: 0;
  }
  .sky {
    position: relative;
    flex: 1;
    min-width: 0;
    min-height: 0;
    overflow: hidden;
    background: radial-gradient(ellipse at center, color-mix(in srgb, var(--accent) 7%, transparent), transparent 70%);
  }
  svg {
    position: absolute;
    inset: 0;
    color: var(--fg);
  }
  .orbit {
    pointer-events: none;
    fill: none;
    stroke: color-mix(in srgb, var(--fg) 9%, transparent);
    stroke-dasharray: 2 6;
  }
  .orbit.edge {
    stroke: color-mix(in srgb, var(--fg) 5%, transparent);
  }
  .arc {
    fill: none;
    stroke-width: 3;
    stroke-linecap: round;
    stroke-opacity: 0.75;
  }
  .wedge {
    fill-opacity: 0.05;
    pointer-events: none;
  }
  .space-name {
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    cursor: pointer;
  }
  .link {
    stroke-opacity: 0.16;
    transition: stroke-opacity 0.2s;
  }
  .link.lit {
    stroke-opacity: 0.75;
  }
  .link.dim {
    stroke-opacity: 0.04;
  }
  .link.you {
    stroke: var(--accent);
    stroke-opacity: 0.6;
    stroke-dasharray: 3 4;
  }
  .me circle {
    fill: var(--accent);
    stroke: color-mix(in srgb, #fff 40%, var(--accent));
    stroke-width: 2;
  }
  .me text {
    fill: #fff;
    font-size: 0.72rem;
    font-weight: 700;
  }
  .star {
    cursor: pointer;
    outline: none;
    transition: opacity 0.2s;
  }
  /* Positions glide when the slider moves (an interaction), never on their own. */
  .star.moving {
    transition:
      transform 0.6s var(--ease, ease),
      opacity 0.2s;
  }
  .star.dim {
    opacity: 0.25;
  }
  .star.drifting .dot {
    fill-opacity: 0.35;
  }
  .dot {
    stroke: color-mix(in srgb, #fff 35%, transparent);
    stroke-width: 1;
  }
  .star:hover .dot,
  .star:focus-visible .dot,
  .star.picked .dot {
    stroke: var(--fg);
    stroke-width: 2.5;
  }
  .halo {
    fill: #f59e0b;
    opacity: 0.55;
  }
  .vip {
    fill: none;
    stroke: #fbbf24;
    stroke-width: 1.6;
  }
  .ini {
    fill: #fff;
    font-weight: 700;
    pointer-events: none;
  }
  .name {
    fill: var(--fg);
    font-size: 0.72rem;
    font-weight: 600;
    paint-order: stroke;
    stroke: var(--surface);
    stroke-width: 3px;
    pointer-events: none;
  }
  .time {
    position: absolute;
    left: 50%;
    bottom: 0.9rem;
    transform: translateX(-50%);
    width: min(30rem, calc(100% - 2rem));
    padding: 0.55rem 0.9rem 0.45rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 88%, transparent);
    backdrop-filter: blur(8px);
  }
  .slider {
    display: grid;
    gap: 0.25rem;
  }
  .when {
    font-weight: 600;
    font-size: 0.88em;
    text-align: center;
  }
  .slider input {
    width: 100%;
    accent-color: var(--accent);
  }
  .ends {
    display: flex;
    justify-content: space-between;
    color: var(--muted);
    font-size: 0.75em;
  }
  .panel {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    align-content: start;
    gap: 0.8rem;
    width: 19rem;
    flex-shrink: 0;
    min-height: 0;
    overflow-y: auto;
    padding: 0.9rem;
    border-left: 1px solid var(--border);
  }
  .card {
    display: grid;
    gap: 0.45rem;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card h2 {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin: 0;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .muted {
    margin: 0;
    color: var(--muted);
    font-size: 0.88em;
  }
  .small {
    font-size: 0.78em;
  }
  .who-head {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .who-text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .who-text > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .facts {
    display: grid;
    gap: 0.2rem;
    margin: 0;
    padding: 0;
    list-style: none;
    font-size: 0.9em;
  }
  .facts .down {
    color: #f59e0b;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    justify-self: start;
    padding: 0.1rem 0.6rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--sc) 16%, transparent);
    color: var(--fg);
    font-size: 0.82em;
    font-weight: 600;
  }
  .dot-s {
    width: 0.55rem;
    height: 0.55rem;
    border-radius: 50%;
    background: var(--sc);
  }
  .waiting {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    padding: 0.3rem 0.5rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #f59e0b 14%, transparent);
    color: var(--fg);
    font-size: 0.84em;
    font-weight: 500;
    text-align: start;
    justify-content: flex-start;
  }
  .touch {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    font-size: 0.88em;
  }
  .touch span {
    white-space: nowrap;
  }
  .touch select {
    flex: 1 1 0;
    width: 0;
    min-width: 0;
    max-width: 9rem;
  }
  .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .buttons button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  .legend {
    display: grid;
    gap: 0.35rem;
    margin: 0.2rem 0;
    padding: 0;
    list-style: none;
    font-size: 0.84em;
  }
  .legend li {
    display: flex;
    align-items: center;
    gap: 0.55rem;
  }
  .legend li > span {
    flex: none;
    width: 0.9rem;
    height: 0.9rem;
    border-radius: 50%;
  }
  .l-dot {
    background: radial-gradient(circle, var(--accent) 40%, transparent 42%);
  }
  .legend .l-line {
    height: 2px !important;
    border-radius: 0 !important;
    background: color-mix(in srgb, var(--fg) 45%, transparent);
  }
  .l-halo {
    background: radial-gradient(circle, #f59e0b 30%, color-mix(in srgb, #f59e0b 25%, transparent) 60%, transparent 70%);
  }
  .l-vip {
    border: 2px solid #fbbf24;
  }
  .l-key {
    border: 2px dashed var(--accent);
  }
  .l-bridge {
    background: hsl(220 8% 62%);
  }
  .key {
    fill: none;
    stroke-width: 1.5;
    stroke-dasharray: 3 3;
  }
  .new {
    fill: var(--accent);
    font-size: 0.62rem;
    font-weight: 800;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    paint-order: stroke;
    stroke: var(--surface);
    stroke-width: 3px;
    pointer-events: none;
  }
  .space-name.plain {
    cursor: default;
  }
  .small-btn {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    justify-self: start;
    font-size: 0.85em;
  }
  .l-space {
    background: conic-gradient(#0d9488 0 33%, #e11d48 0 66%, #d97706 0);
  }
  .row {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    width: 100%;
    padding: 0.3rem 0.35rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .row:hover {
    background: var(--hover);
  }
  .row-text {
    display: grid;
    min-width: 0;
  }
  .row-text > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  :global(:root[data-compact]) .flock {
    flex-direction: column;
  }
  :global(:root[data-compact]) .sky {
    min-height: 26rem;
  }
  :global(:root[data-compact]) .panel {
    width: auto;
    border-left: 0;
  }
</style>
