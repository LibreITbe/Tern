<script lang="ts">
  import type { Account } from "./api";

  let { account, onLogout }: { account: Account; onLogout: () => void } = $props();
</script>

<section class="card">
  <h1>{account.displayName}</h1>
  <p class="ok" role="status">Connected</p>
  <dl>
    <dt>Server</dt>
    <dd>{account.server}</dd>
    <dt>Username</dt>
    <dd>{account.username}</dd>
    <dt>Account ID</dt>
    <dd><code>{account.jmapAccountId}</code></dd>
    <dt>Capabilities</dt>
    <dd>
      <ul>
        {#each account.capabilities as cap (cap)}
          <li><code>{cap}</code></li>
        {/each}
      </ul>
    </dd>
  </dl>
  <button class="secondary" onclick={onLogout}>Sign out</button>
</section>

<style>
  section {
    width: min(34rem, 90vw);
  }
  h1 {
    margin: 0;
    font-size: 1.4rem;
  }
  dl {
    display: grid;
    grid-template-columns: max-content 1fr;
    gap: 0.4rem 1rem;
    margin: 1.2rem 0;
  }
  dt {
    color: var(--muted);
  }
  dd {
    margin: 0;
    overflow-wrap: anywhere;
  }
  ul {
    margin: 0;
    padding: 0;
    list-style: none;
  }
</style>
