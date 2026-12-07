<script lang="ts">
  // Today's "Back today": snoozed mail that comes back later today and mail
  // scheduled to go out today, so neither surprises you. Asked from the servers
  // (`coming_back`, online; nothing shows offline).
  import { onDestroy } from "svelte";
  import { comingBack, type ComingBackRow } from "./api";
  import { displayName } from "./format";
  import { t } from "./i18n.svelte";
  import TodayCard from "./TodayCard.svelte";

  let {
    count = $bindable(0),
    onOpen,
  }: {
    count?: number;
    onOpen: (to: { account: string; emailId: string; threadId: string }) => void;
  } = $props();

  let rows = $state<ComingBackRow[]>([]);
  function load() {
    const now = Math.floor(Date.now() / 1000);
    const end = new Date();
    end.setHours(24, 0, 0, 0);
    void comingBack(now, Math.floor(end.getTime() / 1000))
      .then((r) => (rows = r))
      .catch(() => {});
  }
  load();
  // Once something has come back it leaves the list.
  const timer = setInterval(load, 10 * 60_000);
  onDestroy(() => clearInterval(timer));

  $effect(() => {
    count = rows.length;
  });
  const time = (at: number) => new Date(at * 1000).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  const people = (list: { name: string | null; email: string }[]) => list.map(displayName).join(", ");
</script>

{#if rows.length}
  <TodayCard icon="snoozed" title={t("Back today")}>
    {#each rows as r (r.account + r.emailId + r.kind)}
      <li>
        <button class="tc-row" onclick={() => onOpen(r)}>
          <span class="tc-top">
            <span class="tc-title">{r.subject || t("(no subject)")}</span>
            <span class="tc-side">{time(r.at)}</span>
          </span>
          <span class="tc-sub">
            {r.kind === "snoozed" ? t("Snoozed · from {name}", { name: people(r.from) }) : t("Goes out · to {name}", { name: people(r.to) })}
          </span>
        </button>
      </li>
    {/each}
  </TodayCard>
{/if}
