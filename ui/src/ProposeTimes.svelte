<script lang="ts">
  // Composer › Propose times: free slots from my calendars (cache, all own
  // accounts, working hours), the chosen ones inserted as a list at the caret.
  import { proposeTimes, toCommandError, translateMessage } from "./api";
  import { modal } from "./dialog";
  import { escapeHtml } from "./format";
  import Icon from "./Icon.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";

  let { onInsert, onClose }: { onInsert: (html: string, poll?: string) => void; onClose: () => void } = $props();

  /** Ask as a poll: numbered times, and Tern counts the replies (X-Tern-Poll). */
  let asPoll = $state(false);

  const LENGTHS = [30, 60, 90, 120];
  let minutes = $state(60);
  let slots = $state<number[] | null>(null);
  let picked = $state<number[]>([]);
  let error = $state<string | null>(null);

  $effect(() => {
    const m = minutes;
    slots = null;
    proposeTimes(m * 60, 6)
      .then((s) => {
        if (m !== minutes) return;
        slots = s;
        picked = s.slice(0, 3);
      })
      .catch((e) => (error = translateMessage(toCommandError(e).message)));
  });

  const day = (s: number) => dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(new Date(s * 1000));
  const hm = (s: number) => dateFormat({ hour: "numeric", minute: "2-digit" }).format(new Date(s * 1000));
  const label = (s: number) => t("{day}, {start} – {end}", { day: day(s), start: hm(s), end: hm(s + minutes * 60) });
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;

  function toggle(s: number) {
    picked = picked.includes(s) ? picked.filter((x) => x !== s) : [...picked, s].sort((a, b) => a - b);
  }

  function insert() {
    if (!picked.length) return;
    if (asPoll && picked.length > 1) {
      const items = picked.map((s) => `<li>${escapeHtml(label(s))}</li>`).join("");
      const ask = t("Which of these times suit you? Just reply with their numbers, e.g. “1 and 3”, or “none”.");
      const poll = "v1 " + picked.map((s) => `${s}-${s + minutes * 60}`).join(",");
      onInsert(`<p>${escapeHtml(ask)}</p><ol>${items}</ol><p>${escapeHtml(t("Times in {zone}.", { zone }))}</p>`, poll);
      onClose();
      return;
    }
    const items = picked.map((s) => `<li>${escapeHtml(label(s))}</li>`).join("");
    const intro = picked.length === 1 ? t("Would this time suit you?") : t("Would one of these times suit you?");
    onInsert(`<p>${escapeHtml(intro)}</p><ul>${items}</ul><p>${escapeHtml(t("Times in {zone}.", { zone }))}</p>`);
    onClose();
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()} onkeydown={(e) => e.stopPropagation()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="propose-title" use:modal={{ onClose }}>
    <header>
      <h2 id="propose-title">{t("Propose times")}</h2>
      <button class="ghost" aria-label={t("Close")} onclick={onClose}><Icon name="close" size={18} /></button>
    </header>
    <p class="hint">{t("Free times in your calendar (working hours, next three weeks). Pick the ones to offer.")}</p>
    <div class="segmented" role="radiogroup" aria-label={t("How long")}>
      {#each LENGTHS as m (m)}
        <button role="radio" aria-checked={minutes === m} onclick={() => (minutes = m)}
          >{m < 60 ? `${m} min` : m % 60 ? t("{h} h {m} min", { h: Math.floor(m / 60), m: m % 60 }) : tn("{n} hour", "{n} hours", m / 60)}</button
        >
      {/each}
    </div>
    {#if error}
      <p class="error" role="alert">{error}</p>
    {:else if !slots}
      <p class="hint">{t("Looking for free times…")}</p>
    {:else if !slots.length}
      <p class="hint">{t("No free time found in the next three weeks.")}</p>
    {:else}
      <ul>
        {#each slots as s (s)}
          <li>
            <label class="pick">
              <input type="checkbox" checked={picked.includes(s)} onchange={() => toggle(s)} />
              <span>{label(s)}</span>
            </label>
          </li>
        {/each}
      </ul>
    {/if}
    <label class="pick poll">
      <input type="checkbox" bind:checked={asPoll} disabled={picked.length < 2} />
      <span>{t("Ask as a poll: Tern counts the answers in this conversation")}</span>
    </label>
    <footer>
      <button disabled={!picked.length} onclick={insert}>{tn("Insert {n} time", "Insert {n} times", picked.length)}</button>
      <button class="secondary" onclick={onClose}>{t("Cancel")}</button>
    </footer>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .box {
    display: grid;
    gap: 0.8rem;
    width: min(28rem, 94vw);
    padding: 1.1rem 1.2rem;
    border-radius: 16px;
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.9em;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 2px;
  }
  .pick {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 0.45rem 0.5rem;
    border-radius: var(--radius-sm);
    cursor: pointer;
  }
  .pick:hover {
    background: var(--hover);
  }
  footer {
    display: flex;
    gap: 0.5rem;
  }
  .error {
    color: var(--danger, #dc2626);
  }
</style>
