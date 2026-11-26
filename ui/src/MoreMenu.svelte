<script lang="ts">
  // A "…" button with a menu of further actions (reader toolbar and others).
  // Pass the items; the menu opens under the button, keyboard included.
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";

  let { items, label }: { items: MenuItem[]; label?: string } = $props();

  let at = $state<{ x: number; y: number } | null>(null);

  function toggle(e: MouseEvent) {
    if (at) {
      at = null;
      return;
    }
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
    at = { x: r.left, y: r.bottom + 4 };
  }
</script>

{#if items.length}
  <button
    class="ghost"
    title={label ?? t("More actions")}
    aria-label={label ?? t("More actions")}
    aria-haspopup="menu"
    aria-expanded={!!at}
    onclick={toggle}
  >
    <Icon name="more" />
  </button>
  {#if at}
    <ContextMenu x={at.x} y={at.y} label={label ?? t("More actions")} {items} onClose={() => (at = null)} />
  {/if}
{/if}
