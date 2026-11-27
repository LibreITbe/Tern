<script lang="ts">
  // Several conversations selected (MessageList): what can be done to all of them,
  // in the reading pane. MailView runs the actions (`bulk`), per account and folder.
  import type { Mailbox, Row } from "./api";
  import { accountOf } from "./accounts.svelte";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import type { ReaderAction } from "./Reader.svelte";

  let {
    rows,
    mailboxes,
    onAction,
    onLabels,
    onClear,
  }: {
    rows: Row[];
    /** The folders of the selection's account (moving needs one account). */
    mailboxes: Mailbox[] | null;
    onAction: (a: Extract<ReaderAction, { kind: "archive" | "delete" | "read" | "unread" | "flag" | "move" | "label" | "spam" }>) => void;
    onLabels: (x: number, y: number) => void;
    onClear: () => void;
  } = $props();

  const unread = $derived(rows.some((r) => !r.seen));
  const flagged = $derived(rows.every((r) => r.flagged));
  const shared = $derived(rows.some((r) => !!accountOf(r.account)?.sharedFrom));
  const folders = $derived(mailboxes ? flattenMailboxes(mailboxes).filter(({ mailbox: m }) => m.role !== "drafts" && m.role !== "scheduled") : []);
</script>

<div class="bulk" role="region" aria-label={t("Selected conversations")}>
  <div class="count">
    <span class="num">{rows.length}</span>
    <span>{tn("conversation selected", "conversations selected", rows.length)}</span>
  </div>
  <div class="actions">
    {#if !shared}
      <button onclick={() => onAction({ kind: "archive" })}><Icon name="archive" size={17} />{t("Archive")}</button>
    {/if}
    <button class="secondary" onclick={() => onAction({ kind: "delete" })}><Icon name="trash" size={17} />{t("Delete")}</button>
    {#if unread}
      <button class="secondary" onclick={() => onAction({ kind: "read" })}><Icon name="check" size={17} />{t("Mark read")}</button>
    {:else}
      <button class="secondary" onclick={() => onAction({ kind: "unread" })}><Icon name="mail" size={17} />{t("Mark unread")}</button>
    {/if}
    <button class="secondary" onclick={() => onAction({ kind: "flag", flagged: !flagged })}><Icon name="star" size={17} />{flagged ? t("Unflag") : t("Flag")}</button>
    <button class="secondary" onclick={(e) => onLabels(e.clientX, e.clientY)}><Icon name="tag" size={17} />{t("Label…")}</button>
    {#if !shared}
      <button class="secondary" onclick={() => onAction({ kind: "spam", spam: true })}><Icon name="spam" size={17} />{t("Report spam")}</button>
    {/if}
  </div>
  {#if mailboxes}
    <label class="move">
      <Icon name="move" size={17} />
      <select
        aria-label={t("Move to…")}
        value=""
        onchange={(e) => {
          const to = e.currentTarget.value;
          e.currentTarget.value = "";
          if (to) onAction({ kind: "move", to });
        }}
      >
        <option value="" disabled>{t("Move to…")}</option>
        {#each folders as { mailbox: m, depth } (m.id)}
          <option value={m.id}>{"  ".repeat(depth)}{mailboxName(m)}</option>
        {/each}
      </select>
    </label>
  {:else}
    <p class="hint">{t("These are in different accounts: moving works per account.")}</p>
  {/if}
  <p class="hint">{t("Tip: drag them onto a folder. Ctrl+click adds or removes one, Shift+click selects a range, Esc clears.")}</p>
  <button class="ghost" onclick={onClear}>{t("Clear selection")}</button>
</div>

<style>
  .bulk {
    display: grid;
    place-content: center;
    justify-items: center;
    gap: 1rem;
    height: 100%;
    padding: 2rem;
    text-align: center;
  }
  .count {
    display: grid;
    justify-items: center;
    color: var(--muted);
  }
  .num {
    font-size: 3rem;
    font-weight: 700;
    line-height: 1.1;
    color: var(--accent);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 0.5rem;
    max-width: 32rem;
  }
  .actions button {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
  .move {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .move select {
    min-width: 14rem;
  }
  .hint {
    margin: 0;
    max-width: 26rem;
    color: var(--muted);
    font-size: 0.88em;
  }
</style>
