<script lang="ts">
  import {
    cancelLogin,
    loginBasic,
    loginOauth,
    toCommandError,
    type Account,
    type CommandError,
    type OAuthProvider,
  } from "./api";

  let {
    onLogin,
    initialServer = "",
    initialUsername = "",
    initialMode = "password",
    notice = null,
  }: {
    onLogin: (account: Account) => void;
    initialServer?: string;
    initialUsername?: string;
    initialMode?: "password" | "browser";
    notice?: string | null;
  } = $props();

  // svelte-ignore state_referenced_locally
  let mode = $state<"password" | "browser">(initialMode);
  let providerKind = $state<"stalwart" | "oidc">("stalwart");
  let issuer = $state("");
  let clientId = $state("");
  let waiting = $state(false);

  async function signInWithBrowser() {
    busy = true;
    waiting = true;
    error = null;
    const provider: OAuthProvider =
      providerKind === "stalwart" ? { type: "stalwart" } : { type: "oidc", issuer, clientId };
    try {
      onLogin(await loginOauth(server, provider));
    } catch (e) {
      const err = toCommandError(e);
      if (err.kind !== "cancelled" || waiting) error = err;
    } finally {
      busy = false;
      waiting = false;
    }
  }

  function cancel() {
    waiting = false;
    void cancelLogin();
  }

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
    if (mode === "browser") return signInWithBrowser();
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

  <div class="modes" role="radiogroup" aria-label="Sign-in method">
    <button
      type="button"
      role="radio"
      aria-checked={mode === "password"}
      class:secondary={mode !== "password"}
      disabled={waiting}
      onclick={() => {
        mode = "password";
        error = null;
      }}>Password</button
    >
    <button
      type="button"
      role="radio"
      aria-checked={mode === "browser"}
      class:secondary={mode !== "browser"}
      disabled={waiting}
      onclick={() => {
        mode = "browser";
        error = null;
      }}>Browser</button
    >
  </div>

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
  {#if mode === "password"}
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
        Two-factor authentication? Use "Browser" above, or an app password from your mail
        server's account settings.
      </small>
    </label>
  {:else}
    <fieldset disabled={waiting}>
      <legend>Sign in with</legend>
      <label class="radio">
        <input type="radio" bind:group={providerKind} value="stalwart" />
        This mail server
      </label>
      <label class="radio">
        <input type="radio" bind:group={providerKind} value="oidc" />
        Another identity provider (e.g. Authentik)
      </label>
    </fieldset>
    {#if providerKind === "oidc"}
      <label>
        Issuer URL
        <input
          bind:value={issuer}
          placeholder="https://auth.example.com/application/o/tern/"
          autocapitalize="off"
          spellcheck="false"
          required
          disabled={waiting}
        />
      </label>
      <label>
        Client ID
        <input bind:value={clientId} autocapitalize="off" spellcheck="false" required disabled={waiting} />
        <small>From your administrator (a public client with redirect http://127.0.0.1/callback).</small>
      </label>
    {:else}
      <small>Your browser opens your mail server's sign-in page. Two-factor codes are entered there.</small>
    {/if}
  {/if}

  {#if error}
    <p class="error" role="alert">{error.message}</p>
  {/if}

  {#if waiting}
    <p class="notice" role="status">Waiting for you to finish signing in in your browser…</p>
    <button type="button" class="secondary" onclick={cancel}>Cancel</button>
  {:else}
    <button type="submit" disabled={busy}>
      {busy ? "Signing in…" : mode === "browser" ? "Continue in browser" : "Sign in"}
    </button>
  {/if}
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
  .modes {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 0.4rem;
  }
  fieldset {
    display: grid;
    gap: 0.4rem;
    margin: 0;
    padding: 0;
    border: 0;
  }
  legend {
    font-weight: 500;
    margin-bottom: 0.3rem;
  }
  label.radio {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    font-weight: normal;
  }
</style>
