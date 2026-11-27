<script lang="ts">
  // Settings › Writing: quick compose from anywhere, a system-wide shortcut that
  // opens a new message window (registered in Rust, shortcut.rs). Per device.
  import { shortcutStatus, translateMessage } from "./api";
  import { t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";

  const DEFAULT = "Ctrl+Alt+M";
  let recording = $state(false);
  let problem = $state<string | null>(null);
  const on = $derived(prefs.value.composeShortcut !== "");

  async function set(composeShortcut: string) {
    await updatePrefs({ composeShortcut });
    problem = composeShortcut ? await shortcutStatus().catch(() => null) : null;
  }
  void shortcutStatus()
    .then((p) => (problem = p))
    .catch(() => {});

  /** A pressed combination as the shortcut parser reads it ("Ctrl+Alt+M"). */
  function record(e: KeyboardEvent) {
    e.preventDefault();
    e.stopPropagation();
    if (e.key === "Escape") return void (recording = false);
    if (["Control", "Alt", "Shift", "Meta", "AltGraph", "OS"].includes(e.key)) return;
    const mods = [e.ctrlKey && "Ctrl", e.altKey && "Alt", e.shiftKey && "Shift", e.metaKey && "Super"].filter(Boolean);
    if (!mods.length) return;
    const key = e.code.replace(/^Key/, "").replace(/^Digit/, "");
    recording = false;
    void set([...mods, key].join("+"));
  }
</script>

<div class="row">
  <span class="label">{t("Quick compose")}</span>
  <div class="stack">
    <label class="check">
      <input type="checkbox" checked={on} onchange={(e) => void set(e.currentTarget.checked ? DEFAULT : "")} />
      {t("Open a new message from anywhere with a keyboard shortcut")}
    </label>
    {#if on}
      <div class="keys">
        <button class="secondary small" class:recording onclick={() => (recording = true)} onkeydown={(e) => recording && record(e)} onblur={() => (recording = false)}>
          {recording ? t("Press the keys…") : prefs.value.composeShortcut}
        </button>
        <span class="muted">{t("Click to choose other keys.")}</span>
      </div>
      {#if problem}
        <span class="error" role="alert">{t("The shortcut doesn't work here: {reason}", { reason: translateMessage(problem) })}</span>
      {/if}
      <span class="muted">{t("Works while Tern is running, also from the tray. Some Linux desktops (Wayland) don't let apps use global shortcuts.")}</span>
    {/if}
  </div>
</div>

<style>
  /* Same layout as the other Settings rows (Settings.svelte). */
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: start;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .label {
    color: var(--fg);
    padding-top: 0.15rem;
  }
  .stack {
    display: grid;
    gap: 0.45rem;
  }
  .check {
    display: flex;
    align-items: center;
    gap: 0.45rem;
  }
  .keys {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .keys button {
    font-variant-numeric: tabular-nums;
    min-width: 8rem;
  }
  .recording {
    outline: 2px solid var(--accent);
  }
  .muted {
    color: var(--muted);
    font-size: 0.88em;
  }
  .error {
    color: var(--danger, #dc2626);
    font-size: 0.9em;
  }
</style>
