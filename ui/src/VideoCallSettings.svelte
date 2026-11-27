<script lang="ts">
  // Settings › Calendar: the Jitsi Meet server for new video calls (events'
  // "Add video call", the composer's link button). Synced; checked in Rust.
  import { t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";

  const PUBLIC = "https://meet.jit.si";
  // svelte-ignore state_referenced_locally
  let text = $state(prefs.value.videoServer);
  let refused = $state(false);

  async function save(value: string) {
    const typed = value.trim();
    await updatePrefs({ videoServer: typed || PUBLIC });
    // Rust falls back to the public server for anything it won't use.
    refused = !!typed && prefs.value.videoServer === PUBLIC && !/^(https:\/\/)?meet\.jit\.si\/?$/i.test(typed);
    text = prefs.value.videoServer;
  }
</script>

<div class="row">
  <label class="label" for="video-server">{t("Video calls")}</label>
  <div class="stack">
    <div class="line">
      <input
        id="video-server"
        bind:value={text}
        placeholder={PUBLIC}
        spellcheck="false"
        autocomplete="off"
        onchange={() => void save(text)}
        onkeydown={(e) => e.key === "Enter" && void save(text)}
      />
      {#if prefs.value.videoServer !== PUBLIC}
        <button class="secondary small" onclick={() => void save(PUBLIC)}>{t("Use the public server")}</button>
      {/if}
    </div>
    {#if refused}
      <span class="error" role="alert">{t("Tern only uses https addresses for video calls, so it kept the public server.")}</span>
    {/if}
    <span class="muted">{t("New video calls get a room on this Jitsi Meet server.")}</span>
    {#if prefs.value.videoServer === PUBLIC}
      <span class="muted">{t("On the public server (meet.jit.si), whoever starts a meeting signs in first. Guests don't need an account.")}</span>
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
    padding-top: 0.45rem;
  }
  .stack {
    display: grid;
    gap: 0.45rem;
  }
  .line {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .line input {
    flex: 1;
    min-width: 0;
    max-width: 22rem;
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
