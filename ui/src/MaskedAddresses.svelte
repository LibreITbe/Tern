<script lang="ts">
  // Settings › Filters: masked addresses (you+tag@…) for websites and
  // newsletters. Mail to them arrives as usual; a switched-off one goes to
  // Trash (a server-side rule). Stored with the filters, so online only.
  import { createMasked, toCommandError, translateMessage, updateMasked, type MaskedList } from "./api";
  import { shortDate } from "./format";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { refreshMasked, remember } from "./masked.svelte";

  let { account }: { account: string } = $props();

  let data = $state<MaskedList | null>(null);
  let error = $state<string | null>(null);
  let note = $state("");
  let busy = $state(false);
  let fresh = $state<string | null>(null);
  let copied = $state<string | null>(null);

  $effect(() => {
    const a = account;
    data = null;
    error = null;
    fresh = null;
    if (!a) return;
    refreshMasked(a)
      .then((l) => a === account && (data = l))
      .catch((e) => a === account && (error = translateMessage(toCommandError(e).message)));
  });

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
  {/if}
{:else if !error}
  <p class="hint">{t("Loading…")}</p>
{/if}
</section>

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
