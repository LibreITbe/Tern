<script lang="ts" module>
  import type { SpaceOverview } from "./api";
  /** Overviews asked recently (the composer asks on every recipient change). */
  const cache = new Map<string, { at: number; overview: SpaceOverview }>();
</script>

<script lang="ts">
  // A quiet line in the composer when a recipient belongs to a space: what's open
  // with them (waiting for your answer, the next meeting, last contact), so you
  // write with the context in mind. Cache only (`space_overview`).
  import { spaceOverview, type Space } from "./api";
  import { fromUnix, timeLabel } from "./caltime";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import { spacesFor } from "./spacematch";

  let { text, onOpenSpace }: { text: string; onOpenSpace?: (id: string) => void } = $props();

  const emails = $derived([...text.matchAll(/[^\s<>,;"()]+@[^\s<>,;"()]+\.[a-z]{2,}/gi)].map((m) => ({ name: null, email: m[0].toLowerCase() })));
  const spaces = $derived(spacesFor(emails).slice(0, 2));
  let overviews = $state<Record<string, SpaceOverview>>({});

  let timer: ReturnType<typeof setTimeout> | undefined;
  $effect(() => {
    const list = spaces.map((s) => $state.snapshot(s) as Space);
    clearTimeout(timer);
    timer = setTimeout(async () => {
      for (const s of list) {
        const hit = cache.get(s.id);
        if (hit && Date.now() - hit.at < 120_000) {
          overviews = { ...overviews, [s.id]: hit.overview };
          continue;
        }
        const o = await spaceOverview(s).catch(() => null);
        if (!o) continue;
        cache.set(s.id, { at: Date.now(), overview: o });
        overviews = { ...overviews, [s.id]: o };
      }
    }, 400);
    return () => clearTimeout(timer);
  });

  function facts(o: SpaceOverview): string[] {
    const now = Date.now() / 1000;
    const out: string[] = [];
    if (o.waiting.length) out.push(tn("{n} waiting for your answer", "{n} waiting for your answer", o.waiting.length));
    const next = o.meetings.find((m) => m.endUtc > now);
    if (next)
      out.push(
        t("meeting {when}", {
          when: `${dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(next.startUtc * 1000))}${next.allDay ? "" : " " + timeLabel(fromUnix(next.startUtc))}`,
        }),
      );
    if (o.last) {
      const d = Math.floor((now - o.last) / 86_400);
      out.push(d === 0 ? t("last contact today") : tn("last contact {n} day ago", "last contact {n} days ago", d));
    }
    return out;
  }
</script>

{#each spaces as s (s.id)}
  {@const o = overviews[s.id]}
  {#if o}
    <p class="hint" style:--sc={s.color || "var(--accent)"}>
      <span class="dot"></span>
      {#if onOpenSpace}
        <button class="name" onclick={() => onOpenSpace(s.id)} title={t("Open the space")}>{s.name}</button>
      {:else}
        <strong>{s.name}</strong>
      {/if}
      <span class="facts">{facts(o).join(" · ") || t("nothing open")}</span>
    </p>
  {/if}
{/each}

<style>
  .hint {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0.15rem 0 0.25rem;
    padding: 0.3rem 0.6rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--sc) 9%, transparent);
    font-size: 0.85em;
    min-width: 0;
  }
  .dot {
    flex: none;
    width: 0.55rem;
    height: 0.55rem;
    border-radius: 50%;
    background: var(--sc);
  }
  .name {
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 700;
  }
  .name:hover {
    text-decoration: underline;
  }
  .facts {
    min-width: 0;
    overflow: hidden;
    color: var(--muted);
    text-overflow: ellipsis;
    white-space: nowrap;
  }
</style>
