<script lang="ts">
  // A space's Pulse: is the relationship healthy? A year of mail with them per
  // week (theirs up, yours down, meetings marked), how quickly each side answers
  // (and whether that changed), and a plain sentence when something is unusual.
  // Cache only (`space_pulse`).
  import { spacePulse, type OccurrenceRow, type Space, type SpacePulse } from "./api";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let { space, meetings }: { space: Space; meetings: OccurrenceRow[] } = $props();

  let pulse = $state<SpacePulse | null>(null);
  let failed = $state(false);
  $effect(() => {
    const s = $state.snapshot(space) as Space;
    pulse = null;
    failed = false;
    spacePulse(s)
      .then((p) => s.id === space.id && (pulse = p))
      .catch(() => (failed = true));
  });

  const DAY = 86_400;
  const weeks = $derived(pulse?.weeks ?? []);
  const max = $derived(Math.max(1, ...weeks.map((w) => Math.max(w.received, w.sent))));
  const meetingWeeks = $derived(new Set(meetings.map((m) => weeks.findIndex((w) => m.startUtc >= w.start && m.startUtc < w.start + 7 * DAY)).filter((i) => i >= 0)));
  const activeShare = $derived(weeks.length ? weeks.filter((w) => w.received + w.sent > 0).length / weeks.length : 0);
  const quietDays = $derived(pulse?.last ? Math.floor((Date.now() / 1000 - pulse.last) / DAY) : null);

  /** "4 min", "3 h", "2 days". */
  function span(min: number | null): string {
    if (min === null) return "—";
    if (min < 60) return tn("{n} minute", "{n} minutes", Math.max(1, min));
    if (min < 48 * 60) return tn("{n} hour", "{n} hours", Math.round(min / 60));
    return tn("{n} day", "{n} days", Math.round(min / 1440));
  }
  /** Faster / slower than the three months before (only when clearly so). */
  function trend(now: number | null, before: number | null): "faster" | "slower" | null {
    if (now === null || before === null || Math.abs(now - before) < 30) return null;
    if (now < before / 1.5) return "faster";
    if (now > before * 1.5) return "slower";
    return null;
  }

  const lines = $derived.by((): { tone: "good" | "warn" | "plain"; text: string }[] => {
    const p = pulse;
    if (!p) return [];
    const out: { tone: "good" | "warn" | "plain"; text: string }[] = [];
    if (quietDays !== null && quietDays >= 21 && activeShare >= 0.35)
      out.push({ tone: "warn", text: tn("Quiet for {n} week — unusual for them.", "Quiet for {n} weeks — unusual for them.", Math.floor(quietDays / 7)) });
    const [now, before] = [p.conversationsNow, p.conversationsBefore];
    if (before >= 2 && now >= before * 1.4)
      out.push({ tone: "good", text: t("Busier than usual: {now} conversations in the last three months, {before} in the three before.", { now, before }) });
    else if (before >= 2 && now <= before * 0.6)
      out.push({ tone: "warn", text: t("Cooling down: {now} conversations in the last three months, {before} in the three before.", { now, before }) });
    else if (now) out.push({ tone: "plain", text: t("Steady: {now} conversations in the last three months.", { now }) });
    if (p.youReply !== null && p.theyReply !== null) {
      if (p.youReply > p.theyReply * 2 && p.youReply - p.theyReply > 120) out.push({ tone: "warn", text: t("They usually wait longer for you than you wait for them.") });
      else if (p.theyReply > p.youReply * 2 && p.theyReply - p.youReply > 120) out.push({ tone: "plain", text: t("You usually wait longer for them than they wait for you.") });
    }
    if (trend(p.youReply, p.youReplyBefore) === "slower") out.push({ tone: "warn", text: t("You answer them more slowly than in the three months before.") });
    return out;
  });

  const month = (s: number) => dateFormat({ month: "short" }).format(new Date(s * 1000));
  const weekLabel = (s: number) => dateFormat({ day: "numeric", month: "short" }).format(new Date(s * 1000));
</script>

<div class="pulse">
  {#if failed}
    <p class="muted">{t("Couldn't read the mail on this device.")}</p>
  {:else if !pulse}
    <p class="muted">{t("Loading…")}</p>
  {:else if !pulse.last}
    <p class="muted">{t("No mail with them in the mail saved on this device yet.")}</p>
  {:else}
    {#if lines.length}
      <ul class="lines">
        {#each lines as l (l.text)}
          <li class={l.tone}><Icon name={l.tone === "warn" ? "bell" : l.tone === "good" ? "sparkle" : "chart"} size={15} />{l.text}</li>
        {/each}
      </ul>
    {/if}

    <div class="body">
    <article class="card chart">
      <h2><Icon name="chart" size={15} />{t("A year of mail with them")}</h2>
      <div class="strip" role="img" aria-label={t("Messages per week: theirs above the line, yours below")}>
        {#each weeks as w, i (w.start)}
          <div class="week" title={`${weekLabel(w.start)}: ${t("{received} from them, {sent} from you", { received: w.received, sent: w.sent })}${meetingWeeks.has(i) ? " · " + t("Meeting") : ""}`}>
            <span class="up" style:height="{(w.received / max) * 100}%"></span>
            <span class="down" style:height="{(w.sent / max) * 100}%"></span>
            {#if meetingWeeks.has(i)}<span class="meet"></span>{/if}
          </div>
        {/each}
      </div>
      <div class="months">
        {#each weeks as w, i (w.start)}
          <span>{i % 9 === 0 ? month(w.start) : ""}</span>
        {/each}
      </div>
      <ul class="key">
        <li><span class="k-up"></span>{t("From them")}</li>
        <li><span class="k-down"></span>{t("From you")}</li>
        <li><span class="k-meet"></span>{t("Meeting")}</li>
      </ul>
    </article>

    <div class="replies">
      <article class="card stat">
        <h2><Icon name="reply" size={15} />{t("You answer them in")}</h2>
        <strong>{span(pulse.youReply)}</strong>
        {#if trend(pulse.youReply, pulse.youReplyBefore)}
          {@const tr = trend(pulse.youReply, pulse.youReplyBefore)}
          <span class={tr === "faster" ? "good" : "warn"}>{tr === "faster" ? t("faster than before ({was})", { was: span(pulse.youReplyBefore) }) : t("slower than before ({was})", { was: span(pulse.youReplyBefore) })}</span>
        {:else}
          <span class="muted">{t("median, last three months")}</span>
        {/if}
      </article>
      <article class="card stat">
        <h2><Icon name="mail" size={15} />{t("They answer you in")}</h2>
        <strong>{span(pulse.theyReply)}</strong>
        {#if trend(pulse.theyReply, pulse.theyReplyBefore)}
          {@const tr = trend(pulse.theyReply, pulse.theyReplyBefore)}
          <span class={tr === "faster" ? "good" : "warn"}>{tr === "faster" ? t("faster than before ({was})", { was: span(pulse.theyReplyBefore) }) : t("slower than before ({was})", { was: span(pulse.theyReplyBefore) })}</span>
        {:else}
          <span class="muted">{t("median, last three months")}</span>
        {/if}
      </article>
      <article class="card stat">
        <h2><Icon name="compose" size={15} />{t("Conversations")}</h2>
        <strong>{pulse.conversationsNow}</strong>
        <span class="muted">{t("last three months ({before} before)", { before: pulse.conversationsBefore })}</span>
      </article>
    </div>
    </div>
    <p class="muted small">{t("Made from the mail on this device; nothing leaves your computer.")}</p>
  {/if}
</div>

<style>
  .pulse {
    display: grid;
    gap: 1rem;
  }
  /* Wide windows: the year beside the three numbers; narrower: the numbers in a row below. */
  .body {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(14rem, 19rem);
    gap: 1rem;
    align-items: stretch;
  }
  .body .replies {
    grid-template-columns: minmax(0, 1fr);
    align-content: start;
  }
  @media (max-width: 1250px) {
    .body {
      grid-template-columns: minmax(0, 1fr);
    }
    .body .replies {
      grid-template-columns: repeat(auto-fit, minmax(13rem, 1fr));
    }
  }
  .chart {
    display: flex;
    flex-direction: column;
  }
  .muted {
    margin: 0;
    color: var(--muted);
  }
  .small {
    font-size: 0.82em;
  }
  .lines {
    display: grid;
    gap: 0.4rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .lines li {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    padding: 0.55rem 0.8rem;
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--fg) 5%, transparent);
    font-weight: 500;
  }
  .lines li.warn {
    background: color-mix(in srgb, #f59e0b 14%, transparent);
  }
  .lines li.good {
    background: color-mix(in srgb, #16a34a 13%, transparent);
  }
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card h2 {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 0 0.6rem;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .strip {
    display: grid;
    grid-template-columns: repeat(52, 1fr);
    gap: 2px;
    flex: 1;
    height: auto;
    min-height: 10rem;
  }
  .week {
    position: relative;
    display: grid;
    grid-template-rows: 1fr 1fr;
  }
  .week:hover {
    background: var(--hover);
  }
  .up,
  .down {
    width: 100%;
    border-radius: 2px;
  }
  .up {
    align-self: end;
    background: var(--sc, var(--accent));
  }
  .down {
    align-self: start;
    border-top: 1px solid var(--border);
    background: color-mix(in srgb, var(--sc, var(--accent)) 40%, transparent);
  }
  .meet {
    position: absolute;
    left: 50%;
    top: 50%;
    width: 7px;
    height: 7px;
    border: 2px solid var(--surface);
    border-radius: 50%;
    background: #f59e0b;
    transform: translate(-50%, -50%);
  }
  .months {
    display: grid;
    grid-template-columns: repeat(52, 1fr);
    margin-top: 0.3rem;
    color: var(--muted);
    font-size: 0.72em;
    white-space: nowrap;
  }
  .key {
    display: flex;
    flex-wrap: wrap;
    gap: 1rem;
    margin: 0.6rem 0 0;
    padding: 0;
    list-style: none;
    color: var(--muted);
    font-size: 0.82em;
  }
  .key li {
    display: flex;
    align-items: center;
    gap: 0.35rem;
  }
  .key span {
    width: 0.8rem;
    height: 0.8rem;
    border-radius: 3px;
  }
  .k-up {
    background: var(--sc, var(--accent));
  }
  .k-down {
    background: color-mix(in srgb, var(--sc, var(--accent)) 40%, transparent);
  }
  .key .k-meet {
    border-radius: 50%;
    background: #f59e0b;
  }
  .replies {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(13rem, 1fr));
    gap: 1rem;
  }
  .stat {
    display: grid;
    gap: 0.15rem;
  }
  .stat strong {
    font-size: 1.6rem;
  }
  .stat span {
    font-size: 0.85em;
  }
  .good {
    color: color-mix(in srgb, #16a34a 80%, var(--fg));
  }
  .warn {
    color: color-mix(in srgb, #d97706 85%, var(--fg));
  }
</style>
