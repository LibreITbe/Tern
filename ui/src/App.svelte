<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    getAccount,
    logout,
    onAppEvent,
    startAccount,
    toCommandError,
    type Account,
  } from "./api";
  import Login from "./Login.svelte";
  import MailView from "./MailView.svelte";

  type View =
    | { name: "loading" }
    | { name: "login"; notice: string | null; prefill: Account | null }
    | { name: "mail"; account: Account };

  let view = $state<View>({ name: "loading" });

  async function start() {
    try {
      const account = await getAccount();
      if (!account) {
        view = { name: "login", notice: null, prefill: null };
        return;
      }
      // Cached mail shows right away; connecting happens in the background.
      view = { name: "mail", account: await startAccount() };
    } catch (e) {
      const error = toCommandError(e);
      const account = await getAccount().catch(() => null);
      if (error.kind === "needsLogin" && account) await logout().catch(() => {});
      view = { name: "login", notice: error.message, prefill: account };
    }
  }

  // Password changed, 2FA switched on, ...: back to the login form.
  const unlisten = onAppEvent(async (e) => {
    if (e.type !== "authFailed" || view.name !== "mail") return;
    const prefill = view.account;
    await logout().catch(() => {});
    view = { name: "login", notice: e.error.message, prefill };
  });
  onDestroy(() => {
    unlisten.then((f) => f());
  });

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

<main class:full={view.name === "mail"}>
  {#if view.name === "loading"}
    <p class="starting">Starting…</p>
  {:else if view.name === "login"}
    <Login
      onLogin={(account) => (view = { name: "mail", account })}
      notice={view.notice}
      initialServer={view.prefill?.server ?? ""}
      initialUsername={view.prefill?.username ?? ""}
      initialMode={view.prefill?.auth?.type === "oAuth" ? "browser" : "password"}
    />
  {:else}
    <MailView account={view.account} onLogout={signOut} />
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
