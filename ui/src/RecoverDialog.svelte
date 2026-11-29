<script lang="ts">
  // "Recover deleted items" (Trash header): what the server kept after deleting
  // for good (Stalwart Enterprise, x:ArchivedItem; only when the admin keeps
  // deleted items). Restoring asks the server to put an item back; it shows up
  // after the next sync.
  import { archivedItems, restoreArchived, toCommandError, translateMessage, type ArchivedItem } from "./api";
  import { modal } from "./dialog";
  import Icon, { type IconName } from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let { account, onClose }: { account: string; onClose: () => void } = $props();

  let items = $state<ArchivedItem[] | null>(null);
  let unavailable = $state(false);
  let error = $state<string | null>(null);
  let busy = $state<string | null>(null);
  /** Restore asked for (still in the archive). */
  let restored = $state<string[]>([]);
  /** Gone from the archive after a restore: back in the mailbox. */
  let back = $state<ArchivedItem[]>([]);
  let polling: ReturnType<typeof setTimeout> | undefined;
  let filter = $state("");

  $effect(() => {
    const a = account;
    archivedItems(a)
      .then((r) => {
        if (a !== account) return;
        if (r === "unavailable") unavailable = true;
        else items = r.items;
      })
      .catch((e) => (error = translateMessage(toCommandError(e).message)));
    return () => clearTimeout(polling);
  });

  /** The server restores in the background: look again until the asked-for
   * items have left the archive (every 3 s, for up to a minute). */
  function watch(tries = 20) {
    clearTimeout(polling);
    if (!restored.length || tries <= 0) return;
    polling = setTimeout(async () => {
      try {
        const r = await archivedItems(account);
        if (r !== "unavailable") {
          const still = new Set(r.items.map((i) => i.id));
          const done = (items ?? []).filter((i) => restored.includes(i.id) && !still.has(i.id));
          back = [...back, ...done];
          restored = restored.filter((id) => still.has(id));
          items = r.items.filter((i) => !back.some((b) => b.id === i.id));
        }
      } catch {
        // offline for a moment: try again
      }
      watch(tries - 1);
    }, 3000);
  }

  const shown = $derived(
    (items ?? []).filter((i) => {
      const q = filter.trim().toLowerCase();
      return !q || i.title.toLowerCase().includes(q) || (i.from ?? "").toLowerCase().includes(q);
    }),
  );

  async function restore(item: ArchivedItem) {
    busy = item.id;
    error = null;
    try {
      await restoreArchived(account, item.id);
      restored = [...restored, item.id];
      watch();
    } catch (e) {
      error = translateMessage(toCommandError(e).message);
    } finally {
      busy = null;
    }
  }

  const ICONS: Record<string, IconName> = {
    Email: "mail",
    FileNode: "cloud",
    CalendarEvent: "calendar",
    ContactCard: "contacts",
  };
  const KINDS: Record<string, string> = {
    Email: "Message",
    FileNode: "File",
    CalendarEvent: "Event",
    ContactCard: "Contact",
    SieveScript: "Filter script",
  };
  const day = (iso: string | null) =>
    iso ? dateFormat({ day: "numeric", month: "short", year: "numeric" }).format(new Date(iso)) : "";
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()} onkeydown={(e) => e.stopPropagation()}>
  <div class="box" role="dialog" aria-modal="true" aria-labelledby="recover-title" use:modal={{ onClose }}>
    <header>
      <h2 id="recover-title">{t("Recover deleted items")}</h2>
      <button class="ghost" aria-label={t("Close")} onclick={onClose}><Icon name="close" size={16} /></button>
    </header>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    {#if unavailable}
      <p class="hint">{t("Your mail server doesn't keep deleted items for you to recover. Stalwart can, in its Enterprise edition, when the administrator turns it on.")}</p>
    {:else if items === null && !error}
      <p class="hint">{t("Loading…")}</p>
    {:else if items}
      <p class="hint">{t("Items deleted for good that your mail server still keeps for a while.")}</p>
      {#if items.length > 8}
        <input class="filter" bind:value={filter} placeholder={t("Search by subject, name or sender")} aria-label={t("Search")} />
      {/if}
      {#if back.length}
        <ul class="back">
          {#each back as item (item.id)}
            <li>
              <Icon name="check" size={16} />
              <span class="what"><strong>{item.title || t("(no title)")}</strong></span>
              <span class="ok">{t("Restored")}</span>
            </li>
          {/each}
        </ul>
      {/if}
      {#if shown.length}
        <ul>
          {#each shown as item (item.id)}
            {@const done = restored.includes(item.id) || item.restoring}
            <li>
              <Icon name={ICONS[item.kind] ?? "trash"} size={16} />
              <span class="what">
                <strong>{item.title || t("(no title)")}</strong>
                <small>
                  {t(KINDS[item.kind] ?? "Item")}{#if item.from} · {item.from}{/if}{#if item.archivedAt} · {t("deleted {date}", { date: day(item.archivedAt) })}{/if}{#if item.archivedUntil} · {t("kept until {date}", { date: day(item.archivedUntil) })}{/if}
                </small>
              </span>
              {#if done}
                <span class="ok">{t("Restoring…")}</span>
              {:else}
                <button class="small secondary" disabled={!!busy} onclick={() => void restore(item)}>{t("Restore")}</button>
              {/if}
            </li>
          {/each}
        </ul>
      {:else if items.length || !back.length}
        <p class="hint">{items.length ? t("Nothing matches.") : t("Nothing to recover. If you expected something, ask your administrator whether deleted items are kept (Stalwart needs a restart after switching that on).")}</p>
      {/if}
      {#if restored.length || back.length}<p class="hint">{t("Restored items come back where they were, or in the Inbox, within a minute.")}</p>{/if}
    {/if}
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .box {
    display: grid;
    gap: 0.7rem;
    width: min(36rem, 94vw);
    max-height: min(40rem, 88vh);
    overflow: auto;
    padding: 1.2rem 1.3rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.9em;
  }
  .error {
    margin: 0;
    color: var(--danger);
  }
  .filter {
    width: 100%;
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
    gap: 0.6rem;
    padding: 0.45rem 0.5rem;
    border-radius: var(--radius-sm);
  }
  li:hover {
    background: var(--hover);
  }
  .what {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .what > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  small {
    color: var(--muted);
  }
  .ok {
    color: var(--muted);
    font-size: 0.85em;
  }
  .back li {
    color: var(--accent);
  }
  .back .what {
    color: var(--text);
  }
</style>
