<script lang="ts">
  // The meeting companion: one page per meeting. Before: who's coming, your mail with
  // them, what's waiting for your answer, their spaces and attachments, the agenda and
  // the call. During: a notes pad (a private note, synced like conversation notes).
  // After: the summary mail to everyone, your action items as tasks, the next meeting.
  import { onDestroy } from "svelte";
  import {
    getEvent,
    listAttachments,
    meetingContext,
    meetingNoteKey,
    saveTask,
    toCommandError,
    type AttachmentRow,
    type CalendarEvent,
    type EventParticipant,
    type MeetingContext,
    type OccurrenceRow,
    type Row,
  } from "./api";
  import Avatar from "./Avatar.svelte";
  import { fromUnix, timeLabel } from "./caltime";
  import { shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import JoinButton from "./JoinButton.svelte";
  import { parseNotes, summaryHtml } from "./meetingnotes";
  import { noteFor, setNote, startNotes } from "./notes.svelte";
  import { prefs } from "./prefs.svelte";
  import type { MailtoDraft } from "./updates.svelte";

  let {
    row,
    onBack,
    onOpen,
    onOpenAttachment,
    onOpenSpace,
    onSummary,
    onPlanNext,
  }: {
    row: OccurrenceRow;
    onBack: () => void;
    onOpen: (row: Row) => void;
    onOpenAttachment: (row: AttachmentRow) => void;
    onOpenSpace: (id: string) => void;
    onSummary: (draft: MailtoDraft, account: string) => void;
    onPlanNext: (title: string, description: string, participants: EventParticipant[]) => void;
  } = $props();
  startNotes();

  let event = $state<CalendarEvent | null>(null);
  let context = $state<MeetingContext | null>(null);
  let attachments = $state<AttachmentRow[]>([]);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  const key = $derived(meetingNoteKey(row));
  // svelte-ignore state_referenced_locally
  let text = $state(noteFor(row.account, meetingNoteKey(row))?.text ?? "");
  let typed = false;
  // The note arrives with the notes list (other devices too) until the user types.
  $effect(() => {
    const n = noteFor(row.account, key);
    if (!typed && n && n.text !== text) text = n.text;
  });

  async function load() {
    error = null;
    try {
      const [e, c] = await Promise.all([getEvent(row.account, row.eventId), meetingContext(row.account, row.eventId)]);
      event = e;
      context = c;
      const others = c.attendees.filter((a) => !a.me);
      const lists = await Promise.all(others.map((a) => listAttachments(null, `from:${a.email}`, null, 0, 6).catch(() => null)));
      const seen = new Set<string>();
      attachments = lists
        .flatMap((l) => l?.items ?? [])
        // Invitations' own parts (.ics, nameless calendar data) aren't documents.
        .filter((a) => a.name && !a.mediaType.startsWith("text/calendar") && !/\.ics$/i.test(a.name))
        .filter((a) => !seen.has(a.account + a.blobId) && (seen.add(a.account + a.blobId), true))
        .sort((a, b) => b.receivedAt - a.receivedAt)
        .slice(0, 8);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  $effect(() => {
    void row;
    void load();
  });

  // Notes are saved a moment after typing stops (and when leaving).
  let timer: ReturnType<typeof setTimeout> | undefined;
  function edited() {
    typed = true;
    clearTimeout(timer);
    timer = setTimeout(save, 800);
  }
  function save() {
    clearTimeout(timer);
    void setNote(row.account, key, text, row.title, "").catch((e) => (error = toCommandError(e).message));
  }
  onDestroy(() => {
    if (typed) save();
  });

  const others = $derived((context?.attendees ?? []).filter((a) => !a.me));
  const parsed = $derived(parseNotes(text, context?.attendees ?? []));
  const mine = $derived(parsed.actions.filter((a) => !a.owner && !a.ownerName && !a.done));
  const spaceName = (id: string) => (prefs.value.spaces ?? []).find((s) => s.id === id)?.name ?? "";

  const day = $derived(
    row.allDay
      ? dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(new Date(row.startUtc * 1000))
      : `${dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(new Date(row.startUtc * 1000))} · ${timeLabel(fromUnix(row.startUtc))}–${timeLabel(fromUnix(row.endUtc))}`,
  );
  const now = Date.now() / 1000;
  const phase = $derived(now < row.startUtc ? "before" : now < row.endUtc ? "during" : "after");
  const STATUS: Record<string, string> = { accepted: "Accepted", tentative: "Maybe", declined: "Declined", "needs-action": "No answer yet" };
  const ago = (at: number) => {
    const d = Math.max(0, Math.floor((now - at) / 86_400));
    return d === 0 ? t("today") : d === 1 ? t("yesterday") : tn("{n} day ago", "{n} days ago", d);
  };

  // Tasks already made from this meeting's notes (by text), so a second click adds only new ones.
  const MADE_KEY = "tern.meetingTasks";
  const made = (): Record<string, string[]> => JSON.parse(localStorage.getItem(MADE_KEY) ?? "{}");
  async function makeTasks() {
    const done = made();
    const already = new Set(done[key] ?? []);
    const todo = mine.filter((a) => !already.has(a.text));
    if (!todo.length) return void (notice = t("Your action items are already in your tasks."));
    try {
      for (const a of todo) {
        await saveTask(row.account, { id: "", calendarId: "", title: a.text, due: null, timeZone: null, done: false, description: `Meeting: ${row.title} (${day})` });
        already.add(a.text);
      }
      done[key] = [...already];
      localStorage.setItem(MADE_KEY, JSON.stringify(done));
      notice = tn("{n} task added.", "{n} tasks added.", todo.length);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  function sendSummary() {
    save();
    const body = summaryHtml(parsed, {
      intro: t("Thanks for the meeting. A short summary:"),
      notes: t("Notes"),
      actions: t("Action items"),
      you: t("Me"),
      done: t("done"),
      thanks: t("Let me know if I missed anything."),
    });
    onSummary(
      {
        to: others.map((a) => ({ name: a.name || null, email: a.email })),
        cc: [],
        bcc: [],
        subject: t("Summary: {title}", { title: row.title }),
        bodyHtml: body,
        files: 0,
      },
      row.account,
    );
  }

  function planNext() {
    const people: EventParticipant[] = others.map((a) => ({ key: null, name: a.name, email: a.email, role: "required", status: "needs-action" }));
    onPlanNext(row.title, event?.description ?? "", people);
  }
</script>

<section class="wide-view meeting" aria-label={t("Meeting")}>
  <header class="head">
    <button class="ghost" aria-label={t("Back")} title={t("Back")} onclick={onBack}><Icon name="left" size={18} /></button>
    <div class="title">
      <p class="phase">{phase === "before" ? t("Coming up") : phase === "during" ? t("Now") : t("Finished")}</p>
      <h1>{row.title || t("(no title)")}</h1>
      <p class="facts">{day}{row.location ? ` · ${row.location}` : ""}</p>
    </div>
    {#if row.meeting}<JoinButton meeting={row.meeting} />{/if}
  </header>

  {#if error}<p class="error" role="alert">{error}</p>{/if}

  <div class="grid">
    <div class="main">
      <article class="card notes">
        <h2><Icon name="note" size={15} />{t("Notes")}</h2>
        <textarea
          bind:value={text}
          oninput={edited}
          onblur={() => typed && save()}
          rows="14"
          placeholder={t("What was said and decided…\n[ ] An action item for you\n[ ] Send the quote @Eva")}
          aria-label={t("Meeting notes")}
        ></textarea>
        <p class="hint">{t("Private, like your notes on conversations. Lines starting with [ ] are action items; @name gives one to someone.")}</p>
        {#if parsed.actions.length}
          <ul class="actions-list" aria-label={t("Action items")}>
            {#each parsed.actions as a, i (i)}
              <li class:done={a.done}>
                <Icon name={a.done ? "check" : "pin"} size={13} />
                <strong>{a.owner ? a.owner.name || a.owner.email : (a.ownerName ?? t("Me"))}</strong>
                <span>{a.text}</span>
              </li>
            {/each}
          </ul>
        {/if}
        <div class="after">
          <button disabled={!others.length || (!parsed.notes.length && !parsed.actions.length)} onclick={sendSummary}>
            <Icon name="sent" size={16} />{t("Send the summary")}
          </button>
          <button class="secondary" disabled={!mine.length} onclick={() => void makeTasks()}>
            <Icon name="check" size={16} />{mine.length ? tn("Add my {n} task", "Add my {n} tasks", mine.length) : t("No tasks for you")}
          </button>
          <button class="secondary" onclick={planNext}><Icon name="calendar" size={16} />{t("Plan the next one")}</button>
        </div>
        {#if notice}<p class="notice" role="status">{notice}</p>{/if}
      </article>

      {#if event?.description?.trim()}
        <article class="card">
          <h2><Icon name="book" size={15} />{t("Agenda")}</h2>
          <p class="description">{event.description}</p>
        </article>
      {/if}

      {#if context?.conversations.length}
        <article class="card">
          <h2><Icon name="mail" size={15} />{t("Recent mail with them")}</h2>
          {#each context.conversations as r (r.account + r.id)}
            <button class="item" onclick={() => onOpen(r)}>
              <Avatar address={r.from[0]} size={26} />
              <span class="item-body">
                <span class="item-top"><span class="who">{r.from.map((a) => a.name || a.email).join(", ")}</span><time>{shortDate(r.receivedAt)}</time></span>
                <span class="subject">{r.subject || t("(no subject)")}</span>
              </span>
            </button>
          {/each}
        </article>
      {/if}
    </div>

    <div class="side">
      <article class="card">
        <h2><Icon name="contacts" size={15} />{t("Who's coming")}</h2>
        {#if !context}
          <p class="muted">{t("Loading…")}</p>
        {:else if !context.attendees.length}
          <p class="muted">{t("Nobody else is invited.")}</p>
        {/if}
        {#each context?.attendees ?? [] as a (a.email)}
          <div class="person" class:me={a.me}>
            <Avatar address={{ name: a.name || null, email: a.email }} size={32} />
            <div class="item-body">
              <span class="item-top">
                <strong class="who">{a.name || a.email}{a.me ? ` (${t("you")})` : ""}</strong>
                {#if a.organizer}<span class="tag">{t("Organizer")}</span>
                {:else if a.status}<span class="tag" class:no={a.status === "declined"} class:yes={a.status === "accepted"}>{t(STATUS[a.status] ?? a.status)}</span>{/if}
              </span>
              {#if !a.me}
                <span class="muted small">
                  {a.last ? t("Last contact {when}", { when: ago(a.last) }) : t("No mail with them yet")}{a.conversations ? ` · ${tn("{n} conversation", "{n} conversations", a.conversations)}` : ""}
                </span>
                {#if a.waiting.length || a.spaces.length}
                  <span class="chips">
                    {#each a.waiting.slice(0, 2) as w (w.account + w.id)}
                      <button class="chip hot" onclick={() => onOpen(w)} title={w.subject}>{t("Waiting for your answer")}: {w.subject || t("(no subject)")}</button>
                    {/each}
                    {#each a.spaces as id (id)}
                      {#if spaceName(id)}<button class="chip" onclick={() => onOpenSpace(id)}><Icon name="compass" size={12} />{spaceName(id)}</button>{/if}
                    {/each}
                  </span>
                {/if}
              {/if}
            </div>
          </div>
        {/each}
      </article>

      {#if attachments.length}
        <article class="card">
          <h2><Icon name="paperclip" size={15} />{t("Their attachments")}</h2>
          {#each attachments as f (f.account + f.blobId)}
            <button class="item file" onclick={() => onOpenAttachment(f)} title={f.subject}>
              <Icon name="file" size={15} />
              <span class="subject strong">{f.name || t("(no name)")}</span>
              <time>{shortDate(f.receivedAt)}</time>
            </button>
          {/each}
        </article>
      {/if}
    </div>
  </div>
</section>

<style>
  .meeting {
    flex-direction: column;
    height: calc(var(--app-h, 100vh) - 2 * var(--pane-gap));
    box-sizing: border-box;
    overflow-y: auto;
    padding: 1.1rem 1.6rem 2rem;
  }
  .head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.8rem;
    margin-bottom: 1.1rem;
  }
  .title {
    flex: 1;
    min-width: 14rem;
  }
  .phase {
    margin: 0;
    color: var(--accent);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
  }
  h1 {
    margin: 0.1rem 0;
    font-size: var(--title-size, 1.6rem);
  }
  .facts {
    margin: 0;
    color: var(--muted);
  }
  .grid {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(16rem, 22rem);
    gap: 1rem;
    align-items: start;
  }
  .main,
  .side {
    display: grid;
    gap: 1rem;
    min-width: 0;
  }
  .card {
    min-width: 0;
    padding: 0.85rem 0.95rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card h2 {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 0 0.55rem;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  textarea {
    width: 100%;
    min-height: 14rem;
    resize: vertical;
    font: inherit;
    line-height: 1.5;
  }
  .hint,
  .muted {
    color: var(--muted);
    font-size: 0.85em;
  }
  .hint {
    margin: 0.35rem 0 0.6rem;
  }
  .small {
    font-size: 0.8em;
  }
  .actions-list {
    display: grid;
    gap: 0.25rem;
    margin: 0 0 0.6rem;
    padding: 0;
    list-style: none;
  }
  .actions-list li {
    display: flex;
    align-items: baseline;
    gap: 0.45rem;
    font-size: 0.92em;
  }
  .actions-list li.done span {
    color: var(--muted);
    text-decoration: line-through;
  }
  .after {
    display: flex;
    flex-wrap: wrap;
    gap: 0.45rem;
  }
  .after button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .notice {
    margin: 0.5rem 0 0;
    color: var(--ok, var(--accent));
  }
  .error {
    color: var(--danger);
  }
  .description {
    margin: 0;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
  }
  .item {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    width: 100%;
    min-width: 0;
    padding: 0.4rem 0.45rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .item:hover {
    background: var(--hover);
  }
  .item-body {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .item-top {
    display: flex;
    align-items: baseline;
    gap: 0.5rem;
    min-width: 0;
  }
  .who {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  time {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.8em;
  }
  .subject {
    min-width: 0;
    overflow: hidden;
    color: var(--muted);
    font-size: 0.9em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .subject.strong {
    flex: 1;
    color: var(--fg);
  }
  .person {
    display: flex;
    align-items: flex-start;
    gap: 0.6rem;
    padding: 0.45rem 0.2rem;
  }
  .person + .person {
    border-top: 1px solid color-mix(in srgb, var(--border) 60%, transparent);
  }
  .person.me {
    opacity: 0.75;
  }
  .tag {
    flex: none;
    padding: 0 0.45rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    color: var(--muted);
    font-size: 0.75em;
  }
  .tag.yes {
    border-color: color-mix(in srgb, var(--ok, #16a34a) 50%, var(--border));
    color: var(--ok, #16a34a);
  }
  .tag.no {
    border-color: color-mix(in srgb, var(--danger) 50%, var(--border));
    color: var(--danger);
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem;
    margin-top: 0.3rem;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    max-width: 100%;
    padding: 0.1rem 0.5rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--fg) 6%, transparent);
    color: var(--fg);
    font-size: 0.78em;
    font-weight: 500;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .chip.hot {
    background: color-mix(in srgb, var(--accent) 15%, transparent);
    color: var(--accent);
  }
  @media (max-width: 1000px) {
    .grid {
      grid-template-columns: minmax(0, 1fr);
    }
  }
</style>
