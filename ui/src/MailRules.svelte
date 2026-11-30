<script lang="ts">
  // Out-of-office reply and mail filters of one account (stored on the server).
  import {
    addSender as addListedSender,
    getFilters,
    removeSender,
    saveFilters,
    senderLists,
    translateMessage,
    type SenderListKind,
    type SenderLists,
    toCommandError,
    type FilterAction,
    type FilterRule,
    type FilterState,
    type Filters,
  } from "./api";
  import { accountLabel, accounts, isAway, noteScreener } from "./accounts.svelte";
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

  // Stalwart's own block / trust lists (changed at once, not with Save).
  const stalwartLists = $derived(
    !!accounts.list.find((a) => a.key === account)?.capabilities.includes("urn:stalwart:jmap"),
  );
  let lists = $state<SenderLists | null>(null);
  let listEntry = $state("");
  let listBusy = $state(false);
  let listError = $state<string | null>(null);

  async function changeList(op: () => Promise<SenderLists>) {
    listBusy = true;
    listError = null;
    try {
      lists = await op();
    } catch (e) {
      listError = translateMessage(toCommandError(e).message);
    } finally {
      listBusy = false;
    }
  }

  function addToList(list: SenderListKind) {
    if (!validSender(listEntry)) return;
    const entry = listEntry;
    void changeList(() => addListedSender(account, list, entry)).then(() => {
      if (!listError) listEntry = "";
    });
  }

  async function load() {
    if (!account) return;
    loading = true;
    error = null;
    saved = false;
    lists = null;
    listError = null;
    try {
      // Loading may move old script blocks to Stalwart's list: lists after it.
      const got = await getFilters(account);
      if (stalwartLists) lists = await senderLists(account).catch(() => null);
      stored = got;
      accounts.away[account] = isAway(got.filters.vacation);
      noteScreener(account, got.filters);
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
      noteScreener(account, got.filters);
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

  // --- screener ------------------------------------------------------------------

  let newSender = $state("");
  /** An address, or a domain (`example.com` / `@example.com`). */
  const validSender = (s: string) => {
    const v = s.trim().toLowerCase().replace(/^@/, "");
    return /^[^\s@"]+@[^\s@"]+\.[^\s@"]+$/.test(v) || /^[\p{L}\p{N}-]+(\.[\p{L}\p{N}-]+)+$/u.test(v);
  };

  function addSender(allow: boolean) {
    if (!draft || !validSender(newSender)) return;
    const v = newSender.trim().toLowerCase().replace(/^@/, "");
    const s = draft.screener;
    s.allowed = s.allowed.filter((x) => x.toLowerCase() !== v);
    s.blocked = s.blocked.filter((x) => x.toLowerCase() !== v);
    (allow ? s.allowed : s.blocked).push(v);
    newSender = "";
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
    {#if stalwartLists}
      <section class="screener" aria-labelledby="senders-title">
        <h3 id="senders-title">{t("Blocked and trusted senders")}</h3>
        <p class="hint">
          {t("Kept by your mail server, so they also apply in other apps. Changes are saved at once.")}
        </p>
        {#if listError}<p class="error" role="alert">{listError}</p>{/if}
        <div class="senders">
          <div>
            <h4>{t("Blocked (mail goes to Junk)")}</h4>
            {#each lists?.blocked ?? [] as s (s.id)}
              <div class="sender">
                <span>{s.address}</span>
                <button class="ghost" disabled={listBusy} aria-label={t("Remove {sender}", { sender: s.address })} title={t("Remove")} onclick={() => void changeList(() => removeSender(account, "blocked", s.id))}><Icon name="close" size={14} /></button>
              </div>
            {:else}
              <p class="empty">{lists ? t("Nobody yet.") : t("Loading…")}</p>
            {/each}
          </div>
          <div>
            <h4>{t("Trusted (never Junk)")}</h4>
            {#each lists?.safe ?? [] as s (s.id)}
              <div class="sender">
                <span>{s.address}</span>
                <button class="ghost" disabled={listBusy} aria-label={t("Remove {sender}", { sender: s.address })} title={t("Remove")} onclick={() => void changeList(() => removeSender(account, "safe", s.id))}><Icon name="close" size={14} /></button>
              </div>
            {:else}
              <p class="empty">{lists ? t("Nobody yet.") : t("Loading…")}</p>
            {/each}
          </div>
        </div>
        <div class="add-sender">
          <input
            bind:value={listEntry}
            placeholder={t("Address or domain, e.g. example.com")}
            aria-label={t("Address or domain")}
          />
          <button class="secondary small" disabled={listBusy || !validSender(listEntry)} onclick={() => addToList("blocked")}>{t("Block")}</button>
          <button class="secondary small" disabled={listBusy || !validSender(listEntry)} onclick={() => addToList("safe")}>{t("Trust")}</button>
        </div>
      </section>
    {/if}
    <section class="screener" aria-labelledby="screener-title">
      <h3 id="screener-title">{t("Screener")}</h3>
      <label class="switch">
        <input type="checkbox" bind:checked={draft.screener.enabled} />
        <span>{t("Screen first-time senders")}</span>
      </label>
      <p class="hint">
        {t("Mail from people you haven't written to and who aren't in your contacts waits in a Screener folder until you let them in or block them. Your rules below run first; spam still goes to Junk.")}
      </p>
      <div class="senders">
        <div>
          <h4>{t("Let in")}</h4>
          {#each draft.screener.allowed as a, i (a)}
            <div class="sender">
              <span>{a}</span>
              <button class="ghost" aria-label={t("Remove {sender}", { sender: a })} title={t("Remove")} onclick={() => draft!.screener.allowed.splice(i, 1)}><Icon name="close" size={14} /></button>
            </div>
          {:else}
            <p class="empty">{t("Nobody yet.")}</p>
          {/each}
        </div>
        {#if !stalwartLists || draft.screener.blocked.length}
        <div>
          <h4>{t("Blocked (mail goes to Trash)")}</h4>
          {#each draft.screener.blocked as a, i (a)}
            <div class="sender">
              <span>{a}</span>
              <button class="ghost" aria-label={t("Remove {sender}", { sender: a })} title={t("Remove")} onclick={() => draft!.screener.blocked.splice(i, 1)}><Icon name="close" size={14} /></button>
            </div>
          {:else}
            <p class="empty">{t("Nobody yet.")}</p>
          {/each}
        </div>
        {/if}
      </div>
      <div class="add-sender">
        <input
          bind:value={newSender}
          placeholder={t("Address or domain, e.g. example.com")}
          aria-label={t("Address or domain")}
          onkeydown={(e) => e.key === "Enter" && addSender(true)}
        />
        <button class="secondary small" disabled={!validSender(newSender)} onclick={() => addSender(true)}>{t("Let in")}</button>
        {#if !stalwartLists}
          <button class="secondary small" disabled={!validSender(newSender)} onclick={() => addSender(false)}>{t("Block")}</button>
        {/if}
      </div>
    </section>
    <h3>{t("Rules")}</h3>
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
  /* Settings draws checkboxes as switches; a fixed 1rem box squeezed the rule's
     switch into a bare knob. Only the small "keep" box stays a plain size. */
  .switch input,
  .rule header input[type="checkbox"] {
    flex: none;
  }
  .keep input {
    accent-color: var(--accent);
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
    /* Wide enough for the longest action in Dutch ("Naar map verplaatsen"). */
    grid-template-columns: 13.5rem 8rem minmax(0, 1fr) auto;
    gap: 0.4rem;
    align-items: center;
  }
  .line:has(> .keep) {
    grid-template-columns: 13.5rem minmax(0, 1fr) auto auto;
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
  h3 {
    margin: 0 0 0.6rem;
    font-size: 1em;
  }
  h4 {
    margin: 0 0 0.35rem;
    color: var(--muted);
    font-size: 0.88em;
    font-weight: 500;
  }
  .screener {
    margin-bottom: 1.2rem;
    padding-bottom: 1rem;
    border-bottom: 1px solid var(--border);
  }
  .senders {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 1rem;
  }
  .senders .empty {
    margin: 0;
    font-size: 0.9em;
  }
  .sender {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
  }
  .sender span {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .sender button {
    padding: 0.1rem 0.3rem;
  }
  .add-sender {
    display: flex;
    gap: 0.4rem;
    margin-top: 0.7rem;
  }
  .add-sender input {
    flex: 1;
    min-width: 0;
  }
</style>
