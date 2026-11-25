<script lang="ts">
  // Share a folder of one of your own accounts with other people on the same server.
  import { listShares, setShare, shareFolder, SHARE_CAPABILITY, toCommandError, type Share, type ShareAccess } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { flattenMailboxes } from "./mailboxTree";

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(SHARE_CAPABILITY)));
  const shared = $derived(accounts.list.filter((a) => a.sharedFrom));
  // svelte-ignore state_referenced_locally
  let account = $state(own[0]?.key ?? "");
  let mailbox = $state("");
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
    // Pick the first shareable folder of the chosen account.
    if (!folders.some((f) => f.mailbox.id === mailbox)) mailbox = folders[0]?.mailbox.id ?? "";
  });

  let token = 0;
  $effect(() => {
    const [a, m] = [account, mailbox];
    shares = null;
    error = null;
    if (!a || !m) return;
    const t = ++token;
    listShares(a, m)
      .then((s) => t === token && (shares = s))
      .catch((e) => t === token && (error = toCommandError(e).message));
  });

  async function add(e: Event) {
    e.preventDefault();
    busy = true;
    error = null;
    try {
      shares = await shareFolder(account, mailbox, email, access);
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
      shares = await setShare(account, mailbox, s.principalId, to);
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }

  const ACCESS: [ShareAccess, string][] = [
    ["read", "Can read"],
    ["organize", "Can read and organise"],
  ];
</script>

{#if own.length === 0}
  <p class="empty">Your mail server doesn't support sharing folders.</p>
{:else}
  <p class="hint">Share a folder with people who have an account on the same mail server. It appears in their mail app as a separate section.</p>
  {#if own.length > 1}
    <div class="row">
      <label class="label" for="share-account">Account</label>
      <select id="share-account" bind:value={account}>
        {#each own as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
      </select>
    </div>
  {/if}
  <div class="row">
    <label class="label" for="share-folder">Folder</label>
    <select id="share-folder" bind:value={mailbox}>
      {#each folders as { mailbox: m, depth } (m.id)}
        <option value={m.id}>{"  ".repeat(depth)}{m.name}</option>
      {/each}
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
