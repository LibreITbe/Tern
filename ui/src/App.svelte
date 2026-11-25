<script lang="ts">
  import {
    connectAccount,
    getAccount,
    logout,
    toCommandError,
    type Account,
    type CommandError,
  } from "./api";
  import Login from "./Login.svelte";
  import MailView from "./MailView.svelte";

  type View =
    | { name: "loading" }
    | { name: "login"; notice: string | null; prefill: Account | null }
    | { name: "connecting"; account: Account }
    | { name: "connected"; account: Account }
    | { name: "offline"; account: Account; error: CommandError };

  let view = $state<View>({ name: "loading" });

  async function start() {
    try {
      const account = await getAccount();
      if (account) {
        await connect(account);
      } else {
        view = { name: "login", notice: null, prefill: null };
      }
    } catch (e) {
      view = { name: "login", notice: toCommandError(e).message, prefill: null };
    }
  }

  async function connect(account: Account) {
    view = { name: "connecting", account };
    try {
      view = { name: "connected", account: await connectAccount() };
    } catch (e) {
      const error = toCommandError(e);
      if (
        error.kind === "needsLogin" ||
        error.kind === "unauthorized" ||
        error.kind === "twoFactorRequired"
      ) {
        // Password changed, 2FA switched on, or keyring entry gone: sign in again.
        await logout().catch(() => {});
        view = { name: "login", notice: error.message, prefill: account };
      } else {
        view = { name: "offline", account, error };
      }
    }
  }

  async function signOut() {
    try {
      await logout();
      view = { name: "login", notice: null, prefill: null };
    } catch (e) {
      alert(toCommandError(e).message);
    }
  }

  start();
</script>

<main class:full={view.name === "connected"}>
  {#if view.name === "loading"}
    <p>Starting…</p>
  {:else if view.name === "login"}
    <Login
      onLogin={(account) => (view = { name: "connected", account })}
      notice={view.notice}
      initialServer={view.prefill?.server ?? ""}
      initialUsername={view.prefill?.username ?? ""}
    />
  {:else if view.name === "connecting"}
    <p role="status">Connecting to {view.account.server}…</p>
  {:else if view.name === "connected"}
    <MailView account={view.account} onLogout={signOut} />
  {:else if view.name === "offline"}
    {@const account = view.account}
    <section class="card">
      <h1>{account.displayName}</h1>
      <p class="error" role="alert">{view.error.message}</p>
      <div class="row">
        <button onclick={() => connect(account)}>Retry</button>
        <button class="secondary" onclick={signOut}>Sign out</button>
      </div>
    </section>
  {/if}
</main>

<style>
  main {
    display: grid;
    place-items: center;
    min-height: 100vh;
    padding: 2rem;
    box-sizing: border-box;
  }
  main.full {
    display: block;
    /* WebKit applies place-items to block layout too (CSS box alignment),
       which would shrink-wrap and center the mail layout. */
    place-items: normal;
    padding: 0;
  }
  h1 {
    margin: 0;
    font-size: 1.4rem;
  }
  .row {
    display: flex;
    gap: 0.6rem;
  }
</style>
