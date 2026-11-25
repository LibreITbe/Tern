<script lang="ts">
  import { startAccounts, toCommandError } from "./api";
  import { accounts, refreshAccounts } from "./accounts.svelte";
  import Login from "./Login.svelte";
  import MailView from "./MailView.svelte";

  type View = { name: "loading" } | { name: "login"; notice: string | null } | { name: "mail" };

  let view = $state<View>({ name: "loading" });

  async function start() {
    try {
      // Cached mail shows right away; connecting happens in the background.
      accounts.list = await startAccounts();
      view = accounts.list.length ? { name: "mail" } : { name: "login", notice: null };
    } catch (e) {
      view = { name: "login", notice: toCommandError(e).message };
    }
  }

  async function signedIn() {
    await refreshAccounts();
    view = { name: "mail" };
  }

  start();
</script>

<main class:full={view.name === "mail"}>
  {#if view.name === "loading"}
    <p class="starting">Starting…</p>
  {:else if view.name === "login"}
    <Login onLogin={signedIn} notice={view.notice} />
  {:else}
    <MailView onNoAccounts={() => (view = { name: "login", notice: null })} />
  {/if}
</main>

<style>
  main {
    display: grid;
    place-items: center;
    min-height: 100vh;
    padding: 2rem;
    box-sizing: border-box;
    background:
      radial-gradient(60rem 30rem at 15% -10%, var(--accent-soft), transparent 70%),
      radial-gradient(40rem 30rem at 110% 110%, var(--accent-soft), transparent 70%),
      var(--bg);
  }
  .starting {
    color: var(--muted);
  }
  main.full {
    display: block;
    /* WebKit applies place-items to block layout too (CSS box alignment),
       which would shrink-wrap and center the mail layout. */
    place-items: normal;
    padding: 0;
    background: var(--bg);
  }
</style>
