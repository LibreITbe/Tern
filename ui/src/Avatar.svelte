<script lang="ts">
  import type { Address } from "./api";

  let { address, size = 36 }: { address: Address | undefined; size?: number } = $props();

  // Stable colour per address: a hue from a simple string hash.
  function hue(s: string): number {
    let h = 0;
    for (const c of s) h = (h * 31 + c.charCodeAt(0)) % 360;
    return h;
  }

  function initials(a: Address | undefined): string {
    if (!a) return "?";
    // A name that is just the address counts as no name.
    const name = a.name && !a.name.includes("@") ? a.name : null;
    const source = (name ?? a.email.split("@")[0]).trim();
    const parts = source.split(/[\s._-]+/).filter((p) => /\p{L}|\p{N}/u.test(p));
    if (parts.length === 0) return "?";
    const letters = parts.length > 1 ? parts[0][0] + parts[parts.length - 1][0] : parts[0][0];
    return letters.toUpperCase();
  }

  const h = $derived(hue(address?.email.toLowerCase() ?? ""));
</script>

<span
  class="avatar"
  style:width="{size}px"
  style:height="{size}px"
  style:font-size="{Math.round(size * 0.38)}px"
  style:--h={h}
  aria-hidden="true">{initials(address)}</span
>

<style>
  .avatar {
    display: inline-grid;
    place-items: center;
    flex-shrink: 0;
    border-radius: 50%;
    font-weight: 600;
    letter-spacing: 0.02em;
    color: hsl(var(--h) 45% 32%);
    background: hsl(var(--h) 70% 88%);
    user-select: none;
  }
  :global([data-resolved-theme="dark"]) .avatar {
    color: hsl(var(--h) 70% 85%);
    background: hsl(var(--h) 35% 28%);
  }
</style>
