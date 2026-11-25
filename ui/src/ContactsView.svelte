<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    CONTACTS_CAPABILITY,
    deleteContact,
    emptyContact,
    getContact,
    listAddressBooks,
    listContacts,
    onAppEvent,
    pickInlineImage,
    saveContact,
    toCommandError,
    type Address,
    type AddressBook,
    type Contact,
    type ContactEntry,
    type ContactLabel,
    type ContactRow,
  } from "./api";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import { forgetPeople, loadPhoto, photoFor } from "./people.svelte";

  let {
    active,
    onWrite,
  }: {
    active: boolean;
    /** Start a message to this address from this account. */
    onWrite: (account: string, to: Address) => void;
  } = $props();

  const LIMIT = 2000;
  const EMAIL_LABELS: [ContactLabel, string][] = [
    ["work", "Work"],
    ["home", "Home"],
    ["other", "Other"],
  ];
  const PHONE_LABELS: [ContactLabel, string][] = [
    ["mobile", "Mobile"],
    ["work", "Work"],
    ["home", "Home"],
    ["other", "Other"],
  ];

  /** Accounts whose server has contacts. */
  const contactAccounts = $derived(accounts.list.filter((a) => a.capabilities.includes(CONTACTS_CAPABILITY)));
  const several = $derived(contactAccounts.length > 1);

  let books = $state<Record<string, AddressBook[]>>({});
  let scope = $state<{ account: string | null; book: string | null }>({ account: null, book: null });
  let query = $state("");
  let rows = $state<ContactRow[]>([]);
  let loading = $state(false);
  let selected = $state<{ account: string; id: string } | null>(null);
  let contact = $state<Contact | null>(null);
  /** The contact being edited (a copy), with the account it goes to. */
  let editing = $state<{ account: string; draft: Contact } | null>(null);
  let confirmDelete = $state(false);
  let error = $state<string | null>(null);
  let saving = $state(false);
  let listToken = 0;

  async function loadBooks() {
    const entries = await Promise.all(
      contactAccounts.map(async (a) => [a.key, await listAddressBooks(a.key).catch(() => [])] as const),
    );
    books = Object.fromEntries(entries);
  }

  async function loadList() {
    const token = ++listToken;
    loading = true;
    try {
      const found = await listContacts(scope.account, scope.book, query, LIMIT);
      if (token === listToken) rows = found;
    } catch (e) {
      if (token === listToken) error = toCommandError(e).message;
    } finally {
      if (token === listToken) loading = false;
    }
  }

  async function select(account: string, id: string) {
    selected = { account, id };
    editing = null;
    confirmDelete = false;
    error = null;
    contact = await getContact(account, id).catch(() => null);
    if (contact?.photo || contact?.newPhoto) void loadPhoto(account, id);
  }

  function setScope(account: string | null, book: string | null) {
    scope = { account, book };
    void loadList();
  }

  // Refresh when contacts change (sync, or our own edits).
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.contacts) {
      forgetPeople();
      void loadBooks();
      void loadList();
      if (selected && !editing) {
        const { account, id } = selected;
        const email = contact?.emails[0]?.value.toLowerCase();
        getContact(account, id)
          .then(async (c) => {
            if (selected?.account !== account || selected.id !== id) return;
            if (!c && id.startsWith("local-") && email) {
              // Created on the server meanwhile: it has a new id now.
              const found = await listContacts(account, null, email, 5).catch(() => []);
              const same = found.find((r) => r.emails.some((e) => e.value.toLowerCase() === email));
              if (same) return select(account, same.id);
            }
            contact = c;
            if (c?.photo || c?.newPhoto) void loadPhoto(account, id);
          })
          .catch(() => {});
      }
    } else if (e.type === "accountsChanged") void loadBooks();
  });
  onDestroy(() => {
    unlisten.then((f) => f());
  });

  let started = false;
  $effect(() => {
    // Load the first time the view is shown.
    if (active && !started) {
      started = true;
      void loadBooks();
      void loadList();
    }
  });

  // --- editing ---------------------------------------------------------------------

  function startNew() {
    const account = scope.account ?? contactAccounts[0]?.key;
    if (!account) return;
    const draft = emptyContact();
    if (scope.book) draft.addressBookIds = [scope.book];
    draft.emails = [{ key: null, value: "", label: "other" }];
    editing = { account, draft };
    selected = null;
    contact = null;
    error = null;
  }

  function startEdit() {
    if (!contact || !selected) return;
    editing = { account: selected.account, draft: structuredClone($state.snapshot(contact)) as Contact };
    error = null;
  }

  function addEntry(list: ContactEntry[], label: ContactLabel) {
    list.push({ key: null, value: "", label });
  }

  async function choosePhoto() {
    if (!editing) return;
    try {
      const url = await pickInlineImage();
      if (url) editing.draft.newPhoto = url;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function save() {
    if (!editing) return;
    saving = true;
    error = null;
    try {
      const { account } = editing;
      const stored = await saveContact(account, $state.snapshot(editing.draft) as Contact);
      editing = null;
      forgetPeople();
      await loadList();
      await select(account, stored.id);
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      saving = false;
    }
  }

  async function remove() {
    if (!selected) return;
    try {
      await deleteContact(selected.account, selected.id);
      selected = null;
      contact = null;
      confirmDelete = false;
      forgetPeople();
      await loadList();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  const labelText = (labels: [ContactLabel, string][], l: ContactLabel) => t(labels.find(([v]) => v === l)?.[1] ?? "");
  const editPhoto = $derived(
    editing
      ? editing.draft.newPhoto === ""
        ? null
        : (editing.draft.newPhoto ?? (selected ? photoFor(selected.account, selected.id) : null))
      : null,
  );
  const shownPhoto = $derived(selected ? photoFor(selected.account, selected.id) : null);
  const editBooks = $derived(editing ? (books[editing.account] ?? []).filter((b) => b.mayWrite) : []);
  const primary = (c: Contact | ContactRow) => c.emails[0]?.value ?? "";
</script>

<div class="layout">
  <aside class="books">
    <h2>{t("Contacts")}</h2>
    <button class="new" onclick={startNew} disabled={!contactAccounts.length}><Icon name="plus" size={17} />{t("New contact")}</button>
    <nav aria-label={t("Address books")}>
      <button class="book" class:selected={!scope.account} onclick={() => setScope(null, null)}>
        <Icon name="contacts" size={17} /><span>{t("All contacts")}</span>
      </button>
      {#each contactAccounts as a (a.key)}
        {#if several}
          <div class="account-head" style:--acc={a.color}><span class="dot"></span>{accountLabel(a)}</div>
        {/if}
        {#each books[a.key] ?? [] as b (b.id)}
          <button
            class="book"
            class:selected={scope.account === a.key && scope.book === b.id}
            onclick={() => setScope(a.key, b.id)}
            title={b.name}
          >
            <Icon name="book" size={17} /><span>{b.isDefault && b.name.startsWith("Stalwart") ? t("Personal") : b.name}</span>
          </button>
        {/each}
      {/each}
    </nav>
    {#if !contactAccounts.length}
      <p class="hint">{t("None of your accounts' servers offer contacts.")}</p>
    {/if}
  </aside>

  <section class="list-pane" aria-label={t("Contact list")}>
    <form class="search" role="search" onsubmit={(e) => e.preventDefault()}>
      <Icon name="search" size={16} />
      <input type="search" bind:value={query} placeholder={t("Search contacts")} aria-label={t("Search contacts")} oninput={loadList} />
    </form>
    <div class="count">{loading ? t("Loading…") : tn("{n} contact", "{n} contacts", rows.length)}</div>
    <ul class="list">
      {#each rows as r (r.account + "/" + r.id)}
        {@const isSel = selected?.account === r.account && selected.id === r.id}
        <li>
          <button class="row" class:selected={isSel} class:tagged={several} style:--acc={accountOf(r.account)?.color} onclick={() => select(r.account, r.id)}>
            <Avatar address={{ name: r.displayName, email: primary(r) || r.displayName }} size={34} />
            <span class="text">
              <span class="name">{r.displayName}</span>
              {#if primary(r) && primary(r) !== r.displayName}<span class="sub">{primary(r)}</span>
              {:else if r.organization}<span class="sub">{r.organization}</span>{/if}
            </span>
            {#if r.id.startsWith("local-")}<span class="pending" title={t("Not on the server yet")}>●</span>{/if}
          </button>
        </li>
      {:else}
        {#if !loading}
          <li class="empty">
            <Icon name="contacts" size={40} />
            <span>{query ? t("No contacts match.") : t("No contacts yet.")}</span>
          </li>
        {/if}
      {/each}
    </ul>
  </section>

  <section class="detail">
    {#if editing}
      {@const d = editing.draft}
      <form
        class="editor"
        onsubmit={(e) => {
          e.preventDefault();
          void save();
        }}
      >
        <header class="edit-head">
          <Avatar address={{ name: `${d.given} ${d.surname}`.trim() || null, email: d.emails[0]?.value || "?" }} size={72} photo={editPhoto} />
          <div class="photo-actions">
            <button type="button" class="secondary small" onclick={choosePhoto}>{t("Choose photo…")}</button>
            {#if editPhoto}
              <button type="button" class="ghost small" onclick={() => (d.newPhoto = "")}>{t("Remove photo")}</button>
            {/if}
          </div>
        </header>
        {#if !d.id && several}
          <label class="row-field"><span>{t("Account")}</span>
            <select bind:value={editing.account} onchange={() => (d.addressBookIds = [])}>
              {#each contactAccounts as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
            </select>
          </label>
        {/if}
        {#if !d.id && editBooks.length > 1}
          <label class="row-field"><span>{t("Address book")}</span>
            <select value={d.addressBookIds[0] ?? ""} onchange={(e) => (d.addressBookIds = e.currentTarget.value ? [e.currentTarget.value] : [])}>
              <option value="">{t("Default")}</option>
              {#each editBooks as b (b.id)}<option value={b.id}>{b.name}</option>{/each}
            </select>
          </label>
        {/if}
        <div class="two">
          <label class="stack"><span>{t("First name")}</span><input bind:value={d.given} autocomplete="off" /></label>
          <label class="stack"><span>{t("Last name")}</span><input bind:value={d.surname} autocomplete="off" /></label>
        </div>
        <label class="stack"><span>{t("Organization")}</span><input bind:value={d.organization} autocomplete="off" /></label>

        <fieldset>
          <legend>{t("Email")}</legend>
          {#each d.emails as entry, i (i)}
            <div class="entry">
              <select bind:value={entry.label} aria-label={t("Kind of address")}>
                {#each EMAIL_LABELS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
              </select>
              <input type="email" bind:value={entry.value} placeholder="name@example.com" aria-label={t("Email address")} autocomplete="off" spellcheck="false" />
              <button type="button" class="ghost" aria-label={t("Remove address")} onclick={() => d.emails.splice(i, 1)}><Icon name="close" size={15} /></button>
            </div>
          {/each}
          <button type="button" class="ghost small add" onclick={() => addEntry(d.emails, "other")}><Icon name="plus" size={14} />{t("Add email")}</button>
        </fieldset>

        <fieldset>
          <legend>{t("Phone")}</legend>
          {#each d.phones as entry, i (i)}
            <div class="entry">
              <select bind:value={entry.label} aria-label={t("Kind of number")}>
                {#each PHONE_LABELS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
              </select>
              <input type="tel" bind:value={entry.value} placeholder="+31 6 1234 5678" aria-label={t("Phone number")} autocomplete="off" />
              <button type="button" class="ghost" aria-label={t("Remove number")} onclick={() => d.phones.splice(i, 1)}><Icon name="close" size={15} /></button>
            </div>
          {/each}
          <button type="button" class="ghost small add" onclick={() => addEntry(d.phones, "mobile")}><Icon name="plus" size={14} />{t("Add phone")}</button>
        </fieldset>

        <label class="stack"><span>{t("Note")}</span><textarea bind:value={d.note} rows="3"></textarea></label>

        {#if error}<p class="error" role="alert">{error}</p>{/if}
        <div class="actions">
          <button type="submit" disabled={saving}>{saving ? t("Saving…") : t("Save")}</button>
          <button type="button" class="secondary" onclick={() => ((editing = null), (error = null))}>{t("Cancel")}</button>
        </div>
      </form>
    {:else if contact && selected}
      {@const c = contact}
      {@const acc = selected.account}
      <article class="card">
        <header class="card-head">
          <Avatar address={{ name: c.displayName, email: primary(c) || c.displayName }} size={84} photo={shownPhoto} />
          <div class="who">
            <h1>{c.displayName}</h1>
            {#if c.organization}<div class="org">{c.organization}</div>{/if}
            {#if several}<div class="acc" style:--acc={accountOf(acc)?.color}><span class="dot"></span>{accountLabel(accountOf(acc))}</div>{/if}
            {#if selected.id.startsWith("local-")}<div class="sync-note">{t("Saved on this device; it reaches the server when you're online.")}</div>{/if}
          </div>
        </header>
        <div class="card-actions">
          {#if c.emails[0]}
            <button onclick={() => onWrite(acc, { name: c.displayName, email: c.emails[0].value })}><Icon name="compose" size={16} />{t("Write")}</button>
          {/if}
          <button class="secondary" onclick={startEdit}>{t("Edit")}</button>
          {#if confirmDelete}
            <button class="danger" onclick={remove}>{t("Delete {name}?", { name: c.displayName })}</button>
            <button class="secondary" onclick={() => (confirmDelete = false)}>{t("Cancel")}</button>
          {:else}
            <button class="ghost" aria-label={t("Delete contact")} title={t("Delete contact")} onclick={() => (confirmDelete = true)}><Icon name="trash" size={18} /></button>
          {/if}
        </div>
        {#if error}<p class="error" role="alert">{error}</p>{/if}

        {#if c.emails.length}
          <section class="facts">
            <h3>{t("Email")}</h3>
            {#each c.emails as e, i (i)}
              <div class="fact">
                <span class="label">{labelText(EMAIL_LABELS, e.label)}</span>
                <button class="link" onclick={() => onWrite(acc, { name: c.displayName, email: e.value })} title={t("Write to {address}", { address: e.value })}>{e.value}</button>
              </div>
            {/each}
          </section>
        {/if}
        {#if c.phones.length}
          <section class="facts">
            <h3>{t("Phone")}</h3>
            {#each c.phones as p, i (i)}
              <div class="fact">
                <span class="label">{labelText(PHONE_LABELS, p.label)}</span>
                <span class="value selectable">{p.value}</span>
              </div>
            {/each}
          </section>
        {/if}
        {#if c.note.trim()}
          <section class="facts">
            <h3>{t("Note")}</h3>
            <p class="note">{c.note}</p>
          </section>
        {/if}
      </article>
    {:else}
      <div class="placeholder">
        <Icon name="contacts" size={56} />
        <p>{t("Select a contact, or create one.")}</p>
      </div>
    {/if}
  </section>
</div>

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(12rem, 15rem) minmax(16rem, 22rem) 1fr;
    height: 100vh;
    background: var(--bg);
  }
  .books {
    display: flex;
    flex-direction: column;
    min-height: 0;
    background: var(--sidebar);
    padding-bottom: 0.6rem;
  }
  .books h2 {
    margin: 0;
    padding: 1.1rem 1.1rem 0.8rem;
    font-size: 1.1rem;
  }
  .new {
    margin: 0 0.75rem 0.8rem;
    padding: 0.65rem 1rem;
    border-radius: var(--radius);
    box-shadow: 0 4px 14px color-mix(in srgb, var(--accent) 30%, transparent);
  }
  nav {
    display: grid;
    gap: 1px;
    padding: 0 0.6rem;
    overflow-y: auto;
  }
  .book {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.65rem;
    padding: 0.45rem 0.7rem;
    background: transparent;
    color: var(--muted);
    font-weight: 500;
  }
  .book span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--fg);
  }
  .book:hover {
    background: var(--hover);
  }
  .book.selected {
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 600;
  }
  .account-head {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0.6rem 0.2rem 0.1rem;
    font-size: 0.75em;
    font-weight: 700;
    letter-spacing: 0.03em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .dot {
    width: 0.55rem;
    height: 0.55rem;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--acc);
  }
  .hint {
    margin: 0.5rem 1.1rem;
    color: var(--muted);
    font-size: 0.88em;
  }
  .list-pane {
    display: flex;
    flex-direction: column;
    min-height: 0;
    margin: 0.5rem 0;
    border: 1px solid var(--border);
    border-right: 0;
    border-radius: var(--radius) 0 0 var(--radius);
    background: var(--surface);
  }
  .search {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin: 0.75rem 0.75rem 0.3rem;
    padding: 0 0.75rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background: var(--surface-2);
    color: var(--faint);
  }
  .search:focus-within {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
    background: var(--surface);
  }
  .search input {
    flex: 1;
    border: 0;
    background: transparent;
    padding: 0.5rem 0.2rem;
  }
  .search input:focus {
    box-shadow: none;
  }
  .count {
    padding: 0.2rem 1.1rem 0.4rem;
    font-size: 0.8em;
    color: var(--faint);
  }
  .list {
    flex: 1;
    overflow-y: auto;
    list-style: none;
    margin: 0;
    padding: 0 0.5rem 0.6rem;
    display: grid;
    align-content: start;
    gap: 2px;
  }
  .row {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.7rem;
    width: 100%;
    padding: 0.45rem 0.7rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .row:hover {
    background: var(--hover);
  }
  .row:active {
    transform: none;
  }
  .row.tagged {
    box-shadow: inset 3px 0 0 var(--acc);
  }
  .row.selected {
    background: var(--selected);
  }
  .text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .text span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .name {
    font-weight: 600;
  }
  .sub {
    color: var(--muted);
    font-size: 0.86em;
  }
  .pending {
    color: #f59e0b;
    font-size: 0.7em;
  }
  .empty {
    display: grid;
    justify-items: center;
    gap: 0.5rem;
    padding: 3rem 1rem;
    color: var(--faint);
  }
  .detail {
    min-width: 0;
    min-height: 0;
    overflow-y: auto;
    margin: 0.5rem 0.5rem 0.5rem 0;
    border: 1px solid var(--border);
    border-radius: 0 var(--radius) var(--radius) 0;
    background: var(--surface-2);
  }
  :global([data-resolved-theme="dark"]) .detail {
    background: var(--bg);
  }
  .placeholder {
    display: grid;
    place-items: center;
    align-content: center;
    gap: 0.3rem;
    height: 100%;
    color: var(--faint);
  }
  .placeholder p {
    margin: 0;
    color: var(--muted);
  }
  .card,
  .editor {
    max-width: 40rem;
    margin: 1.5rem auto;
    padding: 1.6rem 1.8rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow);
    animation: fade-in 0.18s var(--ease);
  }
  .card-head {
    display: flex;
    align-items: center;
    gap: 1.2rem;
  }
  .who h1 {
    margin: 0;
    font-size: 1.5rem;
    letter-spacing: -0.01em;
    overflow-wrap: anywhere;
  }
  .org {
    color: var(--muted);
  }
  .acc {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin-top: 0.3rem;
    font-size: 0.85em;
    color: var(--muted);
  }
  .sync-note {
    margin-top: 0.3rem;
    font-size: 0.82em;
    color: #d97706;
  }
  .card-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin: 1.2rem 0 0.4rem;
  }
  .facts {
    margin-top: 1.2rem;
  }
  .facts h3 {
    margin: 0 0 0.4rem;
    font-size: 0.78em;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--faint);
  }
  .fact {
    display: grid;
    grid-template-columns: 5rem 1fr;
    align-items: baseline;
    gap: 0.8rem;
    padding: 0.3rem 0;
  }
  .label {
    color: var(--muted);
    font-size: 0.88em;
  }
  .value,
  .note {
    overflow-wrap: anywhere;
  }
  .selectable,
  .note {
    user-select: text;
  }
  .note {
    margin: 0;
    white-space: pre-wrap;
  }
  button.link {
    justify-self: start;
    padding: 0;
    background: none;
    color: var(--accent);
    font-weight: 500;
    overflow-wrap: anywhere;
    text-align: left;
  }
  button.link:hover {
    background: none;
    text-decoration: underline;
  }
  .editor {
    display: grid;
    gap: 0.9rem;
  }
  .edit-head {
    display: flex;
    align-items: center;
    gap: 1rem;
  }
  .photo-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .two {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 0.8rem;
  }
  .stack {
    display: grid;
    gap: 0.3rem;
  }
  .stack span,
  .row-field span,
  legend {
    color: var(--muted);
    font-size: 0.88em;
    font-weight: 500;
  }
  .row-field {
    display: grid;
    grid-template-columns: 7rem 1fr;
    align-items: center;
    gap: 0.6rem;
  }
  .row-field select {
    justify-self: start;
  }
  fieldset {
    display: grid;
    gap: 0.45rem;
    margin: 0;
    padding: 0;
    border: 0;
  }
  legend {
    margin-bottom: 0.3rem;
  }
  .entry {
    display: grid;
    grid-template-columns: 7rem 1fr auto;
    gap: 0.5rem;
    align-items: center;
  }
  .add {
    justify-self: start;
  }
  textarea {
    resize: vertical;
    font: inherit;
  }
  .actions {
    display: flex;
    gap: 0.5rem;
  }
  button.small {
    padding: 0.3rem 0.7rem;
    font-size: 0.88em;
  }
</style>
