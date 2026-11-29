<script lang="ts">
  // Settings › Filters: masked addresses for websites and newsletters. On
  // Stalwart the server makes them (x:MaskedEmail; switched off = not delivered);
  // the older you+tag@… ones (a filter-script rule: switched off = Trash) are
  // listed below while there are any. Online only.
  import {
    createMasked,
    createServerMasked,
    toCommandError,
    translateMessage,
    updateMasked,
    updateServerMasked,
    type MaskedEmail,
    type MaskedList,
  } from "./api";
  import { accounts } from "./accounts.svelte";
  import { shortDate } from "./format";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { refreshMasked, refreshServerMasked, remember, rememberServer } from "./masked.svelte";

  let { account }: { account: string } = $props();

  let data = $state<MaskedList | null>(null);
  let error = $state<string | null>(null);
  let note = $state("");
  let busy = $state(false);
  let fresh = $state<string | null>(null);
  let copied = $state<string | null>(null);

  const stalwart = $derived(!!accounts.list.find((x) => x.key === account)?.capabilities.includes("urn:stalwart:jmap"));
  let serverList = $state<MaskedEmail[] | null>(null);
  let confirmRemove = $state<string | null>(null);

  $effect(() => {
    const a = account;
    data = null;
    serverList = null;
    error = null;
    fresh = null;
    if (!a) return;
    refreshMasked(a)
      .then((l) => a === account && (data = l))
      .catch((e) => a === account && (error = translateMessage(toCommandError(e).message)));
    if (stalwart)
      refreshServerMasked(a)
        .then((l) => a === account && (serverList = l))
        .catch((e) => a === account && (error = translateMessage(toCommandError(e).message)));
  });

  async function runServer(job: () => Promise<MaskedEmail[]>) {
    busy = true;
    error = null;
    try {
      serverList = await job();
      rememberServer(account, serverList);
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }

  async function createOnServer(e: SubmitEvent) {
    e.preventDefault();
    if (!note.trim()) return;
    busy = true;
    error = null;
    try {
      const made = await createServerMasked(account, note);
      serverList = [made, ...(serverList ?? [])];
      rememberServer(account, serverList);
      fresh = made.id;
      note = "";
      void copy(made.email, made.id);
    } catch (err) {
      error = translateMessage(toCommandError(err).message);
    } finally {
      busy = false;
    }
  }

  async function run(job: () => Promise<MaskedList>) {
    busy = true;
    error = null;
    try {
      data = await job();
      remember(account, data);
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }

  async function create(e: SubmitEvent) {
    e.preventDefault();
    if (!note.trim()) return;
    const before = new Set(data?.list.map((m) => m.tag));
    await run(() => createMasked(account, note));
    const made = data?.list.find((m) => !before.has(m.tag));
    if (made) {
      fresh = made.tag;
      note = "";
      void copy(made.address, made.tag);
    }
  }

  async function copy(text: string, tag: string) {
    await navigator.clipboard.writeText(text).catch(() => {});
    copied = tag;
    setTimeout(() => copied === tag && (copied = null), 1800);
  }
</script>

<section class="masked">
<h4>{t("Masked addresses")}</h4>
{#if stalwart}
  <p class="hint">
    {t("Give every website or newsletter its own address, made by your mail server. Mail to it arrives in your inbox as usual, and you see who passed it on. If one starts getting spam, switch it off: mail to it is then no longer delivered.")}
  </p>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  {#if serverList}
    <form class="new" onsubmit={createOnServer}>
      <input bind:value={note} placeholder={t("What is it for? (e.g. Webshop)")} aria-label={t("What is it for?")} maxlength="80" />
      <button type="submit" disabled={busy || !note.trim()}><Icon name="plus" size={15} />{t("Create")}</button>
    </form>
    {#if serverList.length}
      <ul>
        {#each serverList as m (m.id)}
          <li class:off={!m.enabled} class:fresh={fresh === m.id}>
            <div class="what">
              <strong>{m.description || m.email}</strong>
              <span class="addr">{m.email}</span>
              <small>{m.enabled ? t("Made {date}", { date: m.createdAt ? shortDate(Math.floor(Date.parse(m.createdAt) / 1000)) : "" }) : t("Switched off: mail to it isn't delivered")}</small>
            </div>
            <button class="ghost small" onclick={() => copy(m.email, m.id)}>{copied === m.id ? t("Copied") : t("Copy")}</button>
            <label class="switch" title={m.enabled ? t("Switch off") : t("Switch on")}>
              <input type="checkbox" checked={m.enabled} disabled={busy} onchange={(e) => runServer(() => updateServerMasked(account, m.id, { enabled: e.currentTarget.checked }))} />
              <span class="sr">{t("Receive mail")}</span>
            </label>
            {#if confirmRemove === m.id}
              <button class="small danger" disabled={busy} onclick={() => ((confirmRemove = null), runServer(() => updateServerMasked(account, m.id, { remove: true })))}>{t("Delete")}</button>
              <button class="small secondary" onclick={() => (confirmRemove = null)}>{t("Cancel")}</button>
            {:else}
              <button class="ghost tiny" aria-label={t("Remove {label}", { label: m.email })} title={t("Remove")} disabled={busy} onclick={() => (confirmRemove = m.id)}
                ><Icon name="close" size={13} /></button
              >
            {/if}
          </li>
        {/each}
      </ul>
      {#if confirmRemove}<p class="hint">{t("Deleting an address also stops its mail, for good.")}</p>{/if}
    {/if}
  {:else if !error}
    <p class="hint">{t("Loading…")}</p>
  {/if}
  {#if data?.list.length}
    <h5>{t("Older addresses (+tag)")}</h5>
    <p class="hint">{t("They keep working. Switched off, their mail goes to Trash.")}</p>
    {@render older(data)}
  {/if}
{:else}
<p class="hint">
  {t("Give every website or newsletter its own address. Mail to it arrives in your inbox as usual, and you see who passed it on. If one starts getting spam, switch it off: its mail then goes to Trash.")}
</p>

{#if error}<p class="error" role="alert">{error}</p>{/if}

{#if data}
  <form class="new" onsubmit={create}>
    <input bind:value={note} placeholder={t("What is it for? (e.g. Webshop)")} aria-label={t("What is it for?")} maxlength="80" />
    <button type="submit" disabled={busy || !note.trim()}><Icon name="plus" size={15} />{t("Create")}</button>
  </form>
  <p class="hint">{t("Addresses look like {example}.", { example: data.base.replace("@", "+webshop-k7x2m@") })}</p>

  {#if data.list.length}
    {@render older(data)}
  {/if}
{:else if !error}
  <p class="hint">{t("Loading…")}</p>
{/if}
{/if}
</section>

{#snippet older(data: MaskedList)}
    <ul>
      {#each data.list as m (m.tag)}
        <li class:off={m.blocked} class:fresh={fresh === m.tag}>
          <div class="what">
            <strong>{m.note || m.tag}</strong>
            <span class="addr">{m.address}</span>
            <small>{m.blocked ? t("Switched off: its mail goes to Trash") : t("Made {date}", { date: shortDate(m.created) })}</small>
          </div>
          <button class="ghost small" onclick={() => copy(m.address, m.tag)}>{copied === m.tag ? t("Copied") : t("Copy")}</button>
          <label class="switch" title={m.blocked ? t("Switch on") : t("Switch off")}>
            <input type="checkbox" checked={!m.blocked} disabled={busy} onchange={(e) => run(() => updateMasked(account, m.tag, { blocked: !e.currentTarget.checked }))} />
            <span class="sr">{t("Receive mail")}</span>
          </label>
          <button class="ghost tiny" aria-label={t("Remove {label}", { label: m.address })} title={t("Remove")} disabled={busy} onclick={() => run(() => updateMasked(account, m.tag, { remove: true }))}
            ><Icon name="close" size={13} /></button
          >
        </li>
      {/each}
    </ul>
    <p class="hint">{t("Removing an address from this list doesn't stop its mail; switch it off for that.")}</p>
{/snippet}

<style>
  /* After the filters editor, whose Save bar hangs 1.8rem below it. */
  .masked {
    margin-top: 2.6rem;
  }
  .new {
    display: flex;
    gap: 0.5rem;
    max-width: 30rem;
  }
  .new input {
    flex: 1;
    min-width: 0;
  }
  .new button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  ul {
    list-style: none;
    margin: 0.5rem 0;
    padding: 0;
    display: grid;
    gap: 2px;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 0.45rem 0.6rem;
    border-radius: var(--radius-sm);
  }
  li:hover {
    background: var(--hover);
  }
  li.fresh {
    background: color-mix(in srgb, var(--accent) 12%, transparent);
  }
  li.off .what {
    opacity: 0.6;
  }
  .what {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .what > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .addr {
    font-family: var(--mono, ui-monospace, monospace);
    font-size: 0.85em;
  }
  small {
    color: var(--muted);
  }
  h5 {
    margin: 1.2rem 0 0.2rem;
    font-size: 0.9em;
  }
  .sr {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
  }
  .hint {
    color: var(--muted);
    font-size: 0.88em;
  }
  .error {
    color: var(--danger, #dc2626);
  }
</style>
