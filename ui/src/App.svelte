<script lang="ts">
  import { appInfo, type AppInfo } from "./api";

  let info = $state<AppInfo | null>(null);
  let error = $state<string | null>(null);

  appInfo()
    .then((i) => (info = i))
    .catch((e) => (error = String(e)));
</script>

<main>
  <h1>Tern</h1>
  {#if info}
    <p>{info.name} v{info.version} — core bridge OK.</p>
  {:else if error}
    <p class="error">Could not reach the Rust core: {error}</p>
  {:else}
    <p>Starting…</p>
  {/if}
</main>

<style>
  main {
    display: grid;
    place-content: center;
    height: 100vh;
    text-align: center;
  }
  .error {
    color: var(--danger);
  }
</style>
