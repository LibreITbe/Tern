<script lang="ts">
  // Today's "Focus time": when several things need you and the calendar has a
  // free hour today (working hours, `propose_times`), offer to block it. The
  // button opens the event editor prefilled, so nothing is saved without you.
  import { proposeTimes } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    waiting,
    onBlock,
  }: {
    /** How many things need you (the radar's count). */
    waiting: number;
    onBlock: (title: string, description: string, start: Date, end: Date) => void;
  } = $props();

  const DISMISS_KEY = "tern.focusDismissed";
  const ymd = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  const today = ymd(new Date());
  let dismissed = $state(localStorage.getItem(DISMISS_KEY) === today);
  let slot = $state<{ start: Date; end: Date } | null>(null);

  async function find() {
    for (const minutes of [60, 30]) {
      const [at] = await proposeTimes(minutes * 60, 1).catch(() => [] as number[]);
      if (at === undefined) continue;
      const start = new Date(at * 1000);
      if (ymd(start) !== today) continue;
      slot = { start, end: new Date(start.getTime() + minutes * 60_000) };
      return;
    }
    slot = null;
  }
  void find();

  const time = (d: Date) => d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  function block() {
    if (!slot) return;
    onBlock(t("Focus time: answer mail"), t("Blocked from Today in Tern: {n} things were waiting for you.", { n: waiting }), slot.start, slot.end);
  }
  function dismiss() {
    localStorage.setItem(DISMISS_KEY, today);
    dismissed = true;
  }
</script>

{#if slot && waiting >= 3 && !dismissed}
  <div class="focus">
    <span class="icon"><Icon name="target" size={18} /></span>
    <span class="text">
      <strong>{t("You're free {from}–{to}", { from: time(slot.start), to: time(slot.end) })}</strong>
      <span class="muted">{t("{n} things are waiting for you. Block the time to handle them?", { n: waiting })}</span>
    </span>
    <button onclick={block}>{t("Block this time")}</button>
    <button class="ghost" aria-label={t("Not today")} title={t("Not today")} onclick={dismiss}><Icon name="close" size={15} /></button>
  </div>
{/if}

<style>
  .focus {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    margin-bottom: 1rem;
    padding: 0.75rem 1rem;
    border: 1px solid color-mix(in srgb, var(--accent) 35%, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--accent) 9%, color-mix(in srgb, var(--surface) 70%, transparent));
  }
  .icon {
    display: grid;
    place-items: center;
    flex: none;
    width: 2.2rem;
    height: 2.2rem;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 18%, transparent);
    color: var(--accent);
  }
  .text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
</style>
