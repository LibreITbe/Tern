<script lang="ts">
  // The integrated title bar (Settings › Appearance › Title bar): a thin strip at
  // the top of every app window with its own window buttons; pressing on the
  // strip moves the window, a double press maximises. Window actions go through
  // Rust commands (the webview has no window permissions).
  import { onMount } from "svelte";
  import { titleBarLayout, windowClose, windowDrag, windowFrame, windowMinimize, windowToggleMaximize, type WindowButton } from "./api";
  import { t } from "./i18n.svelte";
  import { prefs } from "./prefs.svelte";

  const windows = navigator.userAgent.includes("Windows");
  let left = $state<WindowButton[]>([]);
  let right = $state<WindowButton[]>(["minimize", "maximize", "close"]);
  let maximized = $state(false);

  // The page frames the window: rounded corners (transparent Linux windows) unless
  // maximised; app.css reads these attributes.
  const root = document.documentElement;
  const refresh = () =>
    void windowFrame()
      .then((f) => {
        maximized = f.maximized;
        root.toggleAttribute("data-maximized", f.maximized);
        root.toggleAttribute("data-rounded", f.rounded);
        root.toggleAttribute("data-mica", f.mica);
      })
      .catch(() => {});

  // The look or the Mica preference changed: ask again whether Mica shows.
  $effect(() => {
    void prefs.value.style;
    void prefs.value.mica;
    // After the preference has reached Rust (saving is asynchronous).
    const timer = setTimeout(refresh, 400);
    return () => clearTimeout(timer);
  });

  onMount(() => {
    titleBarLayout()
      .then((l) => ((left = l.left), (right = l.right)))
      .catch(() => {});
    refresh();
    addEventListener("resize", refresh);
    return () => {
      removeEventListener("resize", refresh);
      root.removeAttribute("data-maximized");
      root.removeAttribute("data-rounded");
      root.removeAttribute("data-mica");
    };
  });

  // The move starts only once the pointer moves: on Windows the system's move
  // loop swallows the next click, so starting it on the press made a double
  // press impossible (Tauri's own drag regions work the same way).
  // A double press is timed here: Chromium (WebView2) reports `detail` 0 on
  // pointer events, only WebKit counts clicks there.
  let pressedAt: { x: number; y: number } | null = null;
  let lastPress: { x: number; y: number; at: number } | null = null;
  function press(e: PointerEvent) {
    if (e.button !== 0 || (e.target as HTMLElement).closest("button")) return;
    e.preventDefault();
    const now = performance.now();
    const second = lastPress && now - lastPress.at < 500 && Math.hypot(e.clientX - lastPress.x, e.clientY - lastPress.y) < 6;
    lastPress = second ? null : { x: e.clientX, y: e.clientY, at: now };
    if (second) {
      pressedAt = null;
      void windowToggleMaximize();
      return;
    }
    pressedAt = { x: e.clientX, y: e.clientY };
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
  }
  function move(e: PointerEvent) {
    if (!pressedAt) return;
    if (!(e.buttons & 1)) {
      pressedAt = null;
      return;
    }
    if (Math.hypot(e.clientX - pressedAt.x, e.clientY - pressedAt.y) < 4) return;
    pressedAt = null;
    (e.currentTarget as HTMLElement).releasePointerCapture(e.pointerId);
    void windowDrag();
  }
  const release = () => (pressedAt = null);

  const label = (b: WindowButton) =>
    b === "minimize" ? t("Minimise") : b === "close" ? t("Close") : maximized ? t("Restore") : t("Maximise");
  const run = (b: WindowButton) => (b === "minimize" ? windowMinimize() : b === "close" ? windowClose() : windowToggleMaximize());
</script>

{#snippet buttons(list: WindowButton[])}
  {#each list as b (b)}
    <button class="wb {b}" aria-label={label(b)} title={label(b)} onclick={() => void run(b)}>
      <svg viewBox="0 0 10 10" aria-hidden="true">
        {#if b === "minimize"}
          <path d="M1 5.5h8" />
        {:else if b === "close"}
          <path d="M1.5 1.5l7 7M8.5 1.5l-7 7" />
        {:else if maximized}
          <path d="M1.5 3.5h5v5h-5z M3.5 3.5v-2h5v5h-2" />
        {:else}
          <path d="M1.5 1.5h7v7h-7z" />
        {/if}
      </svg>
    </button>
  {/each}
{/snippet}

<!-- svelte-ignore a11y_no_static_element_interactions -->
<header class="titlebar" class:win={windows} onpointerdown={press} onpointermove={move} onpointerup={release} onpointercancel={release}>
  <div class="side">{@render buttons(left)}</div>
  <div class="side">{@render buttons(right)}</div>
</header>

<style>
  .titlebar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    height: var(--titlebar-h);
    padding: 0 0.55rem;
    user-select: none;
    -webkit-user-select: none;
    color: var(--fg);
  }
  .side {
    display: flex;
    align-items: center;
    gap: 0.4rem;
  }
  /* Linux: round buttons. Colours come from the look (app.css --wb-* tokens). */
  .wb {
    display: grid;
    place-items: center;
    width: 1.45rem;
    height: 1.45rem;
    padding: 0;
    border: 0;
    border-radius: 50%;
    background: var(--wb-bg);
    box-shadow: var(--wb-shadow, none);
    color: var(--wb-fg, var(--fg));
    transition:
      background 0.15s var(--ease),
      color 0.15s var(--ease),
      box-shadow 0.15s var(--ease);
  }
  .wb:hover {
    background: var(--wb-hover);
    box-shadow: var(--wb-hover-shadow, var(--wb-shadow, none));
    color: var(--wb-hover-fg, var(--fg));
  }
  .wb.close:hover {
    background: var(--wb-close);
    box-shadow: var(--wb-close-shadow, none);
    color: #fff;
  }
  .wb svg {
    width: 0.55rem;
    height: 0.55rem;
    fill: none;
    stroke: currentColor;
    stroke-width: 1.4;
    stroke-linecap: round;
    stroke-linejoin: round;
  }
  /* Windows: flat caption buttons across the full strip height; the close button
     reaches the window's corner, as on Windows. */
  .win {
    padding: 0 0 0 0.55rem;
  }
  .win .side {
    gap: 0;
    align-self: stretch;
  }
  .win .wb {
    width: 2.9rem;
    height: 100%;
    border-radius: 0;
    background: transparent;
    box-shadow: none;
  }
  .win .wb:hover {
    background: var(--wb-hover);
    box-shadow: none;
  }
  .win .wb.close:hover {
    background: #c42b1c;
  }
  .win .wb svg {
    width: 0.62rem;
    height: 0.62rem;
    stroke-width: 1;
    stroke-linecap: butt;
    stroke-linejoin: miter;
  }
</style>
