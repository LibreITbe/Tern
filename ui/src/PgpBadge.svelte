<script lang="ts">
  // The reader's OpenPGP / S/MIME strip: encrypted / signed status, problems (no
  // key, passphrase needed, bad signature) and the signer's fingerprint. S/MIME
  // trust comes from the certificate's issuer (a known authority), not from
  // comparing fingerprints.
  import Icon from "./Icon.svelte";
  import PassphraseDialog from "./PassphraseDialog.svelte";
  import { toCommandError } from "./api";
  import { groupedFingerprint, pgpSetVerified, type PgpView } from "./pgp";
  import { t } from "./i18n.svelte";

  let {
    account,
    view,
    onChanged,
  }: {
    account: string;
    view: PgpView;
    /** Keys or passphrases changed: render the message again. */
    onChanged: () => void;
  } = $props();

  let details = $state(false);
  let unlocking = $state(false);
  let error = $state<string | null>(null);

  const sig = $derived(view.signature);
  const problem = $derived(view.problem);
  const sigLabel = $derived.by(() => {
    if (!sig) return null;
    if (sig.state === "bad") return t("Bad signature");
    if (sig.state === "unknownKey") return t("Signed with an unknown key");
    if (!sig.matchesSender) return t("Signed by {signer}, not the sender", { signer: sig.signer ?? "?" });
    if (view.smime) {
      if (sig.trust === "expired") return t("Signed (expired certificate)");
      return sig.verified ? t("Signed (S/MIME certificate)") : t("Signed (unknown certificate authority)");
    }
    return sig.verified ? t("Signed (verified key)") : t("Signed (unverified key)");
  });

  async function markVerified() {
    if (!sig?.signer || !sig.fingerprint) return;
    try {
      await pgpSetVerified(sig.signer, sig.fingerprint, true);
      onChanged();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
</script>

<div class="pgp" class:bad={sig?.state === "bad"} role="status">
  {#if view.encrypted}
    <span class="chip" class:off={!view.decrypted}>
      <Icon name="lock" size={14} />
      {#if view.smime}<span class="method">S/MIME</span>{/if}
      {#if view.decrypted}
        {view.atRest ? t("Encrypted on your server") : t("Encrypted")}
      {:else}
        {t("Encrypted")}
      {/if}
    </span>
  {/if}
  {#if sig && sigLabel}
    <button class="ghost chip sig {sig.state}" class:verified={sig.verified} aria-expanded={details} onclick={() => (details = !details)}>
      <Icon name={sig.state === "good" && sig.matchesSender ? "shieldCheck" : sig.state === "bad" ? "shieldAlert" : "shield"} size={14} />
      {#if view.smime && !view.encrypted}<span class="method">S/MIME</span>{/if}
      {sigLabel}
    </button>
  {/if}
  {#if problem?.kind === "locked"}
    <span class="text">{t("Enter your passphrase to read this message.")}</span>
    <button class="small" onclick={() => (unlocking = true)}><Icon name="key" size={14} />{t("Unlock")}</button>
  {:else if problem?.kind === "noKey"}
    <span class="text">
      {view.smime
        ? t("Can't decrypt: none of your S/MIME certificates can open this message. Import yours in Settings › Encryption.")
        : t("Can't decrypt: none of your keys can open this message.")}
    </span>
  {:else if problem?.kind === "failed"}
    <span class="text">{t("Couldn't open the encryption: {reason}", { reason: problem.message })}</span>
  {/if}
  {#if error}<span class="text err" role="alert">{error}</span>{/if}
</div>

{#if details && sig}
  <div class="details" role="region" aria-label={t("Signature")}>
    {#if sig.state === "bad"}
      <p>{t("The message was changed after it was signed, or the signature is broken. Don't trust its contents.")}</p>
    {:else if sig.state === "unknownKey"}
      <p>
        {view.smime
          ? t("The message doesn't include the certificate that signed it, so the signature can't be checked.")
          : t("You don't have the key that signed this message. Import it in Settings › Encryption to check the signature.")}
      </p>
    {:else if view.smime}
      {#if sig.verified}
        <p>{t("Signed with a certificate for {signer}, issued by {issuer}.", { signer: sig.signer ?? "", issuer: sig.issuer ?? "?" })}</p>
      {:else if sig.trust === "expired"}
        <p>{t("The signature is valid, but the certificate for {signer} has expired.", { signer: sig.signer ?? "" })}</p>
      {:else}
        <p>
          {t("The signature is valid, but the certificate for {signer} was issued by {issuer}, which this computer doesn't know as a certificate authority. Ask the sender if in doubt.", { signer: sig.signer ?? "", issuer: sig.issuer ?? "?" })}
        </p>
      {/if}
    {:else if sig.verified}
      <p>{t("Signed with the key you verified for {signer}.", { signer: sig.signer ?? "" })}</p>
    {:else}
      <p>{t("The signature is valid, but you haven't confirmed that the key really belongs to {signer}. Compare the fingerprint with them (in person or by phone), then mark it verified.", { signer: sig.signer ?? "" })}</p>
    {/if}
    {#if sig.fingerprint}
      <p><span class="muted">{t("Fingerprint")}</span> <code>{groupedFingerprint(sig.fingerprint)}</code></p>
    {/if}
    {#if sig.state === "good" && !sig.verified && sig.signer && !view.smime}
      <button class="small secondary" onclick={markVerified}>{t("Mark key as verified")}</button>
    {/if}
  </div>
{/if}

{#if unlocking && problem?.kind === "locked"}
  <PassphraseDialog
    {account}
    fingerprint={problem.fingerprint}
    userId={problem.userId}
    reason={t("This message is encrypted to your key.")}
    onDone={(ok) => {
      unlocking = false;
      if (ok) onChanged();
    }}
  />
{/if}

<style>
  .pgp {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    margin: 0.2rem 0 0.5rem;
    font-size: 0.88em;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.15rem 0.55rem;
    border-radius: 999px;
    border: 1px solid var(--border);
    background-color: var(--surface-2);
    color: var(--text);
  }
  .method {
    font-size: 0.85em;
    font-weight: 600;
    color: var(--muted);
  }
  .chip.off {
    color: var(--muted);
  }
  .sig.good.verified {
    border-color: color-mix(in srgb, var(--ok) 50%, var(--border));
  }
  .sig.bad {
    border-color: var(--danger);
    color: var(--danger);
  }
  .text {
    color: var(--muted);
  }
  .err {
    color: var(--danger);
  }
  .details {
    margin: 0 0 0.6rem;
    padding: 0.6rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: 10px;
    background-color: var(--surface-2);
    font-size: 0.9em;
    display: grid;
    gap: 0.4rem;
  }
  .details p {
    margin: 0;
  }
  .muted {
    color: var(--muted);
  }
  code {
    overflow-wrap: anywhere;
  }
  button.small {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.2rem 0.6rem;
    font-size: 0.95em;
  }
</style>
