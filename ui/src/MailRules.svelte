<script lang="ts">
  // Out-of-office reply and mail filters of one account (stored on the server).
  import {
    getFilters,
    saveFilters,
    toCommandError,
    type FilterAction,
    type FilterRule,
    type FilterState,
    type Filters,
  } from "./api";
  import { accountLabel, accounts, isAway } from "./accounts.svelte";
  import Icon from "./Icon.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { t } from "./i18n.svelte";

  let {
    section,
    account = $bindable(accounts.list[0]?.key ?? ""),
  }: {
    section: "vacation" | "rules";
    /** Shared by the Out of office and Filters tabs. */
    account?: string;
  } = $props();
  let stored = $state<FilterState | null>(null);
  /** The edited copy. */
  let draft = $state<Filters | null>(null);
  let loading = $state(false);
  let saving = $state(false);
  let error = $state<string | null>(null);
  let saved = $state(false);
  let showExtra = $state(false);

  const several = $derived(accounts.list.filter((a) => !a.sharedFrom).length > 1);
  const folders = $derived(flattenMailboxes(accounts.mailboxes[account] ?? []));
  const dirty = $derived(!!stored && !!draft && JSON.stringify(stored.filters) !== JSON.stringify(draft));

  async function load() {
    if (!account) return;
    loading = true;
    error = null;
    saved = false;
    try {
      const got = await getFilters(account);
      stored = got;
      accounts.away[account] = isAway(got.filters.vacation);
      draft = structuredClone(got.filters);
      showExtra = !!got.filters.extra.trim();
    } catch (e) {
      stored = null;
      draft = null;
      error = toCommandError(e).message;
    } finally {
      loading = false;
    }
  }

  $effect(() => {
    void account;
    void load();
  });

  async function save() {
    if (!draft) return;
    saving = true;
    error = null;
    saved = false;
    try {
      const got = await saveFilters(account, $state.snapshot(draft) as Filters);
      stored = got;
      accounts.away[account] = isAway(got.filters.vacation);
      draft = structuredClone(got.filters);
      saved = true;
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      saving = false;
    }
  }

  // --- rules ---------------------------------------------------------------------
  // Values are data (stored in the filters JSON); labels are translated where rendered.

  const FIELDS: [string, string][] = [
    ["from", "From"],
    ["to", "To or Cc"],
    ["subject", "Subject"],
    ["body", "Message text"],
  ];
  const OPS: [string, string][] = [
    ["contains", "contains"],
    ["notContains", "doesn't contain"],
    ["is", "is"],
    ["isNot", "isn't"],
  ];
  const ACTIONS: [FilterAction["type"], string][] = [
    ["move", "Move to folder"],
    ["markRead", "Mark as read"],
    ["flag", "Flag"],
    ["forward", "Forward to"],
    ["delete", "Move to Trash"],
    ["stop", "Don't apply later rules"],
  ];

  function newRule(): FilterRule {
    return {
      name: "",
      enabled: true,
      any: false,
      conditions: [{ field: "from", op: "contains", value: "" }],
      actions: [{ type: "move", mailboxId: "", mailboxName: "" }],
    };
  }

  function makeAction(type: FilterAction["type"]): FilterAction {
    switch (type) {
      case "move":
        return { type, mailboxId: "", mailboxName: "" };
      case "forward":
        return { type, address: "", keep: true };
      default:
        return { type } as FilterAction;
    }
  }

  function setFolder(a: FilterAction, id: string) {
    if (a.type !== "move") return;
    a.mailboxId = id;
    a.mailboxName = folders.find((f) => f.mailbox.id === id)?.mailbox.name ?? "";
  }

  function moveRule(i: number, step: number) {
    if (!draft) return;
    const j = i + step;
    if (j < 0 || j >= draft.rules.length) return;
    [draft.rules[i], draft.rules[j]] = [draft.rules[j], draft.rules[i]];
  }

  const missingFolder = (a: FilterAction) =>
    a.type === "move" && !!a.mailboxId && !folders.some((f) => f.mailbox.id === a.mailboxId);
</script>

{#if several}
  <div class="row">
    <label class="label" for="rules-account">{t("Account")}</label>
    <select id="rules-account" bind:value={account}>
      {#each accounts.list.filter((x) => !x.sharedFrom) as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
    </select>
  </div>
{/if}

{#if loading && !draft}
  <p class="hint">{t("Loading…")}</p>
{:else if !draft || !stored}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <button class="secondary" onclick={load}>{t("Try again")}</button>
{:else if section === "vacation"}
  {#if !stored.vacationSupported && !stored.filtersSupported}
    <p class="hint">{t("This mail server doesn't offer an out-of-office reply.")}</p>
  {:else}
    {@const v = draft.vacation}
    <p class="hint">
      {t("Automatically answer mail while you're away. Each sender gets the reply at most once every few days; mailing lists and automated mail are never answered.")}
    </p>
    <label class="switch">
      <input type="checkbox" bind:checked={v.enabled} />
      <span>{t("Send an out-of-office reply")}</span>
    </label>
    <fieldset class="vacation" disabled={!v.enabled}>
      <div class="dates">
        <label class="stack"><span>{t("From (optional)")}</span><input type="date" value={v.fromDate ?? ""} onchange={(e) => (v.fromDate = e.currentTarget.value || null)} /></label>
        <label class="stack"><span>{t("Until (optional)")}</span><input type="date" value={v.toDate ?? ""} onchange={(e) => (v.toDate = e.currentTarget.value || null)} /></label>
      </div>
      <label class="stack"><span>{t("Subject")}</span><input bind:value={v.subject} placeholder={t("Out of office")} /></label>
      <label class="stack"><span>{t("Message")}</span><textarea
          bind:value={v.text}
          rows="6"
          placeholder={t("I'm away until … and will answer when I'm back.")}
        ></textarea></label>
    </fieldset>
  {/if}
{:else}
  {#if !stored.filtersSupported}
    <p class="hint">{t("This mail server doesn't offer filters.")}</p>
  {:else}
    <p class="hint">{t("Rules run on the server as mail arrives, in this order, even when Tern is closed.")}</p>
    {#if stored.otherActive}
      <p class="warning" role="status">
        {t("Filters set up elsewhere (“{name}”) are active. Saving here switches them off (they're kept on the server).", {
          name: stored.otherActive,
        })}
      </p>
    {/if}
    {#each draft.rules as rule, i (i)}
      <section class="rule" class:off={!rule.enabled}>
        <header>
          <input type="checkbox" bind:checked={rule.enabled} aria-label={t("Rule enabled")} title={rule.enabled ? t("On") : t("Off")} />
          <input class="name" bind:value={rule.name} placeholder={t("Rule {n}", { n: i + 1 })} aria-label={t("Rule name")} />
          <button class="ghost tiny" aria-label={t("Move up")} disabled={i === 0} onclick={() => moveRule(i, -1)}>▲</button>
          <button class="ghost tiny" aria-label={t("Move down")} disabled={i === draft.rules.length - 1} onclick={() => moveRule(i, 1)}>▼</button>
          <button class="ghost" aria-label={t("Delete rule")} title={t("Delete rule")} onclick={() => draft!.rules.splice(i, 1)}><Icon name="trash" size={16} /></button>
        </header>
        <div class="when">
          {t("If")}
          <select bind:value={rule.any} aria-label={t("Match")}>
            <option value={false}>{t("all")}</option>
            <option value={true}>{t("any")}</option>
          </select>
          {t("of these match:")}
        </div>
        {#each rule.conditions as c, j (j)}
          <div class="line">
            <select bind:value={c.field} aria-label={t("Field")}>
              {#each FIELDS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
            </select>
            <select bind:value={c.op} aria-label={t("Comparison")}>
              {#each OPS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
            </select>
            <input bind:value={c.value} aria-label={t("Value")} placeholder={c.field === "from" ? t("name or address") : t("text")} />
            <button class="ghost" aria-label={t("Remove condition")} disabled={rule.conditions.length === 1} onclick={() => rule.conditions.splice(j, 1)}><Icon name="close" size={14} /></button>
          </div>
        {/each}
        <button class="ghost small add" onclick={() => rule.conditions.push({ field: "subject", op: "contains", value: "" })}>
          <Icon name="plus" size={14} />{t("Condition")}
        </button>
        <div class="when">{t("Then:")}</div>
        {#each rule.actions as a, j (j)}
          <div class="line">
            <select value={a.type} aria-label={t("Action")} onchange={(e) => (rule.actions[j] = makeAction(e.currentTarget.value as FilterAction["type"]))}>
              {#each ACTIONS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
            </select>
            {#if a.type === "move"}
              <select class="wide" value={a.mailboxId} aria-label={t("Folder")} onchange={(e) => setFolder(a, e.currentTarget.value)}>
                <option value="">{t("Choose a folder…")}</option>
                {#if missingFolder(a)}<option value={a.mailboxId}>{t("{folder} (missing)", { folder: a.mailboxName })}</option>{/if}
                {#each folders as { mailbox: m, depth } (m.id)}
                  <option value={m.id}>{"  ".repeat(depth)}{mailboxName(m)}</option>
                {/each}
              </select>
            {:else if a.type === "forward"}
              <input bind:value={a.address} type="email" placeholder="name@example.com" aria-label={t("Forward to")} />
              <label class="keep"><input type="checkbox" bind:checked={a.keep} />{t("Keep a copy")}</label>
            {:else}
              <span class="fill"></span>
            {/if}
            <button class="ghost" aria-label={t("Remove action")} disabled={rule.actions.length === 1} onclick={() => rule.actions.splice(j, 1)}><Icon name="close" size={14} /></button>
          </div>
        {/each}
        <button class="ghost small add" onclick={() => rule.actions.push(makeAction("markRead"))}><Icon name="plus" size={14} />{t("Action")}</button>
      </section>
    {:else}
      <p class="empty">{t("No rules yet.")}</p>
    {/each}
    <div class="actions">
      <button class="secondary" onclick={() => draft!.rules.push(newRule())}><Icon name="plus" size={16} />{t("Add rule")}</button>
      <button class="ghost small" onclick={() => (showExtra = !showExtra)}>{showExtra ? t("Hide Sieve") : t("Advanced: Sieve")}</button>
    </div>
    {#if showExtra}
      <label class="stack extra">
        <span>{t("Extra Sieve, run after the rules (checked by the server when you save)")}</span>
        <textarea bind:value={draft.extra} rows="6" spellcheck="false" placeholder={'require "fileinto";\nif size :over 20M { fileinto "Large"; }'}></textarea>
      </label>
    {/if}
  {/if}
{/if}

{#if draft && stored}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <div class="actions save">
    <button onclick={save} disabled={saving || !dirty}>{saving ? t("Saving…") : t("Save")}</button>
    {#if dirty}<button class="secondary" onclick={() => (draft = structuredClone($state.snapshot(stored!.filters)))}>{t("Undo changes")}</button>{/if}
    {#if saved && !dirty}<span class="ok" role="status">{t("Saved on the server.")}</span>{/if}
  </div>
{/if}

<style>
  .row {
    display: grid;
    grid-template-columns: 9.5rem 1fr;
    align-items: center;
    gap: 1rem;
    padding: 0 0 0.8rem;
  }
  .row select {
    justify-self: start;
  }
  .label {
    color: var(--muted);
    font-weight: 500;
  }
  .hint,
  .empty {
    color: var(--muted);
    margin: 0 0 0.8rem;
  }
  .empty {
    font-style: italic;
  }
  .warning {
    margin: 0 0 0.8rem;
    padding: 0.55rem 0.8rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #f59e0b 15%, transparent);
  }
  .switch {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    margin-bottom: 0.9rem;
    font-weight: 600;
  }
  .switch input,
  .rule header input[type="checkbox"],
  .keep input {
    accent-color: var(--accent);
    width: 1rem;
    height: 1rem;
  }
  .vacation {
    display: grid;
    gap: 0.8rem;
    margin: 0;
    padding: 0;
    border: 0;
  }
  .vacation:disabled {
    opacity: 0.55;
  }
  .dates {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 0.8rem;
  }
  .stack {
    display: grid;
    gap: 0.3rem;
  }
  .stack span {
    color: var(--muted);
    font-size: 0.88em;
    font-weight: 500;
  }
  textarea {
    resize: vertical;
    font: inherit;
  }
  .extra textarea {
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    font-size: 0.88em;
  }
  .rule {
    display: grid;
    gap: 0.45rem;
    margin-bottom: 0.8rem;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface-2);
  }
  .rule.off {
    opacity: 0.6;
  }
  .rule header {
    display: flex;
    align-items: center;
    gap: 0.4rem;
  }
  .name {
    flex: 1;
    font-weight: 600;
    background-color: transparent;
    border-color: transparent;
  }
  .name:hover {
    border-color: var(--border);
  }
  .when {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    color: var(--muted);
    font-size: 0.9em;
  }
  .when select {
    padding-top: 0.2rem;
    padding-bottom: 0.2rem;
  }
  .line > * {
    min-width: 0;
  }
  .line {
    display: grid;
    grid-template-columns: 9.75rem 8rem minmax(0, 1fr) auto;
    gap: 0.4rem;
    align-items: center;
  }
  .line:has(> .keep) {
    grid-template-columns: 9.75rem minmax(0, 1fr) auto auto;
  }
  .wide {
    grid-column: span 2;
  }
  .keep {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    font-size: 0.88em;
    white-space: nowrap;
  }
  .fill {
    grid-column: span 2;
  }
  .add {
    justify-self: start;
  }
  .tiny {
    padding: 0.1rem 0.35rem;
    font-size: 0.7em;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem;
    margin-top: 0.6rem;
  }
  /* Always reachable, also when the rules are longer than the dialog. */
  .save {
    position: sticky;
    bottom: -1.8rem;
    z-index: 2;
    margin: 1.2rem -1.8rem -1.8rem;
    padding: 0.9rem 1.8rem;
    border-top: 1px solid var(--border);
    background: var(--surface);
  }
  .save .ok {
    margin: 0;
  }
</style>
