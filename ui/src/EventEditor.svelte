<script lang="ts">
  import { modal } from "./dialog";
  // Create or edit an event. Times are wall-clock times in the event's own
  // time zone (new events: this computer's), as the server stores them.
  import {
    parseAddresses,
    saveEvent,
    toCommandError,
    type CalendarEvent,
    type CalendarInfo,
    type EventParticipant,
    type Recurrence,
  } from "./api";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import { localTimeZone } from "./caltime";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import RecipientInput from "./RecipientInput.svelte";

  let {
    account: initialAccount,
    event,
    recurrenceId = null,
    calendars,
    onSaved,
    onCancel,
  }: {
    account: string;
    event: CalendarEvent;
    /** Editing only this instance of a series. */
    recurrenceId?: string | null;
    calendars: CalendarInfo[];
    onSaved: () => void;
    onCancel: () => void;
  } = $props();

  // --- form state (from the event) -------------------------------------------------

  const pad = (n: number) => String(n).padStart(2, "0");
  /** Naive "YYYY-MM-DDTHH:MM:SS" arithmetic in seconds (wall time, no zone). */
  const naive = (s: string) => Date.UTC(+s.slice(0, 4), +s.slice(5, 7) - 1, +s.slice(8, 10), +s.slice(11, 13) || 0, +s.slice(14, 16) || 0) / 1000;
  const fromNaive = (secs: number) => {
    const d = new Date(secs * 1000);
    return `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}T${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}:00`;
  };

  // svelte-ignore state_referenced_locally
  const isNew = !event.id;
  // svelte-ignore state_referenced_locally
  const startStr = recurrenceId && !event.start ? recurrenceId : event.start;
  // svelte-ignore state_referenced_locally
  const endStr = fromNaive(naive(startStr) + Math.max(event.durationSecs, 0));

  // svelte-ignore state_referenced_locally
  let title = $state(event.title);
  // svelte-ignore state_referenced_locally
  let location = $state(event.location);
  // svelte-ignore state_referenced_locally
  let description = $state(event.description);
  // svelte-ignore state_referenced_locally
  let allDay = $state(event.allDay);
  let startDate = $state(startStr.slice(0, 10));
  let startTime = $state(startStr.slice(11, 16) || "09:00");
  // All-day: the end date is the last day (inclusive).
  // svelte-ignore state_referenced_locally
  let endDate = $state(event.allDay ? fromNaive(naive(endStr) - 86_400).slice(0, 10) : endStr.slice(0, 10));
  let endTime = $state(endStr.slice(11, 16) || "10:00");
  // svelte-ignore state_referenced_locally
  const timeZone = event.timeZone ?? localTimeZone();
  // svelte-ignore state_referenced_locally
  let busy = $state(event.busy);

  // svelte-ignore state_referenced_locally
  let repeat = $state<"none" | Recurrence["frequency"]>(event.recurrence?.frequency ?? "none");
  // svelte-ignore state_referenced_locally
  let interval = $state(event.recurrence?.interval ?? 1);
  // svelte-ignore state_referenced_locally
  let byDay = $state<string[]>(event.recurrence?.byDay ?? []);
  // svelte-ignore state_referenced_locally
  let ends = $state<"never" | "on" | "after">(event.recurrence?.count ? "after" : event.recurrence?.until ? "on" : "never");
  // svelte-ignore state_referenced_locally
  let until = $state(event.recurrence?.until ?? "");
  // svelte-ignore state_referenced_locally
  let count = $state(event.recurrence?.count ?? 10);

  // svelte-ignore state_referenced_locally
  let alerts = $state<number[]>(event.alerts.map((a) => a.minutesBefore));
  // svelte-ignore state_referenced_locally
  let participants = $state<EventParticipant[]>(structuredClone($state.snapshot(event.participants)) as EventParticipant[]);
  let inviteText = $state("");
  // svelte-ignore state_referenced_locally
  let target = $state(`${initialAccount}|${event.calendarIds[0] ?? calendars.find((c) => c.account === initialAccount && c.isDefault)?.id ?? ""}`);
  let notify = $state(true);
  let saving = $state(false);
  let error = $state<string | null>(null);

  /** Server weekday codes, Monday first; labels come from the locale (1 Jan 2024 was a Monday). */
  const WEEKDAYS = ["mo", "tu", "we", "th", "fr", "sa", "su"];
  const weekdayLabel = (i: number) => dateFormat({ weekday: "short" }).format(new Date(2024, 0, 1 + i)).slice(0, 2);
  const ALERTS = [0, 5, 10, 15, 30, 60, 120, 1440, 10080];
  function alertLabel(m: number): string {
    if (m === 0) return t("At the start");
    if (m % 10080 === 0) return tn("{n} week before", "{n} weeks before", m / 10080);
    if (m % 1440 === 0) return tn("{n} day before", "{n} days before", m / 1440);
    if (m % 60 === 0) return tn("{n} hour before", "{n} hours before", m / 60);
    return tn("{n} minute before", "{n} minutes before", m);
  }
  const STATUS_LABEL: Record<string, string> = {
    accepted: "Going",
    tentative: "Maybe",
    declined: "Not going",
    "needs-action": "Not answered",
    delegated: "Delegated",
  };
  const UNITS: Record<Recurrence["frequency"], [string, string]> = {
    daily: ["day", "days"],
    weekly: ["week", "weeks"],
    monthly: ["month", "months"],
    yearly: ["year", "years"],
  };

  const writable = $derived(calendars.filter((c) => c.mayWrite));
  const several = $derived(new Set(writable.map((c) => c.account)).size > 1);
  const attendees = $derived(participants.filter((p) => p.role !== "owner"));
  const otherZone = timeZone !== localTimeZone();

  // Keep the end after the start when the start moves.
  // svelte-ignore state_referenced_locally
  let lastStart = naive(`${startDate}T${startTime}:00`);
  function startChanged() {
    const now = naive(`${startDate}T${startTime}:00`);
    const end = naive(`${endDate}T${endTime}:00`) + (now - lastStart);
    lastStart = now;
    const s = fromNaive(end);
    endDate = s.slice(0, 10);
    endTime = s.slice(11, 16);
  }

  async function addInvitees() {
    if (!inviteText.trim()) return;
    try {
      const list = await parseAddresses(inviteText);
      for (const a of list) {
        if (participants.some((p) => p.email.toLowerCase() === a.email.toLowerCase())) continue;
        participants.push({ key: null, name: a.name ?? "", email: a.email, role: "required", status: "needs-action" });
      }
      inviteText = "";
      error = null;
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function save() {
    error = null;
    if (inviteText.trim()) await addInvitees();
    let start: string;
    let durationSecs: number;
    if (allDay) {
      start = `${startDate}T00:00:00`;
      durationSecs = naive(`${endDate}T00:00:00`) - naive(start) + 86_400;
    } else {
      start = `${startDate}T${startTime}:00`;
      durationSecs = naive(`${endDate}T${endTime}:00`) - naive(start);
    }
    if (durationSecs < 0) {
      error = t("The event ends before it starts.");
      return;
    }
    const recurrence: Recurrence | null =
      repeat === "none"
        ? null
        : {
            frequency: repeat,
            interval: Math.max(1, interval || 1),
            count: ends === "after" ? Math.max(1, count || 1) : null,
            until: ends === "on" && until ? until : null,
            byDay: repeat === "weekly" ? byDay : [],
          };
    const [account, calendarId] = target.split("|");
    const edited: CalendarEvent = {
      ...($state.snapshot(event) as CalendarEvent),
      title,
      location,
      description,
      allDay,
      start,
      durationSecs,
      timeZone: allDay ? null : timeZone,
      busy,
      alerts: alerts.map((m) => ({ key: null, minutesBefore: m })),
      participants: $state.snapshot(participants) as EventParticipant[],
      calendarIds: calendarId ? [calendarId] : event.calendarIds,
    };
    // A series' rule stays as it is when editing one instance or a custom rule.
    if (!recurrenceId && !event.recurrenceCustom) edited.recurrence = recurrence;
    saving = true;
    try {
      await saveEvent(account, edited, recurrenceId, notify && attendees.length > 0);
      onSaved();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      saving = false;
    }
  }

  /** Focus the title once the dialog is shown (autofocus isn't reliable in WebKit dialogs). */
  function focusFirst(el: HTMLInputElement) {
    requestAnimationFrame(() => el.focus());
  }

  function onKeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.stopPropagation();
      onCancel();
    } else if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
      e.preventDefault();
      void save();
    }
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onCancel()}>
  <div class="wrap" role="dialog" aria-modal="true" use:modal aria-label={isNew ? t("New event") : t("Edit event")}>
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
  <form
    class="editor"
    onkeydown={onKeydown}
    onsubmit={(e) => {
      e.preventDefault();
      void save();
    }}
  >
    <header>
      <h2>{isNew ? t("New event") : recurrenceId ? t("Edit this occurrence") : t("Edit event")}</h2>
      <button type="button" class="ghost" aria-label={t("Close")} onclick={onCancel}><Icon name="close" /></button>
    </header>

    <input class="title" bind:value={title} placeholder={t("Title")} aria-label={t("Title")} use:focusFirst />

    <div class="when">
      <label class="check"><input type="checkbox" bind:checked={allDay} />{t("All day")}</label>
      <div class="times">
        <input type="date" bind:value={startDate} aria-label={t("Start date")} onchange={startChanged} />
        {#if !allDay}<input type="time" bind:value={startTime} aria-label={t("Start time")} onchange={startChanged} />{/if}
        <span class="dash">–</span>
        <input type="date" bind:value={endDate} aria-label={t("End date")} />
        {#if !allDay}<input type="time" bind:value={endTime} aria-label={t("End time")} />{/if}
      </div>
      {#if otherZone && !allDay}<p class="hint">{t("Times in {zone}.", { zone: timeZone })}</p>{/if}
    </div>

    {#if !recurrenceId}
      <div class="row">
        <Icon name="repeat" size={17} />
        {#if event.recurrenceCustom}
          <span class="hint">{t("Repeats by a custom rule (kept as it is).")}</span>
        {:else}
          <select bind:value={repeat} aria-label={t("Repeat")}>
            <option value="none">{t("Doesn't repeat")}</option>
            <option value="daily">{t("Daily")}</option>
            <option value="weekly">{t("Weekly")}</option>
            <option value="monthly">{t("Monthly")}</option>
            <option value="yearly">{t("Yearly")}</option>
          </select>
          {#if repeat !== "none"}
            <label class="inline">{t("every")} <input type="number" min="1" max="99" bind:value={interval} aria-label={t("Interval")} />
              {tn(UNITS[repeat][0], UNITS[repeat][1], interval)}</label
            >
          {/if}
        {/if}
      </div>
      {#if repeat === "weekly" && !event.recurrenceCustom}
        <div class="row days" role="group" aria-label={t("On days")}>
          <span class="spacer-icon"></span>
          {#each WEEKDAYS as d, i (d)}
            <button
              type="button"
              class="day"
              class:on={byDay.includes(d)}
              aria-pressed={byDay.includes(d)}
              onclick={() => (byDay = byDay.includes(d) ? byDay.filter((x) => x !== d) : [...byDay, d])}>{weekdayLabel(i)}</button
            >
          {/each}
        </div>
      {/if}
      {#if repeat !== "none" && !event.recurrenceCustom}
        <div class="row">
          <span class="spacer-icon"></span>
          <select bind:value={ends} aria-label={t("Ends")}>
            <option value="never">{t("Forever")}</option>
            <option value="on">{t("Until")}</option>
            <option value="after">{t("Times")}</option>
          </select>
          {#if ends === "on"}<input type="date" bind:value={until} aria-label={t("Last day")} />{/if}
          {#if ends === "after"}<input type="number" min="1" max="999" bind:value={count} aria-label={t("Number of times")} class="num" />{/if}
        </div>
      {/if}
    {/if}

    <div class="row"><Icon name="pin" size={17} /><input bind:value={location} placeholder={t("Location")} aria-label={t("Location")} /></div>

    <div class="row top">
      <Icon name="contacts" size={17} />
      <div class="people">
        {#each attendees as p (p.email)}
          <div class="person">
            <span class="status {p.status}" title={t(STATUS_LABEL[p.status] ?? p.status)}></span>
            <span class="who">{p.name || p.email}{#if p.name}<small>{p.email}</small>{/if}</span>
            <button type="button" class="ghost tiny" aria-label={t("Remove {email}", { email: p.email })} onclick={() => (participants = participants.filter((x) => x !== p))}
              ><Icon name="close" size={13} /></button
            >
          </div>
        {/each}
        <div class="invite">
          <RecipientInput bind:value={inviteText} label={t("Invite")} onchange={() => {}} />
          <button type="button" class="secondary small" onclick={addInvitees}>{t("Invite")}</button>
        </div>
        {#if attendees.length}
          <label class="check small-text"><input type="checkbox" bind:checked={notify} />{isNew ? t("Send invitations by email") : t("Send updates by email")}</label>
        {/if}
      </div>
    </div>

    <div class="row top">
      <Icon name="bell" size={17} />
      <div class="alerts">
        {#each alerts as _, i (i)}
          <div class="alert">
            <select bind:value={alerts[i]} aria-label={t("Reminder")}>
              {#each ALERTS as m (m)}<option value={m}>{alertLabel(m)}</option>{/each}
            </select>
            <button type="button" class="ghost tiny" aria-label={t("Remove reminder")} onclick={() => alerts.splice(i, 1)}><Icon name="close" size={13} /></button>
          </div>
        {/each}
        <button type="button" class="ghost small add" onclick={() => alerts.push(10)}><Icon name="plus" size={14} />{t("Reminder")}</button>
      </div>
    </div>

    <div class="row">
      <Icon name="calendar" size={17} />
      <select bind:value={target} aria-label={t("Calendar")} disabled={!isNew && !several && writable.filter((c) => c.account === initialAccount).length < 2}>
        {#each writable.filter((c) => isNew || c.account === initialAccount) as c (c.account + c.id)}
          <option value="{c.account}|{c.id}">{c.isDefault && c.name.startsWith("Stalwart") ? t("Calendar") : c.name}{several ? ` (${accountLabel(accountOf(c.account))})` : ""}</option>
        {/each}
      </select>
      <label class="check small-text"><input type="checkbox" bind:checked={busy} />{t("Show as busy")}</label>
    </div>

    <textarea bind:value={description} rows="3" placeholder={t("Description")} aria-label={t("Description")}></textarea>

    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <footer>
      <button type="submit" disabled={saving}>{saving ? t("Saving…") : t("Save")}</button>
      <button type="button" class="secondary" onclick={onCancel}>{t("Cancel")}</button>
    </footer>
  </form>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    padding: 1.5rem;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .wrap {
    display: contents;
  }
  .editor {
    display: grid;
    gap: 0.75rem;
    width: min(36rem, 100%);
    max-height: 100%;
    overflow-y: auto;
    padding: 1.2rem 1.4rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
  }
  .title {
    font-size: 1.2rem;
    font-weight: 600;
  }
  .when {
    display: grid;
    gap: 0.4rem;
  }
  .times {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }
  .dash {
    color: var(--muted);
  }
  .row {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    color: var(--muted);
  }
  .row.top {
    align-items: flex-start;
  }
  .row.top > :global(svg) {
    margin-top: 0.55rem;
  }
  .row > input:not([type="checkbox"]),
  .row > select {
    color: var(--fg);
  }
  .row > input:not([type="checkbox"]):not(.num) {
    flex: 1;
  }
  .spacer-icon {
    width: 17px;
  }
  .inline {
    display: flex;
    align-items: center;
    gap: 0.4rem;
  }
  .inline input,
  .num {
    width: 4.5rem;
  }
  .days {
    gap: 0.3rem;
  }
  .day {
    width: 2.2rem;
    padding: 0.3rem 0;
    background: var(--surface-2);
    color: var(--fg);
    border: 1px solid var(--border);
    font-weight: 500;
  }
  .day.on {
    background: var(--accent);
    border-color: var(--accent);
    color: var(--accent-fg);
  }
  .check {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    color: var(--fg);
  }
  .check input {
    accent-color: var(--accent);
  }
  .small-text {
    font-size: 0.88em;
  }
  .people,
  .alerts {
    display: grid;
    gap: 0.35rem;
    flex: 1;
    color: var(--fg);
  }
  .person {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .status {
    width: 0.55rem;
    height: 0.55rem;
    border-radius: 50%;
    background: var(--faint);
  }
  .status.accepted {
    background: var(--ok);
  }
  .status.declined {
    background: var(--danger);
  }
  .status.tentative {
    background: #f59e0b;
  }
  .who {
    flex: 1;
    display: grid;
  }
  .who small {
    color: var(--muted);
  }
  .invite {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 0 0.3rem 0 0.5rem;
  }
  .alert {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .add {
    justify-self: start;
  }
  .tiny {
    padding: 0.15rem 0.3rem;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.88em;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.85em;
  }
  textarea {
    resize: vertical;
    font: inherit;
  }
  footer {
    display: flex;
    gap: 0.5rem;
  }
</style>
