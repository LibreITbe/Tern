<script lang="ts">
  import type { Address } from "./api";
  import { lookUp, photoForEmail } from "./people.svelte";

  let {
    address,
    size = 36,
    photo = null,
  }: {
    address: Address | undefined;
    size?: number;
    /** A known photo (e.g. in the contact editor); otherwise the contact's photo is looked up. */
    photo?: string | null;
  } = $props();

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

  $effect(() => {
    if (!photo && address?.email) lookUp([address.email]);
  });

  const h = $derived(hue(address?.email.toLowerCase() ?? ""));
  const shown = $derived(photo || photoForEmail(address?.email));
</script>

{#if shown}
  <img class="avatar" src={shown} alt="" style:width="{size}px" style:height="{size}px" />
{:else}
  <span
    class="avatar"
    style:width="{size}px"
    style:height="{size}px"
    style:font-size="{Math.round(size * 0.38)}px"
    style:--h={h}
    aria-hidden="true">{initials(address)}</span
  >
{/if}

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
    object-fit: cover;
  }
  :global([data-resolved-theme="dark"]) .avatar {
    color: hsl(var(--h) 70% 85%);
    background: hsl(var(--h) 35% 28%);
  }
  /* Glass: initials on a soft two-tone gradient. */
  :global([data-style="glass"]) .avatar:not(img),
  :global([data-style="aurora"]) .avatar:not(img) {
    color: #fff;
    background: linear-gradient(135deg, hsl(var(--h) 75% 62%), hsl(calc(var(--h) + 45) 70% 52%));
    text-shadow: 0 1px 2px rgba(0, 0, 0, 0.15);
  }
</style>
