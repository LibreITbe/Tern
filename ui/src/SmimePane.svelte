<script lang="ts">
  // Settings › Security › S/MIME: your certificate per account (imported from the
  // .p12 / .pfx file your certificate provider gave you; the private key goes only
  // to the system keyring), and other people's certificates (collected from their
  // signed mail, or imported from a file).
  import { toCommandError } from "./api";
  import { dateFormat, t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { groupedFingerprint } from "./pgp";
  import { smimeDeleteCert, smimeDeleteOwn, smimeImportCert, smimeImportIdentity, smimeOverview, type SmimeCert } from "./smime";

  let { account, ownCount = $bindable(null) }: { account: string; ownCount?: number | null } = $props();

  let own = $state<SmimeCert[]>([]);
  let people = $state<SmimeCert[]>([]);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let busy = $state(false);
  let confirm = $state<string | null>(null);
  let expanded = $state<string | null>(null);
  // Import of your own certificate
  let p12 = $state<{ name: string; data: Uint8Array } | null>(null);
  let password = $state("");

  const date = (s: number) => dateFormat({ dateStyle: "medium" }).format(new Date(s * 1000));
  const now = () => Date.now() / 1000;

  async function load() {
    const a = account;
    if (!a) return;
    try {
      const o = await smimeOverview(a);
      if (a !== account) return;
      own = o.own;
      people = o.contacts;
      ownCount = o.own.length;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  $effect(() => {
    void account;
    void load();
  });

  async function run(f: () => Promise<unknown>, done?: string) {
    busy = true;
    error = null;
    notice = null;
    try {
      await f();
      if (done) notice = done;
      await load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  async function pick(input: HTMLInputElement, use: (name: string, data: Uint8Array) => void) {
    const file = input.files?.[0];
    if (!file) return;
    if (file.size > 256 * 1024) {
      error = t("That file is too large for a certificate.");
      return;
    }
    use(file.name, new Uint8Array(await file.arrayBuffer()));
  }

  function importOwn(e: SubmitEvent) {
    e.preventDefault();
    const file = p12;
    if (!file) return;
    const form = e.currentTarget as HTMLFormElement;
    void run(async () => {
      await smimeImportIdentity(account, file.data, password);
      p12 = null;
      password = "";
      form.reset();
    }, t("Certificate imported. You can now sign, and read mail encrypted to it."));
  }

  function trustLabel(c: SmimeCert): string {
    if (c.trust === "expired" || c.notAfter < now()) return t("Expired");
    return c.trust === "trusted" ? t("Known authority") : t("Unknown authority");
  }

  const SOURCE: Record<string, string> = {
    mail: "From their signed mail",
    import: "Imported",
  };
</script>

<p class="hint">
  {t("Get an email certificate from a certificate provider (your employer may give you one), then import the .p12 or .pfx file here. Its private key stays in your system's keyring on this device.")}
</p>

{#if error}<p class="error" role="alert">{error}</p>{/if}
{#if notice}<p class="notice" role="status">{notice}</p>{/if}

<h4 id="smime">{t("Your S/MIME certificates")}</h4>
{#if own.length === 0}
  <p class="empty">{t("No certificate yet for this account.")}</p>
{:else}
  <ul class="keys">
    {#each own as c (c.fingerprint)}
      <li>
        <div class="key-head">
          <Icon name="key" size={16} />
          <strong>{c.emails.join(", ")}</strong>
          <span class="muted">{c.subject} · {c.issuer}</span>
          <span class="chip" class:bad={c.trust !== "trusted" || c.notAfter < now()}>{trustLabel(c)}</span>
          <span class="chip">{t("Valid until {date}", { date: date(c.notAfter) })}</span>
        </div>
        <code class="fp">{groupedFingerprint(c.fingerprint)}</code>
        <div class="actions">
          {#if confirm === c.fingerprint}
            <button class="small danger" disabled={busy} onclick={() => run(() => smimeDeleteOwn(account, c.fingerprint)).then(() => (confirm = null))}>{t("Delete for good")}</button>
            <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
          {:else}
            <button class="small ghost" disabled={busy} onclick={() => (confirm = c.fingerprint)}>{t("Delete")}</button>
          {/if}
        </div>
        {#if confirm === c.fingerprint}
          <p class="warn">{t("Without this certificate's key, mail encrypted to it can't be read on this device. Keep your .p12 file safe if you might need it.")}</p>
        {/if}
      </li>
    {/each}
  </ul>
{/if}

<form class="block" onsubmit={importOwn}>
  <h5>{t("Import your certificate")}</h5>
  <label class="file">
    <span>{t("Certificate file (.p12, .pfx)")}</span>
    <input type="file" accept=".p12,.pfx,application/x-pkcs12" onchange={(e) => pick(e.currentTarget, (name, data) => (p12 = { name, data }))} />
  </label>
  <input type="password" bind:value={password} placeholder={t("The file's password")} aria-label={t("The file's password")} autocomplete="off" />
  <div class="actions">
    <button type="submit" disabled={busy || !p12}>{t("Import")}</button>
  </div>
</form>

<h4>{t("Other people's S/MIME certificates")}</h4>
<p class="hint">{t("When someone sends you a signed S/MIME message, their certificate is kept here, so you can encrypt to them.")}</p>
{#if people.length === 0}
  <p class="empty">{t("No certificates yet.")}</p>
{:else}
  <ul class="keys">
    {#each people as p (p.emails[0])}
      {@const email = p.emails[0]}
      <li>
        <div class="key-head">
          <strong>{email}</strong>
          <span class="muted">{t(SOURCE[p.source ?? ""] ?? "Imported")}</span>
          <span class="chip" class:bad={p.trust !== "trusted" || p.notAfter < now()}>{trustLabel(p)}</span>
          <button class="ghost small" aria-expanded={expanded === email} onclick={() => (expanded = expanded === email ? null : email)}>{t("Details")}</button>
        </div>
        {#if expanded === email}
          <p class="muted">{p.subject} · {t("issued by {issuer}", { issuer: p.issuer })} · {t("Valid until {date}", { date: date(p.notAfter) })}</p>
          <code class="fp">{groupedFingerprint(p.fingerprint)}</code>
          <div class="actions">
            {#if confirm === email}
              <button class="small danger" disabled={busy} onclick={() => run(() => smimeDeleteCert(email)).then(() => (confirm = null))}>{t("Delete for good")}</button>
              <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
            {:else}
              <button class="small ghost" disabled={busy} onclick={() => (confirm = email)}>{t("Delete")}</button>
            {/if}
          </div>
        {/if}
      </li>
    {/each}
  </ul>
{/if}

<div class="block">
  <h5>{t("Import someone's certificate")}</h5>
  <label class="file">
    <span>{t("Certificate file (.cer, .crt, .pem)")}</span>
    <input
      type="file"
      accept=".cer,.crt,.pem,.der,application/x-x509-ca-cert,application/pkix-cert"
      disabled={busy}
      onchange={(e) => pick(e.currentTarget, (_, data) => run(() => smimeImportCert(data), t("Certificate imported.")))}
    />
  </label>
</div>

<style>
  h5 {
    margin: 0 0 0.5rem;
    font-size: 0.95rem;
  }
  .hint,
  .empty,
  .muted {
    color: var(--muted);
  }
  /* Like the OpenPGP panel (EncryptionPane). */
  .hint,
  .empty {
    margin: 0 0 0.8rem;
  }
  .error {
    color: var(--danger);
  }
  .notice {
    color: var(--ok, var(--accent));
  }
  .keys {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.6rem;
  }
  .keys li {
    padding: 0.6rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: 10px;
    background-color: var(--surface-2);
  }
  .key-head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
  }
  .chip {
    padding: 0.05rem 0.5rem;
    border-radius: 999px;
    border: 1px solid var(--border);
    font-size: 0.82em;
  }
  .chip.bad {
    color: var(--danger);
    border-color: color-mix(in srgb, var(--danger) 40%, var(--border));
  }
  .fp {
    display: block;
    margin-top: 0.3rem;
    font-size: 0.82em;
    color: var(--muted);
    word-break: break-all;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    margin-top: 0.45rem;
  }
  .warn {
    color: var(--danger);
    font-size: 0.88em;
  }
  /* Like the OpenPGP panel's forms (EncryptionPane). */
  .block {
    display: grid;
    gap: 0.45rem;
    margin: 0.8rem 0;
    padding: 0.8rem;
    border: 1px dashed var(--border);
    border-radius: 10px;
  }
  .file {
    display: grid;
    gap: 0.25rem;
    font-size: 0.9em;
  }
</style>
