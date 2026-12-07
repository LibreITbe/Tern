<script lang="ts">
  // A Today card: heading with an icon and a list of rows. Rows use the classes
  // `tc-row` (a button: `tc-top` with `tc-title` + `tc-side`, then `tc-sub`).
  import type { Snippet } from "svelte";
  import Icon from "./Icon.svelte";

  let { icon, title, children }: { icon: string; title: string; children: Snippet } = $props();
</script>

<article class="card">
  <h2><Icon name={icon} size={16} />{title}</h2>
  <ul>{@render children()}</ul>
</article>

<style>
  .card {
    min-width: 0;
    padding: 0.9rem 1rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0 0 0.6rem;
    color: var(--muted);
    font-size: 0.8rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
  }
  ul {
    display: grid;
    gap: 0.2rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  ul :global(li) {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    min-width: 0;
  }
  ul :global(.tc-row) {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    flex: 1;
    min-width: 0;
    padding: 0.3rem 0.4rem;
    border: none;
    border-radius: var(--radius-sm);
    background: none;
    color: inherit;
    font-weight: 400;
    text-align: left;
    cursor: pointer;
  }
  ul :global(.tc-row:hover) {
    background: var(--hover);
  }
  ul :global(.tc-top) {
    display: flex;
    gap: 0.5rem;
    min-width: 0;
  }
  ul :global(.tc-title) {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  ul :global(.tc-side) {
    flex: none;
    color: var(--accent);
    font-size: 0.85em;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
  ul :global(.tc-sub) {
    overflow: hidden;
    color: var(--muted);
    font-size: 0.85em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
</style>
