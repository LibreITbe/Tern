<script lang="ts">
  // Settings › Help (Linux AppImage only): add Tern to the applications menu, so the
  // window shows Tern's icon, Tern appears in the menu and can handle mail links.
  import { desktopIntegration, integrateDesktop, toCommandError, type IntegrationStatus } from "./api";
  import { t } from "./i18n.svelte";

  let status = $state<IntegrationStatus | null>(null);
  let busy = $state(false);
  let error = $state<string | null>(null);
  desktopIntegration().then((s) => (status = s)).catch(() => {});

  async function set(add: boolean) {
    busy = true;
    error = null;
    try {
      status = await integrateDesktop(add);
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }
</script>

{#if status?.appimage}
  <div class="row">
    <span class="label">{t("Applications menu")}</span>
    <div>
      {#if status.integrated}
        <button class="secondary" disabled={busy} onclick={() => set(false)}>{t("Remove from the applications menu")}</button>
      {:else}
        <button disabled={busy} onclick={() => set(true)}>{t("Add Tern to the applications menu")}</button>
      {/if}
    </div>
  </div>
  <p class="hint">
    {status.integrated
      ? t("Tern is in your applications menu, with its icon. If you move the AppImage file, Tern updates the menu entry when it starts.")
      : t("Tern runs as an AppImage, which installs nothing. Adding it puts Tern in your applications menu, shows its icon on the window and lets it open mail links.")}
  </p>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
{/if}

<style>
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .label {
    color: var(--fg);
    font-weight: 550;
  }
  .hint {
    margin: 0.4rem 0 0.2rem calc(11rem + 1.2rem);
    color: var(--muted);
    font-size: 0.86em;
  }
</style>
