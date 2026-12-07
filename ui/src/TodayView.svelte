<script lang="ts">
  // Mail › Today: the day at a glance. Meetings today, tasks due (or overdue),
  // unread mail from people, sent mail nobody answered, and flagged mail.
  // Everything comes from the cache, so it opens at once and works offline.
  import { onDestroy } from "svelte";
  import { listOccurrences, listTasks, listUnified, nudges, onAppEvent, saveTask, type Address, type FrequentSender, type OccurrenceRow, type Row, type TaskRow } from "./api";
  import InboxRadar from "./InboxRadar.svelte";
  import FocusTime from "./FocusTime.svelte";
  import TodayArriving from "./TodayArriving.svelte";
  import TodayBack from "./TodayBack.svelte";
  import TodayBirthdays from "./TodayBirthdays.svelte";
  import { compact } from "./compact.svelte";
  import KeepInTouch from "./KeepInTouch.svelte";
  import MoneyCard from "./MoneyCard.svelte";
  import PromiseKeeper from "./PromiseKeeper.svelte";
  import { accountOf } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { addDays, fromUnix, startOfDay, timeLabel, unix, ymd } from "./caltime";
  import { displayName, shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import { labelDef, labelName, shownLabels } from "./labels.svelte";
  import JoinButton from "./JoinButton.svelte";
  import { joinable } from "./meeting";

  let {
    onOpen,
    onPlace,
    onBills,
    onMeeting,
    onOpenMail,
    onNudge,
    onWrite,
    onOpenSpace,
    onReview,
    awaySince = null,
    onWelcome,
    onWelcomeDismiss,
    onBlockTime,
  }: {
    onOpen: (row: Row) => void;
    onPlace: (view: "unread" | "flagged") => void;
    /** Mail › Bills & renewals. */
    onBills: () => void;
    onMeeting?: (row: OccurrenceRow) => void;
    /** Open a message by id (a promise's mail). */
    onOpenMail: (to: { account: string; emailId: string; threadId: string }) => void;
    /** Reply to a message starting with a reminder. */
    onNudge: (to: { account: string; emailId: string; threadId: string }, introHtml: string) => void;
    /** A new message starting with an opener (keep in touch). */
    onWrite: (to: Address, account: string | null, introHtml: string) => void;
    onOpenSpace?: (id: string) => void;
    /** Week in review. */
    onReview: () => void;
    /** Back from being away since then (unix seconds): offer Welcome back. */
    awaySince?: number | null;
    onWelcome: () => void;
    onWelcomeDismiss: () => void;
    /** Focus time: open the event editor for this slot (no calendar: not offered). */
    onBlockTime?: (title: string, description: string, start: Date, end: Date) => void;
  } = $props();
  let arrivingCount = $state(0);
  let backCount = $state(0);
  let birthdayCount = $state(0);
  let promiseCount = $state(0);
  let touchCount = $state(0);
  let moneyCount = $state(0);
  let radarCount = $state(0);


  let now = $state(new Date());
  /** Friday afternoon and the weekend: the week is worth looking back on. */
  const reviewTime = $derived(now.getDay() === 6 || now.getDay() === 0 || (now.getDay() === 5 && now.getHours() >= 14));
  let meetings = $state<OccurrenceRow[]>([]);
  let tasks = $state<TaskRow[]>([]);
  let people = $state<Row[]>([]);
  let peopleTotal = $state(0);
  let followUps = $state<Row[]>([]);
  let flagged = $state<Row[]>([]);
  let waiting = $state<Row[]>([]);
  let frequent = $state<FrequentSender[]>([]);
  // Nudges the user waved away: per message, so a new message from them brings it back.
  const DISMISSED_KEY = "tern.nudgesDismissed";
  let dismissed = $state<string[]>(JSON.parse(localStorage.getItem(DISMISSED_KEY) ?? "[]"));
  const nudgeKey = (r: Row) => `${r.account}|${r.id}`;
  function dismiss(r: Row) {
    dismissed = [...dismissed, nudgeKey(r)].slice(-300);
    localStorage.setItem(DISMISSED_KEY, JSON.stringify(dismissed));
  }
  const shownWaiting = $derived(waiting.filter((r) => !dismissed.includes(nudgeKey(r))).slice(0, 6));
  const shownFrequent = $derived(frequent.filter((f) => !dismissed.includes(nudgeKey(f.latest))).slice(0, 4));
  const daysAgo = (at: number) => Math.max(1, Math.floor((now.getTime() / 1000 - at) / 86_400));
  let loaded = $state(false);

  async function load() {
    now = new Date();
    const day = startOfDay(now);
    const [occ, allTasks, unread, inbox, flags, nudged] = await Promise.all([
      listOccurrences(unix(day), unix(addDays(day, 1))).catch(() => []),
      listTasks().catch(() => []),
      listUnified("unread", 0, 40, "people").catch(() => null),
      listUnified("inboxes", 0, 100).catch(() => null),
      listUnified("flagged", 0, 6).catch(() => null),
      nudges().catch(() => null),
    ]);
    const today = ymd(now);
    meetings = occ
      .filter((r) => r.status !== "cancelled" && r.myStatus !== "declined")
      .sort((a, b) => Number(b.allDay) - Number(a.allDay) || a.startUtc - b.startUtc);
    tasks = allTasks.filter((x) => !x.done && x.due && x.due.slice(0, 10) <= today).sort((a, b) => a.due!.localeCompare(b.due!));
    people = (unread?.items ?? []).slice(0, 8);
    peopleTotal = unread?.total ?? people.length;
    followUps = (inbox?.items ?? []).filter((r) => r.followUp).slice(0, 5);
    flagged = (flags?.items ?? []).slice(0, 5);
    waiting = nudged?.waiting ?? [];
    frequent = nudged?.frequent ?? [];
    loaded = true;
  }
  void load();
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced") void load();
  });
  const ticker = setInterval(() => void load(), 5 * 60_000);
  // "Join" appears 10 minutes before a call: the clock moves between loads.
  const clock = setInterval(() => (now = new Date()), 30_000);
  onDestroy(() => {
    clearInterval(ticker);
    clearInterval(clock);
    unlisten.then((f) => f());
  });

  const hour = $derived(now.getHours());
  const greeting = $derived(hour < 12 ? t("Good morning") : hour < 18 ? t("Good afternoon") : t("Good evening"));
  const upcoming = $derived(meetings.filter((m) => m.allDay || m.endUtc * 1000 > now.getTime()));
  const nothing = $derived(loaded && !radarCount && !arrivingCount && !backCount && !birthdayCount && !promiseCount && !touchCount && !moneyCount && !upcoming.length && !tasks.length && !people.length && !followUps.length && !flagged.length && !shownWaiting.length && !shownFrequent.length);

  async function complete(task: TaskRow) {
    tasks = tasks.filter((x) => x !== task);
    try {
      await saveTask(task.account, { ...task, done: true });
    } catch {
      void load();
    }
  }
</script>

{#snippet mail(r: Row)}
  <button class="mail" onclick={() => onOpen(r)}>
    <Avatar address={r.from[0]} size={30} />
    <span class="mail-body">
      <span class="mail-top">
        <span class="who" class:unread={!r.seen}>{r.from.map(displayName).join(", ") || t("(no sender)")}</span>
        <time>{shortDate(r.receivedAt)}</time>
      </span>
      <span class="subject">
        {r.subject || t("(no subject)")}
        {#each shownLabels(r.labels) as k (k)}
          {@const d = labelDef(k)}
          <span class="chip" style:--lc={d.color}>{labelName(d)}</span>
        {/each}
      </span>
    </span>
  </button>
{/snippet}

<section class="wide-view today" aria-label={t("Today")}>
  <div class="scroll">
    <header>
      <button class="ghost review-link" onclick={onReview}><Icon name="chart" size={15} />{t("Week in review")}</button>
      <p class="date">{dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(now)}</p>
      <h1>{greeting}</h1>
      {#if loaded}
        <p class="summary">
          {tn("{n} meeting", "{n} meetings", upcoming.length)} · {tn("{n} task due", "{n} tasks due", tasks.length)} ·
          {tn("{n} unread from people", "{n} unread from people", peopleTotal)}
        </p>
      {/if}
    </header>

    {#if nothing}
      <div class="calm">
        <Icon name="sparkle" size={44} />
        <p>{t("Nothing needs you right now. Enjoy the quiet.")}</p>
      </div>
    {/if}

    {#if awaySince}
      <div class="welcome-banner">
        <Icon name="sparkle" size={20} />
        <span>
          <strong>{t("Welcome back!")}</strong>
          <span class="muted">{t("Tern sorted what came in since {day}: what needs you, and what got solved without you.", { day: dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(new Date(awaySince * 1000)) })}</span>
        </span>
        <button onclick={onWelcome}>{t("Catch up")}</button>
        <button class="ghost" aria-label={t("Not now")} title={t("Not now")} onclick={onWelcomeDismiss}><Icon name="close" size={15} /></button>
      </div>
    {/if}

    {#if reviewTime}
      <button class="review" onclick={onReview}>
        <Icon name="chart" size={18} />
        <span><strong>{t("Your week in review is ready")}</strong><span class="muted">{t("What happened, what's still open, and how you did compared to usual.")}</span></span>
        <Icon name="right" size={16} />
      </button>
    {/if}

    <!-- Too small to read on a phone (tablets keep it). -->
    {#if !compact.on}
      <InboxRadar bind:count={radarCount} {onOpen} onOpenMail={onOpenMail} {onMeeting} />
    {/if}

    {#if onBlockTime && !compact.on}
      <FocusTime waiting={radarCount} onBlock={onBlockTime} />
    {/if}

    {#if people.length}
      <article class="card wide people-card">
        <h2>
          <Icon name="mail" size={16} />{t("Unread from people")}
          {#if peopleTotal > people.length}
            <button class="link" onclick={() => onPlace("unread")}>{t("All {n}", { n: peopleTotal })}</button>
          {/if}
        </h2>
        <div class="mails">
          {#each people as r (r.account + r.id)}{@render mail(r)}{/each}
        </div>
      </article>
    {/if}

    <div class="grid">
      <TodayArriving bind:count={arrivingCount} onOpen={onOpenMail} />
      <TodayBack bind:count={backCount} onOpen={onOpenMail} />
      <TodayBirthdays bind:count={birthdayCount} {onWrite} />
      <PromiseKeeper bind:count={promiseCount} onOpen={onOpenMail} {onNudge} />
      <KeepInTouch bind:count={touchCount} {onWrite} {onOpenSpace} />
      <MoneyCard bind:count={moneyCount} onOpen={onOpenMail} onAll={onBills} />
      {#if upcoming.length}
        <article class="card">
          <h2><Icon name="calendar" size={16} />{t("Meetings")}</h2>
          <ul>
            {#each upcoming as m (m.account + m.eventId + (m.recurrenceId ?? ""))}
              <li class="meeting" style:--acc={accountOf(m.account)?.color}>
                <span class="when">{m.allDay ? t("All day") : timeLabel(fromUnix(m.startUtc))}</span>
                <span class="what">
                  {#if onMeeting}
                    <button class="meeting-open" title={t("Open the meeting page")} onclick={() => onMeeting(m)}>{m.title || t("(no title)")}</button>
                  {:else}
                    <strong>{m.title || t("(no title)")}</strong>
                  {/if}
                  {#if m.location}<span class="muted">{m.location}</span>{/if}
                </span>
                {#if m.meeting && joinable(m, now.getTime() / 1000)}
                  <JoinButton meeting={m.meeting} small />
                {:else if m.meeting}
                  <span class="call-mark" title={t("Video call")}><Icon name="video" size={15} /></span>
                {/if}
              </li>
            {/each}
          </ul>
        </article>
      {/if}

      {#if tasks.length}
        <article class="card">
          <h2><Icon name="check" size={16} />{t("Tasks due")}</h2>
          <ul>
            {#each tasks as task (task.account + task.id)}
              <li class="task">
                <input type="checkbox" aria-label={t("Done: {task}", { task: task.title })} onchange={() => void complete(task)} />
                <span class="what">
                  <span>{task.title}</span>
                  {#if task.due!.slice(0, 10) < ymd(now)}<span class="overdue">{t("Overdue")}</span>{/if}
                </span>
              </li>
            {/each}
          </ul>
        </article>
      {/if}

      {#if shownWaiting.length || shownFrequent.length}
        <article class="card nudges">
          <h2><Icon name="reply" size={16} />{t("Waiting for your answer")}</h2>
          <ul>
            {#each shownFrequent as f (f.email)}
              {@const who = f.name || f.email}
              {@const said = tn("{name} wrote {n} time this week", "{name} wrote {n} times this week", f.count, { name: who })}
              <li class="nudge">
                <button class="nudge-open" title={said} aria-label={said} onclick={() => onOpen(f.latest)}>
                  <Avatar address={{ name: f.name, email: f.email }} size={30} />
                  <span class="nudge-text">
                    <span class="nudge-top"><strong>{who}</strong><span class="age hot">{tn("{n}× this week", "{n}× this week", f.count)}</span></span>
                    <span class="subject">{f.latest.subject || t("(no subject)")}</span>
                  </span>
                </button>
                <button class="ghost dismiss" aria-label={t("Not needed")} title={t("Not needed")} onclick={() => dismiss(f.latest)}><Icon name="close" size={14} /></button>
              </li>
            {/each}
            {#each shownWaiting as r (nudgeKey(r))}
              {@const who = r.from[0] ? displayName(r.from[0]) : t("(no sender)")}
              {@const said = tn("You haven't answered {name} for {n} day", "You haven't answered {name} for {n} days", daysAgo(r.receivedAt), { name: who })}
              <li class="nudge">
                <button class="nudge-open" title={said} aria-label={said} onclick={() => onOpen(r)}>
                  <Avatar address={r.from[0]} size={30} />
                  <span class="nudge-text">
                    <span class="nudge-top"><strong>{who}</strong><span class="age">{tn("{n} day", "{n} days", daysAgo(r.receivedAt))}</span></span>
                    <span class="subject">{r.subject || t("(no subject)")}</span>
                  </span>
                </button>
                <button class="ghost dismiss" aria-label={t("Not needed")} title={t("Not needed")} onclick={() => dismiss(r)}><Icon name="close" size={14} /></button>
              </li>
            {/each}
          </ul>
        </article>
      {/if}

      {#if followUps.length}
        <article class="card">
          <h2><Icon name="clock" size={16} />{t("No reply yet")}</h2>
          <div class="mails">
            {#each followUps as r (r.account + r.id)}{@render mail(r)}{/each}
          </div>
        </article>
      {/if}

      {#if flagged.length}
        <article class="card">
          <h2>
            <Icon name="star" size={16} />{t("Flagged")}
            <button class="link" onclick={() => onPlace("flagged")}>{t("All")}</button>
          </h2>
          <div class="mails">
            {#each flagged as r (r.account + r.id)}{@render mail(r)}{/each}
          </div>
        </article>
      {/if}
    </div>
  </div>
</section>

<style>
  /* A module of its own (the rail's first entry): the full window height. */
  .today {
    height: calc(var(--app-h, 100vh) - 2 * var(--pane-gap));
    box-sizing: border-box;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 1.6rem 1.8rem 2rem;
  }
  header {
    margin-bottom: 1.4rem;
  }
  .date {
    margin: 0;
    color: var(--muted);
    font-weight: 600;
    text-transform: capitalize;
  }
  h1 {
    margin: 0.1rem 0 0.3rem;
    font-size: calc(var(--title-size, 1.6rem) * 1.15);
    letter-spacing: -0.02em;
  }
  .summary {
    margin: 0;
    color: var(--muted);
  }
  header {
    position: relative;
  }
  .review-link {
    position: absolute;
    top: 0;
    right: 0;
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .review {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    width: 100%;
    margin-bottom: 1rem;
    padding: 0.8rem 1rem;
    border: 1px solid color-mix(in srgb, var(--accent) 40%, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--accent) 10%, var(--surface));
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .welcome-banner {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    margin-bottom: 1rem;
    padding: 0.9rem 1rem;
    border: 1px solid color-mix(in srgb, var(--accent) 50%, var(--border));
    border-radius: var(--radius);
    background: linear-gradient(135deg, color-mix(in srgb, var(--accent) 18%, var(--surface)), color-mix(in srgb, var(--surface) 85%, transparent));
  }
  .welcome-banner > span {
    display: grid;
    flex: 1;
  }
  .welcome-banner .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .review > span {
    display: grid;
    flex: 1;
  }
  .review .muted {
    color: var(--muted);
    font-size: 0.88em;
  }
  .grid {
    display: grid;
    /* auto-fit: when there are only one or two cards they share the width. */
    grid-template-columns: repeat(auto-fit, minmax(18rem, 1fr));
    gap: 1rem;
    align-items: start;
  }
  .card {
    min-width: 0;
    padding: 0.9rem 1rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card.wide {
    grid-column: 1 / -1;
  }
  /* Outside the grid (a full-width card there keeps every column open, so
     one or two other cards couldn't share the width). */
  .people-card {
    margin-bottom: 1rem;
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 0 0.6rem;
    font-size: 0.82rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .link {
    margin-left: auto;
    padding: 0;
    background: none;
    color: var(--accent);
    font-size: 0.95em;
    text-transform: none;
    letter-spacing: 0;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.5rem;
  }
  .call-mark {
    margin-left: auto;
    color: var(--muted);
  }
  .meeting > :global(.join) {
    margin-left: auto;
    align-self: center;
  }
  .meeting {
    display: flex;
    /* A long Join label ("Deelnemen via Zoom") goes under the title instead of squeezing it. */
    flex-wrap: wrap;
    gap: 0.35rem 0.8rem;
    padding-left: 0.6rem;
    border-left: 3px solid var(--acc, var(--accent));
  }
  .meeting-open {
    /* A block, so a long title wraps like the plain text did (buttons are inline-flex). */
    display: block;
    min-width: 0;
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 700;
    text-align: start;
    justify-content: flex-start;
    white-space: normal;
  }
  .meeting-open:hover {
    color: var(--accent);
    text-decoration: underline;
  }
  .when {
    flex-shrink: 0;
    width: 3.6rem;
    color: var(--muted);
    font-variant-numeric: tabular-nums;
  }
  .what {
    display: grid;
    flex: 1 1 9rem;
    min-width: 0;
  }
  .what > * {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .muted {
    color: var(--muted);
    font-size: 0.88em;
  }
  .task {
    display: flex;
    align-items: flex-start;
    gap: 0.6rem;
  }
  .task input {
    margin-top: 0.2rem;
  }
  .overdue {
    color: var(--danger);
    font-size: 0.82em;
    font-weight: 600;
  }
  .mails {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(17rem, 1fr));
    gap: 0.2rem 0.8rem;
  }
  .mail {
    display: flex;
    align-items: center;
    gap: 0.65rem;
    min-width: 0;
    padding: 0.45rem 0.5rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
    justify-content: flex-start;
    overflow: hidden;
  }
  .mail:hover {
    background: var(--hover);
  }
  .mail-body {
    display: grid;
    /* A long sender name must shorten, not push the time over the next item. */
    grid-template-columns: minmax(0, 1fr);
    flex: 1;
    min-width: 0;
  }
  .mail-top {
    display: flex;
    gap: 0.5rem;
  }
  .who {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who.unread {
    font-weight: 700;
  }
  time {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.82em;
  }
  .subject {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.92em;
  }
  .chip {
    margin-left: 0.3rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    font-size: 0.8em;
    font-weight: 600;
    background: color-mix(in srgb, var(--lc) 18%, transparent);
    color: color-mix(in srgb, var(--lc) 75%, var(--fg));
  }
  /* Stretched over a wide row, the list takes columns. */
  .nudges ul {
    grid-template-columns: repeat(auto-fill, minmax(17rem, 1fr));
    gap: 0.2rem 0.8rem;
  }
  .nudge {
    display: flex;
    align-items: center;
    gap: 0.2rem;
  }
  .nudge-open {
    display: flex;
    flex: 1;
    align-items: center;
    gap: 0.65rem;
    min-width: 0;
    padding: 0.45rem 0.5rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
    justify-content: flex-start;
  }
  .nudge-open:hover {
    background: var(--hover);
  }
  .nudge-text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .nudge-top {
    display: flex;
    align-items: baseline;
    gap: 0.5rem;
    min-width: 0;
  }
  .nudge-top strong {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .age {
    flex: none;
    color: var(--muted);
    font-size: 0.82em;
  }
  .age.hot {
    color: var(--accent);
    font-weight: 600;
  }
  .dismiss {
    flex: none;
    padding: 0.3rem;
    color: var(--muted);
    opacity: 0.6;
  }
  .nudge:hover .dismiss,
  .dismiss:focus-visible {
    opacity: 1;
  }
  .calm {
    display: grid;
    justify-items: center;
    gap: 0.6rem;
    margin: 3rem 0;
    color: var(--muted);
  }
</style>
