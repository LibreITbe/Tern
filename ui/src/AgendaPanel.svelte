<script lang="ts">
  // The panel on the right of Mail: the coming week and your tasks.
  import { onDestroy } from "svelte";
  import {
    CALENDARS_CAPABILITY,
    deleteEvent,
    deleteTask,
    listCalendars,
    listOccurrences,
    listTasks,
    onAppEvent,
    saveTask,
    toCommandError,
    type CalendarInfo,
    type OccurrenceRow,
    type TaskRow,
  } from "./api";
  import { accountOf, accounts } from "./accounts.svelte";
  import { addDays, dayTitle, fromUnix, localTimeZone, sameDay, startOfDay, timeLabel, unix, weekdayShort, ymd } from "./caltime";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import { modal } from "./dialog";
  import FolderDialog from "./FolderDialog.svelte";
  import Icon from "./Icon.svelte";
  import { MAIL_DRAG, type DraggedMail } from "./MessageList.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let {
    onOpenCalendar,
    onClose,
    onEventFrom,
    onFindMail,
  }: {
    onOpenCalendar: () => void;
    onClose: () => void;
    /** A message was dropped on "Make an event": open the editor with this. */
    onEventFrom?: (title: string, description: string) => void;
    /** Find the email a task was made from. */
    onFindMail?: (query: string) => void;
  } = $props();

  // --- Drag a message here: make a task or an event of it ---
  let dragging = $state(false);
  let dragDepth = 0;
  const isMail = (e: DragEvent) => !!e.dataTransfer?.types.includes(MAIL_DRAG);
  /** The first description line links back to the mail (plain text, readable in other apps too). */
  const MAIL_REF = /^Email: "(.*)" from (.*)$/m;
  const reference = (m: DraggedMail) => `Email: "${m.subject.replace(/"/g, "'")}" from ${m.email || m.sender}`;

  function dragEnter(e: DragEvent) {
    if (!isMail(e)) return;
    // WebKit only treats this as a drop target (copy cursor, not "not allowed")
    // when dragenter is cancelled as well as dragover.
    e.preventDefault();
    if (e.dataTransfer) e.dataTransfer.dropEffect = "copy";
    dragDepth++;
    dragging = true;
  }
  function dragLeave(e: DragEvent) {
    if (!isMail(e)) return;
    dragDepth = Math.max(0, dragDepth - 1);
    if (!dragDepth) dragging = false;
  }
  function dragOver(e: DragEvent) {
    if (!isMail(e)) return;
    e.preventDefault();
    if (e.dataTransfer) e.dataTransfer.dropEffect = "copy";
  }
  async function drop(e: DragEvent, kind: "task" | "event") {
    e.preventDefault();
    dragDepth = 0;
    dragging = false;
    let mail: DraggedMail;
    try {
      mail = JSON.parse(e.dataTransfer?.getData(MAIL_DRAG) ?? "");
    } catch {
      return;
    }
    const title = mail.subject || t("(no subject)");
    if (kind === "event") return onEventFrom?.(title, reference(mail));
    const account = calendarAccounts.find((a) => a.key === mail.account)?.key ?? calendarAccounts[0]?.key;
    if (!account) return;
    error = null;
    try {
      await saveTask(account, { id: "", calendarId: "", title, due: null, timeZone: null, done: false, description: reference(mail) });
      await load();
    } catch (err) {
      error = toCommandError(err).message;
    }
  }
  function findMail(task: TaskRow) {
    const m = task.description.match(MAIL_REF);
    if (m) onFindMail?.(`subject:"${m[1]}" from:${m[2]}`);
  }

  let rows = $state<OccurrenceRow[]>([]);
  let tasks = $state<TaskRow[]>([]);
  let calendars = $state<CalendarInfo[]>([]);
  let title = $state("");
  /** Optional due date ("YYYY-MM-DD") and time ("HH:MM") of the task being added. */
  let newDate = $state("");
  let newTime = $state("");
  let error = $state<string | null>(null);
  let showDone = $state(false);
  let now = $state(new Date());
  const ticker = setInterval(() => (now = new Date()), 60_000);

  const calendarAccounts = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(CALENDARS_CAPABILITY)));

  async function load() {
    const from = startOfDay(new Date());
    try {
      [rows, tasks, calendars] = await Promise.all([listOccurrences(unix(from), unix(addDays(from, 7))), listTasks(), listCalendars()]);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  void load();
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.calendars) void load();
  });
  onDestroy(() => {
    clearInterval(ticker);
    unlisten.then((f) => f());
  });

  const days = $derived.by(() => {
    const first = startOfDay(now);
    return Array.from({ length: 7 }, (_, i) => addDays(first, i))
      .map((d) => {
        const key = ymd(d);
        const [s, e] = [unix(d), unix(addDays(d, 1))];
        const list = rows
          .filter((r) => r.status !== "cancelled")
          .filter((r) => (r.allDay ? r.startDate! <= key && key < r.endDate! : r.startUtc < e && r.endUtc > s))
          .filter((r) => r.allDay || !sameDay(d, now) || r.endUtc * 1000 > now.getTime())
          .sort((a, b) => Number(b.allDay) - Number(a.allDay) || a.startUtc - b.startUtc);
        return { day: d, list };
      })
      .filter((d) => d.list.length);
  });

  // Open tasks by due date (undated last), then done ones.
  const dueKey = (task: TaskRow) => task.due ?? "9999";
  const open = $derived(tasks.filter((task) => !task.done).sort((a, b) => dueKey(a).localeCompare(dueKey(b)) || a.title.localeCompare(b.title)));
  const done = $derived(tasks.filter((task) => task.done));
  // A due date without a time is stored as midnight and means "that day".
  const dateOnly = (due: string) => due.endsWith("T00:00:00");
  const overdue = (task: TaskRow) =>
    !!task.due && (dateOnly(task.due) ? task.due.slice(0, 10) < ymd(now) : new Date(task.due).getTime() < now.getTime());

  /** Date and optional time fields → the task's `due` (local, in the computer's zone). */
  const toDue = (date: string, time: string): string | null => (date ? `${date}T${time ? `${time}:00` : "00:00:00"}` : null);
  function fromDue(due: string | null): { date: string; time: string } {
    if (!due) return { date: "", time: "" };
    return { date: due.slice(0, 10), time: dateOnly(due) ? "" : due.slice(11, 16) };
  }

  function dueLabel(task: TaskRow): string {
    if (!task.due) return "";
    const d = new Date(task.due);
    const day = sameDay(d, now)
      ? t("Today")
      : sameDay(d, addDays(now, 1))
        ? t("Tomorrow")
        : sameDay(d, addDays(now, -1))
          ? t("Yesterday")
          : dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(d);
    return dateOnly(task.due) ? day : `${day} ${timeLabel(d)}`;
  }

  async function toggle(task: TaskRow) {
    const was = task.done;
    task.done = !task.done; // at once; the server follows
    try {
      await saveTask(task.account, { ...task, done: task.done });
    } catch (e) {
      task.done = was;
      error = toCommandError(e).message;
    }
  }

  async function add(e: Event) {
    e.preventDefault();
    const account = calendarAccounts[0]?.key;
    if (!title.trim() || !account) return;
    error = null;
    const due = toDue(newDate, newTime);
    try {
      await saveTask(account, { id: "", calendarId: "", title: title.trim(), due, timeZone: due ? localTimeZone() : null, done: false, description: "" });
      title = "";
      newDate = "";
      newTime = "";
      await load();
    } catch (err) {
      error = toCommandError(err).message;
    }
  }

  async function remove(task: TaskRow) {
    try {
      await deleteTask(task.account, task.id);
      tasks = tasks.filter((x) => x !== task);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function update(task: TaskRow, change: Partial<TaskRow>) {
    error = null;
    await saveTask(task.account, { ...task, ...change });
    Object.assign(task, change);
  }

  // --- context menus ----------------------------------------------------------

  let menu = $state<{ x: number; y: number; label: string; items: MenuItem[] } | null>(null);
  let dialog = $state<{
    title: string;
    message?: string;
    name?: string;
    action: string;
    danger?: boolean;
    onSubmit: (name: string) => Promise<void>;
  } | null>(null);
  /** "Set due date…": the task and the fields. */
  let dueFor = $state<{ task: TaskRow; date: string; time: string; error: string | null } | null>(null);

  /** Right click (at the mouse), or the menu key / Shift+F10 (below the element). */
  function at(e: MouseEvent | KeyboardEvent, open: (x: number, y: number) => void) {
    if (e instanceof KeyboardEvent) {
      if (!(e.key === "ContextMenu" || (e.key === "F10" && e.shiftKey))) return;
      e.stopPropagation();
    }
    e.preventDefault();
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
    if (e instanceof MouseEvent && (e.clientX !== 0 || e.clientY !== 0)) open(e.clientX, e.clientY);
    else open(r.left + 24, r.bottom);
  }

  /** Own, single (not repeating) events you organise can be deleted from here. */
  function canDelete(r: OccurrenceRow): boolean {
    const own = !accountOf(r.account)?.sharedFrom;
    const writable = calendars.some((c) => c.account === r.account && c.id === r.calendarId && c.mayWrite);
    return own && writable && !r.recurring && r.myStatus === null;
  }

  function eventMenu(r: OccurrenceRow, x: number, y: number) {
    const name = r.title || t("(no title)");
    const items: MenuItem[] = [{ label: t("Open in calendar"), icon: "calendar", onSelect: onOpenCalendar }];
    if (canDelete(r)) {
      items.push({
        label: t("Delete event…"),
        icon: "trash",
        danger: true,
        onSelect: () =>
          (dialog = {
            title: t("Delete “{name}”?", { name }),
            message: t("This can't be undone."),
            action: t("Delete"),
            danger: true,
            onSubmit: async () => {
              await deleteEvent(r.account, r.eventId, null, true);
              await load();
            },
          }),
      });
    }
    menu = { x, y, label: t("Event “{name}”", { name }), items };
  }

  function taskMenu(task: TaskRow, x: number, y: number) {
    const items: MenuItem[] = [
      task.done
        ? { label: t("Mark not done"), icon: "close", onSelect: () => void toggle(task) }
        : { label: t("Mark done"), icon: "check", onSelect: () => void toggle(task) },
      { label: t("Set due date…"), icon: "clock", onSelect: () => (dueFor = { task, ...fromDue(task.due), error: null }) },
      {
        label: t("Rename…"),
        icon: "compose",
        onSelect: () =>
          (dialog = {
            title: t("Rename task"),
            name: task.title,
            action: t("Rename"),
            onSubmit: (name) => update(task, { title: name }),
          }),
      },
      { label: t("Delete"), icon: "trash", danger: true, onSelect: () => void remove(task) },
    ];
    menu = { x, y, label: t("Task “{name}”", { name: task.title }), items };
  }

  async function saveDue(e: Event, clear = false) {
    e.preventDefault();
    if (!dueFor) return;
    const { task, date, time } = dueFor;
    const due = clear ? null : toDue(date, time);
    if (!clear && !due) {
      dueFor.error = t("Choose a date.");
      return;
    }
    try {
      await update(task, { due, timeZone: due ? localTimeZone() : null });
      dueFor = null;
    } catch (err) {
      if (dueFor) dueFor.error = toCommandError(err).message;
    }
  }

  const several = $derived(calendarAccounts.length > 1);
  const colorOf = (account: string) => accountOf(account)?.color ?? "var(--accent)";
</script>

<!-- svelte-ignore a11y_no_static_element_interactions -->
<aside class="agenda" class:dragging aria-label={t("Calendar and tasks")} ondragenter={dragEnter} ondragleave={dragLeave} ondragover={dragOver}>
  {#if dragging}
    <div class="drop-zones">
      {#if onEventFrom}
        <div class="zone" role="region" aria-label={t("Make an event")} ondragenter={dragOver} ondragover={dragOver} ondrop={(e) => void drop(e, "event")}>
          <Icon name="calendar" size={22} /><span>{t("Make an event")}</span>
        </div>
      {/if}
      <div class="zone" role="region" aria-label={t("Make a task")} ondragenter={dragOver} ondragover={dragOver} ondrop={(e) => void drop(e, "task")}>
        <Icon name="check" size={22} /><span>{t("Make a task")}</span>
      </div>
    </div>
  {/if}
  <header>
    <!-- Today as a date block: big day number, weekday and month/year beside it
         (the full sentence wrapped at random places in the narrow panel). -->
    <h2 class="today" aria-label={dayTitle(now)} title={dayTitle(now)}>
      <span class="day-num" aria-hidden="true">{now.getDate()}</span>
      <span class="day-words" aria-hidden="true">
        <span class="weekday">{dateFormat({ weekday: "long" }).format(now)}</span>
        <span class="month">{dateFormat({ month: "long", year: "numeric" }).format(now)}</span>
      </span>
    </h2>
    <button class="ghost" aria-label={t("Open the calendar")}
      title={t("Open the calendar ({key})", { key: "Ctrl+2" })} onclick={onOpenCalendar}><Icon name="calendar" size={17} /></button>
    <button class="ghost" aria-label={t("Hide this panel")} title={t("Hide this panel")} onclick={onClose}><Icon name="close" size={16} /></button>
  </header>

  <section class="half" aria-labelledby="agenda-coming">
    <h3 id="agenda-coming">{t("Coming up")}</h3>
    <div class="scroll">
    {#each days as { day, list } (ymd(day))}
      <div class="day">
        <div class="day-name">{sameDay(day, now) ? t("Today") : sameDay(day, addDays(now, 1)) ? t("Tomorrow") : `${weekdayShort(day)} ${day.getDate()}`}</div>
        <ul>
          {#each list as r (r.account + r.eventId + (r.recurrenceId ?? ""))}
            <li style:--c={colorOf(r.account)}>
              <button
                class="event"
                onclick={onOpenCalendar}
                oncontextmenu={(e) => at(e, (x, y) => eventMenu(r, x, y))}
                onkeydown={(e) => at(e, (x, y) => eventMenu(r, x, y))}
              >
                <span class="bar"></span>
                <span class="time">{r.allDay ? t("All day") : timeLabel(fromUnix(r.startUtc))}</span>
                <span class="what">{r.title || t("(no title)")}{#if r.location}<small>{r.location}</small>{/if}</span>
              </button>
            </li>
          {/each}
        </ul>
      </div>
    {:else}
      <p class="empty">{t("Nothing in the next 7 days.")}</p>
    {/each}
    </div>
  </section>

  <section class="half" aria-labelledby="agenda-tasks">
    <h3 id="agenda-tasks">{t("Tasks")}</h3>
    {#if calendarAccounts.length}
      <form class="add" onsubmit={add}>
        <div class="add-row">
          <input bind:value={title} placeholder={t("Add a task")} aria-label={t("New task")} />
          <button type="submit" class="ghost add-button" disabled={!title.trim()} aria-label={t("Add task")} title={t("Add task")}>
            <Icon name="plus" size={16} />
          </button>
        </div>
        <div class="add-row due">
          <input type="date" bind:value={newDate} aria-label={t("Due date (optional)")} title={t("Due date (optional)")} />
          <input type="time" bind:value={newTime} disabled={!newDate} aria-label={t("Due time (optional)")} title={t("Due time (optional)")} />
        </div>
      </form>
    {/if}
    <div class="scroll">
    <ul class="tasks">
      {#each open as task (task.account + task.id)}
        <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
        <li style:--c={colorOf(task.account)} oncontextmenu={(e) => at(e, (x, y) => taskMenu(task, x, y))} onkeydown={(e) => at(e, (x, y) => taskMenu(task, x, y))}>
          <input type="checkbox" checked={false} aria-label={t("Done: {title}", { title: task.title })} onchange={() => toggle(task)} />
          <span class="task-title">
            {task.title}
            {#if task.due}<small class:late={overdue(task)}>{dueLabel(task)}</small>{/if}
            {#if several}<small class="acc">{accountOf(task.account)?.displayName}</small>{/if}
          </span>
          {#if onFindMail && MAIL_REF.test(task.description)}
            <button class="ghost tiny" aria-label={t("Find the email")} title={t("Find the email")} onclick={() => findMail(task)}><Icon name="mail" size={13} /></button>
          {/if}
          <button class="ghost tiny" aria-label={t("Delete {title}", { title: task.title })} title={t("Delete")} onclick={() => remove(task)}><Icon name="close" size={13} /></button>
        </li>
      {:else}
        <li class="empty">{t("No open tasks.")}</li>
      {/each}
    </ul>
    {#if done.length}
      <button class="ghost small" aria-expanded={showDone} onclick={() => (showDone = !showDone)}>{t("Completed ({n})", { n: done.length })}</button>
      {#if showDone}
        <ul class="tasks done">
          {#each done as task (task.account + task.id)}
            <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
            <li oncontextmenu={(e) => at(e, (x, y) => taskMenu(task, x, y))} onkeydown={(e) => at(e, (x, y) => taskMenu(task, x, y))}>
              <input type="checkbox" checked aria-label={t("Not done: {title}", { title: task.title })} onchange={() => toggle(task)} />
              <span class="task-title">{task.title}</span>
              <button class="ghost tiny" aria-label={t("Delete {title}", { title: task.title })} title={t("Delete")} onclick={() => remove(task)}><Icon name="close" size={13} /></button>
            </li>
          {/each}
        </ul>
      {/if}
    {/if}
    </div>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
  </section>
</aside>

{#if menu}
  <ContextMenu x={menu.x} y={menu.y} label={menu.label} items={menu.items} onClose={() => (menu = null)} />
{/if}

{#if dialog}
  <FolderDialog {...dialog} onClose={() => (dialog = null)} />
{/if}

{#if dueFor}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && (dueFor = null)} onkeydown={(e) => e.stopPropagation()}>
    <div class="box" role="dialog" aria-modal="true" aria-labelledby="due-dialog-title" use:modal={{ onClose: () => (dueFor = null) }}>
      <form onsubmit={(e) => saveDue(e)}>
        <h2 id="due-dialog-title">{t("Due date for “{name}”", { name: dueFor.task.title })}</h2>
        <div class="fields">
          <label>
            <span>{t("Date")}</span>
            <input type="date" bind:value={dueFor.date} />
          </label>
          <label>
            <span>{t("Time (optional)")}</span>
            <input type="time" bind:value={dueFor.time} disabled={!dueFor.date} />
          </label>
        </div>
        {#if dueFor.error}<p class="error" role="alert">{dueFor.error}</p>{/if}
        <div class="actions">
          <button type="submit" disabled={!dueFor.date}>{t("Save")}</button>
          {#if dueFor.task.due}
            <button type="button" class="secondary" onclick={(e) => saveDue(e, true)}>{t("Remove due date")}</button>
          {/if}
          <button type="button" class="ghost" onclick={() => (dueFor = null)}>{t("Cancel")}</button>
        </div>
      </form>
    </div>
  </div>
{/if}

<style>
  .agenda {
    display: flex;
    flex-direction: column;
    gap: 1rem;
    min-height: 0;
    margin: var(--pane-gap) var(--pane-gap) var(--pane-gap) 0;
    padding: 0.8rem 0.9rem;
    overflow: hidden;
    border: 1px solid var(--pane-border);
    border-radius: var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
  }
  /* Calendar and tasks each get half of the height and scroll on their own. */
  .half {
    display: flex;
    flex: 1 1 0;
    flex-direction: column;
    min-height: 0;
  }
  .half + .half {
    padding-top: 0.8rem;
    border-top: 1px solid var(--border);
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    margin-right: -0.5rem;
    padding-right: 0.5rem;
  }
  header {
    display: flex;
    align-items: center;
    gap: 0.2rem;
  }
  h2 {
    flex: 1;
    margin: 0;
    font-size: 1rem;
  }
  .today {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    min-width: 0;
  }
  .day-num {
    flex-shrink: 0;
    font-size: 2rem;
    font-weight: 750;
    line-height: 1;
    letter-spacing: -0.03em;
    color: var(--accent);
    font-variant-numeric: tabular-nums;
  }
  :global([data-resolved-theme="dark"]) .day-num {
    color: color-mix(in srgb, var(--accent) 60%, white);
  }
  .day-words {
    display: grid;
    min-width: 0;
    line-height: 1.2;
  }
  .day-words > span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .weekday {
    font-weight: 700;
    text-transform: capitalize;
  }
  .month {
    color: var(--muted);
    font-size: 0.82em;
    font-weight: 500;
  }
  h3 {
    margin: 0 0 0.4rem;
    font-size: 0.75rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--muted);
  }
  ul {
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .day {
    margin-bottom: 0.5rem;
  }
  .day-name {
    font-size: 0.82em;
    font-weight: 600;
    margin-bottom: 0.15rem;
  }
  .event {
    display: grid;
    grid-template-columns: 3px 4.2rem 1fr;
    gap: 0.45rem;
    align-items: start;
    width: 100%;
    padding: 0.25rem 0.3rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
    font-size: 0.86em;
  }
  .event:hover {
    background: var(--hover);
  }
  .bar {
    align-self: stretch;
    border-radius: 2px;
    background: var(--c);
  }
  .time {
    color: var(--muted);
  }
  .what small {
    display: block;
    color: var(--muted);
  }
  .add {
    display: grid;
    gap: 0.3rem;
    margin-bottom: 0.3rem;
  }
  .add-row {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .add-row input {
    flex: 1;
    min-width: 0;
    padding: 0.35rem 0.5rem;
  }
  /* Date + time under the title, lined up with it (not under the + button).
     WebKit's date/time inputs have a wide intrinsic size: a grid with
     minmax(0, …) tracks keeps them inside the panel. */
  .add-row.due {
    display: grid;
    grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr);
    margin-right: calc(16px + 0.6rem + 0.3rem);
  }
  .add-row.due input {
    width: 100%;
    max-width: 100%;
    overflow: hidden;
    font-size: 0.85em;
    padding: 0.25rem 0.4rem;
  }
  .add-button {
    padding: 0.3rem;
  }
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .box {
    width: min(24rem, 92vw);
    padding: 1.3rem 1.4rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.2s var(--ease);
  }
  .box form {
    display: grid;
    gap: 0.8rem;
  }
  .box h2 {
    font-size: 1.1rem;
  }
  .fields {
    display: flex;
    gap: 0.6rem;
  }
  .fields label {
    display: grid;
    flex: 1;
    gap: 0.3rem;
    font-size: 0.9em;
    font-weight: 500;
  }
  .box .error {
    margin: 0;
    color: var(--danger);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }
  .tasks li {
    display: flex;
    align-items: flex-start;
    gap: 0.5rem;
    padding: 0.3rem 0.2rem;
    border-bottom: 1px solid var(--border);
    font-size: 0.9em;
  }
  .tasks input {
    margin-top: 0.15rem;
    accent-color: var(--c, var(--accent));
  }
  .task-title {
    flex: 1;
    overflow-wrap: anywhere;
  }
  .task-title small {
    display: block;
    color: var(--muted);
    font-size: 0.85em;
  }
  .task-title small.late {
    color: var(--danger);
  }
  .tasks .tiny {
    padding: 0.1rem;
    opacity: 0;
  }
  .tasks li:hover .tiny,
  .tasks .tiny:focus-visible {
    opacity: 1;
  }
  .done .task-title {
    color: var(--muted);
    text-decoration: line-through;
  }
  .empty {
    color: var(--muted);
    font-size: 0.88em;
    border: 0;
  }
  .agenda {
    position: relative;
  }
  .drop-zones {
    position: absolute;
    inset: 0.5rem;
    z-index: 5;
    display: grid;
    grid-auto-rows: 1fr;
    gap: 0.5rem;
  }
  .zone {
    display: grid;
    place-content: center;
    justify-items: center;
    gap: 0.4rem;
    border: 2px dashed color-mix(in srgb, var(--accent) 60%, transparent);
    border-radius: var(--radius);
    background-color: color-mix(in srgb, var(--surface) 88%, var(--accent));
    color: var(--fg);
    font-weight: 600;
  }
  .zone:hover,
  .zone:has(:hover) {
    background-color: color-mix(in srgb, var(--surface) 75%, var(--accent));
  }
</style>
