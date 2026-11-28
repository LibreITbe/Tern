<script lang="ts">
  import { modal } from "./dialog";
  // Pick a moment: quick choices plus a date and time. Used by "Send later"
  // and "Snooze". Calls onPick with unix seconds.
  import { onMount } from "svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let {
    title,
    pickLabel,
    onPick,
    onCancel,
    extra = null,
  }: {
    title: string;
    pickLabel: string;
    onPick: (at: number) => void;
    onCancel: () => void;
    /** One more choice on top (e.g. "Their morning"), with a note. */
    extra?: { label: string; when: Date; note?: string } | null;
  } = $props();

  const at = (d: Date, h: number, m = 0) => new Date(d.getFullYear(), d.getMonth(), d.getDate(), h, m);
  const addDays = (d: Date, n: number) => new Date(d.getFullYear(), d.getMonth(), d.getDate() + n);

  function choices(now: Date): { label: string; when: Date }[] {
    const list: { label: string; when: Date }[] = [];
    if (now.getHours() < 17) list.push({ label: t("This evening"), when: at(now, 18) });
    else if (now.getHours() < 21) list.push({ label: t("Later tonight"), when: at(now, now.getHours() + 2) });
    list.push({ label: t("Tomorrow morning"), when: at(addDays(now, 1), 8) });
    list.push({ label: t("Tomorrow afternoon"), when: at(addDays(now, 1), 13) });
    const day = now.getDay(); // 0 = Sunday
    if (day >= 1 && day <= 4) list.push({ label: t("This weekend"), when: at(addDays(now, 6 - day), 9) });
    list.push({ label: t("Next week"), when: at(addDays(now, ((8 - day) % 7) || 7), 8) });
    return list;
  }

  const now = new Date();
  const options = $derived(extra ? [extra, ...choices(now)] : choices(now));
  const fmt = dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });

  const pad = (n: number) => String(n).padStart(2, "0");
  const local = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  let custom = $state(local(at(addDays(now, 1), 8)));
  let error = $state<string | null>(null);
  let first = $state<HTMLButtonElement | null>(null);

  onMount(() => requestAnimationFrame(() => first?.focus()));

  function pickCustom(e: Event) {
    e.preventDefault();
    const d = new Date(custom);
    if (Number.isNaN(d.getTime())) {
      error = t("Choose a date and time.");
    } else if (d.getTime() <= Date.now() + 60_000) {
      error = t("Choose a moment in the future.");
    } else {
      onPick(Math.floor(d.getTime() / 1000));
    }
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      onCancel();
    }
  }
</script>

<!-- svelte-ignore a11y_no_static_element_interactions, a11y_click_events_have_key_events -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onCancel()} onkeydown={onKeydown}>
  <div class="menu" role="dialog" aria-modal="true" use:modal={{ onBack: onCancel }} aria-label={title}>
    <h2>{title}</h2>
    <ul>
      {#each options as o, i (o.label)}
        <li>
          {#if i === 0}
            <button bind:this={first} class="choice" onclick={() => onPick(Math.floor(o.when.getTime() / 1000))}>
              <span>{o.label}{#if "note" in o && o.note}<small class="note">{o.note}</small>{/if}</span><time>{fmt.format(o.when)}</time>
            </button>
          {:else}
            <button class="choice" onclick={() => onPick(Math.floor(o.when.getTime() / 1000))}>
              <span>{o.label}</span><time>{fmt.format(o.when)}</time>
            </button>
          {/if}
        </li>
      {/each}
    </ul>
    <form onsubmit={pickCustom}>
      <label for="when-custom">{t("Pick a date and time")}</label>
      <div class="row">
        <input id="when-custom" type="datetime-local" bind:value={custom} min={local(now)} />
        <button type="submit">{pickLabel}</button>
      </div>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
    </form>
    <button class="ghost cancel" onclick={onCancel}>{t("Cancel")}</button>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.35);
  }
  .menu {
    display: grid;
    gap: 0.6rem;
    width: min(22rem, 92vw);
    padding: 1rem 1.1rem;
    border-radius: 16px;
    border: 1px solid var(--border);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.15s var(--ease);
  }
  h2 {
    margin: 0;
    font-size: 1.05rem;
  }
  ul {
    display: grid;
    gap: 2px;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .choice {
    display: flex;
    justify-content: space-between;
    width: 100%;
    padding: 0.5rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: left;
  }
  .choice:hover,
  .choice:focus-visible {
    background: var(--hover);
  }
  .choice time {
    color: var(--muted);
    font-weight: normal;
    font-size: 0.9em;
  }
  form {
    display: grid;
    gap: 0.3rem;
    padding-top: 0.6rem;
    border-top: 1px solid var(--border);
  }
  label {
    font-size: 0.85em;
    color: var(--muted);
  }
  .row {
    display: flex;
    gap: 0.4rem;
  }
  .row input {
    flex: 1;
    min-width: 0;
  }
  .error {
    margin: 0;
    font-size: 0.85em;
  }
  .cancel {
    justify-self: end;
  }
  .note {
    display: block;
    color: var(--muted);
    font-size: 0.8em;
    font-weight: normal;
  }
</style>
