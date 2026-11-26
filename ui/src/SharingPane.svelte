<script lang="ts">
  // Share a folder of one of your own accounts with other people on the same server.
  import {
    CALENDARS_CAPABILITY,
    listCalendars,
    listShares,
    setShare,
    shareFolder,
    SHARE_CAPABILITY,
    toCommandError,
    type CalendarInfo,
    type Share,
    type ShareAccess,
    type ShareKind,
  } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { t } from "./i18n.svelte";

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(SHARE_CAPABILITY)));
  const shared = $derived(accounts.list.filter((a) => a.sharedFrom));
  // svelte-ignore state_referenced_locally
  let account = $state(own[0]?.key ?? "");
  let mailbox = $state("");
  let kind = $state<ShareKind>("mailbox");
  let calendars = $state<CalendarInfo[]>([]);
  void listCalendars()
    .then((c) => (calendars = c))
    .catch(() => {});
  const ownCalendars = $derived(calendars.filter((c) => c.account === account));
  const canShareCalendars = $derived(!!accounts.list.find((a) => a.key === account)?.capabilities.includes(CALENDARS_CAPABILITY));
  let shares = $state<Share[] | null>(null);
  let email = $state("");
  let access = $state<ShareAccess>("read");
  let busy = $state(false);
  let error = $state<string | null>(null);

  // Folders you can share (not Drafts: it holds unsent work).
  const folders = $derived(
    flattenMailboxes(accounts.mailboxes[account] ?? []).filter(({ mailbox: m }) => m.role !== "drafts"),
  );

  $effect(() => {
    // Pick the first shareable folder (or calendar) of the chosen account.
    if (kind === "mailbox" && !folders.some((f) => f.mailbox.id === mailbox)) mailbox = folders[0]?.mailbox.id ?? "";
    if (kind === "calendar" && !ownCalendars.some((c) => c.id === mailbox)) mailbox = ownCalendars[0]?.id ?? "";
  });

  let token = 0;
  $effect(() => {
    const [a, m, k] = [account, mailbox, kind];
    shares = null;
    error = null;
    if (!a || !m) return;
    const req = ++token;
    listShares(a, k, m)
      .then((s) => req === token && (shares = s))
      .catch((e) => req === token && (error = toCommandError(e).message));
  });

  async function add(e: Event) {
    e.preventDefault();
    busy = true;
    error = null;
    try {
      shares = await shareFolder(account, kind, mailbox, email, access);
      email = "";
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }

  async function change(s: Share, to: ShareAccess | null) {
    busy = true;
    error = null;
    try {
      shares = await setShare(account, kind, mailbox, s.principalId, to);
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }

  // Labels are translated where rendered.
  const ACCESS = $derived<[ShareAccess, string][]>(
    kind === "calendar"
      ? [
          ["read", "Can see events"],
          ["organize", "Can add and change events"],
        ]
      : [
          ["read", "Can read"],
          ["organize", "Can read and organise"],
        ],
  );
</script>

{#if own.length === 0}
  <p class="empty">{t("Your mail server doesn't support sharing folders.")}</p>
{:else}
  <p class="hint">
    {t("Share a mail folder or a calendar with people who have an account on the same mail server. It appears in their app as a separate section.")}
  </p>
  {#if own.length > 1}
    <div class="row">
      <label class="label" for="share-account">{t("Account")}</label>
      <select id="share-account" bind:value={account}>
        {#each own as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
      </select>
    </div>
  {/if}
  {#if canShareCalendars}
    <div class="row">
      <div class="label" id="share-kind">{t("Share")}</div>
      <div class="segmented" role="radiogroup" aria-labelledby="share-kind">
        <button role="radio" aria-checked={kind === "mailbox"} onclick={() => (kind = "mailbox")}>{t("A mail folder")}</button>
        <button role="radio" aria-checked={kind === "calendar"} onclick={() => (kind = "calendar")}>{t("A calendar")}</button>
      </div>
    </div>
  {/if}
  <div class="row">
    <label class="label" for="share-folder">{kind === "calendar" ? t("Calendar") : t("Folder")}</label>
    <select id="share-folder" bind:value={mailbox}>
      {#if kind === "calendar"}
        {#each ownCalendars as c (c.id)}
          <option value={c.id}>{c.isDefault && c.name.startsWith("Stalwart") ? t("Calendar") : c.name}</option>
        {/each}
      {:else}
        {#each folders as { mailbox: m, depth } (m.id)}
          <option value={m.id}>{"  ".repeat(depth)}{mailboxName(m)}</option>
        {/each}
      {/if}
    </select>
  </div>

  <h4>{t("Shared with")}</h4>
  {#if shares === null && !error}
    <p class="empty">{t("Loading…")}</p>
  {:else if shares && shares.length === 0}
    <p class="empty">{t("Nobody yet.")}</p>
  {:else if shares}
    <ul class="people">
      {#each shares as s (s.principalId)}
        <li>
          <span class="who">{s.name}</span>
          <select aria-label={t("Access for {name}", { name: s.name })} value={s.access} disabled={busy} onchange={(e) => change(s, e.currentTarget.value as ShareAccess)}>
            {#each ACCESS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
          </select>
          <button class="ghost small" disabled={busy} onclick={() => change(s, null)}>{t("Stop sharing")}</button>
        </li>
      {/each}
    </ul>
  {/if}

  <form class="add" onsubmit={add}>
    <input type="email" placeholder={t("Their email address")} aria-label={t("Email address to share with")} bind:value={email} required />
    <select aria-label={t("Access")} bind:value={access}>
      {#each ACCESS as [v, l] (v)}<option value={v}>{t(l)}</option>{/each}
    </select>
    <button type="submit" disabled={busy || !email.trim() || !mailbox}>{t("Share")}</button>
  </form>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
{/if}

{#if shared.length}
  <h4>{t("Shared with you")}</h4>
  <ul class="people">
    {#each shared as a (a.key)}
      <li>
        <span class="who">{accountLabel(a)}</span>
        <span class="muted">{t("via {account}", { account: accountLabel(accounts.list.find((x) => x.key === a.sharedFrom)) })}</span>
      </li>
    {/each}
  </ul>
  <p class="hint">{t("These appear in the sidebar. They go away when their owner stops sharing.")}</p>
{/if}

<style>
  /* Same row layout as the other Settings tabs (name left, control right). */
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .row .segmented,
  .row select {
    justify-self: start;
    max-width: 100%;
  }
  .label {
    color: var(--fg);
    font-weight: 550;
  }
  .hint,
  .empty {
    margin: 0 0 0.8rem;
    color: var(--muted);
  }
  h4 {
    margin: 2rem 0 0.6rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  .add {
    margin-top: 0.4rem;
  }
  .people {
    display: grid;
    gap: 0.3rem;
    margin: 0 0 0.8rem;
    padding: 0;
    list-style: none;
  }
  .people li {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .who {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .add {
    display: flex;
    gap: 0.4rem;
  }
  .add input {
    flex: 1;
    min-width: 0;
  }
</style>
