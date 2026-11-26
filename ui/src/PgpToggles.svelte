<script lang="ts">
  // Composer: "Sign" and "Encrypt" (OpenPGP). Encrypting needs a key for
  // every recipient; missing ones are listed, with a Web Key Directory
  // lookup the user starts (never automatic: it tells the domain who you write to).
  import { onDestroy } from "svelte";
  import Icon from "./Icon.svelte";
  import PassphraseDialog from "./PassphraseDialog.svelte";
  import { parseAddresses, toCommandError } from "./api";
  import { pgpLookupWkd, pgpRecipientStatus, type RecipientStatus } from "./pgp";
  import { t } from "./i18n.svelte";

  let {
    account,
    from,
    recipients,
    sign = $bindable(false),
    encrypt = $bindable(false),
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
    /** A new draft: "sign by default" applies. */
    fresh?: boolean;
    onChange: () => void;
  } = $props();

  let status = $state<RecipientStatus | null>(null);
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
      if (fresh && !defaulted && status.ownKey && status.signByDefault && !sign && !encrypt) {
        sign = true;
        onChange();
      }
      defaulted = true;
    } catch {
      status = null;
    }
  }

  $effect(() => {
    // Re-check when the sender or the recipients change (debounced while typing).
    void [account, from, ...recipients];
    clearTimeout(timer);
    timer = setTimeout(() => void refresh(), 400);
  });
  onDestroy(() => clearTimeout(timer));

  const canEncrypt = $derived(!!status?.ownKey && emails.length > 0 && (status?.missing.length ?? 1) === 0);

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

{#if status?.ownKey || sign || encrypt}
  <span class="pgp">
    <label title={t("Sign with your OpenPGP key, so recipients can check it's from you and unchanged")}>
      <input type="checkbox" bind:checked={sign} onchange={onChange} disabled={!status?.ownKey && !sign} />
      {t("Sign")}
    </label>
    <label
      title={canEncrypt || encrypt
        ? t("Encrypt for the recipients and you (OpenPGP). The draft stays on this device.")
        : status?.missing.length
          ? t("No key to encrypt to: {addresses}", { addresses: status.missing.join(", ") })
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
{#if (encrypt || (status?.ownKey && emails.length)) && status?.missing.length}
  <span class="missing" role={encrypt ? "alert" : undefined}>
    {t("No key for:")}
    {#each status.missing as m (m)}
      <span class="who">
        {m}
        <button class="ghost tiny" disabled={lookingUp !== null} onclick={() => lookUp(m)} title={t("Ask {domain} for this person's published key", { domain: m.split("@")[1] ?? "" })}>
          {lookingUp === m ? t("Looking…") : t("Look up key")}
        </button>
      </span>
    {/each}
  </span>
{/if}
{#if status?.changed.length && encrypt}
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
  .tiny {
    padding: 0.05rem 0.4rem;
    font-size: 0.95em;
  }
  .error {
    color: var(--danger);
    font-size: 0.88em;
  }
</style>
