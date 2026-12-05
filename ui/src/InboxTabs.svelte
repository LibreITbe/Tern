<script lang="ts">
  // Smart inbox split: All · People · Newsletters · Notifications, with the
  // unread conversations of each tab (counted in the local cache).
  import type { CategoryCounts, MailCategory } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    value,
    counts,
    onChange,
    onRead,
  }: {
    value: MailCategory | null;
    counts: CategoryCounts | null;
    onChange: (tab: MailCategory | null) => void;
    /** Newsletters tab: open them as a reading list (NewsletterView). */
    onRead?: () => void;
  } = $props();

  const tabs: [MailCategory | null, string][] = [
    [null, "All"],
    ["people", "People"],
    ["newsletters", "Newsletters"],
    ["notifications", "Notifications"],
  ];

  const unread = (tab: MailCategory | null) => (counts ? counts[tab ?? "all"].unread : 0);
</script>

<div class="tabs" role="group" aria-label={t("Inbox tabs")}>
  {#each tabs as [tab, label] (tab ?? "all")}
    <button
      aria-pressed={value === tab}
      onclick={() => onChange(tab)}
      title={unread(tab) ? t("{label}: {n} unread", { label: t(label), n: unread(tab) }) : t(label)}
    >
      <span class="label">{t(label)}</span>
      {#if unread(tab)}
        <span class="count" aria-hidden="true">{unread(tab) > 999 ? "999+" : unread(tab)}</span>
        <span class="sr-only">{t("{n} unread", { n: unread(tab) })}</span>
      {/if}
    </button>
  {/each}
  {#if value === "newsletters" && onRead}
    <button class="read" onclick={onRead} aria-label={t("Read as a list")} title={t("Read as a list") + " · " + t("Read the newsletters one after another")}>
      <Icon name="book" size={15} />
    </button>
  {/if}
</div>

<style>
  .tabs .read {
    flex: 0 0 auto;
    margin-left: auto;
    color: var(--accent);
  }
  /* Light text tabs with an accent underline (no filled bar): calm in every look,
     and one row even with longer translations — a tab that doesn't fit shrinks
     with an ellipsis, the row never wraps. */
  .tabs {
    container-type: inline-size;
    display: flex;
    gap: 0.1rem;
    margin: 0 0.75rem 0.4rem;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .tabs button {
    position: relative;
    flex: 0 1 auto;
    min-width: 0;
    display: inline-flex;
    align-items: center;
    gap: 0.35em;
    padding: 0.45rem 0.55rem 0.5rem;
    border: 0;
    border-radius: var(--radius-sm) var(--radius-sm) 0 0;
    background: transparent;
    color: var(--muted);
    font-size: 0.88em;
    font-weight: 550;
    white-space: nowrap;
    box-shadow: none;
  }
  /* "All" and the open tab keep their whole name; the others give way first. */
  .tabs button:first-child,
  .tabs button[aria-pressed="true"] {
    flex-shrink: 0;
  }
  /* A narrow list: only the open tab shows its count (the title still tells every tab's). */
  @container (max-width: 26rem) {
    .tabs button:not([aria-pressed="true"]) .count {
      display: none;
    }
    .tabs button {
      padding-inline: 0.45rem;
    }
  }
  .tabs button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .tabs button[aria-pressed="true"] {
    color: var(--fg);
    font-weight: 650;
  }
  .tabs button[aria-pressed="true"]::after {
    content: "";
    position: absolute;
    left: 0.4rem;
    right: 0.4rem;
    bottom: -1px;
    height: 2px;
    border-radius: 2px;
    background: var(--accent);
  }
  .label {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .count {
    flex-shrink: 0;
    font-size: 0.75em;
    font-weight: 600;
    min-width: 1.5em;
    padding: 0 0.4em;
    border-radius: 999px;
    background-color: color-mix(in srgb, var(--accent) 16%, transparent);
    color: inherit;
  }
  .sr-only {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
    white-space: nowrap;
  }
</style>
