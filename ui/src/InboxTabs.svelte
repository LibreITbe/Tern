<script lang="ts">
  // Smart inbox split: All · People · Newsletters · Notifications, with the
  // unread conversations of each tab (counted in the local cache).
  import type { CategoryCounts, MailCategory } from "./api";
  import { t } from "./i18n.svelte";

  let {
    value,
    counts,
    onChange,
  }: {
    value: MailCategory | null;
    counts: CategoryCounts | null;
    onChange: (tab: MailCategory | null) => void;
  } = $props();

  const tabs: [MailCategory | null, string][] = [
    [null, "All"],
    ["people", "People"],
    ["newsletters", "Newsletters"],
    ["notifications", "Notifications"],
  ];

  const unread = (tab: MailCategory | null) => (counts ? counts[tab ?? "all"].unread : 0);
</script>

<div class="tabs segmented" role="group" aria-label={t("Inbox tabs")}>
  {#each tabs as [tab, label] (tab ?? "all")}
    <button
      aria-pressed={value === tab}
      onclick={() => onChange(tab)}
      title={unread(tab) ? t("{label}: {n} unread", { label: t(label), n: unread(tab) }) : t(label)}
    >
      {t(label)}
      {#if unread(tab)}
        <span class="count" aria-hidden="true">{unread(tab) > 999 ? "999+" : unread(tab)}</span>
        <span class="sr-only">{t("{n} unread", { n: unread(tab) })}</span>
      {/if}
    </button>
  {/each}
</div>

<style>
  .tabs {
    margin: 0 0.75rem 0.5rem;
    display: flex;
    flex-wrap: wrap;
  }
  .tabs button {
    flex: 1 1 auto;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 0.35em;
    white-space: nowrap;
  }
  .count {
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
