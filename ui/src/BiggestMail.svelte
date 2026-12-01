<script lang="ts">
  // Clean up › Biggest messages: what takes the most room on the server, biggest
  // first (asked from the server: Email/query sorted by size), with how much a
  // selection frees. Removing moves to Trash; messages already in Trash go for
  // good (asked first). Storage is only freed once they leave Trash.
  import { largestMail, removeLarge, toCommandError, type BigRow, type LargeList } from "./api";
  import { accountOf, accounts, mailboxOf } from "./accounts.svelte";
  import { fileSize, shortDate, usage } from "./format";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import { mailboxName } from "./mailboxTree";

  let {
    onToast,
    onOpen,
  }: {
    onToast: (message: string, isError?: boolean) => void;
    onOpen: (row: BigRow) => void;
  } = $props();

  let data = $state<LargeList | null>(null);
  let error = $state<string | null>(null);
  let picked = $state<Record<string, boolean>>({});
  let confirming = $state(false);
  let busy = $state(false);
  const several = $derived(accounts.list.filter((a) => !a.sharedFrom).length > 1);

  async function load() {
    error = null;
    picked = {};
    try {
      data = await largestMail();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  void load();

  const rowKey = (r: BigRow) => r.account + "|" + r.id;
  /** The folder it's shown in: not Trash when it's elsewhere too. */
  const folderOf = (r: BigRow) => {
    const boxes = r.mailboxIds.map((id) => mailboxOf(r.account, id)).filter((m) => !!m);
    return boxes.find((m) => m.role !== "trash") ?? boxes[0];
  };
  const inTrash = (r: BigRow) => folderOf(r)?.role === "trash";

  const chosen = $derived((data?.mail ?? []).filter((r) => picked[rowKey(r)]));
  const chosenSize = $derived(chosen.reduce((n, r) => n + r.size, 0));
  const forever = $derived(chosen.filter(inTrash).length);

  async function remove() {
    confirming = false;
    busy = true;
    const groups = new Map<string, BigRow[]>();
    for (const r of chosen) groups.set(r.account, [...(groups.get(r.account) ?? []), r]);
    try {
      for (const [account, rows] of groups) {
        await removeLarge(
          account,
          rows.flatMap((r) => {
            const box = folderOf(r);
            return box ? [{ id: r.id, mailboxId: box.id }] : [];
          }),
        );
      }
      const n = chosen.length;
      if (data) data = { ...data, mail: data.mail.filter((r) => !picked[rowKey(r)]) };
      picked = {};
      onToast(
        forever === n
          ? tn("{n} message deleted for good.", "{n} messages deleted for good.", n)
          : tn("{n} message moved to Trash. Empty Trash to free the space.", "{n} messages moved to Trash. Empty Trash to free the space.", n),
        false,
      );
    } catch (e) {
      onToast(toCommandError(e).message);
    } finally {
      busy = false;
    }
  }

  function toggleAll(on: boolean) {
    picked = on ? Object.fromEntries((data?.mail ?? []).map((r) => [rowKey(r), true])) : {};
  }
</script>

<div class="biggest">
  <div class="summary">
    {#each accounts.list.filter((a) => !a.sharedFrom && accounts.quotas[a.key]) as a (a.key)}
      {@const q = accounts.quotas[a.key]!}
      <span class="usage" style:--acc={a.color}>
        {#if several}<span class="dot"></span>{/if}
        {q.limit ? usage(q.used, q.limit) : t("{usage} used", { usage: fileSize(q.used) })}
        {#if q.limit}<span class="meter"><i style:width="{Math.min((q.used / q.limit) * 100, 100)}%" class:full={q.used / q.limit > 0.9}></i></span>{/if}
      </span>
    {/each}
    <span class="spacer"></span>
    <button class="ghost" aria-label={t("Look again")} title={t("Look again")} onclick={() => ((data = null), void load())}><Icon name="refresh" /></button>
  </div>

  {#if error}
    <p class="placeholder" role="alert">{error}</p>
  {:else if !data}
    <p class="placeholder">{t("Looking for your biggest messages…")}</p>
  {:else if !data.mail.length}
    <p class="placeholder">{t("No mail found.")}</p>
  {:else}
    {#if data.offline.length}
      <p class="hint">{t("Some accounts are offline and weren't counted.")}</p>
    {/if}
    <div class="select-bar">
      <label class="all">
        <input type="checkbox" checked={chosen.length === data.mail.length} onchange={(e) => toggleAll((e.currentTarget as HTMLInputElement).checked)} />
        {t("Select all")}
      </label>
      {#if chosen.length}
        <span class="freed">{tn("{n} message selected · {size}", "{n} messages selected · {size}", chosen.length, { size: fileSize(chosenSize) })}</span>
        <span class="spacer"></span>
        {#if confirming}
          <span class="ask">{tn("Delete {n} message for good? This can't be undone.", "Delete {n} messages for good? This can't be undone.", forever)}</span>
          <button class="small danger" onclick={() => void remove()}>{t("Delete for good")}</button>
          <button class="small secondary" onclick={() => (confirming = false)}>{t("Cancel")}</button>
        {:else}
          <button class="small" disabled={busy} onclick={() => (forever ? (confirming = true) : void remove())}>
            <Icon name="trash" size={14} />{forever ? t("Delete") : t("Move to Trash")}
          </button>
        {/if}
      {/if}
    </div>
    <ul>
      {#each data.mail as r (rowKey(r))}
        {@const box = folderOf(r)}
        <li class:on={picked[rowKey(r)]} style:--acc={accountOf(r.account)?.color}>
          <input type="checkbox" aria-label={t("Select {subject}", { subject: r.subject || t("(no subject)") })} bind:checked={picked[rowKey(r)]} />
          <button class="open" onclick={() => onOpen(r)}>
            <span class="subject">{r.subject || t("(no subject)")}</span>
            <span class="meta">
              {#if several}<span class="dot" title={accountOf(r.account)?.username}></span>{/if}
              {r.fromName ?? r.fromEmail} · {shortDate(r.receivedAt)}
              {#if box}<span class="folder" class:trash={box.role === "trash"}>{mailboxName(box)}</span>{/if}
            </span>
            {#if r.attachments.length}
              <span class="files">
                <Icon name="paperclip" size={12} />
                {r.attachments
                  .slice(0, 3)
                  .map((a) => `${a.name ?? a.mimeType} (${fileSize(a.size)})`)
                  .join(", ")}{r.attachments.length > 3 ? ` +${r.attachments.length - 3}` : ""}
              </span>
            {/if}
          </button>
          <span class="size">{fileSize(r.size)}</span>
        </li>
      {/each}
    </ul>
    <p class="hint foot">{t("Messages moved to Trash still count until Trash is emptied.")}</p>
  {/if}
</div>

<style>
  .biggest {
    display: grid;
    gap: 0.4rem;
  }
  .summary,
  .select-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem 1rem;
    padding: 0 0.6rem;
  }
  .select-bar {
    position: sticky;
    top: 0;
    z-index: 1;
    min-height: 2.4rem;
    background: var(--surface);
    border-bottom: 1px solid var(--border);
  }
  .usage {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    color: var(--muted);
  }
  .meter {
    width: 7rem;
    height: 0.35rem;
    border-radius: 999px;
    background: var(--hover);
    overflow: hidden;
  }
  .meter i {
    display: block;
    height: 100%;
    background: var(--accent);
  }
  .meter i.full {
    background: var(--danger);
  }
  .spacer {
    flex: 1;
  }
  .all {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
  .freed {
    font-weight: 600;
  }
  .ask,
  .hint {
    color: var(--muted);
    font-size: 0.9em;
  }
  .hint {
    margin: 0 0.6rem;
  }
  .foot {
    margin-top: 0.6rem;
  }
  .placeholder {
    margin: 2rem 1rem;
    color: var(--muted);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 2px;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    padding: 0.35rem 0.6rem;
    border-radius: var(--radius-sm);
  }
  li:hover,
  li.on {
    background: var(--hover);
  }
  .open {
    display: grid;
    flex: 1;
    min-width: 0;
    justify-content: start;
    justify-items: start;
    gap: 0.05rem;
    padding: 0.15rem 0;
    border: none;
    background: none;
    color: inherit;
    text-align: left;
    cursor: pointer;
  }
  .open > * {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .subject {
    font-weight: 600;
  }
  .meta,
  .files {
    color: var(--muted);
    font-size: 0.85em;
  }
  .files {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  .folder {
    margin-left: 0.4rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--hover);
  }
  .folder.trash {
    background: color-mix(in srgb, var(--danger) 14%, transparent);
  }
  .dot {
    display: inline-block;
    width: 0.5rem;
    height: 0.5rem;
    margin-right: 0.3rem;
    border-radius: 50%;
    background: var(--acc);
  }
  .size {
    min-width: 5rem;
    text-align: right;
    font-size: 1.05em;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
</style>
