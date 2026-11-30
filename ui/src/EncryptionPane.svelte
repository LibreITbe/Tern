<script lang="ts">
  // Settings › Security: signing and encrypting mail. One account picker and the
  // shared "sign by default" on top, then a switch between the two standards:
  // OpenPGP (here: your keys per account, private halves only in the system
  // keyring; other people's keys, verified by comparing fingerprints; Autocrypt;
  // Stalwart's encryption at rest) and S/MIME (SmimePane). Both panels stay
  // mounted, so each one's status shows on the switch.
  import { listIdentities, toCommandError, type Identity } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import PassphraseDialog from "./PassphraseDialog.svelte";
  import SmimePane from "./SmimePane.svelte";
  import {
    groupedFingerprint,
    pgpAtRest,
    pgpContactKeys,
    pgpDeleteKey,
    pgpDeleteOwn,
    pgpDisableAtRest,
    pgpEnableAtRest,
    pgpExportPublic,
    pgpGenerate,
    pgpImportPublic,
    pgpImportSecret,
    pgpKeyChange,
    pgpLockAll,
    pgpLookupWkd,
    pgpOverview,
    pgpSavePublic,
    pgpSaveSecret,
    pgpSetPrefs,
    pgpSetVerified,
    type AtRest,
    type ContactKey,
    type KeyKind,
    type OwnKey,
    type PgpPrefs,
  } from "./pgp";

  let { onShowAccounts }: { onShowAccounts?: () => void } = $props();

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom));
  /** Accounts whose password, 2FA and app passwords are on the Account page. */
  const signInSettings = $derived(own.some((a) => a.capabilities.includes("urn:stalwart:jmap")));
  // svelte-ignore state_referenced_locally
  let account = $state(own[0]?.key ?? "");
  let keys = $state<OwnKey[]>([]);
  let prefs = $state<PgpPrefs>({ autocrypt: true, signByDefault: false });
  let identities = $state<Identity[]>([]);
  let people = $state<ContactKey[]>([]);
  /** undefined: not asked yet; null: the server doesn't offer it. */
  let atRest = $state<AtRest | null | undefined>(undefined);
  let atRestKey = $state("");
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let busy = $state(false);

  // New key
  let newEmail = $state("");
  let newKind = $state<KeyKind>("curve25519");
  let newPass = $state("");
  let newPass2 = $state("");
  // Import own key
  let importing = $state(false);
  let importText = $state("");
  let importPass = $state("");
  let importEmail = $state("");
  // Others' keys
  let publicText = $state("");
  let lookup = $state("");
  let confirm = $state<{ what: "own" | "person"; id: string } | null>(null);
  let unlocking = $state<OwnKey | null>(null);
  let expanded = $state<string | null>(null);
  /** Which standard's panel shows. Until the user picks: the one already set up. */
  let method = $state<"pgp" | "smime">("pgp");
  let picked = false;
  let loaded = $state(false);
  /** Own S/MIME certificates of this account (null until SmimePane loaded them). */
  let smimeCount = $state<number | null>(null);
  $effect(() => {
    if (!picked && loaded && smimeCount !== null) method = keys.length === 0 && smimeCount > 0 ? "smime" : "pgp";
  });
  function pick(m: "pgp" | "smime") {
    picked = true;
    method = m;
  }
  /** Arrow keys move between the two tabs (WAI-ARIA tabs pattern). */
  function tabKey(e: KeyboardEvent) {
    if (e.key !== "ArrowLeft" && e.key !== "ArrowRight") return;
    e.preventDefault();
    const next = method === "pgp" ? "smime" : "pgp";
    pick(next);
    document.getElementById(`method-${next}`)?.focus();
  }

  const date = (s: number) => dateFormat({ dateStyle: "medium" }).format(new Date(s * 1000));
  const SOURCE: Record<string, string> = {
    import: "Imported",
    autocrypt: "From their mail (Autocrypt)",
    wkd: "From their domain (WKD)",
  };

  async function load() {
    const a = account;
    if (!a) return;
    error = null;
    try {
      const [o, ids, p] = await Promise.all([pgpOverview(a), listIdentities(a).catch(() => [] as Identity[]), pgpContactKeys()]);
      if (a !== account) return;
      keys = o.ownKeys;
      prefs = o.prefs;
      identities = ids;
      people = p;
      if (!identities.some((i) => i.email.toLowerCase() === newEmail.toLowerCase())) newEmail = identities[0]?.email ?? "";
      if (!keys.some((k) => k.fingerprint === atRestKey)) atRestKey = keys[0]?.fingerprint ?? "";
      loaded = true;
    } catch (e) {
      error = toCommandError(e).message;
    }
    atRest = undefined;
    pgpAtRest(a)
      .then((r) => a === account && (atRest = r))
      .catch(() => a === account && (atRest = null));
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

  function create(e: SubmitEvent) {
    e.preventDefault();
    if (newPass !== newPass2) {
      error = t("The passphrases don't match.");
      return;
    }
    const name = identities.find((i) => i.email === newEmail)?.name ?? "";
    void run(async () => {
      await pgpGenerate(account, name, newEmail, newKind, newPass || null);
      newPass = newPass2 = "";
    }, t("Your key was created. Back up the private key somewhere safe: without it, encrypted mail can't be read."));
  }

  async function readFile(input: HTMLInputElement, into: (text: string) => void) {
    const file = input.files?.[0];
    if (!file) return;
    if (file.size > 1024 * 1024) {
      error = t("That file is too large for a key.");
      return;
    }
    into(await file.text());
    input.value = "";
  }

  function importOwn(e: SubmitEvent) {
    e.preventDefault();
    void run(async () => {
      await pgpImportSecret(account, importEmail || null, importText, importPass || null);
      importText = importPass = "";
      importing = false;
    }, t("Your key was imported."));
  }

  function importPublic(e: SubmitEvent) {
    e.preventDefault();
    void run(async () => {
      const done = await pgpImportPublic(publicText);
      publicText = "";
      notice = t("Key imported for {addresses}.", { addresses: done.join(", ") });
    });
  }

  function lookUp(e: SubmitEvent) {
    e.preventDefault();
    void run(async () => {
      const k = await pgpLookupWkd(lookup);
      lookup = "";
      notice = t("Found a key for {address}. Compare its fingerprint with them before you mark it verified.", { address: k.email });
    });
  }

  async function copyPublic(k: OwnKey) {
    try {
      await navigator.clipboard.writeText(await pgpExportPublic(account, k.fingerprint));
      notice = t("Your public key is on the clipboard.");
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  function savePrefs(p: PgpPrefs) {
    prefs = p;
    void pgpSetPrefs(p).catch((e) => (error = toCommandError(e).message));
  }
</script>

{#if own.length > 1}
  <div class="row">
    <label class="label" for="pgp-account">{t("Account")}</label>
    <select id="pgp-account" bind:value={account}>
      {#each own as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
    </select>
  </div>
{/if}

<h4>{t("Signing and encrypting mail")}</h4>
<p class="hint">
  {t("Signing shows recipients that a message really comes from you and wasn't changed; encrypting makes sure only the recipients can read it. There are two standards for this, and they don't work together: use the one the people you write to use. You can set up both; the composer then lets you choose per message.")}
</p>

{#if error}<p class="error" role="alert">{error}</p>{/if}
{#if notice}<p class="notice" role="status">{notice}</p>{/if}

<label class="check">
  <input type="checkbox" checked={prefs.signByDefault} onchange={(e) => savePrefs({ ...prefs, signByDefault: e.currentTarget.checked })} />
  <span>{t("Sign new messages by default (with OpenPGP or S/MIME, whichever the sender has)")}</span>
</label>

<div class="methods" role="tablist" aria-label={t("Standard")}>
  <button
    id="method-pgp"
    class="method"
    role="tab"
    aria-selected={method === "pgp"}
    aria-controls="panel-pgp"
    tabindex={method === "pgp" ? 0 : -1}
    onclick={() => pick("pgp")}
    onkeydown={tabKey}
  >
    <span class="method-name"><Icon name="key" size={16} />OpenPGP</span>
    <span class="method-text">{t("Keys you make yourself, free. Used by Thunderbird, Proton Mail, GnuPG and many privacy-minded people.")}</span>
    <span class="chip" class:ok={keys.length > 0}>{keys.length ? tn("{n} key", "{n} keys", keys.length, { n: keys.length }) : t("Not set up")}</span>
  </button>
  <button
    id="method-smime"
    class="method"
    role="tab"
    aria-selected={method === "smime"}
    aria-controls="panel-smime"
    tabindex={method === "smime" ? 0 : -1}
    onclick={() => pick("smime")}
    onkeydown={tabKey}
  >
    <span class="method-name"><Icon name="shieldCheck" size={16} />S/MIME</span>
    <span class="method-text">{t("A certificate from a certificate provider. Used by many companies and governments, Outlook and Apple Mail.")}</span>
    <span class="chip" class:ok={!!smimeCount}
      >{smimeCount ? tn("{n} certificate", "{n} certificates", smimeCount, { n: smimeCount }) : t("Not set up")}</span
    >
  </button>
</div>

<div id="panel-pgp" class="panel" role="tabpanel" aria-labelledby="method-pgp" hidden={method !== "pgp"}>
  <p class="hint">
    {t("Create a key here (or import one you already have). Your private key stays in your system's keyring on this device; give people your public key, or let Tern attach it to your mail.")}
  </p>
  <h4>{t("Your OpenPGP keys")}</h4>
  {#if keys.length === 0}
    <p class="empty">{t("No key yet for this account.")}</p>
  {:else}
    <ul class="keys">
      {#each keys as k (k.fingerprint)}
        <li>
          <div class="key-head">
            <Icon name="key" size={16} />
            <strong>{k.email}</strong>
            <span class="muted">{k.info?.algorithm ?? ""}{k.info ? ` · ${date(k.info.created)}` : ""}</span>
            {#if k.missing}<span class="chip bad">{t("Private key missing")}</span>
            {:else if k.protected}<span class="chip">{k.unlocked ? t("Unlocked") : t("Passphrase protected")}</span>{/if}
            {#if k.info?.expires}<span class="chip">{t("Expires {date}", { date: date(k.info.expires) })}</span>{/if}
          </div>
          <code class="fp">{groupedFingerprint(k.fingerprint)}</code>
          <div class="actions">
            <button class="small secondary" disabled={busy} onclick={() => run(() => pgpSavePublic(account, k.fingerprint))}>{t("Export public key…")}</button>
            <button class="small secondary" disabled={busy} onclick={() => copyPublic(k)}>{t("Copy public key")}</button>
            {#if !k.missing}
              <button class="small secondary" disabled={busy} onclick={() => run(() => pgpSaveSecret(account, k.fingerprint))}>{t("Back up private key…")}</button>
            {/if}
            {#if k.protected && !k.unlocked && !k.missing}
              <button class="small secondary" disabled={busy} onclick={() => (unlocking = k)}>{t("Unlock")}</button>
            {/if}
            {#if confirm?.what === "own" && confirm.id === k.fingerprint}
              <button class="small danger" disabled={busy} onclick={() => run(() => pgpDeleteOwn(account, k.fingerprint)).then(() => (confirm = null))}
                >{t("Delete for good")}</button
              >
              <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
            {:else}
              <button class="small ghost" disabled={busy} onclick={() => (confirm = { what: "own", id: k.fingerprint })}>{t("Delete")}</button>
            {/if}
          </div>
          {#if confirm?.what === "own" && confirm.id === k.fingerprint}
            <p class="warn">{t("Without this key, mail encrypted to it can't be read anymore. Back it up first if you might need it.")}</p>
          {/if}
        </li>
      {/each}
    </ul>
  {/if}

  {#if identities.length}
    <form class="block" onsubmit={create}>
      <h5>{t("Create a key")}</h5>
      <div class="grid">
        <label>
          <span>{t("For")}</span>
          <select bind:value={newEmail}>
            {#each identities as i (i.id)}<option value={i.email}>{i.email}</option>{/each}
          </select>
        </label>
        <label>
          <span>{t("Type")}</span>
          <select bind:value={newKind}>
            <option value="curve25519">{t("Ed25519 / Cv25519 (recommended)")}</option>
            <option value="rsa4096">{t("RSA 4096 (for old software)")}</option>
          </select>
        </label>
        <label>
          <span>{t("Passphrase (optional)")}</span>
          <input type="password" bind:value={newPass} autocomplete="new-password" />
        </label>
        <label>
          <span>{t("Repeat passphrase")}</span>
          <input type="password" bind:value={newPass2} autocomplete="new-password" />
        </label>
      </div>
      <p class="hint">{t("A passphrase protects the key if someone gets hold of it; Tern then asks for it when it's needed.")}</p>
      <div class="actions">
        <button type="submit" disabled={busy || !newEmail}>{busy ? t("One moment…") : t("Create key")}</button>
        <button type="button" class="secondary" onclick={() => (importing = !importing)}>{t("Import a private key…")}</button>
      </div>
    </form>
  {/if}

  {#if importing}
    <form class="block" onsubmit={importOwn}>
      <h5>{t("Import your private key")}</h5>
      <label class="file">
        <span>{t("Key file (.asc)")}</span>
        <input type="file" accept=".asc,.gpg,.key,.pgp,application/pgp-keys" onchange={(e) => readFile(e.currentTarget, (x) => (importText = x))} />
      </label>
      <textarea rows="4" bind:value={importText} placeholder="-----BEGIN PGP PRIVATE KEY BLOCK-----" aria-label={t("Private key")}></textarea>
      <div class="grid">
        <label>
          <span>{t("Passphrase")}</span>
          <input type="password" bind:value={importPass} autocomplete="off" />
        </label>
        <label>
          <span>{t("For")}</span>
          <select bind:value={importEmail}>
            <option value="">{t("The address in the key")}</option>
            {#each identities as i (i.id)}<option value={i.email}>{i.email}</option>{/each}
          </select>
        </label>
      </div>
      <div class="actions">
        <button type="submit" disabled={busy || !importText.trim()}>{t("Import")}</button>
        <button type="button" class="secondary" onclick={() => (importing = false)}>{t("Cancel")}</button>
      </div>
    </form>
  {/if}

  <h4>{t("Other people's OpenPGP keys")}</h4>
  <p class="hint">
    {t("Keys come from their mail (Autocrypt), from their domain when you look one up, or from a file. Compare the fingerprint with the person (in person or by phone) before you mark a key verified.")}
  </p>
  {#if people.length === 0}
    <p class="empty">{t("No keys yet.")}</p>
  {:else}
    <ul class="keys">
      {#each people as p (p.email)}
        <li>
          <div class="key-head">
            <strong>{p.email}</strong>
            <span class="muted">{t(SOURCE[p.source] ?? p.source)}</span>
            {#if p.verified}<span class="chip ok"><Icon name="shieldCheck" size={13} />{t("Verified")}</span>{/if}
            {#if p.info && !p.info.canEncrypt}<span class="chip bad">{t("Can't be used to encrypt")}</span>{/if}
            <button class="ghost small" aria-expanded={expanded === p.email} onclick={() => (expanded = expanded === p.email ? null : p.email)}>{t("Details")}</button>
          </div>
          <code class="fp">{groupedFingerprint(p.fingerprint)}</code>
          {#if p.previousFingerprint}
            <p class="warn">
              {t("This key changed (it was {fingerprint}). If you didn't expect that, check with them.", { fingerprint: groupedFingerprint(p.previousFingerprint) })}
              <button class="small secondary" disabled={busy} onclick={() => run(() => pgpKeyChange(p.email, false))}>{t("OK")}</button>
            </p>
          {/if}
          {#if p.pendingFingerprint}
            <p class="warn">
              {t("Their mail carried a different key: {fingerprint}. Your verified key is still used.", { fingerprint: groupedFingerprint(p.pendingFingerprint) })}
              <button class="small secondary" disabled={busy} onclick={() => run(() => pgpKeyChange(p.email, true))}>{t("Use the new key")}</button>
              <button class="small secondary" disabled={busy} onclick={() => run(() => pgpKeyChange(p.email, false))}>{t("Keep mine")}</button>
            </p>
          {/if}
          {#if expanded === p.email}
            <div class="actions">
              {#if p.info}<span class="muted">{p.info.userIds.join(", ")} · {p.info.algorithm}</span>{/if}
              <label class="check">
                <input type="checkbox" checked={p.verified} disabled={busy} onchange={(e) => run(() => pgpSetVerified(p.email, p.fingerprint, e.currentTarget.checked))} />
                <span>{t("I compared the fingerprint: verified")}</span>
              </label>
              {#if confirm?.what === "person" && confirm.id === p.email}
                <button class="small danger" disabled={busy} onclick={() => run(() => pgpDeleteKey(p.email)).then(() => (confirm = null))}>{t("Delete for good")}</button>
                <button class="small secondary" onclick={() => (confirm = null)}>{t("Cancel")}</button>
              {:else}
                <button class="small ghost" disabled={busy} onclick={() => (confirm = { what: "person", id: p.email })}>{t("Delete")}</button>
              {/if}
            </div>
          {/if}
        </li>
      {/each}
    </ul>
  {/if}

  <form class="block" onsubmit={lookUp}>
    <h5>{t("Look up a key")}</h5>
    <p class="hint">{t("Asks the person's mail domain for their published key (Web Key Directory). Only when you click: it tells that domain whose key you looked for.")}</p>
    <div class="actions">
      <input type="email" bind:value={lookup} placeholder={t("Their email address")} aria-label={t("Email address to look up")} required />
      <button type="submit" disabled={busy || !lookup.trim()}>{t("Look up key")}</button>
    </div>
  </form>

  <form class="block" onsubmit={importPublic}>
    <h5>{t("Import someone's public key")}</h5>
    <label class="file">
      <span>{t("Key file (.asc)")}</span>
      <input type="file" accept=".asc,.gpg,.key,.pgp,application/pgp-keys" onchange={(e) => readFile(e.currentTarget, (x) => (publicText = x))} />
    </label>
    <textarea rows="3" bind:value={publicText} placeholder="-----BEGIN PGP PUBLIC KEY BLOCK-----" aria-label={t("Public key")}></textarea>
    <div class="actions">
      <button type="submit" disabled={busy || !publicText.trim()}>{t("Import")}</button>
    </div>
  </form>

  <h4>{t("OpenPGP options")}</h4>
  <label class="check">
    <input type="checkbox" checked={prefs.autocrypt} onchange={(e) => savePrefs({ ...prefs, autocrypt: e.currentTarget.checked })} />
    <span>{t("Attach my public key to messages I send (Autocrypt), so others can write to me encrypted")}</span>
  </label>
  <div class="actions">
    <button class="small secondary" onclick={() => run(async () => pgpLockAll(), t("Passphrases forgotten."))}>{t("Forget passphrases now")}</button>
  </div>

  {#if atRest !== null}
    <h4>{t("Encryption on the server")}</h4>
    <p class="hint">
      {t("Your mail server can encrypt every message it receives with your OpenPGP public key before storing it. Then only apps with your private key can read your stored mail, and the server can't search its contents. Mail already stored stays as it is.")}
    </p>
    {#if atRest === undefined}
      <p class="empty">{t("Loading…")}</p>
    {:else if atRest.enabled}
      <p>
        <Icon name="lock" size={15} />
        {t("On: new mail is stored encrypted with key {fingerprint}.", { fingerprint: atRest.fingerprint ? groupedFingerprint(atRest.fingerprint) : "?" })}
      </p>
      <div class="actions">
        <button class="small secondary" disabled={busy} onclick={() => run(() => pgpDisableAtRest(account), t("Encryption on the server is off. Mail stored encrypted stays encrypted."))}
          >{t("Turn off")}</button
        >
      </div>
    {:else if keys.length === 0}
      <p class="empty">{t("Create or import a key first.")}</p>
    {:else}
      <div class="actions">
        <select aria-label={t("Key")} bind:value={atRestKey}>
          {#each keys as k (k.fingerprint)}<option value={k.fingerprint}>{k.email} · {k.fingerprint.slice(-8)}</option>{/each}
        </select>
        <button class="small" disabled={busy || !atRestKey} onclick={() => run(() => pgpEnableAtRest(account, atRestKey), t("New mail will be stored encrypted."))}
          >{t("Encrypt mail stored on the server with this key")}</button
        >
      </div>
      <p class="warn">{t("Keep a backup of the private key: if it's lost, mail stored this way can't be read by anyone.")}</p>
    {/if}
  {/if}
</div>

<div id="panel-smime" class="panel" role="tabpanel" aria-labelledby="method-smime" hidden={method !== "smime"}>
  <SmimePane {account} bind:ownCount={smimeCount} />
</div>

{#if signInSettings}
  <p class="hint footnote">
    {t("Your password, two-step verification and app passwords are on the {page} page.", { page: accounts.list.length > 1 ? t("Accounts") : t("Account") })}
    {#if onShowAccounts}<button class="small ghost" onclick={onShowAccounts}>{t("Open")}</button>{/if}
  </p>
{/if}

{#if unlocking}
  {@const k = unlocking}
  <PassphraseDialog
    {account}
    fingerprint={k.fingerprint}
    userId={k.email}
    onDone={(ok) => {
      unlocking = null;
      if (ok) void load();
    }}
  />
{/if}



<style>
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .row select {
    justify-self: start;
    max-width: 100%;
  }
  .label {
    font-weight: 550;
  }
  .hint,
  .empty {
    margin: 0 0 0.8rem;
    color: var(--muted);
  }
  .error {
    color: var(--danger);
  }
  .notice {
    color: var(--ok);
  }
  .warn {
    margin: 0.3rem 0;
    color: var(--muted);
    font-size: 0.9em;
  }
  h4 {
    margin: 2rem 0 0.6rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  h5 {
    margin: 0 0 0.5rem;
    font-size: 0.95rem;
  }
  .keys {
    display: grid;
    gap: 0.6rem;
    margin: 0 0 0.8rem;
    padding: 0;
    list-style: none;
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
  .fp {
    display: block;
    margin: 0.3rem 0;
    font-size: 0.85em;
    overflow-wrap: anywhere;
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    padding: 0.05rem 0.5rem;
    border-radius: 999px;
    border: 1px solid var(--border);
    font-size: 0.8em;
  }
  .chip.ok {
    border-color: color-mix(in srgb, var(--ok) 50%, var(--border));
  }
  .chip.bad {
    border-color: var(--danger);
    color: var(--danger);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    margin-top: 0.3rem;
  }
  .block {
    margin: 0.8rem 0;
    padding: 0.8rem;
    border: 1px dashed var(--border);
    border-radius: 10px;
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(14rem, 1fr));
    gap: 0.6rem;
  }
  .grid label,
  .file {
    display: grid;
    gap: 0.25rem;
    font-size: 0.9em;
  }
  textarea {
    width: 100%;
    margin: 0.4rem 0;
    font-family: monospace;
    font-size: 0.85em;
  }
  label.check {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0.3rem 0;
  }
  .methods {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(15rem, 1fr));
    gap: 0.6rem;
    margin: 1.2rem 0 0.4rem;
  }
  .method {
    display: grid;
    justify-items: start;
    align-content: start;
    gap: 0.35rem;
    padding: 0.75rem 0.9rem;
    text-align: start;
    white-space: normal;
    color: var(--fg);
    font-weight: 400;
    /* The shorthand: buttons get the look's primary gradient as a background image. */
    background: var(--surface-2);
    border: 1px solid var(--border);
    border-radius: 10px;
    box-shadow: none;
  }
  .method:hover {
    background: var(--hover);
  }
  .method[aria-selected="true"] {
    border-color: var(--accent);
    box-shadow: 0 0 0 1px var(--accent);
    background: color-mix(in srgb, var(--accent) 10%, var(--surface-2));
  }
  .method-name {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    font-weight: 650;
    font-size: 1.02rem;
  }
  .method-text {
    color: var(--muted);
    font-size: 0.88em;
  }
  .panel {
    padding-top: 0.4rem;
  }
  .footnote {
    margin-top: 2rem;
  }
  button.small {
    padding: 0.25rem 0.65rem;
    font-size: 0.88em;
  }
</style>
