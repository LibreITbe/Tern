<script lang="ts">
  // "Join" for a video call: opens the link in the system browser.
  import type { MeetingLink } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { joinMeeting, serviceName } from "./meeting";

  // `short`: just "Join" (narrow places such as the side panel); the service is in the tooltip.
  let { meeting, small = false, short = false }: { meeting: MeetingLink; small?: boolean; short?: boolean } = $props();
  const full = $derived(t("Join {service}", { service: serviceName(meeting) }));
  const label = $derived(short ? t("Join") : full);
</script>

<button
  type="button"
  class="join"
  class:small
  title={`${full} — ${meeting.url}`}
  onclick={(e) => {
    e.stopPropagation();
    joinMeeting(meeting);
  }}><Icon name="video" size={small ? 14 : 16} /><span class="label">{label}</span></button
>

<style>
  .join {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    padding: 0.3rem 0.7rem;
    border: 0;
    border-radius: 999px;
    background-color: var(--accent);
    color: var(--accent-fg, #fff);
    font-weight: 600;
    font-size: 0.85rem;
    white-space: nowrap;
    /* Never wider than its column: a long label ("Deelnemen via Zoom") ends in "…"
       (the title shows it whole). */
    flex: 0 1 auto;
    max-width: 100%;
    min-width: 0;
  }
  .label {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .join:hover {
    filter: brightness(1.08);
  }
  .join.small {
    padding: 0.15rem 0.55rem;
    font-size: 0.78rem;
  }
</style>
