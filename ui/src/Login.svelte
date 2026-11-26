<script lang="ts">
  import TernMark from "./TernMark.svelte";
  import {
    cancelLogin,
    loginBasic,
    loginOauth,
    toCommandError,
    type Account,
    type CommandError,
    type OAuthProvider,
  } from "./api";
  import { t } from "./i18n.svelte";

  let {
    onLogin,
    initialServer = "",
    initialUsername = "",
    initialMode = "password",
    notice = null,
    title,
    lead,
    onCancel,
  }: {
    onLogin: (account: Account) => void;
    initialServer?: string;
    initialUsername?: string;
    initialMode?: "password" | "browser";
    notice?: string | null;
    title?: string;
    lead?: string;
    /** Shown as a Cancel button (adding an account from the app). */
    onCancel?: () => void;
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
  <div class="logo" aria-hidden="true">
    <TernMark size={34} />
  </div>
  <h1>{title ?? t("Welcome to Tern")}</h1>
  <p class="lead">{lead ?? t("Sign in to your mail account.")}</p>
  {#if notice}
    <p class="notice" role="status">{notice}</p>
  {/if}

  <div class="modes segmented" role="radiogroup" aria-label={t("Sign-in method")}>
    <button
      type="button"
      role="radio"
      aria-checked={mode === "password"}
      disabled={waiting}
      onclick={() => {
        mode = "password";
        error = null;
      }}>{t("Password")}</button
    >
    <button
      type="button"
      role="radio"
      aria-checked={mode === "browser"}
      disabled={waiting}
      onclick={() => {
        mode = "browser";
        error = null;
      }}>{t("Browser")}</button
    >
  </div>

  <label>
    {t("Server")}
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
      {t("Username")}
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
      {t("Password")}
      <input type="password" bind:value={password} autocomplete="current-password" required />
      <small>
        {t('Two-factor authentication? Use "Browser" above, or an app password from your mail server\'s account settings.')}
      </small>
    </label>
  {:else}
    <fieldset disabled={waiting}>
      <legend>{t("Sign in with")}</legend>
      <label class="radio">
        <input type="radio" bind:group={providerKind} value="stalwart" />
        {t("This mail server")}
      </label>
      <label class="radio">
        <input type="radio" bind:group={providerKind} value="oidc" />
        {t("Another identity provider (e.g. Authentik)")}
      </label>
    </fieldset>
    {#if providerKind === "oidc"}
      <label>
        {t("Issuer URL")}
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
        {t("Client ID")}
        <input bind:value={clientId} autocapitalize="off" spellcheck="false" required disabled={waiting} />
        <small>{t("From your administrator (a public client with redirect {url}).", { url: "http://127.0.0.1/callback" })}</small>
      </label>
    {:else}
      <small>{t("Your browser opens your mail server's sign-in page. Two-factor codes are entered there.")}</small>
    {/if}
  {/if}

  {#if error}
    <p class="error" role="alert">{error.message}</p>
  {/if}

  {#if waiting}
    <p class="notice" role="status">{t("Waiting for you to finish signing in in your browser…")}</p>
    <button type="button" class="secondary" onclick={cancel}>{t("Cancel")}</button>
  {:else}
    <button type="submit" disabled={busy}>
      {busy ? t("Signing in…") : mode === "browser" ? t("Continue in browser") : t("Sign in")}
    </button>
    {#if onCancel}
      <button type="button" class="secondary" onclick={onCancel} disabled={busy}>{t("Cancel")}</button>
    {/if}
  {/if}
</form>

<style>
  form {
    display: grid;
    gap: 0.95rem;
    width: min(24rem, 92vw);
    padding: 2rem;
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.3s var(--ease);
  }
  .logo {
    display: grid;
    place-items: center;
    width: 3rem;
    height: 3rem;
    border-radius: 14px;
    color: #fff;
    background: linear-gradient(140deg, color-mix(in srgb, var(--accent) 85%, #22d3ee), var(--accent) 45%, color-mix(in srgb, var(--accent) 55%, #d946ef));
    box-shadow:
      inset 0 1px 0 rgba(255, 255, 255, 0.35),
      0 10px 24px -6px color-mix(in srgb, var(--accent) 60%, transparent);
  }
  .logo :global(svg) {
    transform: rotate(-8deg);
  }
  h1 {
    margin: 0.3rem 0 0;
    font-size: 1.45rem;
    letter-spacing: -0.01em;
  }
  .lead {
    margin: -0.6rem 0 0.2rem;
    color: var(--muted);
  }
  button[type="submit"] {
    margin-top: 0.3rem;
    padding: 0.65rem 1rem;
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
