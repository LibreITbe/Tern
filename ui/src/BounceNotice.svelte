<script lang="ts">
  // A bounce (Reader, things to decide): who the server couldn't reach and why,
  // in plain words, with a fixed address when it looks like a typo, the original
  // message, and "Send again" (the original as a new draft to those people only).
  import type { Address, Bounce, BounceReason } from "./api";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    bounce,
    onOpenOriginal,
    onResend,
  }: {
    bounce: Bounce;
    /** Absent when the original wasn't found. */
    onOpenOriginal?: () => void;
    onResend?: (to: Address[]) => void;
  } = $props();

  const why = (r: BounceReason) =>
    r === "noSuchUser"
      ? t("this address doesn't exist")
      : r === "noSuchDomain"
        ? t("this domain has no mail server (it doesn't exist, or it's misspelled)")
        : r === "mailboxFull"
          ? t("their mailbox is full")
          : r === "tooBig"
            ? t("the message is too big for their server")
            : r === "refused"
              ? t("their server refused it (spam filter or policy)")
              : r === "delayed"
                ? t("not delivered yet; the server keeps trying")
                : t("their server didn't accept it");

  const failed = $derived(bounce.recipients.filter((r) => r.reason !== "delayed"));
  const delayedOnly = $derived(failed.length === 0);
  /** Chosen fix per address (the suggestion by default). */
  let useFix = $state<Record<string, boolean>>({});
  const fixed = (address: string, suggestion: string | null) => (suggestion && useFix[address] !== false ? suggestion : address);
  let showDetails = $state(false);
</script>

<div class="bounce" class:delayed={delayedOnly} role="alert">
  <Icon name={delayedOnly ? "clock" : "spam"} size={20} />
  <div class="body">
    <strong>
      {#if delayedOnly}
        {t("Your message hasn't been delivered yet")}
      {:else}
        {tn("Your message didn't reach {n} person", "Your message didn't reach {n} people", failed.length)}
      {/if}
    </strong>
    {#if bounce.originalSubject}<span class="subject">“{bounce.originalSubject}”</span>{/if}
    <ul>
      {#each bounce.recipients as r (r.address)}
        <li>
          <code>{r.address}</code>: {why(r.reason)}
          {#if r.suggestion}
            <label class="fix">
              <input type="checkbox" checked={useFix[r.address] !== false} onchange={(e) => (useFix[r.address] = (e.currentTarget as HTMLInputElement).checked)} />
              {t("Did you mean {address}?", { address: r.suggestion })}
            </label>
          {/if}
        </li>
      {/each}
    </ul>
    {#if showDetails}
      <ul class="details">
        {#each bounce.recipients.filter((r) => r.detail) as r (r.address)}<li><code>{r.address}</code>: {r.detail}</li>{/each}
      </ul>
    {/if}
    <div class="actions">
      {#if onResend && bounce.originalEmailId && !delayedOnly}
        <button class="small" onclick={() => onResend?.(failed.map((r) => ({ name: null, email: fixed(r.address, r.suggestion) })))}>
          <Icon name="sent" size={14} />{failed.some((r) => r.suggestion && useFix[r.address] !== false) ? t("Fix and send again") : t("Send again")}
        </button>
      {/if}
      {#if onOpenOriginal && bounce.originalEmailId}
        <button class="small secondary" onclick={onOpenOriginal}>{t("Open the original")}</button>
      {/if}
      {#if bounce.recipients.some((r) => r.detail)}
        <button class="small ghost" aria-expanded={showDetails} onclick={() => (showDetails = !showDetails)}>
          {showDetails ? t("Hide the server's message") : t("The server's message")}
        </button>
      {/if}
    </div>
  </div>
</div>

<style>
  .bounce {
    --tone: var(--danger);
    display: flex;
    gap: 0.7rem;
    margin: 0 1.1rem 0.8rem;
    padding: 0.7rem 0.9rem;
    border: 1px solid color-mix(in srgb, var(--tone) 45%, var(--border));
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--tone) 9%, var(--surface));
    font-size: 0.9em;
  }
  .bounce.delayed {
    --tone: #d97706;
  }
  .bounce > :global(svg) {
    flex: none;
    margin-top: 0.1rem;
    color: var(--tone);
  }
  .body {
    display: grid;
    gap: 0.35rem;
    min-width: 0;
  }
  .subject {
    color: var(--muted);
  }
  ul {
    display: grid;
    gap: 0.3rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li {
    overflow-wrap: anywhere;
  }
  code {
    font-size: 0.95em;
  }
  .fix {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    margin-left: 0.4rem;
    font-weight: 600;
  }
  .details {
    color: var(--muted);
    font-size: 0.92em;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
    margin-top: 0.2rem;
  }
</style>
