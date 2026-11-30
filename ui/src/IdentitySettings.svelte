<script lang="ts">
  // Settings › Writing › Sender addresses: the identities of each own account
  // (name, address, reply-to, automatic BCC). Saved on the server (JMAP
  // Identity/set), so webmail and other devices use them too. Stalwart allows
  // only the account's own addresses and aliases.
  import { deleteIdentity, listIdentities, parseAddresses, saveIdentity, toCommandError, type Address, type Identity } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let { onChanged }: { onChanged: () => void } = $props();

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom));
  let lists = $state<Record<string, Identity[]>>({});
  let editing = $state<{ account: string; id: string | null; name: string; email: string; replyTo: string; bcc: string } | null>(null);
  let confirming = $state<string | null>(null);
  let busy = $state(false);
  let error = $state<string | null>(null);

  async function load() {
    const entries = await Promise.all(own.map(async (a) => [a.key, await listIdentities(a.key).catch(() => [] as Identity[])] as const));
    lists = Object.fromEntries(entries);
  }
  void load();

  const show = (list: Address[] | undefined) => (list ?? []).map((a) => (a.name ? `${a.name} <${a.email}>` : a.email)).join(", ");
  const addressesOf = (account: string) => [...new Set((lists[account] ?? []).map((i) => i.email.toLowerCase()))];

  function edit(account: string, i: Identity | null) {
    error = null;
    editing = i
      ? { account, id: i.id, name: i.name, email: i.email, replyTo: show(i.replyTo), bcc: show(i.bcc) }
      : { account, id: null, name: "", email: addressesOf(account)[0] ?? "", replyTo: "", bcc: "" };
  }

  async function save(ev: SubmitEvent) {
    ev.preventDefault();
    if (!editing) return;
    busy = true;
    error = null;
    try {
      const e = editing;
      const [replyTo, bcc] = await Promise.all([parseAddresses(e.replyTo), parseAddresses(e.bcc)]);
      lists[e.account] = await saveIdentity(e.account, { id: e.id, name: e.name, email: e.email, replyTo, bcc });
      editing = null;
      onChanged();
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }

  async function remove(account: string, id: string) {
    busy = true;
    error = null;
    try {
      lists[account] = await deleteIdentity(account, id);
      confirming = null;
      onChanged();
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }
</script>

<h4>{t("Sender addresses")}</h4>
<p class="hint">{t("The names and addresses you send from, kept on your mail server (webmail uses them too). Your server decides which addresses are yours: your own and your aliases.")}</p>
{#each own as a (a.key)}
  {@const list = lists[a.key] ?? []}
  {#if own.length > 1}<div class="acc">{accountLabel(a)}</div>{/if}
  <ul class="ids">
    {#each list as i (i.id)}
      <li>
        {#if editing?.id === i.id && editing.account === a.key}
          {@render form()}
        {:else}
          <div class="who">
            <strong>{i.name && i.name !== i.email ? i.name : t("(no name)")}</strong>
            <span>{i.email}</span>
            {#if i.replyTo?.length}<span class="extra">{t("Replies to {addresses}", { addresses: show(i.replyTo) })}</span>{/if}
            {#if i.bcc?.length}<span class="extra">{t("Always BCC {addresses}", { addresses: show(i.bcc) })}</span>{/if}
          </div>
          {#if confirming === i.id}
            <button class="danger small" disabled={busy} onclick={() => void remove(a.key, i.id)}>{t("Delete")}</button>
            <button class="secondary small" onclick={() => (confirming = null)}>{t("Cancel")}</button>
          {:else}
            <button class="ghost small" disabled={!!editing} onclick={() => edit(a.key, i)}>{t("Edit")}</button>
            {#if i.mayDelete !== false && list.length > 1}
              <button class="ghost" aria-label={t("Delete")} title={t("Delete")} disabled={!!editing} onclick={() => (confirming = i.id)}><Icon name="trash" size={15} /></button>
            {/if}
          {/if}
        {/if}
      </li>
    {/each}
    {#if editing && editing.id === null && editing.account === a.key}
      <li>{@render form()}</li>
    {:else}
      <li><button class="secondary small" disabled={!!editing} onclick={() => edit(a.key, null)}><Icon name="plus" size={14} />{t("Add a sender")}</button></li>
    {/if}
  </ul>
{/each}
{#if error && !editing}<p class="error" role="alert">{error}</p>{/if}

{#snippet form()}
  {#if editing}
    <form class="edit" onsubmit={save}>
      <label><span>{t("Name")}</span><input bind:value={editing.name} placeholder={t("Your name")} /></label>
      <label
        ><span>{t("Address")}</span><input type="email" list="tern-own-addresses" bind:value={editing.email} disabled={editing.id !== null} required /></label
      >
      <datalist id="tern-own-addresses">
        {#each addressesOf(editing.account) as e (e)}<option value={e}></option>{/each}
      </datalist>
      <label><span>{t("Reply-To")}</span><input bind:value={editing.replyTo} placeholder={t("Optional: where replies should go")} /></label>
      <label><span>{t("Always BCC")}</span><input bind:value={editing.bcc} placeholder={t("Optional: e.g. an archive address")} /></label>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="buttons">
        <button disabled={busy}>{busy ? t("Saving…") : t("Save")}</button>
        <button type="button" class="secondary" onclick={() => ((editing = null), (error = null))}>{t("Cancel")}</button>
      </div>
    </form>
  {/if}
{/snippet}

<style>
  /* Same as the other Settings sections (Settings.svelte). */
  h4 {
    margin: 2rem 0 0.4rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  /* A section intro: full size, like the other settings sections. */
  .hint {
    margin: 0 0 0.6rem;
    color: var(--muted);
  }
  .acc {
    margin-top: 0.6rem;
    font-weight: 600;
    font-size: 0.85em;
    color: var(--muted);
  }
  .ids {
    list-style: none;
    margin: 0 0 0.8rem;
    padding: 0;
    display: grid;
    gap: 0.3rem;
  }
  .ids li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.45rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  .ids li:last-child {
    border: 0;
    padding-left: 0;
  }
  .who {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .who span {
    color: var(--muted);
    font-size: 0.88em;
    overflow-wrap: anywhere;
  }
  .who .extra {
    font-size: 0.8em;
  }
  .edit {
    display: grid;
    gap: 0.45rem;
    flex: 1;
  }
  .edit label {
    display: grid;
    grid-template-columns: 7rem 1fr;
    align-items: center;
    gap: 0.6rem;
  }
  .edit label span {
    color: var(--muted);
    font-size: 0.9em;
  }
  .buttons {
    display: flex;
    gap: 0.5rem;
  }
  .error {
    color: var(--danger, #dc2626);
    margin: 0;
  }
</style>
