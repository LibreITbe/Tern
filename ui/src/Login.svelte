<script lang="ts">
  import { loginBasic, toCommandError, type Account, type CommandError } from "./api";

  let {
    onLogin,
    initialServer = "",
    initialUsername = "",
    notice = null,
  }: {
    onLogin: (account: Account) => void;
    initialServer?: string;
    initialUsername?: string;
    notice?: string | null;
  } = $props();

  // Seed the form once from the props.
  // svelte-ignore state_referenced_locally
  let server = $state(initialServer);
  // svelte-ignore state_referenced_locally
  let username = $state(initialUsername);
  let password = $state("");
  let busy = $state(false);
  let error = $state<CommandError | null>(null);

  async function submit(event: SubmitEvent) {
    event.preventDefault();
    busy = true;
    error = null;
    try {
      const account = await loginBasic(server, username, password);
      password = "";
      onLogin(account);
    } catch (e) {
      error = toCommandError(e);
    } finally {
      busy = false;
    }
  }
</script>

<form class="card" onsubmit={submit} aria-busy={busy}>
  <h1>Sign in to Tern</h1>
  {#if notice}
    <p class="notice" role="status">{notice}</p>
  {/if}

  <label>
    Server
    <input
      bind:value={server}
      placeholder="mail.example.com"
      autocomplete="url"
      autocapitalize="off"
      spellcheck="false"
      required
    />
  </label>
  <label>
    Username
    <input
      bind:value={username}
      placeholder="you@example.com"
      autocomplete="username"
      autocapitalize="off"
      spellcheck="false"
      required
    />
  </label>
  <label>
    Password
    <input type="password" bind:value={password} autocomplete="current-password" required />
    <small>
      If two-factor authentication is enabled for your account, use an app password (created
      in your mail server's account settings).
    </small>
  </label>

  {#if error}
    <p class="error" role="alert">{error.message}</p>
  {/if}

  <button type="submit" disabled={busy}>{busy ? "Signing in…" : "Sign in"}</button>
</form>

<style>
  form {
    display: grid;
    gap: 0.9rem;
    width: min(22rem, 90vw);
  }
  h1 {
    margin: 0 0 0.25rem;
    font-size: 1.4rem;
  }
  label {
    display: grid;
    gap: 0.3rem;
    font-weight: 500;
  }
  small {
    font-weight: normal;
    color: var(--muted);
  }
  .notice {
    margin: 0;
    color: var(--muted);
  }
</style>
