<script lang="ts">
  // Composer: "Sign" and "Encrypt", with OpenPGP or S/MIME (whichever the sender
  // has; a choice when both). Encrypting needs a key / certificate for every
  // recipient; missing ones are listed, with (OpenPGP) a Web Key Directory lookup
  // the user starts (never automatic: it tells the domain who you write to).
  // S/MIME certificates are collected from people's signed mail.
  import { onDestroy } from "svelte";
  import Icon from "./Icon.svelte";
  import PassphraseDialog from "./PassphraseDialog.svelte";
  import { parseAddresses, toCommandError } from "./api";
  import { pgpLookupWkd, pgpRecipientStatus, type RecipientStatus } from "./pgp";
  import { smimeStatus, type SmimeStatus } from "./smime";
  import { t } from "./i18n.svelte";

  let {
    account,
    from,
    recipients,
    sign = $bindable(false),
    encrypt = $bindable(false),
    smime = $bindable(false),
    fresh = false,
    onChange,
  }: {
    account: string;
    /** The sending address. */
    from: string;
    /** The To, Cc and Bcc fields as typed. */
    recipients: string[];
    sign?: boolean;
    encrypt?: boolean;
    /** Use S/MIME (the sender's certificate) rather than OpenPGP. */
    smime?: boolean;
    /** A new draft: "sign by default" applies. */
    fresh?: boolean;
    onChange: () => void;
  } = $props();

  let status = $state<RecipientStatus | null>(null);
  let sm = $state<SmimeStatus | null>(null);
  let emails = $state<string[]>([]);
  let lookingUp = $state<string | null>(null);
  let message = $state<string | null>(null);
  let unlock = $state<{ fingerprint: string; resolve: (ok: boolean) => void } | null>(null);
  let defaulted = false;
  let timer: ReturnType<typeof setTimeout> | undefined;

  async function refresh() {
    if (!from) return;
    const list: string[] = [];
    for (const field of recipients) {
      if (!field.trim()) continue;
      try {
        list.push(...(await parseAddresses(field)).map((a) => a.email));
      } catch {
        // Not valid yet (being typed): checked again on the next change.
      }
    }
    emails = list;
    try {
      status = await pgpRecipientStatus(account, from, list);
    } catch {
      status = null;
    }
    try {
      sm = await smimeStatus(account, from, list);
    } catch {
      sm = null;
    }
    // Only one of the two for this sender: that one.
    if (!status?.ownKey && sm?.own && !smime) {
      smime = true;
      onChange();
    } else if (status?.ownKey && !sm?.own && smime) {
      smime = false;
      onChange();
    }
    if (fresh && !defaulted && (status?.ownKey || sm?.own) && status?.signByDefault && !sign && !encrypt) {
      sign = true;
      onChange();
    }
    defaulted = true;
  }

  $effect(() => {
    // Re-check when the sender or the recipients change (debounced while typing).
    void [account, from, ...recipients];
    clearTimeout(timer);
    timer = setTimeout(() => void refresh(), 400);
  });
  onDestroy(() => clearTimeout(timer));

  /** The chosen method's view: own key/certificate and who can't be encrypted to. */
  const own = $derived(smime ? !!sm?.own : !!status?.ownKey);
  const missing = $derived((smime ? sm?.missing : status?.missing) ?? []);
  const both = $derived(!!status?.ownKey && !!sm?.own);
  const canEncrypt = $derived(own && emails.length > 0 && missing.length === 0);

  async function lookUp(email: string) {
    lookingUp = email;
    message = null;
    try {
      await pgpLookupWkd(email);
      await refresh();
    } catch (e) {
      message = toCommandError(e).message;
    } finally {
      lookingUp = null;
    }
  }

  /** Before sending: the passphrase if the key needs one, and every recipient's key. */
  export async function beforeSend(): Promise<boolean> {
    if (!sign && !encrypt) return true;
    await refresh();
    if (smime) {
      if (!sm?.own) {
        message = t("There's no S/MIME certificate for {address}. Import one in Settings › Encryption.", { address: from });
        return false;
      }
      if (encrypt && sm.missing.length) {
        message = t("No certificate to encrypt to: {addresses}", { addresses: sm.missing.join(", ") });
        return false;
      }
      return true;
    }
    if (!status?.ownKey) {
      message = t("There's no OpenPGP key for {address}. Create or import one in Settings › Encryption.", { address: from });
      return false;
    }
    if (encrypt && status.missing.length) {
      message = t("No key to encrypt to: {addresses}", { addresses: status.missing.join(", ") });
      return false;
    }
    if (status.locked) {
      const fingerprint = status.ownKey;
      const ok = await new Promise<boolean>((resolve) => (unlock = { fingerprint, resolve }));
      unlock = null;
      if (!ok) return false;
    }
    return true;
  }
</script>

{#if status?.ownKey || sm?.own || sign || encrypt}
  <span class="pgp">
    {#if both}
      <select class="method" bind:value={smime} onchange={onChange} aria-label={t("Signing and encryption method")}>
        <option value={false}>OpenPGP</option>
        <option value={true}>S/MIME</option>
      </select>
    {/if}
    <label
      title={smime
        ? t("Sign with your S/MIME certificate, so recipients can check it's from you and unchanged")
        : t("Sign with your OpenPGP key, so recipients can check it's from you and unchanged")}
    >
      <input type="checkbox" bind:checked={sign} onchange={onChange} disabled={!own && !sign} />
      {t("Sign")}
    </label>
    <label
      title={canEncrypt || encrypt
        ? smime
          ? t("Encrypt for the recipients and you (S/MIME). The draft stays on this device.")
          : t("Encrypt for the recipients and you (OpenPGP). The draft stays on this device.")
        : missing.length
          ? smime
            ? t("No certificate to encrypt to: {addresses}", { addresses: missing.join(", ") })
            : t("No key to encrypt to: {addresses}", { addresses: missing.join(", ") })
          : t("Add recipients to encrypt")}
    >
      <input
        type="checkbox"
        bind:checked={encrypt}
        onchange={() => {
          if (encrypt) sign = true;
          onChange();
        }}
        disabled={!canEncrypt && !encrypt}
      />
      <Icon name="lock" size={14} />{t("Encrypt")}
    </label>
  </span>
{/if}
{#if (encrypt || (own && emails.length)) && missing.length}
  <span class="missing" role={encrypt ? "alert" : undefined}>
    {smime ? t("No certificate for:") : t("No key for:")}
    {#each missing as m (m)}
      <span class="who">
        {m}
        {#if !smime}
          <button class="ghost tiny" disabled={lookingUp !== null} onclick={() => lookUp(m)} title={t("Ask {domain} for this person's published key", { domain: m.split("@")[1] ?? "" })}>
            {lookingUp === m ? t("Looking…") : t("Look up key")}
          </button>
        {/if}
      </span>
    {/each}
    {#if smime}
      <span class="hint">{t("Their certificate arrives with a signed message from them.")}</span>
    {/if}
  </span>
{/if}
{#if !smime && status?.changed.length && encrypt}
  <span class="missing" role="alert">{t("The key changed recently for: {addresses}", { addresses: status.changed.join(", ") })}</span>
{/if}
{#if message}<span class="error" role="alert">{message}</span>{/if}

{#if unlock}
  {@const u = unlock}
  <PassphraseDialog {account} fingerprint={u.fingerprint} reason={t("Your key signs the message.")} onDone={(ok) => u.resolve(ok)} />
{/if}

<style>
  .pgp {
    display: inline-flex;
    align-items: center;
    gap: 0.7rem;
  }
  .pgp label {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    font-size: 0.88em;
    color: var(--muted);
    white-space: nowrap;
  }
  .missing {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    font-size: 0.85em;
    color: var(--muted);
  }
  .who {
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
  }
  .method {
    padding-block: 0.15rem;
    font-size: 0.85em;
  }
  .hint {
    font-style: italic;
  }
  .tiny {
    padding: 0.05rem 0.4rem;
    font-size: 0.95em;
  }
  .error {
    color: var(--danger);
    font-size: 0.88em;
  }
</style>
