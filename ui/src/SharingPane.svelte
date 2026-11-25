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
  import { flattenMailboxes } from "./mailboxTree";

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
    const t = ++token;
    listShares(a, k, m)
      .then((s) => t === token && (shares = s))
      .catch((e) => t === token && (error = toCommandError(e).message));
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
  <p class="empty">Your mail server doesn't support sharing folders.</p>
{:else}
  <p class="hint">Share a mail folder or a calendar with people who have an account on the same mail server. It appears in their app as a separate section.</p>
  {#if own.length > 1}
    <div class="row">
      <label class="label" for="share-account">Account</label>
      <select id="share-account" bind:value={account}>
        {#each own as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
      </select>
    </div>
  {/if}
  {#if canShareCalendars}
    <div class="row">
      <div class="label" id="share-kind">Share</div>
      <div class="segmented" role="radiogroup" aria-labelledby="share-kind">
        <button role="radio" aria-checked={kind === "mailbox"} onclick={() => (kind = "mailbox")}>A mail folder</button>
        <button role="radio" aria-checked={kind === "calendar"} onclick={() => (kind = "calendar")}>A calendar</button>
      </div>
    </div>
  {/if}
  <div class="row">
    <label class="label" for="share-folder">{kind === "calendar" ? "Calendar" : "Folder"}</label>
    <select id="share-folder" bind:value={mailbox}>
      {#if kind === "calendar"}
        {#each ownCalendars as c (c.id)}
          <option value={c.id}>{c.isDefault && c.name.startsWith("Stalwart") ? "Calendar" : c.name}</option>
        {/each}
      {:else}
        {#each folders as { mailbox: m, depth } (m.id)}
          <option value={m.id}>{"  ".repeat(depth)}{m.name}</option>
        {/each}
      {/if}
    </select>
  </div>

  <h4>Shared with</h4>
  {#if shares === null && !error}
    <p class="empty">Loading…</p>
  {:else if shares && shares.length === 0}
    <p class="empty">Nobody yet.</p>
  {:else if shares}
    <ul class="people">
      {#each shares as s (s.principalId)}
        <li>
          <span class="who">{s.name}</span>
          <select aria-label="Access for {s.name}" value={s.access} disabled={busy} onchange={(e) => change(s, e.currentTarget.value as ShareAccess)}>
            {#each ACCESS as [v, l] (v)}<option value={v}>{l}</option>{/each}
          </select>
          <button class="ghost small" disabled={busy} onclick={() => change(s, null)}>Stop sharing</button>
        </li>
      {/each}
    </ul>
  {/if}

  <form class="add" onsubmit={add}>
    <input type="email" placeholder="Their email address" aria-label="Email address to share with" bind:value={email} required />
    <select aria-label="Access" bind:value={access}>
      {#each ACCESS as [v, l] (v)}<option value={v}>{l}</option>{/each}
    </select>
    <button type="submit" disabled={busy || !email.trim() || !mailbox}>Share</button>
  </form>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
{/if}

{#if shared.length}
  <h4>Shared with you</h4>
  <ul class="people">
    {#each shared as a (a.key)}
      <li>
        <span class="who">{accountLabel(a)}</span>
        <span class="muted">via {accountLabel(accounts.list.find((x) => x.key === a.sharedFrom))}</span>
      </li>
    {/each}
  </ul>
  <p class="hint">These appear in the sidebar. They go away when their owner stops sharing.</p>
{/if}

<style>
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
