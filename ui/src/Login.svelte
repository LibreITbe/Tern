<script lang="ts">
  import TernMark from "./TernMark.svelte";
  import {
    cancelLogin,
    discoverServer,
    loginBasic,
    loginOauth,
    toCommandError,
    type Account,
    type CommandError,
    type FoundServer,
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

  async function signInWithBrowser(server: string) {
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

  // The server is found from the email address (autoconfig etc., in Rust) unless
  // the user types it (or it was given: signing in again). The found server is
  // always shown before the password is sent anywhere.
  // svelte-ignore state_referenced_locally
  let typeServer = $state(initialServer.trim() !== "");
  let found = $state<FoundServer | null>(null);
  /** The domain `found` / the running search belongs to. */
  let foundFor = $state("");
  let finding = $state(false);
  let notFound = $state(false);
  /** Found while pressing Sign in: confirm with a second press. */
  let foundOnSubmit = $state(false);
  /** Switched to Browser because the server allows nothing else. */
  let browserOnly = $state(false);
  let pending: Promise<FoundServer | null> | null = null;
  let serverInput = $state<HTMLInputElement | null>(null);
  let typing: ReturnType<typeof setTimeout> | undefined;

  function domainOf(address: string): string {
    const at = address.lastIndexOf("@");
    if (at < 1) return "";
    const domain = address.slice(at + 1).trim().toLowerCase();
    return /^[^\s@/:]+\.[^\s@/:]+$/.test(domain) ? domain : "";
  }

  let domain = $derived(domainOf(username));
  let showServer = $derived(typeServer || notFound);
  /** The found server, when it belongs to the address typed now. */
  let foundNow = $derived(!typeServer && found && foundFor === domain ? found : null);

  function find(): Promise<FoundServer | null> {
    const d = domain;
    if (!d) return Promise.resolve(null);
    if (d === foundFor && (pending || found || notFound)) return pending ?? Promise.resolve(found);
    foundFor = d;
    found = null;
    notFound = false;
    finding = true;
    const search = discoverServer(username.trim())
      .catch(() => null)
      .then((result) => {
        if (foundFor === d) {
          found = result;
          notFound = !result;
          finding = false;
          pending = null;
          // The server only signs in through the browser (it says so: PACC).
          if (result?.signIn && !result.signIn.password && result.signIn.oauth && mode === "password") {
            mode = "browser";
            providerKind = "stalwart";
            browserOnly = true;
          }
        }
        return foundFor === d ? result : null;
      });
    pending = search;
    return search;
  }

  // Look as soon as the address looks complete (and again when it changes).
  let lastDomain = "";
  $effect(() => {
    const d = domain;
    if (d !== lastDomain) {
      lastDomain = d;
      foundOnSubmit = false;
    }
    clearTimeout(typing);
    if (!d || typeServer || d === foundFor) return;
    typing = setTimeout(() => void find(), 700);
    return () => clearTimeout(typing);
  });

  function changeServer() {
    typeServer = true;
    if (found) server = found.host;
    queueMicrotask(() => serverInput?.focus());
  }

  function findAgain() {
    typeServer = false;
    foundFor = "";
    notFound = false;
    void find();
  }

  /** The server to use now, or null after showing what was found (or not). */
  async function resolveServer(): Promise<string | null> {
    if (foundNow) return foundNow.server;
    if (showServer && server.trim()) return server;
    if (typeServer) return null; // the empty field is required
    busy = true;
    const result = await find();
    busy = false;
    if (result) foundOnSubmit = true;
    else queueMicrotask(() => serverInput?.focus());
    return null;
  }

  async function submit(event: SubmitEvent) {
    event.preventDefault();
    error = null;
    const target = await resolveServer();
    if (!target) return;
    foundOnSubmit = false;
    if (mode === "browser") return signInWithBrowser(target);
    busy = true;
    try {
      const account = await loginBasic(target, username, password);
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
    <TernMark tile size={48} />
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
    {t("Email address")}
    <input
      bind:value={username}
      onblur={() => {
        if (!typeServer && domain && domain !== foundFor) void find();
      }}
      inputmode="email"
      placeholder="you@example.com"
      autocomplete="username"
      autocapitalize="off"
      spellcheck="false"
      required={mode === "password" || !showServer}
    />
  </label>

  {#if showServer}
    <label>
      {t("Server")}
      <input
        bind:this={serverInput}
        bind:value={server}
        placeholder="mail.example.com"
        autocomplete="url"
        autocapitalize="off"
        spellcheck="false"
        required
      />
      {#if notFound && !typeServer}
        <small>{t("Couldn't find the mail server for {domain}. Enter its address.", { domain: foundFor })}</small>
      {:else if domain}
        <button type="button" class="link" onclick={findAgain}>{t("Find it from my email address")}</button>
      {/if}
    </label>
  {:else if finding}
    <p class="server-line" role="status"><span class="spinner" aria-hidden="true"></span>{t("Looking for your mail server…")}</p>
  {:else if foundNow}
    <p class="server-line found" role="status">
      <span>{t("Mail server: {host}", { host: foundNow.host })}</span>
      <button type="button" class="link" onclick={changeServer}>{t("Change")}</button>
    </p>
    {#if browserOnly && mode === "browser"}
      <p class="notice" role="status">{t("This mail server signs you in through your browser.")}</p>
    {/if}
    {#if foundOnSubmit}
      <p class="notice" role="status">{t("Check the mail server, then continue.")}</p>
    {/if}
  {/if}

  {#if mode === "password"}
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
    border-radius: 23%;
    box-shadow: 0 10px 24px -8px rgba(79, 70, 229, 0.6);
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
  .server-line {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: -0.4rem 0 0;
    font-size: 0.9em;
    color: var(--muted);
  }
  .server-line.found span {
    overflow-wrap: anywhere;
  }
  .link {
    justify-self: start;
    padding: 0;
    border: 0;
    background: none;
    color: var(--accent);
    font: inherit;
    font-size: 0.9em;
    font-weight: normal;
    cursor: pointer;
    text-decoration: underline;
    text-underline-offset: 2px;
  }
  .link:hover {
    background: none;
  }
  .spinner {
    width: 0.8rem;
    height: 0.8rem;
    border: 2px solid currentColor;
    border-right-color: transparent;
    border-radius: 50%;
    animation: spin 0.8s linear infinite;
  }
  @keyframes spin {
    to {
      transform: rotate(360deg);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .spinner {
      animation: none;
    }
  }
</style>
