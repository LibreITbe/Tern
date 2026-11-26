<script lang="ts">
  // Statistics (its own module in the rail): how much mail comes and goes, when,
  // from whom, and how fast you usually answer. Computed in Rust from the mail
  // cached on this computer; nothing is sent anywhere.
  import { onDestroy } from "svelte";
  import { mailStats, onAppEvent, toCommandError, type MailStats } from "./api";
  import Avatar from "./Avatar.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let { active, onSearch }: { active: boolean; onSearch: (query: string, title: string) => void } = $props();

  let stats = $state<MailStats | null>(null);
  let error = $state<string | null>(null);

  async function load() {
    try {
      stats = await mailStats();
      error = null;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  $effect(() => {
    if (active) void load();
  });
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.emails && active) void load();
  });
  onDestroy(() => unlisten.then((f) => f()));

  const weekMax = $derived(Math.max(1, ...(stats?.weeks ?? []).map((w) => Math.max(w.received, w.sent))));
  const hourMax = $derived(Math.max(1, ...(stats?.hours ?? [])));
  const dayMax = $derived(Math.max(1, ...(stats?.weekdays ?? [])));
  const busiestHour = $derived(stats && stats.hours.some((h) => h) ? stats.hours.indexOf(Math.max(...stats.hours)) : null);
  const busiestDay = $derived(stats && stats.weekdays.some((d) => d) ? stats.weekdays.indexOf(Math.max(...stats.weekdays)) : null);
  const weekdayName = (i: number) => dateFormat({ weekday: "long" }).format(new Date(2026, 10, 23 + i));
  const weekdayShort = (i: number) => dateFormat({ weekday: "narrow" }).format(new Date(2026, 10, 23 + i));
  const weekLabel = (start: number) => dateFormat({ day: "numeric", month: "short" }).format(new Date(start * 1000));

  function duration(min: number): string {
    if (min < 60) return tn("{n} minute", "{n} minutes", min);
    const h = Math.round(min / 6) / 10;
    if (h < 48) return tn("{n} hour", "{n} hours", h);
    return tn("{n} day", "{n} days", Math.round(h / 24));
  }
</script>

<section class="stats" aria-label={t("Statistics")}>
  <div class="scroll">
    <header>
      <h1>{t("Statistics")}</h1>
      <p class="hint">
        {t("Your inboxes and sent mail, computed on this computer from the mail it keeps. Nothing is sent anywhere.")}
        {#if stats?.since}{t("Mail since {date} is counted.", { date: dateFormat({ day: "numeric", month: "long", year: "numeric" }).format(new Date(stats.since * 1000)) })}{/if}
      </p>
    </header>
    {#if error}
      <p class="error" role="alert">{error}</p>
    {:else if !stats}
      <p class="hint">{t("Loading…")}</p>
    {:else}
      <div class="tiles">
        <div class="tile"><span class="big">{stats.received30}</span><span>{t("received in 30 days")}</span></div>
        <div class="tile"><span class="big">{stats.sent30}</span><span>{t("sent in 30 days")}</span></div>
        <div class="tile">
          <span class="big">{stats.replyMinutes !== null ? duration(stats.replyMinutes) : "—"}</span>
          <span>{t("your usual reply time")}{#if stats.replies}<small> · {tn("{n} reply", "{n} replies", stats.replies)}</small>{/if}</span>
        </div>
        <div class="tile">
          <span class="big day-name">{busiestDay !== null ? weekdayName(busiestDay) : "—"}</span>
          <span>{busiestHour !== null ? t("busiest day · most mail around {hour}:00", { hour: busiestHour }) : t("busiest day")}</span>
        </div>
      </div>

      <article class="card">
        <h2>{t("Per week")} <span class="legend"><i class="in"></i>{t("Received")} <i class="out"></i>{t("Sent")}</span></h2>
        <div class="weeks" role="table" aria-label={t("Mail per week")}>
          {#each stats.weeks as w (w.start)}
            <div class="week" role="row" title={t("Week of {date}: {received} received, {sent} sent", { date: weekLabel(w.start), received: w.received, sent: w.sent })}>
              <div class="bars" role="cell">
                <span class="bar in" style:height="{(w.received / weekMax) * 100}%"></span>
                <span class="bar out" style:height="{(w.sent / weekMax) * 100}%"></span>
              </div>
              <span class="axis" role="cell">{weekLabel(w.start)}</span>
            </div>
          {/each}
        </div>
      </article>

      <div class="two">
        <article class="card">
          <h2>{t("Time of day")}</h2>
          <div class="hours" aria-label={t("Mail received per hour (last 90 days)")}>
            {#each stats.hours as n, h (h)}
              <div class="hour" title={tn("{hour}:00 · {n} message", "{hour}:00 · {n} messages", n, { hour: h })}>
                <div class="bars"><span class="bar in" style:height="{(n / hourMax) * 100}%"></span></div>
                <span class="axis">{h % 6 === 0 ? h : ""}</span>
              </div>
            {/each}
          </div>
        </article>
        <article class="card">
          <h2>{t("Day of the week")}</h2>
          <div class="days">
            {#each stats.weekdays as n, d (d)}
              <div class="day" title={tn("{day} · {n} message", "{day} · {n} messages", n, { day: weekdayName(d) })}>
                <div class="bars"><span class="bar in" style:height="{(n / dayMax) * 100}%"></span></div>
                <span class="axis">{weekdayShort(d)}</span>
              </div>
            {/each}
          </div>
        </article>
      </div>

      {#if stats.topSenders.length}
        <article class="card">
          <h2>{t("Who writes to you most (last 90 days)")}</h2>
          <ul class="senders">
            {#each stats.topSenders as s (s.email)}
              <li>
                <button onclick={() => onSearch(`from:${s.email}`, s.name ?? s.email)}>
                  <Avatar address={{ name: s.name, email: s.email }} size={28} />
                  <span class="who"><strong>{s.name ?? s.email}</strong>{#if s.name}<span>{s.email}</span>{/if}</span>
                  <span class="count">{s.count}</span>
                  <Icon name="search" size={14} />
                </button>
              </li>
            {/each}
          </ul>
        </article>
      {/if}
    {/if}
  </div>
</section>

<style>
  .stats {
    display: flex;
    flex-direction: column;
    height: var(--app-h, 100vh);
    min-width: 0;
    margin: 0 var(--pane-gap) 0 0;
    padding: var(--pane-gap) 0;
    box-sizing: border-box;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 1.4rem 1.6rem 2rem;
    border: 1px solid var(--pane-border);
    border-radius: var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint {
    margin: 0.3rem 0 1.2rem;
    color: var(--muted);
    max-width: 48rem;
  }
  .tiles {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(11rem, 1fr));
    gap: 0.8rem;
    margin-bottom: 1rem;
  }
  .tile {
    display: grid;
    gap: 0.2rem;
    padding: 0.9rem 1rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    color: var(--muted);
    font-size: 0.85em;
  }
  .big {
    color: var(--fg);
    font-size: 1.6rem;
    font-weight: 750;
    letter-spacing: -0.02em;
  }
  .big.day-name {
    text-transform: capitalize;
  }
  .card {
    margin-bottom: 1rem;
    padding: 0.9rem 1rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
  }
  .two {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(18rem, 1fr));
    gap: 0 1rem;
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 1rem;
    margin: 0 0 0.8rem;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .legend {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    margin-left: auto;
    text-transform: none;
    letter-spacing: 0;
    font-weight: 500;
  }
  .legend i {
    display: inline-block;
    width: 0.6rem;
    height: 0.6rem;
    margin-left: 0.5rem;
    border-radius: 2px;
  }
  .in {
    background: var(--accent);
  }
  .out {
    background: color-mix(in srgb, #0d9488 75%, var(--fg));
  }
  .weeks,
  .hours,
  .days {
    display: flex;
    align-items: flex-end;
    gap: 0.35rem;
    height: 9rem;
  }
  .week,
  .hour,
  .day {
    display: flex;
    flex: 1;
    flex-direction: column;
    align-items: center;
    height: 100%;
    min-width: 0;
  }
  .bars {
    display: flex;
    flex: 1;
    align-items: flex-end;
    gap: 2px;
    width: 100%;
  }
  .bar {
    flex: 1;
    min-height: 2px;
    border-radius: 3px 3px 0 0;
  }
  .axis {
    height: 1.2rem;
    margin-top: 0.25rem;
    color: var(--muted);
    font-size: 0.7rem;
    white-space: nowrap;
  }
  .senders {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.1rem;
  }
  .senders button {
    display: flex;
    align-items: center;
    gap: 0.7rem;
    width: 100%;
    padding: 0.4rem 0.5rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--muted);
    font-weight: normal;
    justify-content: flex-start;
    text-align: left;
  }
  .senders button:hover {
    background: var(--hover);
  }
  .who {
    display: grid;
    flex: 1;
    min-width: 0;
    color: var(--fg);
  }
  .who > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who span {
    color: var(--muted);
    font-size: 0.85em;
  }
  .count {
    color: var(--fg);
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
</style>
