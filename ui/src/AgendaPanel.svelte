<script lang="ts">
  // The panel on the right of Mail: the coming week and your tasks.
  import { onDestroy } from "svelte";
  import {
    CALENDARS_CAPABILITY,
    deleteTask,
    listOccurrences,
    listTasks,
    onAppEvent,
    saveTask,
    toCommandError,
    type OccurrenceRow,
    type TaskRow,
  } from "./api";
  import { accountOf, accounts } from "./accounts.svelte";
  import { addDays, dayTitle, fromUnix, sameDay, startOfDay, timeLabel, unix, weekdayShort, ymd } from "./caltime";
  import Icon from "./Icon.svelte";
  import { dateFormat, t } from "./i18n.svelte";

  let { onOpenCalendar, onClose }: { onOpenCalendar: () => void; onClose: () => void } = $props();

  let rows = $state<OccurrenceRow[]>([]);
  let tasks = $state<TaskRow[]>([]);
  let title = $state("");
  let error = $state<string | null>(null);
  let showDone = $state(false);
  let now = $state(new Date());
  const ticker = setInterval(() => (now = new Date()), 60_000);

  const calendarAccounts = $derived(accounts.list.filter((a) => !a.sharedFrom && a.capabilities.includes(CALENDARS_CAPABILITY)));

  async function load() {
    const from = startOfDay(new Date());
    try {
      [rows, tasks] = await Promise.all([listOccurrences(unix(from), unix(addDays(from, 7))), listTasks()]);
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
  const overdue = (task: TaskRow) => !!task.due && new Date(task.due).getTime() < now.getTime();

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
    return task.due.endsWith("T00:00:00") ? day : `${day} ${timeLabel(d)}`;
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
    try {
      await saveTask(account, { id: "", calendarId: "", title, due: null, timeZone: null, done: false, description: "" });
      title = "";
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

  const several = $derived(calendarAccounts.length > 1);
  const colorOf = (account: string) => accountOf(account)?.color ?? "var(--accent)";
</script>

<aside class="agenda" aria-label={t("Calendar and tasks")}>
  <header>
    <h2>{dayTitle(now)}</h2>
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
              <button class="event" onclick={onOpenCalendar}>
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
      <form onsubmit={add}>
        <Icon name="plus" size={16} />
        <input bind:value={title} placeholder={t("Add a task")} aria-label={t("New task")} />
      </form>
    {/if}
    <div class="scroll">
    <ul class="tasks">
      {#each open as task (task.account + task.id)}
        <li style:--c={colorOf(task.account)}>
          <input type="checkbox" checked={false} aria-label={t("Done: {title}", { title: task.title })} onchange={() => toggle(task)} />
          <span class="task-title">
            {task.title}
            {#if task.due}<small class:late={overdue(task)}>{dueLabel(task)}</small>{/if}
            {#if several}<small class="acc">{accountOf(task.account)?.displayName}</small>{/if}
          </span>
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
            <li>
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

<style>
  .agenda {
    display: flex;
    flex-direction: column;
    gap: 1rem;
    min-height: 0;
    margin: 0.5rem 0.5rem 0.5rem 0;
    padding: 0.8rem 0.9rem;
    overflow: hidden;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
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
  form {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin-bottom: 0.3rem;
    color: var(--muted);
  }
  form input {
    flex: 1;
    min-width: 0;
    padding: 0.35rem 0.5rem;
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
</style>
