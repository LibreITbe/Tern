<script lang="ts">
  // A scheduling poll in this conversation (a message Tern sent with
  // "Ask as a poll"): the offered times with who said yes, counted from the
  // replies by Rust (`poll_results`, cache only), and "Book" for a time.
  import { pollResults, type Address, type EventHint, type PollTally } from "./api";
  import { displayName } from "./format";
  import Icon from "./Icon.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";

  let {
    account,
    threadId,
    version,
    onEventFrom,
  }: {
    account: string;
    threadId: string;
    /** Changes when the conversation does (reloads the tally). */
    version: number;
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
  } = $props();

  let tally = $state<PollTally | null>(null);

  $effect(() => {
    void version;
    const [a, th] = [account, threadId];
    pollResults(a, th)
      .then((r) => {
        if (a === account && th === threadId) tally = r;
      })
      .catch(() => (tally = null));
  });

  const best = $derived(tally ? Math.max(0, ...tally.options.map((o) => o.yes.length)) : 0);
  const day = (s: number) => dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(s * 1000));
  const hm = (s: number) => dateFormat({ hour: "numeric", minute: "2-digit" }).format(new Date(s * 1000));
  const names = (list: Address[]) => list.map((a) => displayName(a)).join(", ");

  function book(i: number) {
    if (!tally || !onEventFrom) return;
    const o = tally.options[i];
    const people = [...tally.options.flatMap((x) => x.yes), ...tally.waiting, ...tally.unclear];
    const seen = new Set<string>();
    const participants = people
      .filter((a) => !seen.has(a.email.toLowerCase()) && seen.add(a.email.toLowerCase()))
      .map((a) => ({ key: null, name: a.name ?? "", email: a.email, role: "required" as const, status: "needs-action" as const }));
    const title = tally.subject.replace(/^\s*((re|aw|antw|sv|fw|fwd)\s*:\s*)+/i, "");
    onEventFrom(title, "", { start: new Date(o.start * 1000), end: new Date(o.end * 1000), allDay: false, participants });
  }
</script>

{#if tally}
  <section class="poll" aria-label={t("Poll")}>
    <header>
      <Icon name="calendar" size={15} />
      <strong>{t("Which time suits?")}</strong>
      <span class="muted">
        {tn("{n} answer", "{n} answers", tally.answers)}
      </span>
    </header>
    <ol>
      {#each tally.options as o, i (o.start)}
        <li class:top={best > 0 && o.yes.length === best}>
          <span class="n">{i + 1}</span>
          <span class="when">{day(o.start)} · {hm(o.start)} – {hm(o.end)}</span>
          <span class="bar" aria-hidden="true"><span style:width="{best ? (o.yes.length / best) * 100 : 0}%"></span></span>
          <span class="count" title={names(o.yes)}>{o.yes.length}</span>
          {#if onEventFrom}
            <button class="ghost tiny" onclick={() => book(i)} title={t("Make an event at this time with everyone")}>{t("Book")}</button>
          {/if}
          {#if o.yes.length}<span class="who">{names(o.yes)}</span>{/if}
        </li>
      {/each}
    </ol>
    {#if tally.waiting.length}
      <p class="muted">{t("No answer yet: {names}", { names: names(tally.waiting) })}</p>
    {/if}
    {#if tally.unclear.length}
      <p class="muted">{t("Replied, but not clear which times: {names}", { names: names(tally.unclear) })}</p>
    {/if}
  </section>
{/if}

<style>
  .poll {
    margin: 0.4rem 1.1rem 0.6rem;
    padding: 0.6rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
  }
  header {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin-bottom: 0.4rem;
  }
  header .muted {
    margin-left: auto;
  }
  ol {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.25rem;
  }
  li {
    display: grid;
    grid-template-columns: 1.4rem minmax(9rem, auto) 1fr 1.6rem auto;
    align-items: center;
    gap: 0.5rem;
  }
  li.top .when,
  li.top .count {
    font-weight: 650;
  }
  .n {
    color: var(--muted);
    font-variant-numeric: tabular-nums;
  }
  .bar {
    height: 0.45rem;
    border-radius: 999px;
    background: var(--surface-2);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    background: var(--accent);
  }
  .count {
    text-align: right;
    font-variant-numeric: tabular-nums;
  }
  .who {
    grid-column: 2 / -1;
    color: var(--muted);
    font-size: 0.82rem;
    margin-top: -0.2rem;
  }
  .muted {
    color: var(--muted);
    font-size: 0.85rem;
  }
  p.muted {
    margin: 0.4rem 0 0;
  }
</style>
