<script lang="ts">
  // Settings › Filters: the invoice collector. Incoming invoices (a PDF and an
  // invoice word) are filed in Files under <folder>/<year>/<month> and, if
  // wanted, forwarded to an accountant or bookkeeping address. Synced.
  import { collectInvoices, FILES_CAPABILITY, toCommandError, translateMessage } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { t, tn } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";

  const c = $derived(prefs.value.invoices);
  const own = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(FILES_CAPABILITY)));
  // svelte-ignore state_referenced_locally
  let folder = $state(prefs.value.invoices.folder);
  // svelte-ignore state_referenced_locally
  let forwardTo = $state(prefs.value.invoices.forwardTo);
  let busy = $state(false);
  let result = $state<string | null>(null);

  async function set(change: Partial<typeof c>) {
    const switchedOn = change.enabled === true && !c.enabled;
    await updatePrefs({ invoices: { ...c, ...change } });
    folder = prefs.value.invoices.folder;
    forwardTo = prefs.value.invoices.forwardTo;
    // Look at today's mail right away (then after every sync).
    if (switchedOn) void collect(1, true);
  }

  async function collect(days: number, quiet = false) {
    busy = true;
    result = null;
    try {
      let total = 0;
      for (const a of own) total += await collectInvoices(a.key, days);
      if (!quiet || total) result = tn("{n} invoice filed.", "{n} invoices filed.", total);
    } catch (e) {
      if (!quiet) result = translateMessage(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }
</script>

<section class="invoices">
  <h4>{t("Invoice collector")}</h4>
  <label class="check">
    <input type="checkbox" checked={c.enabled} disabled={!own.length} onchange={(e) => void set({ enabled: e.currentTarget.checked })} />
    {t("File incoming invoices in Files automatically")}
  </label>
  <p class="hint">
    {t("A message with a PDF and a word like invoice, factuur or facture in its subject or file name counts. The PDF goes to {folder}/year/month; nothing is uploaded again.", { folder: c.folder })}
    {#if own.length > 1}{t("For every account with Files: {accounts}.", { accounts: own.map((a) => accountLabel(a)).join(", ") })}{/if}
  </p>
  {#if !own.length}
    <p class="hint">{t("None of your accounts has Files.")}</p>
  {:else if c.enabled}
    <div class="grid">
      <label for="inv-folder">{t("Folder")}</label>
      <input id="inv-folder" bind:value={folder} onchange={() => void set({ folder })} />
      <label for="inv-forward">{t("Also forward to")}</label>
      <input id="inv-forward" type="email" bind:value={forwardTo} placeholder={t("e.g. your accountant (optional)")} onchange={() => void set({ forwardTo })} />
    </div>
    <div class="actions">
      <span class="hint">{t("Collect earlier invoices too:")}</span>
      <button class="secondary small" disabled={busy} onclick={() => void collect(92)}>{t("Last 3 months")}</button>
      <button class="secondary small" disabled={busy} onclick={() => void collect(366)}>{t("Last year")}</button>
      {#if busy}<span class="hint">{t("Collecting…")}</span>{:else if result}<span class="hint" role="status">{result}</span>{/if}
    </div>
  {/if}
</section>

<style>
  .invoices {
    margin-top: 1.6rem;
  }
  .check {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .hint {
    margin: 0.3rem 0;
    color: var(--muted);
    font-size: 0.88em;
  }
  .grid {
    display: grid;
    grid-template-columns: 9rem minmax(0, 22rem);
    align-items: center;
    gap: 0.5rem 1rem;
    margin: 0.6rem 0;
  }
  .actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
</style>
