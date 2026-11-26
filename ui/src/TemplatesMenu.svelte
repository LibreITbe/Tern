<script lang="ts">
  // Composer "Templates": insert a saved message body at the caret, save the
  // current one as a template, or delete templates. Templates live in the
  // server's "Templates" folder; the list comes from the cache (refreshed in
  // the background), saving and deleting need a connection.
  import { deleteTemplate, listTemplates, saveTemplate, toCommandError, type Template } from "./api";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import FolderDialog from "./FolderDialog.svelte";
  import Icon from "./Icon.svelte";
  import { modal } from "./dialog";
  import { t } from "./i18n.svelte";

  let {
    account,
    online = true,
    subject = "",
    getHtml,
    onInsert,
    onError,
  }: {
    account: string;
    online?: boolean;
    /** Suggested name when saving. */
    subject?: string;
    getHtml: () => string;
    onInsert: (html: string) => void;
    onError: (message: string) => void;
  } = $props();

  let templates = $state<Template[]>([]);
  let menuAt = $state<{ x: number; y: number } | null>(null);
  let naming = $state(false);
  let managing = $state(false);
  let confirmDelete = $state<string | null>(null);
  let button = $state<HTMLButtonElement | null>(null);

  async function refresh() {
    try {
      templates = await listTemplates(account);
    } catch (e) {
      onError(toCommandError(e).message);
    }
  }

  // Early (and again when the sender's account changes), so the background
  // refresh is done by the time the menu opens.
  $effect(() => {
    void account;
    void refresh();
  });

  /** Open the menu under the button (also Ctrl+Shift+T). */
  export async function open() {
    await refresh();
    const r = button?.getBoundingClientRect();
    menuAt = { x: r?.left ?? 100, y: (r?.bottom ?? 100) + 4 };
  }

  const offlineHint = t("Templates can be changed when you're online");

  const items = $derived<MenuItem[]>([
    ...(templates.length
      ? templates.map((tpl) => ({ label: tpl.name || t("(no name)"), icon: "file", onSelect: () => onInsert(tpl.html) }))
      : [{ label: t("No templates yet"), disabled: true, onSelect: () => {} }]),
    {
      label: t("Save as template…"),
      icon: "plus",
      disabled: !online,
      title: online ? undefined : offlineHint,
      onSelect: () => (naming = true),
    },
    ...(templates.length
      ? [{ label: t("Manage templates…"), icon: "settings", onSelect: () => ((managing = true), (confirmDelete = null)) }]
      : []),
  ]);

  /** The message body without the signature (it's added per message). */
  function body(): string {
    const tpl = document.createElement("template");
    tpl.innerHTML = getHtml();
    tpl.content.querySelectorAll(".tern-signature").forEach((el) => el.remove());
    return tpl.innerHTML;
  }

  async function remove(id: string) {
    try {
      await deleteTemplate(account, id);
      templates = templates.filter((x) => x.id !== id);
      confirmDelete = null;
      if (!templates.length) managing = false;
    } catch (e) {
      onError(toCommandError(e).message);
    }
  }
</script>

<button bind:this={button} class="ghost" aria-haspopup="menu" title={t("Templates (Ctrl+Shift+T)")} onclick={open}>
  <Icon name="book" size={16} />{t("Templates")}
</button>

{#if menuAt}
  <ContextMenu x={menuAt.x} y={menuAt.y} {items} label={t("Templates")} onClose={() => (menuAt = null)} />
{/if}

{#if naming}
  <FolderDialog
    title={t("Save as template")}
    message={t("Saves the text of this message (not its recipients or attachments) so you can insert it into any message. A template with the same name is replaced.")}
    name={subject}
    action={t("Save")}
    onSubmit={async (name) => {
      await saveTemplate(account, name, body());
      await refresh();
    }}
    onClose={() => (naming = false)}
  />
{/if}

{#if managing}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && (managing = false)} onkeydown={(e) => e.stopPropagation()}>
    <div class="box" role="dialog" aria-modal="true" aria-labelledby="templates-title" use:modal={{ onClose: () => (managing = false) }}>
      <h2 id="templates-title">{t("Templates")}</h2>
      {#if !online}<p class="hint">{offlineHint}</p>{/if}
      <ul>
        {#each templates as tpl (tpl.id)}
          <li>
            <span class="name">{tpl.name || t("(no name)")}</span>
            {#if tpl.name.trim()}
              <code class="shortcut" title={t("Type this in the message, then a space")}>;{tpl.name.trim().toLowerCase().replace(/\s+/g, "-").replace(/[^\p{L}\p{N}_-]/gu, "")}</code>
            {/if}
            {#if confirmDelete === tpl.id}
              <button class="danger" onclick={() => remove(tpl.id)}>{t("Delete")}</button>
              <button class="secondary" onclick={() => (confirmDelete = null)}>{t("Keep")}</button>
            {:else}
              <button
                class="ghost"
                disabled={!online}
                aria-label={t("Delete {name}", { name: tpl.name })}
                title={t("Delete {name}", { name: tpl.name })}
                onclick={() => (confirmDelete = tpl.id)}><Icon name="trash" size={16} /></button
              >
            {/if}
          </li>
        {/each}
      </ul>
      <div class="actions">
        <button class="secondary" onclick={() => (managing = false)}>{t("Close")}</button>
      </div>
    </div>
  </div>
{/if}

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
  }
  .box {
    display: grid;
    gap: 0.7rem;
    width: min(26rem, 92vw);
    max-height: 80vh;
    padding: 1.2rem 1.3rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.9em;
  }
  ul {
    display: grid;
    gap: 2px;
    margin: 0;
    padding: 0;
    list-style: none;
    overflow: auto;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.25rem 0.2rem 0.25rem 0.5rem;
    border-radius: var(--radius);
  }
  li:hover {
    background: var(--hover);
  }
  .name {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
  }
  .shortcut {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.8em;
  }
</style>
