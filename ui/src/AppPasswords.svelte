<script lang="ts">
  // Settings › Accounts: the account's app passwords on Stalwart (for phones and
  // other mail apps, needed with two-factor sign-in). A new password is shown
  // once; Tern doesn't keep it.
  import { createAppPassword, deleteAppPassword, listAppPasswords, toCommandError, type AppPassword } from "./api";
  import Icon from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let { account }: { account: string } = $props();

  let open = $state(false);
  let list = $state<AppPassword[] | null>(null);
  let error = $state<string | null>(null);
  let naming = $state(false);
  let name = $state("");
  let busy = $state(false);
  let created = $state<{ name: string; secret: string } | null>(null);
  let copied = $state(false);
  let confirmDelete = $state<string | null>(null);

  async function load() {
    error = null;
    try {
      list = await listAppPasswords(account);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  function toggle() {
    open = !open;
    if (open && !list) void load();
    if (!open) created = null;
  }

  async function create(ev: SubmitEvent) {
    ev.preventDefault();
    busy = true;
    error = null;
    try {
      const r = await createAppPassword(account, name);
      created = { name: name.trim(), secret: r.secret };
      copied = false;
      naming = false;
      name = "";
      await load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  async function remove(id: string) {
    confirmDelete = null;
    try {
      await deleteAppPassword(account, id);
      list = (list ?? []).filter((p) => p.id !== id);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function copy() {
    if (!created) return;
    try {
      await navigator.clipboard.writeText(created.secret);
      copied = true;
    } catch {
      copied = false;
    }
  }

  const when = (iso: string | null) => (iso ? dateFormat({ day: "numeric", month: "short", year: "numeric" }).format(new Date(iso)) : "");
</script>

<div class="app-passwords">
  <button class="secondary" aria-expanded={open} onclick={toggle}><Icon name="key" size={16} />{t("App passwords")}</button>
  {#if open}
    <div class="panel">
      <p class="hint">{t("For your phone or other mail apps. With two-factor sign-in they can't use your normal password.")}</p>
      {#if created}
        <div class="created" role="status">
          <strong>{t("App password for “{name}”", { name: created.name })}</strong>
          <code>{created.secret}</code>
          <div class="row">
            <button class="small" onclick={copy}><Icon name="check" size={14} />{copied ? t("Copied") : t("Copy")}</button>
            <span class="hint">{t("Shown only now: copy it into the other app.")}</span>
          </div>
        </div>
      {/if}
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      {#if list === null && !error}
        <p class="hint">{t("Loading…")}</p>
      {:else if list}
        {#if list.length}
          <ul>
            {#each list as p (p.id)}
              <li>
                <span class="grow"><strong>{p.description || t("(no name)")}</strong><span class="hint">{t("Made {date}", { date: when(p.createdAt) })}</span></span>
                {#if confirmDelete === p.id}
                  <button class="small danger" onclick={() => void remove(p.id)}>{t("Delete")}</button>
                  <button class="small secondary" onclick={() => (confirmDelete = null)}>{t("Cancel")}</button>
                {:else}
                  <button class="ghost" aria-label={t("Delete {name}", { name: p.description })} title={t("Delete")} onclick={() => (confirmDelete = p.id)}><Icon name="trash" size={16} /></button>
                {/if}
              </li>
            {/each}
          </ul>
        {:else}
          <p class="hint">{t("No app passwords yet.")}</p>
        {/if}
        {#if naming}
          <form onsubmit={create}>
            <!-- svelte-ignore a11y_autofocus -->
            <input bind:value={name} placeholder={t("e.g. Phone")} aria-label={t("Name")} maxlength="100" autofocus />
            <button disabled={busy || !name.trim()}>{t("Create")}</button>
            <button type="button" class="secondary" onclick={() => (naming = false)}>{t("Cancel")}</button>
          </form>
        {:else}
          <button class="secondary" onclick={() => (naming = true)}><Icon name="plus" size={16} />{t("New app password")}</button>
        {/if}
      {/if}
    </div>
  {/if}
</div>

<style>
  .app-passwords {
    display: grid;
    gap: 0.5rem;
    justify-items: start;
    margin-top: 0.6rem;
  }
  .panel {
    display: grid;
    gap: 0.6rem;
    width: 100%;
    padding: 0.8rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.86em;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.3rem;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .grow {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  form {
    display: flex;
    gap: 0.4rem;
  }
  form input {
    flex: 1;
    min-width: 0;
  }
  .created {
    display: grid;
    gap: 0.4rem;
    padding: 0.7rem 0.8rem;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--accent) 10%, transparent);
  }
  code {
    padding: 0.4rem 0.6rem;
    border-radius: 6px;
    background: var(--surface);
    font-size: 1.05em;
    letter-spacing: 0.04em;
    user-select: all;
    word-break: break-all;
  }
  .row {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
</style>
