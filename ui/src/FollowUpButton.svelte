<script lang="ts">
  // Composer "Remind me": if nobody replies by the chosen time, the sent
  // message comes back to the Inbox. The time is stored on the draft.
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import WhenMenu from "./WhenMenu.svelte";
  import Icon from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let {
    value,
    disabled = false,
    onChange,
  }: { value: number | null | undefined; disabled?: boolean; onChange: (at: number | null) => void } = $props();

  let menuAt = $state<{ x: number; y: number } | null>(null);
  let picking = $state(false);

  const fmt = dateFormat({ weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });
  const inDays = (n: number) => Math.floor(Date.now() / 1000) + n * 86_400;

  const items = $derived<MenuItem[]>([
    ...(value ? [{ label: t("No reminder"), icon: "close", onSelect: () => onChange(null) }] : []),
    { label: t("If no reply in 1 day"), onSelect: () => onChange(inDays(1)) },
    { label: t("If no reply in 3 days"), onSelect: () => onChange(inDays(3)) },
    { label: t("If no reply in a week"), onSelect: () => onChange(inDays(7)) },
    { label: t("Pick a date…"), icon: "calendar", onSelect: () => (picking = true) },
  ]);

  function open(e: MouseEvent) {
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
    menuAt = { x: r.left, y: r.bottom + 4 };
  }
</script>

<button
  class="ghost remind"
  class:on={!!value}
  {disabled}
  aria-haspopup="menu"
  title={t("Remind me if nobody replies")}
  onclick={open}
>
  <Icon name="bell" size={16} />
  {value ? t("Remind {date}", { date: fmt.format(new Date(value * 1000)) }) : t("Remind me")}
</button>

{#if menuAt}
  <ContextMenu x={menuAt.x} y={menuAt.y} {items} label={t("Remind me if nobody replies")} onClose={() => (menuAt = null)} />
{/if}
{#if picking}
  <WhenMenu
    title={t("Remind me if nobody replies")}
    pickLabel={t("Set reminder")}
    onPick={(at) => ((picking = false), onChange(at))}
    onCancel={() => (picking = false)}
  />
{/if}

<style>
  .remind {
    white-space: nowrap;
  }
  .remind.on {
    color: var(--accent);
  }
</style>
