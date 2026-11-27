<script lang="ts">
  // "Join" for a video call: opens the link in the system browser.
  import type { MeetingLink } from "./api";
  import { t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { joinMeeting, serviceName } from "./meeting";

  let { meeting, small = false }: { meeting: MeetingLink; small?: boolean } = $props();
  const label = $derived(t("Join {service}", { service: serviceName(meeting) }));
</script>

<button
  type="button"
  class="join"
  class:small
  title={`${label} — ${meeting.url}`}
  onclick={(e) => {
    e.stopPropagation();
    joinMeeting(meeting);
  }}><Icon name="video" size={small ? 14 : 16} />{label}</button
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
    flex: none;
  }
  .join:hover {
    filter: brightness(1.08);
  }
  .join.small {
    padding: 0.15rem 0.55rem;
    font-size: 0.78rem;
  }
</style>
