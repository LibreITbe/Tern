<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    CONTACTS_CAPABILITY,
    contactGroupMembers,
    deleteContact,
    exportContacts,
    importContactsOpen,
    importContactsRun,
    listContactGroups,
    emptyContact,
    getContact,
    listAddressBooks,
    listContacts,
    onAppEvent,
    contactDuplicates,
    type DuplicateGroup,
    pickInlineImage,
    saveContact,
    toCommandError,
    type Address,
    type AddressBook,
    type Contact,
    type ContactEntry,
    type ContactLabel,
    type ContactRow,
    type ImportAction,
    type ImportPreview,
    type ImportSummary,
  } from "./api";
  import { modal } from "./dialog";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import DuplicatesView from "./DuplicatesView.svelte";
  import Icon from "./Icon.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import { forgetPeople, loadPhoto, photoFor } from "./people.svelte";
  import { backLayer, compact } from "./compact.svelte";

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
  let scope = $state<{ account: string | null; book: string | null; group?: string | null }>({ account: null, book: null });
  /** Contact groups of every account. */
  let groups = $state<ContactRow[]>([]);
  /** The open group's members, and how many member uids aren't known here. */
  let groupInfo = $state<{ account: string; id: string; members: Contact[]; unknown: number } | null>(null);
  let creatingGroup = $state<{ account: string; name: string } | null>(null);
  let renaming = $state<string | null>(null);
  let memberQuery = $state("");
  let memberHits = $state<ContactRow[]>([]);
  let notice = $state<string | null>(null);
  /** The vCard import dialog. */
  let importing = $state<{
    step: "account" | "review" | "done";
    account: string;
    preview: ImportPreview | null;
    book: string;
    all: ImportAction;
    actions: Record<number, ImportAction>;
    busy: boolean;
    error: string | null;
    summary: ImportSummary | null;
  } | null>(null);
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

  async function loadGroups() {
    const uid = openGroup?.uid;
    groups = await listContactGroups(null).catch(() => []);
    // A new group got its server id: follow it (same uid).
    if (scope.group && uid && !groups.some((g) => g.account === scope.account && g.id === scope.group)) {
      const moved = groups.find((g) => g.account === scope.account && g.uid === uid);
      if (moved) {
        scope = { ...scope, group: moved.id };
        void loadList();
      }
    }
  }

  async function loadGroupInfo() {
    const g = scope.group && scope.account ? { account: scope.account, id: scope.group } : null;
    if (!g) {
      groupInfo = null;
      return;
    }
    const info = await contactGroupMembers(g.account, g.id).catch(() => null);
    if (scope.group === g.id) groupInfo = info ? { ...g, ...info } : null;
  }

  async function loadList() {
    const token = ++listToken;
    loading = true;
    try {
      if (scope.group && scope.account) {
        await loadGroupInfo();
        const q = query.trim().toLowerCase();
        const found: ContactRow[] = (groupInfo?.members ?? [])
          .filter((c) => !q || c.displayName.toLowerCase().includes(q) || c.emails.some((e) => e.value.toLowerCase().includes(q)))
          .map((c) => ({ ...c, account: scope.account! }));
        if (token === listToken) rows = found;
        return;
      }
      const found = await listContacts(scope.account, scope.book, query, LIMIT);
      if (token === listToken) rows = found;
    } catch (e) {
      if (token === listToken) error = toCommandError(e).message;
    } finally {
      if (token === listToken) loading = false;
    }
  }

  const noYear = (b: string | undefined) => !!b?.startsWith("--");

  /** Show one contact (a birthday clicked in the calendar). */
  export function openContact(account: string, id: string) {
    query = "";
    setScope(null, null);
    void select(account, id);
  }

  async function select(account: string, id: string) {
    showDupes = false;
    selected = { account, id };
    editing = null;
    confirmDelete = false;
    error = null;
    contact = await getContact(account, id).catch(() => null);
    if (contact?.photo || contact?.newPhoto) void loadPhoto(account, id);
  }

  // Probable duplicates (cache); shown in the detail area when chosen.
  let dupes = $state<DuplicateGroup[]>([]);
  let showDupes = $state(false);

  // Phone layout: address books in a drawer; a card (or the editor) covers the list.
  let drawer = $state(false);
  const detailOpen = $derived(!!selected || !!editing || showDupes);
  function closeDetail() {
    if (editing) {
      editing = null;
      error = null;
    } else {
      selected = null;
      showDupes = false;
    }
  }
  backLayer(() => (editing ? "edit" : detailOpen ? "card" : null), closeDetail);
  backLayer(() => drawer && "drawer", () => (drawer = false));
  const loadDupes = () =>
    void contactDuplicates(null)
      .then((d) => (dupes = d))
      .catch(() => {});
  loadDupes();

  function setScope(account: string | null, book: string | null, group: string | null = null) {
    showDupes = false;
    scope = { account, book, group };
    if (group) {
      selected = null;
      contact = null;
      editing = null;
      creatingGroup = null;
      renaming = null;
      confirmDelete = false;
      memberQuery = "";
      memberHits = [];
      error = null;
    }
    void loadList();
  }

  // Refresh when contacts change (sync, or our own edits).
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.contacts) {
      forgetPeople();
      loadDupes();
      void loadBooks();
      void loadGroups();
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
      void loadGroups();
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

  // --- groups ----------------------------------------------------------------------

  const openGroup = $derived(scope.group ? groups.find((g) => g.account === scope.account && g.id === scope.group) : undefined);
  const groupsOf = (account: string) => groups.filter((g) => g.account === account);
  const memberOf = (account: string, uid: string | undefined) =>
    uid ? groupsOf(account).filter((g) => g.members?.includes(uid)) : [];

  function startNewGroup() {
    const account = scope.account ?? contactAccounts[0]?.key;
    if (!account) return;
    creatingGroup = { account, name: "" };
    selected = null;
    contact = null;
    editing = null;
    error = null;
    scope = { ...scope, group: null };
  }

  async function createGroup() {
    if (!creatingGroup) return;
    const { account, name } = creatingGroup;
    error = null;
    try {
      const g = emptyContact();
      g.isGroup = true;
      g.displayName = name;
      g.members = [];
      if (scope.book && scope.account === account) g.addressBookIds = [scope.book];
      const stored = await saveContact(account, g);
      creatingGroup = null;
      await loadGroups();
      setScope(account, null, stored.id);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  /** Change a group (locally first, synced like any contact edit). */
  async function changeGroup(account: string, id: string, change: (g: Contact) => void) {
    error = null;
    try {
      const g = await getContact(account, id);
      if (!g) return;
      g.members ??= [];
      change(g);
      await saveContact(account, g);
      await loadGroups();
      if (scope.group) await loadList();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  const addMember = (account: string, groupId: string, uid: string) =>
    changeGroup(account, groupId, (g) => {
      if (!g.members!.includes(uid)) g.members!.push(uid);
    });
  const removeMember = (account: string, groupId: string, uid: string) =>
    changeGroup(account, groupId, (g) => {
      g.members = g.members!.filter((m) => m !== uid);
    });

  async function findMembers() {
    const g = openGroup;
    const q = memberQuery.trim();
    if (!g || !q) {
      memberHits = [];
      return;
    }
    const found = await listContacts(g.account, null, q, 20).catch(() => []);
    if (memberQuery.trim() === q) memberHits = found.filter((c) => c.uid && !g.members?.includes(c.uid)).slice(0, 8);
  }

  async function renameGroup() {
    const g = openGroup;
    if (!g || renaming === null) return;
    const name = renaming.trim();
    if (!name) return;
    await changeGroup(g.account, g.id, (x) => (x.displayName = name));
    renaming = null;
  }

  async function removeGroup() {
    const g = openGroup;
    if (!g) return;
    try {
      await deleteContact(g.account, g.id);
      confirmDelete = false;
      await loadGroups();
      setScope(null, null);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  // --- import / export ---------------------------------------------------------------

  async function exportNow() {
    notice = null;
    try {
      const path = await exportContacts(scope.account, scope.group ?? null);
      if (path) notice = t("Saved to {path}", { path });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  function startImport() {
    notice = null;
    const account = scope.account ?? contactAccounts[0]?.key;
    if (!account) return;
    importing = {
      step: "account",
      account,
      preview: null,
      book: "",
      all: "skip",
      actions: {},
      busy: false,
      error: null,
      summary: null,
    };
    // One account: straight to the file.
    if (!several || scope.account) void pickImportFile();
  }

  async function pickImportFile() {
    if (!importing) return;
    importing.busy = true;
    importing.error = null;
    try {
      const preview = await importContactsOpen(importing.account);
      if (!importing) return;
      if (!preview) {
        // Cancelled: with one account there's nothing left to choose.
        if (!several || scope.account) importing = null;
        else importing.busy = false;
        return;
      }
      const writable = (books[importing.account] ?? []).filter((b) => b.mayWrite);
      importing.preview = preview;
      importing.book = (scope.account === importing.account && scope.book) || (writable.find((b) => b.isDefault) ?? writable[0])?.id || "";
      importing.actions = {};
      importing.step = "review";
    } catch (e) {
      if (importing) importing.error = toCommandError(e).message;
    } finally {
      if (importing) importing.busy = false;
    }
  }

  async function runImport() {
    const imp = importing;
    if (!imp?.preview) return;
    imp.busy = true;
    imp.error = null;
    try {
      const choices = imp.preview.cards.map((c) => ({
        index: c.index,
        action: (c.duplicate ? (imp.actions[c.index] ?? imp.all) : "import") as ImportAction,
      }));
      imp.summary = await importContactsRun(imp.account, imp.book, choices);
      imp.step = "done";
      forgetPeople();
    } catch (e) {
      imp.error = toCommandError(e).message;
    } finally {
      imp.busy = false;
    }
  }

  const importDuplicates = $derived(importing?.preview?.cards.filter((c) => c.duplicate) ?? []);
  const importBooks = $derived(importing ? (books[importing.account] ?? []).filter((b) => b.mayWrite) : []);
  const ACTIONS: [ImportAction, string][] = [
    ["skip", "Skip"],
    ["merge", "Update the existing contact"],
    ["import", "Import anyway"],
  ];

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

<div class="layout" class:drawer-open={compact.on && drawer} class:detail-open={detailOpen}>
  {#if compact.on && drawer}
    <button class="drawer-backdrop" aria-label={t("Close the list of address books")} onclick={() => (drawer = false)}></button>
  {/if}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_noninteractive_element_interactions -->
  <aside class="books" onclick={(e) => (e.target as Element).closest("button") && (drawer = false)}>
    <h2>{t("Contacts")}</h2>
    <button class="new" onclick={startNew} disabled={!contactAccounts.length}><Icon name="plus" size={17} />{t("New contact")}</button>
    <nav aria-label={t("Address books")}>
      <button class="book" class:selected={!scope.account && !scope.group} onclick={() => setScope(null, null)}>
        <Icon name="contacts" size={17} /><span>{t("All contacts")}</span>
      </button>
      {#if dupes.length}
        <button class="book" class:selected={showDupes} onclick={() => ((showDupes = true), (selected = null), (editing = null))}>
          <Icon name="copy" size={17} /><span>{t("Duplicates")}</span>
          <span class="badge">{dupes.length}</span>
        </button>
      {/if}
      {#each contactAccounts as a (a.key)}
        {#if several}
          <div class="account-head" style:--acc={a.color}><span class="dot"></span>{accountLabel(a)}</div>
        {/if}
        {#each books[a.key] ?? [] as b (b.id)}
          <button
            class="book"
            class:selected={scope.account === a.key && scope.book === b.id && !scope.group}
            onclick={() => setScope(a.key, b.id)}
            title={b.name}
          >
            <Icon name="book" size={17} /><span>{b.isDefault && b.name.startsWith("Stalwart") ? t("Personal") : b.name}</span>
          </button>
        {/each}
      {/each}
      {#if contactAccounts.length}
        <div class="section-head">
          <span>{t("Groups")}</span>
          <button class="ghost icon-only" aria-label={t("New group")} title={t("New group")} onclick={startNewGroup}><Icon name="plus" size={15} /></button>
        </div>
        {#each groups as g (g.account + "/" + g.id)}
          <button
            class="book"
            class:selected={scope.account === g.account && scope.group === g.id}
            onclick={() => setScope(g.account, null, g.id)}
            title={several ? `${g.displayName} · ${accountLabel(accountOf(g.account))}` : g.displayName}
          >
            <Icon name="contacts" size={17} /><span>{g.displayName}</span>
            <span class="badge">{g.members?.length ?? 0}</span>
          </button>
        {:else}
          <p class="hint small">{t("No groups yet.")}</p>
        {/each}
      {/if}
    </nav>
    {#if !contactAccounts.length}
      <p class="hint">{t("None of your accounts' servers offer contacts.")}</p>
    {:else}
      <div class="transfer">
        <button class="ghost small" onclick={startImport}><Icon name="upload" size={15} />{t("Import contacts…")}</button>
        <button class="ghost small" onclick={exportNow} title={scope.group ? t("Export this group as a vCard file") : t("Export these contacts as a vCard file")}>
          <Icon name="download" size={15} />{scope.group ? t("Export group…") : t("Export contacts…")}
        </button>
        {#if notice}<p class="hint small notice" role="status">{notice}</p>{/if}
      </div>
    {/if}
  </aside>

  <section class="list-pane" aria-label={t("Contact list")}>
    {#if compact.on}
      <div class="phone-head">
        <button class="ghost drawer-button" aria-label={t("Address books")} title={t("Address books")} onclick={() => (drawer = true)}>
          <Icon name="menu" size={20} />
        </button>
        <h1>{t("Contacts")}</h1>
      </div>
    {/if}
    <form class="search" role="search" onsubmit={(e) => e.preventDefault()}>
      <Icon name="search" size={16} />
      <input type="search" spellcheck="false" bind:value={query} placeholder={t("Search contacts")} aria-label={t("Search contacts")} oninput={loadList} />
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
    {#if compact.on && detailOpen}
      <div class="phone-back">
        <button class="ghost" onclick={closeDetail}><Icon name="left" size={16} /><span>{t("Back to the list")}</span></button>
      </div>
    {/if}
    {#if showDupes && !editing}
      <DuplicatesView groups={dupes} {several} onChanged={() => { loadDupes(); void loadList(); void loadGroups(); }} />
    {:else if editing}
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
        <div class="two">
          <label class="stack"><span>{t("Job title")}</span><input bind:value={d.title} autocomplete="off" /></label>
          <label class="stack"><span>{t("Organization")}</span><input bind:value={d.organization} autocomplete="off" /></label>
        </div>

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

        <div class="birthday">
          <label class="stack"
            ><span>{t("Birthday")}</span>
            <input
              type="date"
              value={noYear(d.birthday) ? `2000${d.birthday!.slice(1)}` : (d.birthday ?? "")}
              onchange={(e) => {
                const v = e.currentTarget.value;
                d.birthday = !v ? "" : noYear(d.birthday) ? `--${v.slice(5)}` : v;
              }}
            /></label
          >
          {#if d.birthday}
            <label class="check"
              ><input
                type="checkbox"
                checked={noYear(d.birthday)}
                onchange={(e) => (d.birthday = e.currentTarget.checked ? `--${d.birthday!.slice(-5)}` : `2000-${d.birthday!.slice(-5)}`)}
              />{t("Year unknown")}</label
            >
            <button type="button" class="ghost small" onclick={() => (d.birthday = "")}>{t("Remove")}</button>
          {/if}
        </div>

        <label class="stack"><span>{t("Note")}</span><textarea bind:value={d.note} rows="3"></textarea></label>

        {#if error}<p class="error" role="alert">{error}</p>{/if}
        <div class="actions">
          <button type="submit" disabled={saving}>{saving ? t("Saving…") : t("Save")}</button>
          <button type="button" class="secondary" onclick={() => ((editing = null), (error = null))}>{t("Cancel")}</button>
        </div>
      </form>
    {:else if creatingGroup}
      <form
        class="editor"
        onsubmit={(e) => {
          e.preventDefault();
          void createGroup();
        }}
      >
        <h1 class="form-title">{t("New group")}</h1>
        {#if several}
          <label class="row-field"><span>{t("Account")}</span>
            <select bind:value={creatingGroup.account}>
              {#each contactAccounts as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
            </select>
          </label>
        {/if}
        <!-- svelte-ignore a11y_autofocus -->
        <label class="stack"><span>{t("Group name")}</span><input bind:value={creatingGroup.name} autocomplete="off" autofocus /></label>
        {#if error}<p class="error" role="alert">{error}</p>{/if}
        <div class="actions">
          <button type="submit" disabled={!creatingGroup.name.trim()}>{t("Create group")}</button>
          <button type="button" class="secondary" onclick={() => ((creatingGroup = null), (error = null))}>{t("Cancel")}</button>
        </div>
      </form>
    {:else if openGroup && !selected}
      {@const g = openGroup}
      <article class="card">
        <header class="card-head">
          <span class="group-avatar" aria-hidden="true"><Icon name="contacts" size={38} /></span>
          <div class="who">
            {#if renaming !== null}
              <form
                class="rename"
                onsubmit={(e) => {
                  e.preventDefault();
                  void renameGroup();
                }}
              >
                <!-- svelte-ignore a11y_autofocus -->
                <input bind:value={renaming} aria-label={t("Group name")} autofocus />
                <button type="submit" class="small" disabled={!renaming.trim()}>{t("Save")}</button>
                <button type="button" class="secondary small" onclick={() => (renaming = null)}>{t("Cancel")}</button>
              </form>
            {:else}
              <h1>{g.displayName}</h1>
            {/if}
            <div class="org">{tn("{n} member", "{n} members", g.members?.length ?? 0)}</div>
            {#if several}<div class="acc" style:--acc={accountOf(g.account)?.color}><span class="dot"></span>{accountLabel(accountOf(g.account))}</div>{/if}
            {#if g.id.startsWith("local-")}<div class="sync-note">{t("Saved on this device; it reaches the server when you're online.")}</div>{/if}
          </div>
        </header>
        <div class="card-actions">
          <button class="secondary" onclick={() => (renaming = g.displayName)}>{t("Rename")}</button>
          <button class="secondary" onclick={exportNow}><Icon name="download" size={16} />{t("Export group…")}</button>
          {#if confirmDelete}
            <button class="danger" onclick={removeGroup}>{t("Delete the group {name}?", { name: g.displayName })}</button>
            <button class="secondary" onclick={() => (confirmDelete = false)}>{t("Cancel")}</button>
          {:else}
            <button class="ghost" aria-label={t("Delete group")} title={t("Delete group (its contacts stay)")} onclick={() => (confirmDelete = true)}><Icon name="trash" size={18} /></button>
          {/if}
        </div>
        {#if error}<p class="error" role="alert">{error}</p>{/if}

        <section class="facts">
          <h3>{t("Add members")}</h3>
          <div class="member-search">
            <input
              type="search"
              spellcheck="false"
              bind:value={memberQuery}
              oninput={findMembers}
              placeholder={t("Search contacts")}
              aria-label={t("Search contacts to add")}
              autocomplete="off"
            />
            {#if memberHits.length}
              <ul class="hits">
                {#each memberHits as h (h.id)}
                  <li>
                    <button
                      class="row"
                      onclick={async () => {
                        await addMember(g.account, g.id, h.uid!);
                        memberHits = memberHits.filter((x) => x.id !== h.id);
                      }}
                    >
                      <Avatar address={{ name: h.displayName, email: primary(h) || h.displayName }} size={26} />
                      <span class="text"><span class="name">{h.displayName}</span>{#if primary(h)}<span class="sub">{primary(h)}</span>{/if}</span>
                      <Icon name="plus" size={15} />
                    </button>
                  </li>
                {/each}
              </ul>
            {:else if memberQuery.trim()}
              <p class="hint small">{t("No contacts match.")}</p>
            {/if}
          </div>
        </section>

        <section class="facts">
          <h3>{t("Members")}</h3>
          {#each groupInfo?.members ?? [] as m (m.id)}
            <div class="member">
              <button class="link" onclick={() => select(g.account, m.id)}>{m.displayName}</button>
              <span class="sub">{primary(m)}</span>
              <button class="ghost" aria-label={t("Remove {name} from the group", { name: m.displayName })} title={t("Remove from the group")} onclick={() => removeMember(g.account, g.id, m.uid!)}><Icon name="close" size={15} /></button>
            </div>
          {:else}
            <p class="hint small">{t("No members yet: search for contacts above, or use “Add to group” on a contact.")}</p>
          {/each}
          {#if groupInfo?.unknown}
            <p class="hint small">{tn("{n} more member isn't in this account's contacts.", "{n} more members aren't in this account's contacts.", groupInfo.unknown)}</p>
          {/if}
        </section>
      </article>
    {:else if contact && selected}
      {@const c = contact}
      {@const acc = selected.account}
      <article class="card">
        <header class="card-head">
          <Avatar address={{ name: c.displayName, email: primary(c) || c.displayName }} size={84} photo={shownPhoto} />
          <div class="who">
            <h1>{c.displayName}</h1>
            {#if c.title || c.organization}<div class="org">{[c.title, c.organization].filter(Boolean).join(" · ")}</div>{/if}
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
        {#if c.birthday}
          {@const noYear = c.birthday.startsWith("--")}
          {@const [y, m, day] = (noYear ? `2000${c.birthday.slice(1)}` : c.birthday).split("-").map(Number)}
          <section class="facts">
            <h3>{t("Birthday")}</h3>
            <p class="value">{dateFormat(noYear ? { day: "numeric", month: "long" } : { day: "numeric", month: "long", year: "numeric" }).format(new Date(y, m - 1, day))}</p>
          </section>
        {/if}
        {#if c.note.trim()}
          <section class="facts">
            <h3>{t("Note")}</h3>
            <p class="note">{c.note}</p>
          </section>
        {/if}
        {#if c.uid && (groupsOf(acc).length || memberOf(acc, c.uid).length)}
          {@const uid = c.uid}
          {@const inGroups = memberOf(acc, uid)}
          {@const others = groupsOf(acc).filter((g) => !g.members?.includes(uid))}
          <section class="facts">
            <h3>{t("Groups")}</h3>
            <div class="chips">
              {#each inGroups as g (g.id)}
                <span class="chip">
                  <button class="link" onclick={() => setScope(acc, null, g.id)}>{g.displayName}</button>
                  <button class="ghost chip-x" aria-label={t("Remove from {group}", { group: g.displayName })} onclick={() => removeMember(acc, g.id, uid)}><Icon name="close" size={13} /></button>
                </span>
              {/each}
              {#if others.length}
                <select
                  class="add-group"
                  aria-label={t("Add to group")}
                  value=""
                  onchange={(e) => {
                    const id = e.currentTarget.value;
                    e.currentTarget.value = "";
                    if (id) void addMember(acc, id, uid);
                  }}
                >
                  <option value="">{t("Add to group…")}</option>
                  {#each others as g (g.id)}<option value={g.id}>{g.displayName}</option>{/each}
                </select>
              {/if}
            </div>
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

{#if importing}
  {@const imp = importing}
  <div class="backdrop">
    <div class="dialog" role="dialog" aria-modal="true" aria-labelledby="import-title" use:modal={{ onClose: () => !imp.busy && (importing = null) }}>
      <h2 id="import-title">{t("Import contacts")}</h2>
      {#if imp.step === "account"}
        <label class="row-field"><span>{t("Account")}</span>
          <select bind:value={imp.account} disabled={imp.busy}>
            {#each contactAccounts as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
          </select>
        </label>
        <p class="hint">{t("Choose a vCard file (.vcf). It may hold many contacts.")}</p>
        {#if imp.error}<p class="error" role="alert">{imp.error}</p>{/if}
        <div class="actions">
          <button onclick={pickImportFile} disabled={imp.busy}>{imp.busy ? t("Reading…") : t("Choose file…")}</button>
          <button class="secondary" onclick={() => (importing = null)} disabled={imp.busy}>{t("Cancel")}</button>
        </div>
      {:else if imp.step === "review" && imp.preview}
        {@const p = imp.preview}
        <p>{tn("{n} contact found in {file}.", "{n} contacts found in {file}.", p.cards.length, { file: p.fileName })}</p>
        {#if importBooks.length > 1}
          <label class="row-field"><span>{t("Address book")}</span>
            <select bind:value={imp.book}>
              {#each importBooks as b (b.id)}<option value={b.id}>{b.name}</option>{/each}
            </select>
          </label>
        {/if}
        {#if importDuplicates.length}
          <p>{tn("{n} of them is already in your contacts (same email address).", "{n} of them are already in your contacts (same email address).", importDuplicates.length)}</p>
          <label class="row-field"><span>{t("For all of them")}</span>
            <select bind:value={imp.all} onchange={() => (imp.actions = {})}>
              {#each ACTIONS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
            </select>
          </label>
          <ul class="dups">
            {#each importDuplicates as d (d.index)}
              <li>
                <span class="text">
                  <span class="name">{d.name}</span>
                  <span class="sub">{d.emails[0] ?? ""} · {t("matches {name}", { name: d.duplicate?.name ?? "" })}</span>
                </span>
                <select
                  aria-label={t("What to do with {name}", { name: d.name })}
                  value={imp.actions[d.index] ?? imp.all}
                  onchange={(e) => (imp.actions[d.index] = e.currentTarget.value as ImportAction)}
                >
                  {#each ACTIONS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
                </select>
              </li>
            {/each}
          </ul>
        {/if}
        {#if imp.error}<p class="error" role="alert">{imp.error}</p>{/if}
        <div class="actions">
          <button onclick={runImport} disabled={imp.busy || !imp.book}>{imp.busy ? t("Importing…") : t("Import")}</button>
          <button class="secondary" onclick={() => (importing = null)} disabled={imp.busy}>{t("Cancel")}</button>
        </div>
      {:else if imp.step === "done" && imp.summary}
        {@const r = imp.summary}
        <ul class="summary" role="status">
          <li>{tn("{n} contact added", "{n} contacts added", r.created)}</li>
          {#if r.merged}<li>{tn("{n} contact updated", "{n} contacts updated", r.merged)}</li>{/if}
          {#if r.skipped}<li>{tn("{n} skipped", "{n} skipped", r.skipped)}</li>{/if}
        </ul>
        {#if r.failed.length}
          <p class="error">{tn("{n} contact couldn't be imported:", "{n} contacts couldn't be imported:", r.failed.length)}</p>
          <ul class="failed">
            {#each r.failed as f, i (i)}<li>{f}</li>{/each}
          </ul>
        {/if}
        <div class="actions">
          <button onclick={() => (importing = null)}>{t("Close")}</button>
        </div>
      {/if}
    </div>
  </div>
{/if}

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(12rem, 15rem) minmax(16rem, 22rem) 1fr;
    height: var(--app-h, 100vh);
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
    border: 1px solid var(--pane-border);
    border-right: 0;
    border-radius: var(--radius) 0 0 var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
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
    border: 1px solid var(--pane-border);
    border-radius: 0 var(--radius) var(--radius) 0;
    background: var(--well);
    box-shadow: var(--pane-shadow);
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
  .birthday {
    display: flex;
    align-items: flex-end;
    gap: 0.8rem;
    flex-wrap: wrap;
  }
  .birthday .check {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    padding-bottom: 0.45rem;
  }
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
  .section-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin: 0.9rem 0.2rem 0.1rem 0.7rem;
    font-size: 0.75em;
    font-weight: 700;
    letter-spacing: 0.03em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .icon-only {
    padding: 0.2rem;
  }
  .badge {
    margin-left: auto;
    font-size: 0.8em;
    color: var(--faint) !important;
    overflow: visible !important;
  }
  .hint.small {
    margin: 0.2rem 0.7rem;
    font-size: 0.82em;
  }
  .transfer {
    display: grid;
    gap: 2px;
    margin-top: auto;
    padding: 0.6rem 0.6rem 0;
  }
  .transfer button {
    justify-content: flex-start;
    gap: 0.5rem;
    color: var(--muted);
  }
  .notice {
    overflow-wrap: anywhere;
  }
  .form-title {
    margin: 0;
    font-size: 1.3rem;
  }
  .group-avatar {
    display: grid;
    place-content: center;
    width: 84px;
    height: 84px;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--accent-soft);
    color: var(--accent);
  }
  .rename {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
    align-items: center;
  }
  .member-search {
    position: relative;
    display: grid;
    gap: 0.3rem;
  }
  .hits {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 1px;
  }
  .member {
    display: grid;
    grid-template-columns: auto 1fr auto;
    align-items: center;
    gap: 0.7rem;
    padding: 0.15rem 0;
  }
  .member .sub {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
    padding: 0.15rem 0.3rem 0.15rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: 999px;
  }
  .chip-x {
    padding: 0.15rem;
  }
  .add-group {
    width: auto;
  }
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    background: color-mix(in srgb, #000 35%, transparent);
  }
  .dialog {
    display: grid;
    gap: 0.8rem;
    width: min(34rem, calc(100vw - 2rem));
    max-height: calc(100vh - 4rem);
    overflow-y: auto;
    padding: 1.4rem 1.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  .dialog h2 {
    margin: 0;
    font-size: 1.15rem;
  }
  .dialog p {
    margin: 0;
  }
  .dups,
  .summary,
  .failed {
    margin: 0;
    padding: 0;
    list-style: none;
    display: grid;
    gap: 0.4rem;
  }
  .dups li {
    display: grid;
    grid-template-columns: 1fr auto;
    align-items: center;
    gap: 0.6rem;
  }
  .failed li {
    font-size: 0.88em;
    color: var(--muted);
    overflow-wrap: anywhere;
  }
  /* Phone layout: list or card, one at a time (the drawer is in app.css). */
  :global(:root[data-compact]) .layout > .list-pane,
  :global(:root[data-compact]) .layout > .detail {
    grid-area: 1 / 1;
    min-height: 0;
  }
  :global(:root[data-compact]) .layout.detail-open > .list-pane,
  :global(:root[data-compact]) .layout:not(.detail-open) > .detail {
    display: none;
  }
</style>
