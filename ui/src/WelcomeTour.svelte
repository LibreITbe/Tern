<script lang="ts">
  // A short welcome tour over the real interface: each step lights up one
  // element (a cut-out in a dimmed layer) and explains it in a small glass
  // card next to it. Keyboard: Tab between the buttons, ←/→ to step, Esc to
  // skip. Steps whose element isn't on screen show the card in the middle.
  import { onMount } from "svelte";
  import { modal } from "./dialog";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let { onClose }: { onClose: () => void } = $props();

  type Step = { title: string; text: string; target: string[]; keys?: string[] };

  // Selectors in order of preference; the first one on screen is lit up.
  const STEPS = $derived<Step[]>([
    {
      title: t("Welcome to Tern"),
      text: t("A quick look around: six short steps. Press Ctrl+K at any time for the command palette: jump to any folder, person or setting, or run an action by typing a few letters."),
      target: [],
      keys: ["Ctrl", "K"],
    },
    {
      title: t("Write a message"),
      text: t("Start a new message here, or press C anywhere in Mail."),
      target: ["aside.sidebar .new"],
      keys: ["C"],
    },
    {
      title: t("Inbox tabs"),
      text: t("In the Inbox, tabs sort mail into People, Newsletters and Notifications, so the mail from people stays on top. You can switch them off in Settings › Reading."),
      target: [".list-pane .tabs", ".list-pane .pane-title"],
    },
    {
      title: t("The Screener"),
      text: t("The Screener is off by default. When you switch it on (Settings › Filters), mail from people you've never written to waits in a Screener folder until you let them in or block them."),
      target: ["aside.sidebar .screener-place", "aside.sidebar .gear"],
    },
    {
      title: t("Looks and themes"),
      text: t("Settings › Appearance has five looks (Aurora, Glass, Business, Classic, Minimal), light and dark themes, accent colours, text size and where the reading pane goes."),
      target: ["aside.sidebar .gear"],
      keys: [","],
    },
    {
      title: t("Keyboard shortcuts"),
      text: t("Almost everything has a key: J and K move through your mail, E archives, R replies. Press ? to see them all."),
      target: ["aside.sidebar .account"],
      keys: ["?"],
    },
  ]);

  let index = $state(0);
  let rect = $state<DOMRect | null>(null);
  let card = $state<HTMLElement | null>(null);
  let cardSize = $state({ w: 0, h: 0 });
  const step = $derived(STEPS[index]);
  const last = $derived(index === STEPS.length - 1);

  function findTarget(selectors: string[]): HTMLElement | null {
    for (const s of selectors) {
      const el = document.querySelector<HTMLElement>(s);
      if (el && el.offsetParent !== null) {
        const r = el.getBoundingClientRect();
        if (r.width > 0 && r.height > 0) return el;
      }
    }
    return null;
  }

  function measure() {
    const el = findTarget(step.target);
    rect = el?.getBoundingClientRect() ?? null;
    if (card) cardSize = { w: card.offsetWidth, h: card.offsetHeight };
  }

  $effect(() => {
    void index;
    requestAnimationFrame(measure);
  });

  onMount(() => {
    const again = () => measure();
    window.addEventListener("resize", again);
    return () => window.removeEventListener("resize", again);
  });

  const PAD = 6;
  const GAP = 14;
  /** Where the card goes: right of the element, else below, else above; in the middle without one. */
  const cardPos = $derived.by(() => {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const { w, h } = cardSize;
    if (!rect) return { left: Math.max(16, (vw - w) / 2), top: Math.max(16, (vh - h) / 2) };
    const clampX = (x: number) => Math.min(Math.max(16, x), vw - w - 16);
    const clampY = (y: number) => Math.min(Math.max(16, y), vh - h - 16);
    if (rect.right + PAD + GAP + w + 16 <= vw) return { left: rect.right + PAD + GAP, top: clampY(rect.top + rect.height / 2 - h / 2) };
    if (rect.bottom + PAD + GAP + h + 16 <= vh) return { left: clampX(rect.left), top: rect.bottom + PAD + GAP };
    return { left: clampX(rect.left), top: clampY(rect.top - PAD - GAP - h) };
  });

  function go(next: number) {
    if (next < 0) return;
    if (next >= STEPS.length) onClose();
    else index = next;
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "ArrowRight") {
      e.preventDefault();
      go(index + 1);
    } else if (e.key === "ArrowLeft") {
      e.preventDefault();
      go(index - 1);
    }
  }
</script>

<!-- svelte-ignore a11y_no_static_element_interactions -->
<div class="tour" onkeydown={onKeydown}>
  {#if rect}
    <div
      class="spot"
      aria-hidden="true"
      style:left="{rect.left - PAD}px"
      style:top="{rect.top - PAD}px"
      style:width="{rect.width + 2 * PAD}px"
      style:height="{rect.height + 2 * PAD}px"
    ></div>
  {:else}
    <div class="dim" aria-hidden="true"></div>
  {/if}
  <div
    class="card"
    bind:this={card}
    role="dialog"
    aria-modal="true"
    aria-labelledby="tour-title"
    aria-describedby="tour-text"
    style:left="{cardPos.left}px"
    style:top="{cardPos.top}px"
    use:modal={{ onClose }}
  >
    <p class="count">{t("Step {n} of {total}", { n: index + 1, total: STEPS.length })}</p>
    <h2 id="tour-title">{step.title}</h2>
    <p id="tour-text">{step.text}</p>
    {#if step.keys}
      <p class="keys" aria-hidden="true">{#each step.keys as k, i (i)}{#if i}<span>+</span>{/if}<kbd>{k}</kbd>{/each}</p>
    {/if}
    <div class="dots" aria-hidden="true">
      {#each STEPS as _, i (i)}<span class:on={i === index}></span>{/each}
    </div>
    <div class="buttons">
      <button class="ghost skip" onclick={onClose}>{last ? t("Close") : t("Skip")}</button>
      {#if index > 0}
        <button class="secondary" onclick={() => go(index - 1)}><Icon name="left" size={15} />{t("Back")}</button>
      {/if}
      <button onclick={() => go(index + 1)}>
        {last ? t("Done") : t("Next")}{#if !last}<Icon name="right" size={15} />{/if}
      </button>
    </div>
  </div>
</div>

<style>
  .tour {
    position: fixed;
    inset: 0;
    z-index: 90;
  }
  .dim {
    position: fixed;
    inset: 0;
    background: rgba(8, 10, 18, 0.55);
  }
  /* The cut-out: a huge shadow around the lit element dims everything else. */
  .spot {
    position: fixed;
    border-radius: var(--radius-sm, 10px);
    box-shadow:
      0 0 0 3px color-mix(in srgb, var(--accent) 70%, white),
      0 0 0 9999px rgba(8, 10, 18, 0.55);
    transition:
      left 0.25s var(--ease),
      top 0.25s var(--ease),
      width 0.25s var(--ease),
      height 0.25s var(--ease);
    pointer-events: none;
  }
  /* Dark themes: a dark veil at 55 % hardly shows over a dark app; dim harder there. */
  :global(:root[data-resolved-theme="dark"]) .dim {
    background: rgba(0, 0, 0, 0.72);
  }
  :global(:root[data-resolved-theme="dark"]) .spot {
    box-shadow:
      0 0 0 3px color-mix(in srgb, var(--accent) 70%, white),
      0 0 0 9999px rgba(0, 0, 0, 0.72);
  }
  .card {
    position: fixed;
    width: min(26rem, calc(100vw - 2rem));
    padding: 1.1rem 1.2rem 1rem;
    border: 1px solid var(--pane-border, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 90%, transparent);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
    backdrop-filter: blur(22px) saturate(160%);
    animation: fade-in 0.18s var(--ease);
  }
  .card:focus {
    outline: none;
  }
  .count {
    margin: 0 0 0.3rem;
    color: var(--muted);
    font-size: 0.8rem;
    font-weight: 600;
  }
  h2 {
    margin: 0 0 0.45rem;
    font-size: 1.15rem;
  }
  #tour-text {
    margin: 0;
    line-height: 1.5;
  }
  .keys {
    display: flex;
    align-items: center;
    gap: 0.3rem;
    margin: 0.7rem 0 0;
    color: var(--muted);
  }
  .dots {
    display: flex;
    gap: 0.35rem;
    margin: 0.9rem 0 0.2rem;
  }
  .dots span {
    width: 0.45rem;
    height: 0.45rem;
    border-radius: 50%;
    background: var(--border);
  }
  .dots span.on {
    background: var(--accent);
  }
  /* Wraps (Skip on its own row) rather than overflowing when the
     translations are long ("Rondleiding overslaan"). */
  .buttons {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: flex-end;
    gap: 0.5rem;
    margin-top: 0.7rem;
  }
  .buttons .skip {
    margin-right: auto;
    padding-left: 0.4rem;
    padding-right: 0.4rem;
  }
  .buttons button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    white-space: nowrap;
  }
  @keyframes fade-in {
    from {
      opacity: 0;
      transform: translateY(4px);
    }
  }
</style>
