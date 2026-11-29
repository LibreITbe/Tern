<script lang="ts">
  // Settings › Accounts: sign-in and security on Stalwart (the account's own
  // settings): change the password, see two-step verification, the apps signed in
  // through the browser and the passkeys. Two-step verification and new passkeys
  // are set up on the server's own account page (Stalwart doesn't check the first
  // code when 2FA is switched on, so a slip would lock the user out).
  import {
    changePassword,
    deletePasskey,
    revokeGrant,
    securityOverview,
    toCommandError,
    translateMessage,
    type Security,
  } from "./api";
  import Icon from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let { account }: { account: string } = $props();

  let open = $state(false);
  let info = $state<Security | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  // Password change.
  let changing = $state(false);
  let current = $state("");
  let next = $state("");
  let repeat = $state("");
  let busy = $state(false);
  let confirm = $state<{ kind: "grant" | "passkey"; id: string } | null>(null);

  async function load() {
    error = null;
    try {
      info = await securityOverview(account);
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    }
  }

  function toggle() {
    open = !open;
    notice = null;
    if (open) void load();
  }

  const mismatch = $derived(repeat.length > 0 && next !== repeat);

  async function submit(ev: SubmitEvent) {
    ev.preventDefault();
    if (next !== repeat) return;
    busy = true;
    error = null;
    try {
      const reconnected = await changePassword(account, current, next);
      notice = reconnected
        ? t("Password changed. Tern signs in with the new one from now on.")
        : t("Password changed. Other apps that use it need the new one.");
      changing = false;
      current = next = repeat = "";
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }

  async function remove(kind: "grant" | "passkey", id: string) {
    confirm = null;
    error = null;
    try {
      if (kind === "grant") await revokeGrant(account, id);
      else await deletePasskey(account, id);
      await load();
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    }
  }

  const when = (iso: string | null) =>
    iso ? dateFormat({ day: "numeric", month: "short", year: "numeric" }).format(new Date(iso)) : "";

  function appName(name: string, kind: string): string {
    if (kind === "firstParty") return t("Your server's web interface");
    return name || t("(unnamed app)");
  }
</script>

<div class="security">
  <button class="secondary" aria-expanded={open} onclick={toggle}><Icon name="shield" size={16} />{t("Sign-in and security")}</button>
  {#if open}
    <div class="panel">
      {#if notice}<p class="ok" role="status">{notice}</p>{/if}
      {#if error}<p class="error" role="alert">{error}</p>{/if}

      <section>
        <h4>{t("Password")}</h4>
        {#if changing}
          <form onsubmit={submit}>
            <label>
              {t("Current password")}
              <input type="password" bind:value={current} autocomplete="current-password" required />
            </label>
            <label>
              {t("New password")}
              <input type="password" bind:value={next} autocomplete="new-password" minlength="8" required />
              <small>{t("At least 8 characters.")}</small>
            </label>
            <label>
              {t("New password again")}
              <input type="password" bind:value={repeat} autocomplete="new-password" required aria-invalid={mismatch} />
              {#if mismatch}<small class="error-text">{t("The two new passwords differ.")}</small>{/if}
            </label>
            <div class="row">
              <button disabled={busy || mismatch || next.length < 8 || !current}>{busy ? t("Changing…") : t("Change password")}</button>
              <button type="button" class="secondary" onclick={() => ((changing = false), (current = next = repeat = ""))}>{t("Cancel")}</button>
            </div>
          </form>
        {:else}
          <button class="small secondary" onclick={() => ((changing = true), (notice = null))}>{t("Change password…")}</button>
        {/if}
      </section>

      {#if info === null && !error}
        <p class="hint">{t("Loading…")}</p>
      {:else if info}
        <section>
          <h4>{t("Two-step verification")}</h4>
          <p class="hint">
            {#if info.twoFactor === true}
              {t("On: signing in asks for a code from your authenticator app.")}
            {:else if info.twoFactor === false}
              {t("Off. Turn it on to ask for a code from your phone when signing in.")}
            {/if}
            {#if info.signsInWithPassword && info.twoFactor !== true}
              {t("Tern signs in to this account with a password: after turning it on, sign in again with “Browser” or use an app password.")}
            {/if}
          </p>
          <!-- Opens in the system browser (on_new_window hands http(s) to the opener). -->
          <button class="small secondary" onclick={() => window.open(info?.manageUrl, "_blank")}
            ><Icon name="shieldCheck" size={14} />{t("Manage on your server")}</button
          >
        </section>

        <section>
          <h4>{t("Apps signed in through the browser")}</h4>
          {#if info.grants.length}
            <ul>
              {#each info.grants as g (g.id)}
                <li>
                  <span class="grow">
                    <strong>{appName(g.clientName, g.clientKind)}{#if info.ownClientId && g.clientId === info.ownClientId}<span class="tag">{t("Tern")}</span>{/if}</strong>
                    <span class="hint">
                      {t("Signed in {date}", { date: when(g.createdAt) })}{#if g.lastUsedAt} · {t("last used {date}", { date: when(g.lastUsedAt) })}{/if}{#if g.remoteIp} · {g.remoteIp}{/if}{#if g.clientKind === "dynamic" || g.clientKind === "metadataDocument"} · {t("not verified by your administrator")}{/if}
                    </span>
                  </span>
                  {#if confirm?.kind === "grant" && confirm.id === g.id}
                    <button class="small danger" onclick={() => void remove("grant", g.id)}>{t("Sign out")}</button>
                    <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
                  {:else}
                    <button class="small secondary" onclick={() => (confirm = { kind: "grant", id: g.id })}>{t("Sign out…")}</button>
                  {/if}
                </li>
              {/each}
            </ul>
            {#if info.ownClientId}
              <p class="hint">{t("Signing out the one marked Tern signs out every Tern that shares it; you'll be asked to sign in again.")}</p>
            {/if}
          {:else}
            <p class="hint">{t("None.")}</p>
          {/if}
        </section>

        <section>
          <h4>{t("Passkeys")}</h4>
          {#if info.passkeys.length}
            <ul>
              {#each info.passkeys as p (p.id)}
                <li>
                  <span class="grow"><strong>{p.description || t("(unnamed passkey)")}</strong><span class="hint">{t("Made {date}", { date: when(p.createdAt) })}</span></span>
                  {#if confirm?.kind === "passkey" && confirm.id === p.id}
                    <button class="small danger" onclick={() => void remove("passkey", p.id)}>{t("Delete")}</button>
                    <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
                  {:else}
                    <button class="ghost" aria-label={t("Delete {name}", { name: p.description })} title={t("Delete")} onclick={() => (confirm = { kind: "passkey", id: p.id })}><Icon name="trash" size={16} /></button>
                  {/if}
                </li>
              {/each}
            </ul>
          {:else}
            <p class="hint">{t("None. Passkeys are added on your server's account page.")}</p>
          {/if}
        </section>
      {/if}
    </div>
  {/if}
</div>

<style>
  .security {
    display: grid;
    gap: 0.5rem;
    justify-items: start;
    margin-top: 0.6rem;
  }
  .panel {
    display: grid;
    gap: 0.9rem;
    width: 100%;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  section {
    display: grid;
    gap: 0.4rem;
    justify-items: start;
  }
  h4 {
    margin: 0;
    font-size: 0.92em;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.86em;
  }
  form {
    display: grid;
    gap: 0.5rem;
    width: min(22rem, 100%);
  }
  label {
    display: grid;
    gap: 0.2rem;
    font-size: 0.92em;
  }
  small {
    color: var(--muted);
  }
  .error-text {
    color: var(--danger, #c0392b);
  }
  .row {
    display: flex;
    gap: 0.4rem;
    flex-wrap: wrap;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.35rem;
    width: 100%;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .grow {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .tag {
    margin-left: 0.4rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 15%, transparent);
    color: var(--accent);
    font-size: 0.78em;
    font-weight: 600;
  }
  .ok {
    margin: 0;
  }
</style>
