<script lang="ts" module>
  let next = 0;
</script>

<script lang="ts">
  // Tern's mark: a tern in flight (crescent wings, forked tail), one filled path on
  // a 24-unit grid. `tile` draws the full app icon (gradient tile, shine, tilted
  // bird) exactly as src-tauri/icons/icon-source.svg, so the sidebar/login logo
  // and the app icon are the same picture.
  let { size = 20, tile = false }: { size?: number; tile?: boolean } = $props();
  const id = `tern-mark-${next++}`;
  const BIRD = "M12 4 C12.28 4.7 12.5 5.35 12.63 6.05 C12.73 6.6 12.78 7.15 12.8 7.7 C14.2 6.5 16 5.95 17.9 6.15 C19.9 6.4 21.6 7.6 23.2 9.9 C21.3 8.95 19.3 8.75 17.4 9.05 C15.7 9.35 14.2 10.05 13.35 11.2 L13.3 12.9 L15.35 19.6 L14.55 19.75 L12 15.4 L9.45 19.75 L8.65 19.6 L10.7 12.9 L10.65 11.2 C9.8 10.05 8.3 9.35 6.6 9.05 C4.7 8.75 2.7 8.95 0.8 9.9 C2.4 7.6 4.1 6.4 6.1 6.15 C8 5.95 9.8 6.5 11.2 7.7 C11.22 7.15 11.27 6.6 11.37 6.05 C11.5 5.35 11.72 4.7 12 4 Z";
</script>

{#if tile}
  <svg width={size} height={size} viewBox="0 0 1024 1024" aria-hidden="true">
    <defs>
      <linearGradient id="{id}-bg" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0" stop-color="#3fa7e8" />
        <stop offset="0.45" stop-color="#4f46e5" />
        <stop offset="1" stop-color="#a44ad8" />
      </linearGradient>
      <linearGradient id="{id}-shine" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0" stop-color="#ffffff" stop-opacity="0.28" />
        <stop offset="0.5" stop-color="#ffffff" stop-opacity="0" />
      </linearGradient>
    </defs>
    <rect width="1024" height="1024" rx="232" fill="url(#{id}-bg)" />
    <rect width="1024" height="1024" rx="232" fill="url(#{id}-shine)" />
    <g transform="translate(512 540) rotate(-8) scale(38) translate(-12 -12)">
      <path fill="#ffffff" d={BIRD} />
    </g>
  </svg>
{:else}
  <svg width={size} height={size} viewBox="0 0 24 24" aria-hidden="true">
    <path fill="currentColor" d={BIRD} />
  </svg>
{/if}
