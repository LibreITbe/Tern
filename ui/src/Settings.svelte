<script lang="ts">
  import { onMount } from "svelte";
  import {
    ACCENTS,
    allowedSenders,
    listIdentities,
    removeAllowedSender,
    resetCache,
    setSignature,
    toCommandError,
    type Account,
    type ConnStatus,
    type Identity,
  } from "./api";
  import Avatar from "./Avatar.svelte";
  import Icon from "./Icon.svelte";
  import RichEditor from "./RichEditor.svelte";
  import { prefs, updatePrefs } from "./settings.svelte";

  type Tab = "appearance" | "reading" | "writing" | "account";

  let {
    account,
    status,
    initialTab = "appearance",
    onClose,
    onLogout,
  }: {
    account: Account;
    status: ConnStatus;
    initialTab?: Tab;
    onClose: () => void;
    onLogout: () => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let tab = $state<Tab>(initialTab);
  let senders = $state<string[]>([]);
  let identities = $state<Identity[]>([]);
  let sigIdentity = $state<string | null>(null);
  let sigEditor = $state<RichEditor | null>(null);
  let sigState = $state<"clean" | "dirty" | "saving" | "saved">("clean");
  let error = $state<string | null>(null);
  let confirmReset = $state(false);
  let resetDone = $state(false);

  const TABS: [Tab, string][] = [
    ["appearance", "Appearance"],
    ["reading", "Reading"],
    ["writing", "Writing"],
    ["account", "Account"],
  ];

  const p = $derived(prefs.value);
  const sigCurrent = $derived(identities.find((i) => i.id === sigIdentity));
  const label = (i: Identity) => (i.name && i.name !== i.email ? `${i.name} <${i.email}>` : i.email);

  onMount(async () => {
    senders = await allowedSenders().catch(() => []);
    identities = await listIdentities().catch(() => []);
    sigIdentity = identities[0]?.id ?? null;
  });

  const set = (change: Parameters<typeof updatePrefs>[0]) =>
    updatePrefs(change).catch((e) => (error = toCommandError(e).message));

  async function forget(sender: string) {
    try {
      await removeAllowedSender(sender);
      senders = senders.filter((s) => s !== sender);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function saveSignature() {
    if (!sigIdentity || !sigEditor) return;
    sigState = "saving";
    error = null;
    try {
      await setSignature(sigIdentity, sigEditor.getHtml());
      identities = await listIdentities().catch(() => identities);
      sigState = "saved";
    } catch (e) {
      error = toCommandError(e).message;
      sigState = "dirty";
    }
  }

  async function reset() {
    error = null;
    try {
      await resetCache();
      confirmReset = false;
      resetDone = true;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.stopPropagation();
      onClose();
    }
  }

  const statusLabel = $derived(
    { stopped: "Not connected", connecting: "Connecting…", online: "Connected", offline: "Offline" }[status.state],
  );
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()}>
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
  <div class="dialog" role="dialog" aria-modal="true" aria-label="Settings" tabindex="-1" onkeydown={onKeydown}>
    <nav aria-label="Settings sections">
      <h2>Settings</h2>
      {#each TABS as [id, name] (id)}
        <button class="tab" class:active={tab === id} aria-current={tab === id ? "page" : undefined} onclick={() => (tab = id)}
          >{name}</button
        >
      {/each}
    </nav>

    <section class="content">
      <button class="ghost close" aria-label="Close settings" onclick={onClose}><Icon name="close" /></button>

      {#if tab === "appearance"}
        <h3>Appearance</h3>
        <div class="row">
          <div class="label">Theme</div>
          <div class="segmented" role="radiogroup" aria-label="Theme">
            {#each [["system", "System"], ["light", "Light"], ["dark", "Dark"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.theme === v} onclick={() => set({ theme: v as typeof p.theme })}>{l}</button>
            {/each}
          </div>
        </div>
        <div class="row">
          <div class="label">Accent colour</div>
          <div class="swatches" role="radiogroup" aria-label="Accent colour">
            {#each ACCENTS as c (c)}
              <button
                class="swatch"
                role="radio"
                aria-checked={p.accent.toLowerCase() === c}
                aria-label={c}
                style:--c={c}
                onclick={() => set({ accent: c })}
              >
                {#if p.accent.toLowerCase() === c}<Icon name="check" size={14} />{/if}
              </button>
            {/each}
            <label class="swatch custom" title="Custom colour" style:--c={p.accent}>
              <span aria-hidden="true">+</span>
              <input type="color" aria-label="Custom accent colour" value={p.accent} onchange={(e) => set({ accent: e.currentTarget.value })} />
            </label>
          </div>
        </div>
        <div class="row">
          <div class="label">Density</div>
          <div class="segmented" role="radiogroup" aria-label="Density">
            {#each [["comfortable", "Comfortable"], ["compact", "Compact"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.density === v} onclick={() => set({ density: v as typeof p.density })}>{l}</button>
            {/each}
          </div>
        </div>
        <div class="row">
          <div class="label">Message preview</div>
          <div class="segmented" role="radiogroup" aria-label="Preview lines">
            {#each [[0, "None"], [1, "1 line"], [2, "2 lines"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.previewLines === v} onclick={() => set({ previewLines: v as number })}>{l}</button>
            {/each}
          </div>
        </div>
      {:else if tab === "reading"}
        <h3>Reading</h3>
        <div class="row">
          <div class="label">Mark as read</div>
          <div class="segmented" role="radiogroup" aria-label="Mark as read">
            {#each [["immediately", "When opened"], ["afterDelay", "After a delay"], ["manually", "Manually"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.markRead === v} onclick={() => set({ markRead: v as typeof p.markRead })}>{l}</button>
            {/each}
          </div>
        </div>
        {#if p.markRead === "afterDelay"}
          <div class="row">
            <label class="label" for="delay">Delay</label>
            <div class="inline">
              <input
                id="delay"
                type="number"
                min="1"
                max="30"
                value={p.markReadDelay}
                onchange={(e) => set({ markReadDelay: Number(e.currentTarget.value) || 3 })}
              />
              seconds
            </div>
          </div>
        {/if}
        <h4>Remote images</h4>
        <p class="hint">
          Images from the internet are blocked until you allow them, so senders can't see when you read their mail.
          These senders are always allowed:
        </p>
        {#if senders.length}
          <ul class="list">
            {#each senders as s (s)}
              <li>
                <span>{s}</span>
                <button class="ghost small" onclick={() => forget(s)}>Remove</button>
              </li>
            {/each}
          </ul>
        {:else}
          <p class="empty">No senders allowed yet. Use "Always from …" on a message to add one.</p>
        {/if}
      {:else if tab === "writing"}
        <h3>Writing</h3>
        <div class="row">
          <label class="label" for="from">Send from</label>
          <select
            id="from"
            value={p.defaultIdentity ?? ""}
            onchange={(e) => set({ defaultIdentity: e.currentTarget.value || null })}
          >
            <option value="">{identities[0] ? label(identities[0]) : "Default"}</option>
            {#each identities.slice(1) as i (i.id)}<option value={i.id}>{label(i)}</option>{/each}
          </select>
        </div>
        <div class="row">
          <div class="label">When replying</div>
          <div class="segmented" role="radiogroup" aria-label="Reply position">
            {#each [["above", "Write above the quote"], ["below", "Write below"]] as [v, l] (v)}
              <button role="radio" aria-checked={p.replyPosition === v} onclick={() => set({ replyPosition: v as typeof p.replyPosition })}
                >{l}</button
              >
            {/each}
          </div>
        </div>
        <div class="row">
          <span class="label"></span>
          <label class="check">
            <input type="checkbox" checked={p.includeQuote} onchange={(e) => set({ includeQuote: e.currentTarget.checked })} />
            Quote the original message in replies
          </label>
        </div>

        <h4>Signature</h4>
        {#if identities.length === 0}
          <p class="empty">Sending addresses load once you're connected.</p>
        {:else}
          <p class="hint">Saved on your mail server, so webmail and your other devices use it too.</p>
          {#if identities.length > 1}
            <select
              class="identity"
              aria-label="Signature for"
              bind:value={sigIdentity}
              onchange={() => (sigState = "clean")}
            >
              {#each identities as i (i.id)}<option value={i.id}>{label(i)}</option>{/each}
            </select>
          {/if}
          <div class="sig-editor">
            {#key sigIdentity}
              <RichEditor
                bind:this={sigEditor}
                compact
                minHeight="8rem"
                initialHtml={sigCurrent?.htmlSignature ||
                  (sigCurrent?.textSignature ?? "")
                    .split("\n")
                    .map((l) => l.replaceAll("&", "&amp;").replaceAll("<", "&lt;"))
                    .join("<br>")}
                onChange={() => (sigState = "dirty")}
                onError={(m) => (error = m)}
              />
            {/key}
          </div>
          <div class="actions">
            <button onclick={saveSignature} disabled={sigState !== "dirty"}>
              {sigState === "saving" ? "Saving…" : "Save signature"}
            </button>
            {#if sigState === "saved"}
              <span class="ok" role="status">
                Saved{status.state === "online" ? "" : " on this device; it reaches the server when you're online"}.
              </span>
            {/if}
          </div>
        {/if}
      {:else}
        <h3>Account</h3>
        <div class="account-card">
          <Avatar address={{ name: account.displayName, email: account.username }} size={48} />
          <div>
            <strong>{account.displayName || account.username}</strong>
            {#if account.displayName && account.displayName !== account.username}
              <div class="muted">{account.username}</div>
            {/if}
          </div>
          <span class="pill {status.state}">{statusLabel}</span>
        </div>
        <dl>
          <dt>Server</dt>
          <dd>{account.server}</dd>
          <dt>Signed in with</dt>
          <dd>
            {#if account.auth.type === "oAuth"}
              Browser sign-in ({new URL(account.auth.issuer).host})
            {:else}
              Password (stored in your system keyring)
            {/if}
          </dd>
        </dl>

        <h4>Saved mail</h4>
        <p class="hint">
          Tern keeps a copy of your mail on this device for offline reading and search. Clearing it downloads
          everything again; drafts and changes waiting to sync are kept.
        </p>
        <div class="actions">
          {#if confirmReset}
            <button class="danger" onclick={reset}>Clear and sync again</button>
            <button class="secondary" onclick={() => (confirmReset = false)}>Cancel</button>
          {:else}
            <button class="secondary" onclick={() => ((confirmReset = true), (resetDone = false))}>Clear saved mail…</button>
          {/if}
          {#if resetDone}<span class="ok" role="status">Done. Syncing again…</span>{/if}
        </div>

        <h4>Sign out</h4>
        <p class="hint">Removes the account and its saved mail from this device.</p>
        <div class="actions">
          <button class="secondary danger-text" onclick={onLogout}><Icon name="logout" size={16} />Sign out</button>
        </div>
      {/if}

      {#if error}<p class="error" role="alert">{error}</p>{/if}
    </section>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    padding: 2rem;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
    animation: fade 0.15s ease-out;
  }
  @keyframes fade {
    from {
      opacity: 0;
    }
  }
  .dialog {
    display: grid;
    grid-template-columns: 12rem 1fr;
    width: min(52rem, 100%);
    height: min(38rem, 100%);
    overflow: hidden;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.22s var(--ease);
    outline: none;
  }
  nav {
    display: flex;
    flex-direction: column;
    gap: 2px;
    padding: 1.2rem 0.6rem;
    background: var(--sidebar);
    border-right: 1px solid var(--border);
  }
  nav h2 {
    margin: 0 0 0.8rem 0.7rem;
    font-size: 1.1rem;
  }
  .tab {
    justify-content: flex-start;
    background: transparent;
    color: var(--muted);
    font-weight: 500;
    padding: 0.5rem 0.7rem;
  }
  .tab:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .tab.active {
    background: var(--accent-soft);
    color: var(--fg);
    font-weight: 600;
  }
  .content {
    position: relative;
    overflow-y: auto;
    padding: 1.4rem 1.8rem 1.8rem;
  }
  .close {
    position: absolute;
    top: 0.8rem;
    right: 0.8rem;
  }
  h3 {
    margin: 0 0 1.2rem;
    font-size: 1.2rem;
  }
  h4 {
    margin: 1.6rem 0 0.3rem;
    font-size: 0.95rem;
  }
  .row {
    display: grid;
    grid-template-columns: 9.5rem 1fr;
    align-items: center;
    gap: 1rem;
    padding: 0.55rem 0;
  }
  .label {
    color: var(--muted);
    font-weight: 500;
  }
  .row .segmented {
    justify-self: start;
  }
  .segmented button {
    padding: 0.35rem 0.8rem;
  }
  .row select {
    justify-self: start;
    max-width: 100%;
  }
  .swatches {
    display: flex;
    gap: 0.5rem;
    align-items: center;
  }
  .swatch {
    position: relative;
    width: 1.9rem;
    height: 1.9rem;
    padding: 0;
    border-radius: 50%;
    background: var(--c);
    color: #fff;
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 3px transparent;
  }
  .swatch:hover {
    background: var(--c);
    transform: scale(1.08);
  }
  .swatch[aria-checked="true"] {
    box-shadow: 0 0 0 2px var(--surface), 0 0 0 4px var(--c);
  }
  .custom {
    display: grid;
    place-items: center;
    background: conic-gradient(from 0deg, #ef4444, #f59e0b, #22c55e, #06b6d4, #6366f1, #d946ef, #ef4444);
    font-weight: 700;
    cursor: pointer;
  }
  .custom input {
    position: absolute;
    inset: 0;
    opacity: 0;
    cursor: pointer;
  }
  .inline {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    color: var(--muted);
  }
  .inline input {
    width: 4.5rem;
  }
  .check {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .check input {
    accent-color: var(--accent);
    width: 1rem;
    height: 1rem;
  }
  .hint,
  .empty,
  .muted {
    color: var(--muted);
    margin: 0 0 0.6rem;
  }
  .empty {
    font-style: italic;
  }
  .list {
    list-style: none;
    margin: 0;
    padding: 0;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  .list li {
    display: flex;
    align-items: center;
    padding: 0.3rem 0.4rem 0.3rem 0.8rem;
    border-bottom: 1px solid var(--border);
  }
  .list li:last-child {
    border-bottom: 0;
  }
  .list span {
    flex: 1;
    overflow-wrap: anywhere;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
  }
  .identity {
    margin-bottom: 0.6rem;
  }
  .sig-editor {
    display: flex;
    flex-direction: column;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    overflow: hidden;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.6rem;
    margin-top: 0.8rem;
  }
  .actions .ok {
    margin: 0;
  }
  .account-card {
    display: flex;
    align-items: center;
    gap: 0.9rem;
    padding: 1rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface-2);
  }
  .account-card > div {
    flex: 1;
    min-width: 0;
  }
  .pill {
    padding: 0.15rem 0.6rem;
    border-radius: 999px;
    font-size: 0.8em;
    font-weight: 600;
    background: var(--hover);
    color: var(--muted);
  }
  .pill.online {
    background: color-mix(in srgb, var(--ok) 15%, transparent);
    color: var(--ok);
  }
  dl {
    display: grid;
    grid-template-columns: 9.5rem 1fr;
    gap: 0.5rem 1rem;
    margin: 1rem 0 0;
  }
  dt {
    color: var(--muted);
    font-weight: 500;
  }
  dd {
    margin: 0;
    overflow-wrap: anywhere;
  }
  .danger-text {
    color: var(--danger);
  }
  .error {
    margin-top: 1rem;
  }
</style>
