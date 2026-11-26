<script lang="ts">
  // A sender at a glance (click their name in the reader): contact details,
  // recent mail from them, their attachments and upcoming meetings together.
  // Cache first (instant, offline); the mail search asks the server when online.
  import {
    getContact,
    getEvent,
    listAttachments,
    listOccurrences,
    searchAll,
    type Address,
    type AttachmentRow,
    type Contact,
    type OccurrenceRow,
    type Row,
  } from "./api";
  import Avatar from "./Avatar.svelte";
  import { addDays, fromUnix, startOfDay, timeLabel, unix } from "./caltime";
  import { modal } from "./dialog";
  import { displayName, fileSize, shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";
  import { people } from "./people.svelte";
  import { isVip, toggleVip } from "./vip.svelte";

  let {
    person,
    onClose,
    onOpen,
    onWrite,
    onSearch,
  }: {
    person: Address;
    onClose: () => void;
    onOpen: (row: Row) => void;
    onWrite: (to: Address) => void;
    onSearch: (query: string, title: string) => void;
  } = $props();

  const email = $derived(person.email.trim().toLowerCase());
  const known = $derived(people.byEmail[email] ?? null);
  let contact = $state<Contact | null>(null);
  let mails = $state<Row[] | null>(null);
  let files = $state<AttachmentRow[]>([]);
  let meetings = $state<OccurrenceRow[]>([]);

  $effect(() => {
    const e = email;
    const k = known;
    contact = null;
    if (k) void getContact(k.account, k.contactId).then((c) => (contact = c)).catch(() => {});
    void searchAll(`from:${e}`, 0, 6)
      .then((r) => (mails = r.items))
      .catch(() => (mails = []));
    void listAttachments(null, `from:${e}`, null, 0, 6)
      .then((r) => (files = r.items))
      .catch(() => {});
    void upcoming(e).then((m) => (meetings = m));
  });

  /** Meetings in the next 30 days with them among the participants (from the cache). */
  async function upcoming(e: string): Promise<OccurrenceRow[]> {
    try {
      const from = startOfDay(new Date());
      const occ = (await listOccurrences(unix(from), unix(addDays(from, 30)))).filter((o) => o.status !== "cancelled");
      const ids = [...new Map(occ.map((o) => [o.account + "|" + o.eventId, o])).values()].slice(0, 40);
      const withThem = new Set<string>();
      await Promise.all(
        ids.map(async (o) => {
          const ev = await getEvent(o.account, o.eventId).catch(() => null);
          if (ev?.participants.some((p) => p.email.trim().toLowerCase() === e)) withThem.add(o.account + "|" + o.eventId);
        }),
      );
      // The same meeting in two calendars (own + a shared one) shows once.
      const seen = new Set<string>();
      return occ
        .filter((o) => withThem.has(o.account + "|" + o.eventId))
        .filter((o) => !seen.has(o.startUtc + "|" + o.title) && !!seen.add(o.startUtc + "|" + o.title))
        .slice(0, 4);
    } catch {
      return [];
    }
  }

  const name = $derived(contact?.displayName || known?.name || displayName(person));
  const vip = $derived(isVip(email));
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()}>
  <div class="card" role="dialog" aria-modal="true" aria-label={name} use:modal={{ onClose }}>
    <button class="ghost close" aria-label={t("Close")} onclick={onClose}><Icon name="close" /></button>
    <header>
      <Avatar address={person} size={64} />
      <div class="who">
        <h2>{name} {#if vip}<span class="vip">VIP</span>{/if}</h2>
        <span class="muted">{person.email}</span>
        {#if contact?.organization}<span class="muted">{contact.organization}</span>{/if}
        {#each contact?.phones ?? [] as p (p.value)}<span class="muted">{p.value}</span>{/each}
      </div>
    </header>
    <div class="actions">
      <button onclick={() => (onWrite(person), onClose())}><Icon name="compose" size={16} />{t("Write")}</button>
      <button class="secondary" onclick={() => toggleVip(email)}><Icon name="star" size={16} filled={vip} />{vip ? t("Remove from VIPs") : t("Mark as VIP")}</button>
      <button class="secondary" onclick={() => (onSearch(`from:${email}`, name), onClose())}><Icon name="search" size={16} />{t("All mail")}</button>
    </div>

    {#if meetings.length}
      <section>
        <h3>{t("Upcoming together")}</h3>
        <ul>
          {#each meetings as m (m.account + m.eventId + (m.recurrenceId ?? ""))}
            <li class="meeting">
              <span class="when">{dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(fromUnix(m.startUtc))}{m.allDay ? "" : ` · ${timeLabel(fromUnix(m.startUtc))}`}</span>
              <span>{m.title || t("(no title)")}</span>
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    <section>
      <h3>{t("Recent mail")}</h3>
      {#if mails === null}
        <p class="muted">{t("Loading…")}</p>
      {:else if !mails.length}
        <p class="muted">{t("No mail from them yet.")}</p>
      {:else}
        <ul>
          {#each mails as r (r.account + r.id)}
            <li>
              <button class="mail" onclick={() => (onOpen(r), onClose())}>
                <span class="subject" class:unread={!r.seen}>{r.subject || t("(no subject)")}</span>
                <time>{shortDate(r.receivedAt)}</time>
              </button>
            </li>
          {/each}
        </ul>
      {/if}
    </section>

    {#if files.length}
      <section>
        <h3>{t("Attachments")}</h3>
        <ul class="files">
          {#each files as f (f.account + f.emailId + f.partId)}
            <li><Icon name="paperclip" size={14} /><span class="fname">{f.name ?? t("(no name)")}</span><span class="muted">{fileSize(f.size)}</span></li>
          {/each}
        </ul>
      </section>
    {/if}
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 80;
    display: grid;
    place-items: center;
    padding: 1rem;
    background: rgba(0, 0, 0, 0.3);
  }
  .card {
    position: relative;
    display: grid;
    gap: 1rem;
    width: min(30rem, 100%);
    max-height: calc(100vh - 2rem);
    overflow-y: auto;
    padding: 1.4rem;
    border: 1px solid var(--border);
    border-radius: calc(var(--radius) + 4px);
    background: var(--surface);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
  }
  .close {
    position: absolute;
    top: 0.7rem;
    right: 0.7rem;
  }
  header {
    display: flex;
    align-items: center;
    gap: 1rem;
  }
  .who {
    display: grid;
    min-width: 0;
  }
  .who > * {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  h2 {
    margin: 0;
    font-size: 1.3rem;
  }
  .vip {
    padding: 0 0.35rem;
    border-radius: 4px;
    font-size: 0.55em;
    font-weight: 800;
    vertical-align: middle;
    background: color-mix(in srgb, #f59e0b 22%, transparent);
    color: color-mix(in srgb, #b45309 70%, var(--fg));
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  h3 {
    margin: 0 0 0.4rem;
    color: var(--muted);
    font-size: 0.75rem;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.15rem;
  }
  .mail {
    display: flex;
    gap: 0.8rem;
    width: 100%;
    padding: 0.4rem 0.5rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    justify-content: flex-start;
    text-align: left;
  }
  .mail:hover {
    background: var(--hover);
  }
  .subject {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .subject.unread {
    font-weight: 700;
  }
  time {
    color: var(--muted);
    font-size: 0.85em;
  }
  .meeting {
    display: flex;
    gap: 0.8rem;
    padding: 0.2rem 0.5rem;
  }
  .when {
    flex-shrink: 0;
    min-width: 8rem;
    color: var(--muted);
  }
  .files li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.2rem 0.5rem;
  }
  .fname {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
</style>
