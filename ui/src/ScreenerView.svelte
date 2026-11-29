<script lang="ts">
  // The Screener: first-time senders, one row per sender (newest first), each
  // with "Let in" (allow-list, mail to the Inbox) and "Block" (block-list,
  // mail to Junk on Stalwart, its own block list; else Trash). Decisions are saved on the server (online only).
  import { onAppEvent, screenedSenders, screenSender, toCommandError, type Row, type ScreenedSender } from "./api";
  import { accounts, noteScreener } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { shortDate } from "./format";
  import { t, tn } from "./i18n.svelte";

  let {
    account,
    mailboxId,
    selected,
    onOpen,
  }: {
    account: string;
    mailboxId: string;
    /** The open conversation, to highlight its row. */
    selected: { account: string; threadId: string } | null;
    onOpen: (row: Row) => void;
  } = $props();

  let senders = $state<ScreenedSender[] | null>(null);
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let done = $state<string | null>(null);
  const online = $derived(accounts.statuses[account]?.state === "online");

  async function load() {
    try {
      senders = await screenedSenders(account, mailboxId);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  $effect(() => {
    void account;
    void mailboxId;
    senders = null;
    void load();
  });

  $effect(() => {
    const off = onAppEvent((e) => {
      if (e.type === "synced" && e.account === account && (e.emails || e.mailboxes)) void load();
    });
    return () => void off.then((f) => f());
  });

  async function decide(s: ScreenedSender, allow: boolean) {
    busy = s.address;
    error = null;
    done = null;
    try {
      const state = await screenSender(account, s.address, allow);
      noteScreener(account, state.filters);
      done = allow ? t("{sender} can now reach your Inbox.", { sender: s.address }) : t("{sender} is blocked.", { sender: s.address });
      await load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = null;
    }
  }
</script>

<div class="screener">
  <p class="intro">
    {t("First-time senders wait here. Let them in to get their mail in your Inbox, or block them.")}
  </p>
  {#if !online}<p class="status" role="status">{t("Connect to let senders in or block them.")}</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  {#if done}<p class="status" role="status">{done}</p>{/if}
  {#if senders === null}
    <p class="hint">{t("Loading…")}</p>
  {:else if senders.length === 0}
    <p class="hint">{t("Nobody is waiting.")}</p>
  {:else}
    <ul aria-label={t("Screener")}>
      {#each senders as s (s.address)}
        {@const open = selected?.account === account && selected.threadId === s.latest.threadId}
        <li class:open>
          <button class="who" onclick={() => onOpen({ ...s.latest, account })} aria-current={open ? "true" : undefined}>
            <Avatar address={s.latest.from[0] ?? { name: s.name, email: s.address }} size={36} />
            <span class="text">
              <span class="top">
                <strong>{s.name ?? s.address}</strong>
                {#if s.count > 1}<span class="count">{tn("{n} message", "{n} messages", s.count)}</span>{/if}
                <span class="date">{shortDate(s.latest.receivedAt)}</span>
              </span>
              {#if s.name}<span class="address">{s.address}</span>{/if}
              <span class="subject">{s.latest.subject || t("(no subject)")}</span>
            </span>
          </button>
          <div class="buttons">
            <button class="small" disabled={!online || !!busy || !s.address} onclick={() => decide(s, true)}>{t("Let in")}</button>
            <button class="small secondary" disabled={!online || !!busy || !s.address} onclick={() => decide(s, false)}>{t("Block")}</button>
          </div>
        </li>
      {/each}
    </ul>
  {/if}
</div>

<style>
  .screener {
    padding: 0.4rem 0;
  }
  .intro,
  .hint,
  .status,
  .error {
    margin: 0.4rem 1rem 0.6rem;
  }
  .intro,
  .hint {
    color: var(--muted);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
  }
  li {
    border-bottom: 1px solid var(--border);
    padding: 0.55rem 1rem 0.65rem;
  }
  li.open {
    background-color: var(--surface-2);
  }
  .who {
    display: flex;
    gap: 0.7rem;
    width: 100%;
    padding: 0;
    border: 0;
    background-color: transparent;
    color: inherit;
    text-align: left;
    font: inherit;
    cursor: pointer;
  }
  .text {
    display: grid;
    min-width: 0;
    flex: 1;
  }
  .top {
    display: flex;
    gap: 0.5rem;
    align-items: baseline;
    min-width: 0;
  }
  .top strong,
  .subject,
  .address {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .top strong {
    flex: 1;
    min-width: 0;
  }
  .count,
  .date,
  .address {
    color: var(--muted);
    font-size: 0.85em;
  }
  .buttons {
    display: flex;
    gap: 0.4rem;
    margin: 0.45rem 0 0 calc(36px + 0.7rem);
  }
  button.small {
    padding: 0.25rem 0.7rem;
    font-size: 0.88em;
  }
</style>
