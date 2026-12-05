<script lang="ts">
  import WorldClock from "./WorldClock.svelte";
  import type { EventHint } from "./api";
  import { modal } from "./dialog";
  import { onDestroy } from "svelte";
  import {
    deleteEvent,
    emptyEvent,
    exportCalendar,
    getEvent,
    saveEvent,
    importCalendarFile,
    pickCalendarFile,
    refreshSubscription,
    subscribeCalendar,
    unsubscribeCalendar,
    type CalendarImportSummary,
    type PickedCalendarFile,
    listCalendars,
    listOccurrences,
    listBirthdays,
    type BirthdayRow,
    allPromises,
    followUpsDue,
    listTasks,
    money,
    onAppEvent,
    respondEvent,
    toCommandError,
    type CalendarEvent,
    type CalendarInfo,
    type OccurrenceRow,
    type ParticipationStatus,
    parseQuickEvent,
  } from "./api";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import {
    addDays,
    DAY,
    dayTitle,
    fromUnix,
    hm,
    monthTitle,
    parseYmd,
    sameDay,
    startOfDay,
    startOfMonth,
    startOfWeek,
    timeLabel,
    unix,
    weekdayShort,
    ymd,
    localTimeZone,
    wallInZone,
  } from "./caltime";
  import ContextMenu, { type MenuItem } from "./ContextMenu.svelte";
  import EventEditor from "./EventEditor.svelte";
  import JoinButton from "./JoinButton.svelte";
  import Icon from "./Icon.svelte";
  import { displayName } from "./format";
  import { isKept } from "./promisekeep.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import { backLayer, compact } from "./compact.svelte";

  let {
    active,
    onOpenContact,
    onMeetingPage,
    onOpenMail,
  }: {
    active: boolean;
    /** A promise or follow-up in the "Due" calendar was clicked: show its mail. */
    onOpenMail?: (to: { account: string; emailId: string; threadId: string; role?: string }) => void;
    /** The meeting companion page for an event. */
    onMeetingPage?: (row: OccurrenceRow) => void;
    /** A birthday was clicked: show that contact. */
    onOpenContact?: (account: string, id: string) => void;
  } = $props();

  type View = "month" | "week" | "day" | "agenda";
  const HOUR = 48; // px per hour in the time grid

  // A phone starts on one day (a week's seven columns don't fit); agenda or month
  // stay as chosen.
  const storedView = localStorage.getItem("tern.calendarView") as View | null;
  let view = $state<View>(compact.on && (!storedView || storedView === "week") ? "day" : (storedView ?? "week"));

  // Phone layout: the side column (mini month, calendars) is a drawer.
  let drawer = $state(false);
  backLayer(() => drawer && "drawer", () => (drawer = false));
  $effect(() => localStorage.setItem("tern.calendarView", view));
  let anchor = $state(startOfDay(new Date()));
  let rows = $state<OccurrenceRow[]>([]);
  let calendars = $state<CalendarInfo[]>([]);
  let hidden = $state<string[]>(JSON.parse(localStorage.getItem("tern.hiddenCalendars") ?? "[]"));
  $effect(() => localStorage.setItem("tern.hiddenCalendars", JSON.stringify(hidden)));
  let selected = $state<OccurrenceRow | null>(null);
  let detail = $state<CalendarEvent | null>(null);
  let editing = $state<{ account: string; event: CalendarEvent; recurrenceId: string | null } | null>(null);
  let ask = $state<{ action: "edit" | "delete"; row: OccurrenceRow } | null>(null);
  let error = $state<string | null>(null);
  let busy = $state(false);
  let now = $state(new Date());
  let grid = $state<HTMLDivElement | null>(null);
  let token = 0;

  const ticker = setInterval(() => (now = new Date()), 60_000);

  // --- range and data -----------------------------------------------------------

  const range = $derived.by((): [Date, Date] => {
    switch (view) {
      case "month": {
        const first = startOfWeek(startOfMonth(anchor));
        return [first, addDays(first, 42)];
      }
      case "week": {
        const first = startOfWeek(anchor);
        return [first, addDays(first, 7)];
      }
      case "day":
        return [anchor, addDays(anchor, 1)];
      case "agenda":
        return [anchor, addDays(anchor, 30)];
    }
  });
  const days = $derived(Array.from({ length: Math.round((range[1].getTime() - range[0].getTime()) / 86_400_000) }, (_, i) => addDays(range[0], i)));

  async function load() {
    const req = ++token;
    try {
      const [occ, cals, bdays] = await Promise.all([
        listOccurrences(unix(range[0]), unix(range[1])),
        listCalendars(),
        listBirthdays(unix(range[0]), unix(range[1])).catch(() => [] as BirthdayRow[]),
      ]);
      if (req !== token) return;
      rows = occ;
      birthdays = bdays;
      calendars = cals;
    } catch (e) {
      if (req === token) error = toCommandError(e).message;
    }
    void loadDue(req);
  }

  // Things due (a computed, read-only "Due" calendar): promises (yours and
  // theirs, not kept yet), follow-up reminders on sent mail, tasks with a date.
  const DUE = "tern:due";
  type DueItem = {
    key: string;
    account: string;
    date: string;
    title: string;
    /** The mail to open, in the folder with this role (sent mail: Sent). */
    target: { account: string; emailId: string; threadId: string; role?: string } | null;
  };
  let dueItems = $state<DueItem[]>([]);
  let dueLoaded = 0;
  const short = (text: string) => (text.length > 70 ? text.slice(0, 68).trimEnd() + "…" : text);

  async function loadDue(req: number) {
    dueLoaded = Date.now();
    const [from, until] = range;
    const [follow, promises, tasks, bills] = await Promise.all([
      followUpsDue(unix(from), unix(until)).catch(() => []),
      allPromises().catch(() => []),
      listTasks().catch(() => []),
      money().catch(() => null),
    ]);
    if (req !== token) return;
    const first = ymd(from);
    const last = ymd(addDays(until, -1));
    const items: DueItem[] = [];
    for (const p of promises) {
      if (p.due === null || p.followed || isKept(p)) continue;
      const target = { account: p.account, emailId: p.emailId, threadId: p.threadId, role: p.mine ? "sent" : undefined };
      const title = p.mine
        ? t("Promised: {text}", { text: short(p.text) })
        : t("{name} promised: {text}", { name: p.from ? displayName(p.from) : t("They"), text: short(p.text) });
      items.push({ key: `promise:${p.account}:${p.emailId}:${p.text}`, account: p.account, date: ymd(new Date(p.due * 1000)), title, target });
    }
    for (const f of follow) {
      const who = f.to[0] ? displayName(f.to[0]) : "";
      items.push({
        key: `followup:${f.account}:${f.emailId}`,
        account: f.account,
        date: ymd(new Date(f.at * 1000)),
        title: who ? t("Reply from {name} due: {subject}", { name: who, subject: short(f.subject) }) : t("Reply due: {subject}", { subject: short(f.subject) }),
        target: { account: f.account, emailId: f.emailId, threadId: f.threadId, role: "sent" },
      });
    }
    const hiddenMoney: string[] = JSON.parse(localStorage.getItem("tern.moneyHidden") ?? "[]");
    for (const b of bills?.bills ?? []) {
      if (b.paid || !b.due || hiddenMoney.includes(`${b.account}|${b.emailId}`)) continue;
      const who = b.from ? displayName(b.from) : short(b.subject);
      const amount = b.amount !== null ? new Intl.NumberFormat(undefined, { style: "currency", currency: b.currency }).format(b.amount / 100) : "";
      items.push({
        key: `bill:${b.account}:${b.emailId}`,
        account: b.account,
        date: b.due,
        title: amount ? t("Pay {name}: {amount}", { name: who, amount }) : t("Pay {name}", { name: who }),
        target: { account: b.account, emailId: b.emailId, threadId: b.threadId },
      });
    }
    for (const r of bills?.renewals ?? []) {
      if (hiddenMoney.includes(`${r.account}|${r.emailId}`)) continue;
      const what = r.from ? displayName(r.from) : short(r.subject);
      items.push({
        key: `renewal:${r.account}:${r.emailId}`,
        account: r.account,
        date: r.cancelBy ?? r.date,
        title: r.cancelBy ? t("Last day to cancel: {name}", { name: what }) : t("{name} ends", { name: what }),
        target: { account: r.account, emailId: r.emailId, threadId: r.threadId },
      });
    }
    for (const task of tasks) {
      if (task.done || !task.due) continue;
      items.push({ key: `task:${task.account}:${task.id}`, account: task.account, date: task.due.slice(0, 10), title: t("Task: {title}", { title: short(task.title) }), target: null });
    }
    dueItems = items.filter((i) => i.date >= first && i.date <= last);
  }
  const dueRows = $derived(
    dueItems.map((d): OccurrenceRow => {
      const [y, m, day] = d.date.split("-").map(Number);
      const start = new Date(y, m - 1, day);
      const end = addDays(start, 1);
      return {
        account: d.account,
        calendarId: DUE,
        eventId: d.key,
        recurrenceId: d.date,
        startUtc: unix(start),
        endUtc: unix(end),
        allDay: true,
        startDate: d.date,
        endDate: ymd(end),
        title: d.title,
        location: "",
        meeting: null,
        status: "confirmed",
        recurring: false,
        myStatus: null,
      };
    }),
  );

  $effect(() => {
    void range;
    if (active) void load();
  });

  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.calendars && active) void load();
    // New mail can bring promises or change follow-ups: at most once a minute.
    else if (e.type === "synced" && e.emails && active && Date.now() - dueLoaded > 60_000) void loadDue(token);
  });
  onDestroy(() => {
    unlisten.then((f) => f());
    clearInterval(ticker);
  });

  const calKey = (account: string, id: string) => `${account}/${id}`;

  // Contacts' birthdays: a computed, read-only calendar (one for all accounts).
  const BIRTHDAYS = "tern:birthdays";
  let birthdays = $state<BirthdayRow[]>([]);
  const birthdayRows = $derived(
    birthdays.map(
      (b): OccurrenceRow => ({
        account: b.account,
        calendarId: BIRTHDAYS,
        eventId: `birthday:${b.contactId}`,
        recurrenceId: b.date,
        startUtc: b.startUtc,
        endUtc: b.endUtc,
        allDay: true,
        startDate: b.date,
        endDate: b.endDate,
        title: b.age ? t("{name} turns {age}", { name: b.name, age: b.age }) : t("{name}'s birthday", { name: b.name }),
        location: "",
        meeting: null,
        status: "confirmed",
        recurring: true,
        myStatus: null,
      }),
    ),
  );
  const shownKey = (r: OccurrenceRow) => (r.calendarId === BIRTHDAYS || r.calendarId === DUE ? r.calendarId : calKey(r.account, r.calendarId));
  const visible = $derived([...rows, ...birthdayRows, ...dueRows].filter((r) => !hidden.includes(shownKey(r)) && r.status !== "cancelled"));
  function colorOf(account: string, calendarId: string): string {
    if (calendarId === BIRTHDAYS) return "#db2777";
    if (calendarId === DUE) return "#d97706";
    const c = calendars.find((x) => x.account === account && x.id === calendarId);
    return c?.color ?? accountOf(account)?.color ?? "var(--accent)";
  }
  const several = $derived(new Set(calendars.map((c) => c.account)).size > 1);

  /** Instances on a local day (all-day by date, timed ones overlapping it). */
  function onDay(d: Date): OccurrenceRow[] {
    const key = ymd(d);
    const start = unix(d);
    const end = unix(addDays(d, 1));
    return visible.filter((r) =>
      r.allDay ? r.startDate! <= key && key < r.endDate! : r.startUtc < end && (r.endUtc > start || (r.endUtc === r.startUtc && r.startUtc >= start)),
    );
  }

  // --- navigation -------------------------------------------------------------------

  function move(step: number) {
    if (view === "month") {
      // Keep the day (clamped to the month's length), so Day/Week/Agenda don't
      // jump to the 1st afterwards; back in the current month means today.
      const first = new Date(anchor.getFullYear(), anchor.getMonth() + step, 1);
      const last = new Date(first.getFullYear(), first.getMonth() + 1, 0).getDate();
      const today = startOfDay(new Date());
      anchor =
        first.getFullYear() === today.getFullYear() && first.getMonth() === today.getMonth()
          ? today
          : new Date(first.getFullYear(), first.getMonth(), Math.min(anchor.getDate(), last));
    }
    else if (view === "week") anchor = addDays(anchor, 7 * step);
    else if (view === "day") anchor = addDays(anchor, step);
    else anchor = addDays(anchor, 30 * step);
  }

  // Phone layout: a short date, so the title keeps to one line.
  const shortDay = (d: Date) =>
    compact.on ? dateFormat({ weekday: "short", day: "numeric", month: "short", year: "numeric" }).format(d) : dayTitle(d);
  const title = $derived(
    view === "day"
      ? shortDay(anchor)
      : view === "week"
        ? monthTitle(addDays(startOfWeek(anchor), 3))
        : view === "agenda"
          ? t("From {date}", { date: shortDay(anchor) })
          : monthTitle(anchor),
  );

  // Where the time grid opens: around the current time when today is shown (a third from the
  // top, so the rest of the day is in view), else the morning.
  function startScroll(g: HTMLElement): number {
    const n = new Date();
    if (!days.some((d) => sameDay(d, n))) return 7 * HOUR;
    return Math.max(0, (n.getHours() + n.getMinutes() / 60) * HOUR - g.clientHeight / 3);
  }
  // "Today" also brings the grid back to the current time.
  function goToday() {
    anchor = startOfDay(new Date());
    const g = grid;
    if (g) requestAnimationFrame(() => requestAnimationFrame(() => (g.scrollTop = startScroll(g))));
  }
  // Scroll the time grid when it appears.
  $effect(() => {
    const g = grid;
    if (g && (view === "week" || view === "day")) requestAnimationFrame(() => (g.scrollTop = startScroll(g)));
  });
  // Built while the module was hidden, that scroll didn't take: do it once shown.
  $effect(() => {
    const g = grid;
    if (g && active && (view === "week" || view === "day")) requestAnimationFrame(() => g.scrollTop === 0 && (g.scrollTop = startScroll(g)));
  });

  // The time grid's scrollbar narrows its columns; the header and all-day rows leave the same
  // room so their columns line up (0 with overlay scrollbars).
  let scrollbar = $state(0);
  $effect(() => {
    const g = grid;
    if (!g) return;
    const measure = () => (scrollbar = g.offsetWidth - g.clientWidth);
    measure();
    const ro = new ResizeObserver(measure);
    ro.observe(g);
    return () => ro.disconnect();
  });

  function onKeydown(e: KeyboardEvent) {
    if (!active || editing || ask || importing || subscribing || unsubscribing || calMenu) return;
    if (e.key === "Escape" && drag) {
      e.preventDefault();
      cancelDrag();
      return;
    }
    const el = e.target as HTMLElement;
    if (el.isContentEditable || ["INPUT", "TEXTAREA", "SELECT"].includes(el.tagName) || e.ctrlKey || e.metaKey || e.altKey) return;
    const keys: Record<string, () => void> = {
      t: goToday,
      j: () => move(1),
      n: () => move(1),
      k: () => move(-1),
      p: () => move(-1),
      m: () => (view = "month"),
      w: () => (view = "week"),
      d: () => (view = "day"),
      a: () => (view = "agenda"),
      c: () => newEvent(),
    };
    if (e.key === "Escape" && selected) {
      selected = null;
      return;
    }
    const f = keys[e.key];
    if (f) {
      e.preventDefault();
      f();
    }
  }

  // --- time grid layout ---------------------------------------------------------------

  interface Placed {
    row: OccurrenceRow;
    top: number;
    height: number;
    col: number;
    cols: number;
  }

  /** Timed instances of a day, side by side where they overlap. */
  function layout(d: Date): Placed[] {
    const dayStart = unix(d);
    const dayEnd = unix(addDays(d, 1));
    const items = onDay(d)
      .filter((r) => !r.allDay)
      .map((r) => {
        const s = Math.max(r.startUtc, dayStart);
        const e = Math.min(Math.max(r.endUtc, r.startUtc + 15 * 60), dayEnd);
        return { row: r, s, e };
      })
      .sort((a, b) => a.s - b.s || b.e - a.e);
    const placed: Placed[] = [];
    let cluster: { item: (typeof items)[0]; col: number }[] = [];
    let clusterEnd = -1;
    const flush = () => {
      const cols = Math.max(1, ...cluster.map((c) => c.col + 1));
      for (const c of cluster) {
        placed.push({
          row: c.item.row,
          top: ((c.item.s - dayStart) / 3600) * HOUR,
          height: Math.max(((c.item.e - c.item.s) / 3600) * HOUR, 18),
          col: c.col,
          cols,
        });
      }
      cluster = [];
    };
    for (const item of items) {
      if (item.s >= clusterEnd) {
        flush();
        clusterEnd = -1;
      }
      const used = new Set(cluster.filter((c) => c.item.e > item.s).map((c) => c.col));
      let col = 0;
      while (used.has(col)) col++;
      cluster.push({ item, col });
      clusterEnd = Math.max(clusterEnd, item.e);
    }
    flush();
    return placed;
  }

  const nowTop = $derived((now.getHours() + now.getMinutes() / 60) * HOUR);

  // --- picking a time range in the grid -----------------------------------------------

  const SLOT = 15; // minutes
  const SLOT_PX = (HOUR * SLOT) / 60;
  const SLOTS = (24 * 60) / SLOT;

  /** The 15-minute slot under the mouse (empty grid only), and a range being dragged. */
  let hover = $state<{ day: string; slot: number } | null>(null);
  let drag = $state<{ day: string; date: Date; from: number; to: number; pointer: number } | null>(null);

  function slotAt(col: HTMLElement, clientY: number): number {
    const y = clientY - col.getBoundingClientRect().top;
    return Math.min(SLOTS - 1, Math.max(0, Math.floor(y / SLOT_PX)));
  }
  const onEvent = (e: Event) => !!(e.target as HTMLElement).closest(".ev");
  const slotTime = (d: Date, slot: number) => new Date(d.getFullYear(), d.getMonth(), d.getDate(), 0, slot * SLOT);
  /** Start and end (exclusive) slot of the dragged range. */
  const dragSpan = $derived(drag ? [Math.min(drag.from, drag.to), Math.max(drag.from, drag.to) + 1] : null);

  function gridDown(e: PointerEvent, d: Date) {
    // Touch keeps scrolling the grid; ranges are picked with a mouse or pen.
    if (e.button !== 0 || e.pointerType === "touch" || onEvent(e)) return;
    const col = e.currentTarget as HTMLElement;
    const slot = slotAt(col, e.clientY);
    col.setPointerCapture(e.pointerId);
    drag = { day: ymd(d), date: d, from: slot, to: slot, pointer: e.pointerId };
    hover = null;
    e.preventDefault(); // no text selection while dragging
  }

  function gridMove(e: PointerEvent, d: Date) {
    const col = e.currentTarget as HTMLElement;
    const slot = slotAt(col, e.clientY);
    if (drag) {
      if (drag.pointer === e.pointerId) drag.to = slot;
      return;
    }
    hover = onEvent(e) ? null : { day: ymd(d), slot };
  }

  function gridUp(e: PointerEvent) {
    const r = drag;
    if (!r || r.pointer !== e.pointerId) return;
    drag = null;
    // A plain click (still in the same slot) picks nothing; a double click creates an event.
    if (r.from === r.to) return;
    const from = Math.min(r.from, r.to);
    const to = Math.max(r.from, r.to) + 1;
    newEvent(slotTime(r.date, from), false, (to - from) * SLOT * 60);
  }

  function cancelDrag() {
    // A touch pick (pointer -1) is ended by its own touch events: the webview
    // cancels the pointer as soon as it sees a long press.
    if (drag?.pointer !== -1) drag = null;
  }

  // Touch (the mouse keeps click-drag and double click): a tap on an empty spot
  // opens a new event at that half hour; a long press and then a drag picks a range
  // (a plain drag keeps scrolling the grid).
  const LONG_PRESS = 450;
  function touchGrid(node: HTMLElement, day: Date) {
    let current = day;
    let start: { x: number; y: number; at: number } | null = null;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let picking = false;
    const reset = () => {
      clearTimeout(timer);
      start = null;
      picking = false;
    };
    const onStart = (e: TouchEvent) => {
      if (e.touches.length !== 1 || onEvent(e)) return reset();
      const p = e.touches[0];
      start = { x: p.clientX, y: p.clientY, at: Date.now() };
      timer = setTimeout(() => {
        if (!start) return;
        picking = true;
        const slot = slotAt(node, start.y);
        drag = { day: ymd(current), date: current, from: slot, to: slot, pointer: -1 };
        navigator.vibrate?.(15);
      }, LONG_PRESS);
    };
    const onMove = (e: TouchEvent) => {
      if (!start) return;
      const p = e.touches[0];
      if (picking) {
        e.preventDefault(); // pick, don't scroll
        if (drag) drag.to = slotAt(node, p.clientY);
      } else if (Math.hypot(p.clientX - start.x, p.clientY - start.y) > 10) {
        reset(); // scrolling (or swiping)
      }
    };
    const onEnd = (e: TouchEvent) => {
      const s = start;
      const wasPicking = picking;
      reset();
      if (wasPicking) {
        e.preventDefault();
        const r = drag;
        drag = null;
        if (!r) return;
        const from = Math.min(r.from, r.to);
        const to = Math.max(r.from, r.to) + 1;
        newEvent(slotTime(r.date, from), false, (to - from) * SLOT * 60);
      } else if (s && Date.now() - s.at < LONG_PRESS) {
        e.preventDefault(); // no click afterwards
        const slot = slotAt(node, s.y);
        newEvent(slotTime(current, slot - (slot % 2)));
      }
    };
    const onCancel = () => {
      if (picking) drag = null;
      reset();
    };
    node.addEventListener("touchstart", onStart, { passive: true });
    node.addEventListener("touchmove", onMove, { passive: false });
    node.addEventListener("touchend", onEnd, { passive: false });
    node.addEventListener("touchcancel", onCancel);
    return {
      update(next: Date) {
        current = next;
      },
      destroy() {
        reset();
        node.removeEventListener("touchstart", onStart);
        node.removeEventListener("touchmove", onMove);
        node.removeEventListener("touchend", onEnd);
        node.removeEventListener("touchcancel", onCancel);
      },
    };
  }

  /** Touch: a quick horizontal swipe goes to the next or previous day/week/month. */
  function swipeNav(node: HTMLElement) {
    let start: { x: number; y: number; at: number } | null = null;
    const onStart = (e: TouchEvent) => {
      const p = e.touches[0];
      start = e.touches.length === 1 ? { x: p.clientX, y: p.clientY, at: Date.now() } : null;
    };
    const onEnd = (e: TouchEvent) => {
      const s = start;
      start = null;
      if (!s || drag || evDrag || editing) return;
      const p = e.changedTouches[0];
      const dx = p.clientX - s.x;
      const dy = p.clientY - s.y;
      if (Math.abs(dx) > 70 && Math.abs(dx) > 2 * Math.abs(dy) && Date.now() - s.at < 700) move(dx < 0 ? 1 : -1);
    };
    node.addEventListener("touchstart", onStart, { passive: true });
    node.addEventListener("touchend", onEnd, { passive: true });
    return {
      destroy() {
        node.removeEventListener("touchstart", onStart);
        node.removeEventListener("touchend", onEnd);
      },
    };
  }

  // --- moving and resizing events (week and day views) --------------------------------
  /** An event being dragged: moved (also to another day) or made longer/shorter by its bottom edge. */
  let evDrag = $state<{
    row: OccurrenceRow;
    mode: "move" | "resize";
    pointer: number;
    x0: number;
    y0: number;
    moved: boolean;
    slots: number;
    /** The day column under the pointer (moving). */
    day: string;
    from: string;
  } | null>(null);
  /** The click that ends a drag must not open the event. */
  let dragged = false;

  /** Only my own events in calendars I may change (not invitations, birthdays or all-day events). */
  const canDrag = (r: OccurrenceRow) =>
    !r.allDay && r.calendarId !== BIRTHDAYS && r.myStatus === null && !!calendars.find((c) => c.account === r.account && c.id === r.calendarId)?.mayWrite;

  function evDown(e: PointerEvent, r: OccurrenceRow, d: Date) {
    if (e.button !== 0 || e.pointerType === "touch" || !canDrag(r)) return;
    const el = e.currentTarget as HTMLElement;
    const mode = e.clientY > el.getBoundingClientRect().bottom - 7 ? "resize" : "move";
    el.setPointerCapture(e.pointerId);
    evDrag = { row: r, mode, pointer: e.pointerId, x0: e.clientX, y0: e.clientY, moved: false, slots: 0, day: ymd(d), from: ymd(d) };
    e.stopPropagation();
  }

  function evMove(e: PointerEvent) {
    const g = evDrag;
    if (!g || g.pointer !== e.pointerId) return;
    if (!g.moved && Math.hypot(e.clientX - g.x0, e.clientY - g.y0) < 5) return;
    g.moved = true;
    g.slots = Math.round((e.clientY - g.y0) / SLOT_PX);
    if (g.mode === "move") {
      const col = document.elementFromPoint(e.clientX, e.clientY)?.closest<HTMLElement>("[data-day]");
      if (col?.dataset.day) g.day = col.dataset.day;
    }
  }

  /** The new start and end (unix seconds) of the dragged event. */
  function dragTimes(g: NonNullable<typeof evDrag>): [number, number] {
    const r = g.row;
    if (g.mode === "resize") return [r.startUtc, Math.max(r.startUtc + SLOT * 60, r.endUtc + g.slots * SLOT * 60)];
    const start = fromUnix(r.startUtc);
    const days = Math.round((parseYmd(g.day).getTime() - parseYmd(g.from).getTime()) / 86_400_000);
    start.setDate(start.getDate() + days);
    start.setMinutes(start.getMinutes() + g.slots * SLOT);
    const s = unix(start);
    return [s, s + (r.endUtc - r.startUtc)];
  }

  async function evUp(e: PointerEvent) {
    const g = evDrag;
    if (!g || g.pointer !== e.pointerId) return;
    evDrag = null;
    if (!g.moved) return;
    dragged = true;
    setTimeout(() => (dragged = false), 0);
    const [start, end] = dragTimes(g);
    if (start === g.row.startUtc && end === g.row.endUtc) return;
    const r = g.row;
    busy = true;
    try {
      const ev = await getEvent(r.account, r.eventId);
      if (!ev) return;
      const tz = ev.timeZone ?? localTimeZone();
      ev.start = wallInZone(start, tz) + ":00";
      ev.durationSecs = end - start;
      // A repeating event: only this occurrence. Invited people hear about the change.
      await saveEvent(r.account, ev, r.recurring ? r.recurrenceId : null, ev.participants.length > 0);
      await load();
    } catch (err) {
      error = toCommandError(err).message;
    } finally {
      busy = false;
    }
  }

  /** Where the dragged event lands in a day column (top and height in px). */
  function dragBox(d: Date): { top: number; height: number; label: string } | null {
    const g = evDrag;
    if (!g?.moved) return null;
    const [start, end] = dragTimes(g);
    const s = fromUnix(start);
    if (ymd(s) !== ymd(d)) return null;
    const top = ((s.getHours() * 60 + s.getMinutes()) / 60) * HOUR;
    return { top, height: Math.max(SLOT_PX, ((end - start) / 3600) * HOUR), label: `${timeLabel(s)} – ${timeLabel(fromUnix(end))}` };
  }

  // --- events -------------------------------------------------------------------------

  async function open(r: OccurrenceRow) {
    // Birthdays aren't events: they belong to the contact.
    if (r.calendarId === BIRTHDAYS) return void onOpenContact?.(r.account, r.eventId.slice("birthday:".length));
    // Due items belong to their mail (tasks live in the side panel and Today).
    if (r.calendarId === DUE) {
      const target = dueItems.find((d) => d.key === r.eventId)?.target;
      if (target) onOpenMail?.(target);
      return;
    }
    selected = r;
    detail = null;
    error = null;
    detail = await getEvent(r.account, r.eventId).catch(() => null);
  }

  function defaultTarget(): { account: string; calendarId: string } | null {
    const writable = calendars.filter((c) => c.mayWrite && !hidden.includes(calKey(c.account, c.id)));
    const pick = writable.find((c) => c.isDefault) ?? writable[0] ?? calendars.find((c) => c.mayWrite);
    return pick ? { account: pick.account, calendarId: pick.id } : null;
  }

  /** Opened from elsewhere before the calendar was ever shown: its calendars aren't loaded yet. */
  async function ensureCalendars() {
    if (calendars.length) return;
    try {
      calendars = await listCalendars();
    } catch {
      // newEvent reports "no calendar" below.
    }
  }

  /** A new event in the default calendar (command palette). */
  /** Show an event (from the palette): its day, and its details. */
  export function showEvent(r: OccurrenceRow) {
    anchor = startOfDay(new Date(r.startUtc * 1000));
    void open(r);
  }

  export async function startNewEvent() {
    await ensureCalendars();
    error = null;
    newEvent();
  }
  /** A new event from an email (dragged onto Mail's side panel): title and a reference. */
  // Quick add: the sentence becomes a prefilled event; the editor opens to confirm it.
  let quickText = $state("");
  async function quickAdd(ev: SubmitEvent) {
    ev.preventDefault();
    const text = quickText.trim();
    if (!text) return;
    await ensureCalendars();
    error = null;
    try {
      const q = await parseQuickEvent(text);
      const start = new Date(q.start);
      const secs = Math.max(15 * 60, Math.round((new Date(q.end).getTime() - start.getTime()) / 1000));
      newEvent(start, q.allDay, q.allDay ? undefined : secs);
      if (editing) editing = { ...editing, event: { ...editing.event, title: q.title || text, location: q.location ?? "" } };
      quickText = "";
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  /** A new event prefilled from a mail (drag onto the side panel, a smart card). */
  export async function startEventFrom(title: string, description: string, when?: EventHint) {
    await ensureCalendars();
    error = null;
    if (when?.start) {
      const secs = when.end ? Math.round((when.end.getTime() - when.start.getTime()) / 1000) : 0;
      newEvent(when.start, !!when.allDay, when.allDay ? undefined : Math.max(15 * 60, secs || 3600));
      if (when.allDay && editing && secs > DAY) editing = { ...editing, event: { ...editing.event, durationSecs: Math.round(secs / DAY) * DAY } };
    } else newEvent();
    if (editing)
      editing = {
        ...editing,
        event: {
          ...editing.event,
          title,
          description,
          location: when?.location ?? editing.event.location,
          participants: when?.participants?.length ? when.participants : editing.event.participants,
        },
      };
  }

  function newEvent(at?: Date, allDay = false, durationSecs?: number) {
    const target = defaultTarget();
    if (!target) {
      error = t("There's no calendar to add events to.");
      return;
    }
    let start = at;
    if (!start) {
      const base = view === "month" || view === "agenda" ? anchor : new Date();
      start = sameDay(base, new Date()) ? new Date() : new Date(base.getFullYear(), base.getMonth(), base.getDate(), 9);
      start.setMinutes(0, 0, 0);
      if (sameDay(base, new Date())) start.setHours(start.getHours() + 1);
    }
    const ev = emptyEvent();
    ev.start = `${ymd(start)}T${hm(start)}:00`;
    ev.allDay = allDay;
    if (allDay) ev.durationSecs = DAY;
    else if (durationSecs) ev.durationSecs = durationSecs;
    ev.calendarIds = [target.calendarId];
    editing = { account: target.account, event: ev, recurrenceId: null };
  }

  /** The detail's Edit / Delete: repeating events ask which ones first. */
  function edit(r: OccurrenceRow, scope?: "one" | "all") {
    if (!detail) return;
    if (r.recurring && !scope) {
      ask = { action: "edit", row: r };
      return;
    }
    ask = null;
    const one = scope === "one" ? r.recurrenceId : null;
    editing = { account: r.account, event: structuredClone($state.snapshot(detail)) as CalendarEvent, recurrenceId: one };
    if (one && editing) {
      // This instance, in the event's own time zone (its recurrence id is its local start).
      editing.event.start = r.allDay ? `${r.startDate}T00:00:00` : r.recurrenceId!;
      editing.event.durationSecs = r.endUtc - r.startUtc;
    }
    selected = null;
  }

  async function remove(r: OccurrenceRow, scope?: "one" | "all") {
    if (r.recurring && !scope) {
      ask = { action: "delete", row: r };
      return;
    }
    ask = null;
    busy = true;
    try {
      const organizerIsMe = !detail?.organizer || r.myStatus === null;
      await deleteEvent(r.account, r.eventId, scope === "one" ? r.recurrenceId : null, organizerIsMe);
      selected = null;
      await load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  async function respond(r: OccurrenceRow, status: ParticipationStatus) {
    busy = true;
    try {
      await respondEvent(r.account, r.eventId, status);
      selected = { ...r, myStatus: status };
      await load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  function when(r: OccurrenceRow): string {
    if (r.allDay) {
      const first = parseYmd(r.startDate!);
      const last = addDays(parseYmd(r.endDate!), -1);
      return sameDay(first, last) ? t("{day} · all day", { day: dayTitle(first) }) : `${dayTitle(first)} – ${dayTitle(last)}`;
    }
    const s = fromUnix(r.startUtc);
    const e = fromUnix(r.endUtc);
    return sameDay(s, e)
      ? `${dayTitle(s)} · ${timeLabel(s)} – ${timeLabel(e)}`
      : `${dayTitle(s)} ${timeLabel(s)} – ${dayTitle(e)} ${timeLabel(e)}`;
  }

  const STATUS_LABEL: Record<string, string> = {
    accepted: "Going",
    tentative: "Maybe",
    declined: "Not going",
    "needs-action": "Not answered",
    delegated: "Delegated",
  };

  /** Stalwart's default "Stalwart Calendar (address)" reads as just "Calendar". */
  const calName = (c: CalendarInfo | undefined) =>
    !c ? t("Calendar") : c.isDefault && c.name.startsWith("Stalwart") ? t("Calendar") : c.name;

  function toggle(c: CalendarInfo) {
    const k = calKey(c.account, c.id);
    hidden = hidden.includes(k) ? hidden.filter((x) => x !== k) : [...hidden, k];
  }

  // --- import, export, subscriptions --------------------------------------------

  let calMenu = $state<{ x: number; y: number; label: string; items: MenuItem[] } | null>(null);
  let importing = $state<{ target: string; file: PickedCalendarFile | null; done: CalendarImportSummary | null; busy: boolean; error: string | null } | null>(null);
  let subscribing = $state<{ account: string; url: string; name: string; done: CalendarImportSummary | null; busy: boolean; error: string | null } | null>(null);
  let unsubscribing = $state<CalendarInfo | null>(null);
  let notice = $state<string | null>(null);

  /** Own accounts' calendars (imports, subscriptions: not shared ones). */
  const own = (c: CalendarInfo) => !accountOf(c.account)?.sharedFrom;
  const importTargets = $derived(calendars.filter((c) => c.mayWrite && own(c)));
  const ownAccounts = $derived([...new Set(calendars.filter(own).map((c) => c.account))]);

  function summaryText(s: CalendarImportSummary): string {
    const parts = [
      tn("{n} event added", "{n} events added", s.created),
      tn("{n} updated", "{n} updated", s.updated),
      tn("{n} already up to date", "{n} already up to date", s.unchanged),
    ];
    if (s.deleted) parts.push(tn("{n} removed", "{n} removed", s.deleted));
    if (s.skipped) parts.push(tn("{n} skipped", "{n} skipped", s.skipped));
    if (s.failed) parts.push(tn("{n} refused by the server", "{n} refused by the server", s.failed));
    return parts.join(" · ");
  }

  function startImport() {
    const d = importTargets.find((c) => c.isDefault) ?? importTargets[0];
    if (!d) {
      error = t("There's no calendar to add events to.");
      return;
    }
    importing = { target: `${d.account}|${d.id}`, file: null, done: null, busy: false, error: null };
  }

  async function chooseImportFile() {
    if (!importing) return;
    importing.error = null;
    try {
      const f = await pickCalendarFile();
      if (f && importing) importing.file = f;
    } catch (e) {
      if (importing) importing.error = toCommandError(e).message;
    }
  }

  async function runImport() {
    if (!importing?.file) return;
    const [account, id] = importing.target.split("|");
    importing.busy = true;
    importing.error = null;
    try {
      importing.done = await importCalendarFile(account, id, importing.file.token);
      void load();
    } catch (e) {
      if (importing) importing.error = toCommandError(e).message;
    } finally {
      if (importing) importing.busy = false;
    }
  }

  function startSubscribe() {
    const account = ownAccounts[0];
    if (!account) {
      error = t("There's no calendar to add events to.");
      return;
    }
    subscribing = { account, url: "", name: "", done: null, busy: false, error: null };
  }

  async function runSubscribe() {
    if (!subscribing || !subscribing.url.trim()) return;
    subscribing.busy = true;
    subscribing.error = null;
    try {
      const r = await subscribeCalendar(subscribing.account, subscribing.url, subscribing.name.trim() || null, null);
      if (subscribing) subscribing.done = r.summary;
      void load();
    } catch (e) {
      if (subscribing) subscribing.error = toCommandError(e).message;
    } finally {
      if (subscribing) subscribing.busy = false;
    }
  }

  async function runExport(c: CalendarInfo) {
    try {
      const path = await exportCalendar(c.account, c.id);
      if (path) notice = t("Saved as {path}", { path });
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function runRefresh(c: CalendarInfo) {
    notice = t("Refreshing {name}…", { name: calName(c) });
    try {
      const s = await refreshSubscription(c.account, c.id);
      notice = `${calName(c)}: ${summaryText(s)}`;
      void load();
    } catch (e) {
      notice = null;
      error = toCommandError(e).message;
    }
  }

  async function runUnsubscribe() {
    const c = unsubscribing;
    if (!c) return;
    busy = true;
    try {
      await unsubscribeCalendar(c.account, c.id);
      unsubscribing = null;
      hidden = hidden.filter((k) => k !== calKey(c.account, c.id));
      void load();
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }

  function openCalMenu(e: MouseEvent, c: CalendarInfo) {
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
    const items: MenuItem[] = [{ label: t("Export…"), icon: "download", onSelect: () => void runExport(c) }];
    if (c.subscription && own(c)) {
      items.push({ label: t("Refresh now"), icon: "refresh", onSelect: () => void runRefresh(c) });
      items.push({ label: t("Unsubscribe…"), icon: "trash", danger: true, onSelect: () => (unsubscribing = c) });
    }
    calMenu = { x: r.left, y: r.bottom + 4, label: calName(c), items };
  }

  // Mini month for the sidebar.
  let miniMonth = $state(startOfMonth(new Date()));
  $effect(() => {
    miniMonth = startOfMonth(anchor);
  });
  const miniDays = $derived(Array.from({ length: 42 }, (_, i) => addDays(startOfWeek(miniMonth), i)));
  const busyDays = $derived(new Set(visible.flatMap((r) => (r.allDay ? [r.startDate!] : [ymd(fromUnix(r.startUtc))]))));
</script>

<svelte:window onkeydown={onKeydown} />

<div class="layout" class:drawer-open={compact.on && drawer}>
  {#if compact.on && drawer}
    <button class="drawer-backdrop" aria-label={t("Close the list of calendars")} onclick={() => (drawer = false)}></button>
  {/if}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_noninteractive_element_interactions -->
  <aside class="side" onclick={(e) => (e.target as Element).closest("button") && (drawer = false)}>
    <h2>{t("Calendar")}</h2>
    <button class="new" onclick={() => newEvent()} title={t("New event (c)")}><Icon name="plus" size={17} />{t("New event")}</button>
    <div class="mini">
      <div class="mini-head">
        <button class="ghost tiny" aria-label={t("Previous month")} onclick={() => (miniMonth = new Date(miniMonth.getFullYear(), miniMonth.getMonth() - 1, 1))}><Icon name="left" size={14} /></button>
        <span>{monthTitle(miniMonth)}</span>
        <button class="ghost tiny" aria-label={t("Next month")} onclick={() => (miniMonth = new Date(miniMonth.getFullYear(), miniMonth.getMonth() + 1, 1))}><Icon name="right" size={14} /></button>
      </div>
      <div class="mini-grid">
        {#each miniDays.slice(0, 7) as d (ymd(d))}<span class="wd">{weekdayShort(d).slice(0, 2)}</span>{/each}
        {#each miniDays as d (ymd(d))}
          <button
            class="md"
            class:other={d.getMonth() !== miniMonth.getMonth()}
            class:today={sameDay(d, now)}
            class:chosen={sameDay(d, anchor)}
            class:has={busyDays.has(ymd(d))}
            onclick={() => (anchor = d)}>{d.getDate()}</button
          >
        {/each}
      </div>
    </div>
    <div class="cals">
      {#each calendars as c (c.account + c.id)}
        {@const first = calendars.find((x) => x.account === c.account) === c}
        {#if several && first}<div class="acc">{accountLabel(accountOf(c.account))}</div>{/if}
        <div class="cal-row">
          <label class="cal" style:--c={colorOf(c.account, c.id)} title={c.subscription ?? undefined}>
            <input type="checkbox" checked={!hidden.includes(calKey(c.account, c.id))} onchange={() => toggle(c)} />
            <span class="sw"></span>
            <span class="name">{calName(c)}</span>
            {#if c.subscription}<span class="feed" title={t("Subscribed: read-only, refreshed every 12 hours")}><Icon name="cloud" size={13} /></span>{/if}
          </label>
          <button class="ghost tiny cal-more" aria-label={t("More for {name}", { name: calName(c) })} onclick={(e) => openCalMenu(e, c)}><Icon name="more" size={14} /></button>
        </div>
      {/each}
      {#if birthdays.length || hidden.includes(BIRTHDAYS)}
        <div class="cal-row">
          <label class="cal" style:--c={colorOf("", BIRTHDAYS)} title={t("From your contacts (read-only)")}>
            <input type="checkbox" checked={!hidden.includes(BIRTHDAYS)} onchange={() => (hidden = hidden.includes(BIRTHDAYS) ? hidden.filter((x) => x !== BIRTHDAYS) : [...hidden, BIRTHDAYS])} />
            <span class="sw"></span>
            <span class="name">{t("Birthdays")}</span>
          </label>
        </div>
      {/if}
      {#if dueItems.length || hidden.includes(DUE)}
        <div class="cal-row">
          <label class="cal" style:--c={colorOf("", DUE)} title={t("Promises, bills, renewals, follow-up reminders and tasks from your mail (read-only)")}>
            <input type="checkbox" checked={!hidden.includes(DUE)} onchange={() => (hidden = hidden.includes(DUE) ? hidden.filter((x) => x !== DUE) : [...hidden, DUE])} />
            <span class="sw"></span>
            <span class="name">{t("Due")}</span>
          </label>
        </div>
      {/if}
    </div>
    <WorldClock />
    <div class="cal-tools">
      <button class="ghost" onclick={startImport}><Icon name="upload" size={15} />{t("Import events…")}</button>
      <button class="ghost" onclick={startSubscribe}><Icon name="cloud" size={15} />{t("Subscribe to calendar…")}</button>
    </div>
    {#if notice}<p class="notice" role="status">{notice}<button class="ghost tiny" aria-label={t("Close")} onclick={() => (notice = null)}><Icon name="close" size={12} /></button></p>{/if}
  </aside>

  <section class="main" aria-label={t("Calendar")} use:swipeNav>
    <header class="bar">
      {#if compact.on}
        <button class="ghost drawer-button" aria-label={t("Calendars")} title={t("Calendars")} onclick={() => (drawer = true)}>
          <Icon name="menu" size={20} />
        </button>
      {/if}
      <button class="secondary today-button" onclick={goToday} title={t("Today (t)")}>{t("Today")}</button>
      <button class="ghost" aria-label={t("Previous")} title={t("Previous (k)")} onclick={() => move(-1)}><Icon name="left" /></button>
      <button class="ghost" aria-label={t("Next")} title={t("Next (j)")} onclick={() => move(1)}><Icon name="right" /></button>
      <h1>{title}</h1>
      {#if compact.on}<span class="row-break"></span>{/if}
      <form class="quick-add" onsubmit={quickAdd}>
        <Icon name="plus" size={15} />
        <input
          bind:value={quickText}
          placeholder={t("Quick add: lunch with Carol friday 12:30")}
          aria-label={t("Quick add an event")}
          title={t("Type what and when, e.g. “Dentist tomorrow at 3 for 30 min”, then Enter")}
        />
      </form>
      <div class="segmented views" role="radiogroup" aria-label={t("View")}>
        {#each [["day", "Day"], ["week", "Week"], ["month", "Month"], ["agenda", "Agenda"]] as [v, l] (v)}
          <button role="radio" aria-checked={view === v} onclick={() => (view = v as View)}>{t(l)}</button>
        {/each}
      </div>
    </header>
    {#if error}<p class="error pad" role="alert">{error}</p>{/if}

    {#if view === "month"}
      <div class="month">
        {#each days.slice(0, 7) as d (ymd(d))}<div class="mh">{weekdayShort(d)}</div>{/each}
        {#each days as d (ymd(d))}
          {@const list = onDay(d)}
          <!-- svelte-ignore a11y_no_static_element_interactions -->
          <div class="cell" class:other={d.getMonth() !== anchor.getMonth()} class:today={sameDay(d, now)} ondblclick={() => newEvent(new Date(d.getFullYear(), d.getMonth(), d.getDate(), 9))}>
            <button class="num" onclick={() => ((anchor = d), (view = "day"))}>{d.getDate()}</button>
            {#each list.slice(0, 3) as r (r.account + r.eventId + (r.recurrenceId ?? ""))}
              <button class="chip" class:all={r.allDay} class:pending={r.myStatus === "needs-action"} style:--c={colorOf(r.account, r.calendarId)} onclick={() => open(r)}>
                {#if !r.allDay}<span class="t">{timeLabel(fromUnix(r.startUtc))}</span>{/if}{r.title || t("(no title)")}
              </button>
            {/each}
            {#if list.length > 3}<button class="more" onclick={() => ((anchor = d), (view = "day"))}>{t("+{n} more", { n: list.length - 3 })}</button>{/if}
          </div>
        {/each}
      </div>
    {:else if view === "agenda"}
      <div class="agenda">
        {#each days as d (ymd(d))}
          {@const list = onDay(d)}
          {#if list.length}
            <div class="ag-day" class:today={sameDay(d, now)}>
              <div class="ag-date"><strong>{d.getDate()}</strong><span>{weekdayShort(d)}</span></div>
              <div class="ag-list">
                {#each list as r (r.account + r.eventId + (r.recurrenceId ?? ""))}
                  <button class="ag-item" style:--c={colorOf(r.account, r.calendarId)} onclick={() => open(r)}>
                    <span class="sw"></span>
                    <span class="ag-time">{r.allDay ? t("All day") : `${timeLabel(fromUnix(r.startUtc))} – ${timeLabel(fromUnix(r.endUtc))}`}</span>
                    <span class="ag-title">{r.title || t("(no title)")}{#if r.location}<small> · {r.location}</small>{/if}{#if r.meeting}<span class="ag-call" title={t("Video call")}><Icon name="video" size={13} /></span>{/if}</span>
                    {#if r.myStatus === "needs-action"}<span class="tag">{t("Invitation")}</span>{/if}
                  </button>
                {/each}
              </div>
            </div>
          {/if}
        {:else}
          <p class="empty">{t("Nothing planned.")}</p>
        {/each}
        {#if !visible.length}<p class="empty">{t("Nothing planned in the next 30 days.")}</p>{/if}
      </div>
    {:else}
      <div class="week" style:--days={days.length} style:--scrollbar="{scrollbar}px">
        <div class="wk-head">
          <span class="gutter"></span>
          {#each days as d (ymd(d))}
            <button class="wk-day" class:today={sameDay(d, now)} onclick={() => ((anchor = d), (view = "day"))}>
              <span>{weekdayShort(d)}</span><strong>{d.getDate()}</strong>
            </button>
          {/each}
        </div>
        <div class="wk-allday">
          <span class="gutter label">{t("all day")}</span>
          {#each days as d (ymd(d))}
            <!-- svelte-ignore a11y_no_static_element_interactions -->
            <div class="ad-cell" ondblclick={() => newEvent(d, true)}>
              {#each onDay(d).filter((r) => r.allDay) as r (r.account + r.eventId + (r.recurrenceId ?? ""))}
                <button class="chip all" style:--c={colorOf(r.account, r.calendarId)} onclick={() => open(r)}>{r.title || t("(no title)")}</button>
              {/each}
            </div>
          {/each}
        </div>
        <div class="wk-grid" bind:this={grid}>
          <div class="hours">
            {#each Array.from({ length: 24 }, (_, h) => h) as h (h)}
              <div class="hour" style:height="{HOUR}px">{h === 0 ? "" : timeLabel(new Date(2000, 0, 1, h))}</div>
            {/each}
          </div>
          {#each days as d (ymd(d))}
            <!-- svelte-ignore a11y_no_static_element_interactions -->
            <div
              class="col"
              data-day={ymd(d)}
              class:picking={drag !== null}
              style:height="{24 * HOUR}px"
              onpointerdown={(e) => gridDown(e, d)}
              onpointermove={(e) => gridMove(e, d)}
              onpointerup={gridUp}
              onpointercancel={cancelDrag}
              onpointerleave={() => (hover = null)}
              use:touchGrid={d}
              ondblclick={(e) => {
                if (onEvent(e)) return;
                newEvent(slotTime(d, slotAt(e.currentTarget, e.clientY)));
              }}
            >
              {#each Array.from({ length: 24 }, (_, h) => h) as h (h)}<div class="line" style:top="{h * HOUR}px"></div>{/each}
              {#if hover && !drag && hover.day === ymd(d)}
                <div class="slot-hover" style:top="{hover.slot * SLOT_PX}px" style:height="{SLOT_PX}px"></div>
              {/if}
              {#if drag && dragSpan && drag.day === ymd(d)}
                <div class="slot-pick" style:top="{dragSpan[0] * SLOT_PX}px" style:height="{(dragSpan[1] - dragSpan[0]) * SLOT_PX}px">
                  {timeLabel(slotTime(d, dragSpan[0]))} – {timeLabel(slotTime(d, dragSpan[1]))}
                </div>
              {/if}
              {#if sameDay(d, now)}<div class="now" style:top="{nowTop}px"></div>{/if}
              {#if evDrag?.moved}
                {@const box = dragBox(d)}
                {#if box}
                  <div class="ev-drop" style:--c={colorOf(evDrag.row.account, evDrag.row.calendarId)} style:top="{box.top}px" style:height="{box.height - 2}px">
                    <strong>{evDrag.row.title || t("(no title)")}</strong><span>{box.label}</span>
                  </div>
                {/if}
              {/if}
              {#each layout(d) as p (p.row.account + p.row.eventId + (p.row.recurrenceId ?? ""))}
                <button
                  class="ev"
                  class:draggable={canDrag(p.row)}
                  class:dragging={evDrag?.moved && evDrag.row === p.row}
                  class:pending={p.row.myStatus === "needs-action"}
                  class:declined={p.row.myStatus === "declined"}
                  style:--c={colorOf(p.row.account, p.row.calendarId)}
                  style:top="{p.top}px"
                  style:height="{p.height - 2}px"
                  style:left="calc({(p.col / p.cols) * 100}% + 2px)"
                  style:width="calc({100 / p.cols}% - 4px)"
                  onclick={() => !dragged && open(p.row)}
                  onpointerdown={(e) => evDown(e, p.row, d)}
                  onpointermove={evMove}
                  onpointerup={(e) => void evUp(e)}
                  onpointercancel={() => (evDrag = null)}
                  ondblclick={(e) => e.stopPropagation()}
                >
                  <strong>{p.row.title || t("(no title)")}</strong>
                  {#if p.height > 34}<span>{timeLabel(fromUnix(p.row.startUtc)) + (p.row.location ? ` · ${p.row.location}` : "")}</span>{/if}
                </button>
              {/each}
            </div>
          {/each}
        </div>
      </div>
    {/if}
  </section>
</div>

{#if selected}
  {@const r = selected}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && (selected = null)}>
    <div class="detail" role="dialog" aria-modal="true" use:modal={{ onBack: () => (selected = null) }} aria-label={r.title} style:--c={colorOf(r.account, r.calendarId)}>
      <header>
        <span class="sw big"></span>
        <h2>{r.title || t("(no title)")}</h2>
        <button class="ghost" aria-label={t("Close")} onclick={() => (selected = null)}><Icon name="close" /></button>
      </header>
      <p class="info-line"><Icon name="clock" size={16} />{when(r)}</p>
      {#if r.recurring}<p class="info-line"><Icon name="repeat" size={16} />{t("Repeats")}</p>{/if}
      {#if r.location}<p class="info-line"><Icon name="pin" size={16} />{r.location}</p>{/if}
      {#if r.meeting}<p class="info-line"><Icon name="video" size={16} /><JoinButton meeting={r.meeting} /></p>{/if}
      <p class="info-line"><Icon name="calendar" size={16} />{calName(calendars.find((c) => c.account === r.account && c.id === r.calendarId))}{several ? ` · ${accountLabel(accountOf(r.account))}` : ""}</p>
      {#if detail?.participants.length}
        <div class="people">
          {#each detail.participants as p (p.email)}
            <div class="person">
              <span class="st {p.status}" title={t(STATUS_LABEL[p.status])}></span>
              <span>{p.name || p.email}{#if p.role === "owner"}<small>{" · " + t("organizer")}</small>{/if}</span>
              <small class="muted">{t(STATUS_LABEL[p.status])}</small>
            </div>
          {/each}
        </div>
      {/if}
      {#if detail?.description}<p class="desc">{detail.description}</p>{/if}
      {#if r.myStatus}
        <div class="rsvp" role="group" aria-label={t("Your answer")}>
          <span>{t("Going?")}</span>
          {#each [["accepted", "Yes"], ["tentative", "Maybe"], ["declined", "No"]] as [s, l] (s)}
            <button class:secondary={r.myStatus !== s} disabled={busy} aria-pressed={r.myStatus === s} onclick={() => respond(r, s as ParticipationStatus)}>{t(l)}</button>
          {/each}
        </div>
      {/if}
      {#if onMeetingPage && !r.allDay && (detail?.participants.length ?? 0) >= 2}
        <div class="actions">
          <button
            onclick={() => {
              const row = r;
              selected = null;
              onMeetingPage(row);
            }}><Icon name="note" size={16} />{t("Meeting page")}</button
          >
        </div>
      {/if}
      {#if ask}
        <div class="ask">
          <p>{ask.action === "edit" ? t("Change only this occurrence, or the whole series?") : t("Delete only this occurrence, or the whole series?")}</p>
          <button onclick={() => (ask!.action === "edit" ? edit(ask!.row, "one") : remove(ask!.row, "one"))}>{t("Only this one")}</button>
          <button class="secondary" onclick={() => (ask!.action === "edit" ? edit(ask!.row, "all") : remove(ask!.row, "all"))}>{t("All of them")}</button>
          <button class="ghost" onclick={() => (ask = null)}>{t("Cancel")}</button>
        </div>
      {:else if calendars.find((c) => c.account === r.account && c.id === r.calendarId)?.mayWrite}
        <div class="actions">
          {#if !r.myStatus}<button class="secondary" disabled={!detail || busy} onclick={() => edit(r)}>{t("Edit")}</button>{/if}
          <button class="ghost danger-text" disabled={busy} onclick={() => remove(r)}><Icon name="trash" size={16} />{t("Delete")}</button>
        </div>
      {/if}
      {#if error}<p class="error">{error}</p>{/if}
    </div>
  </div>
{/if}

{#if calMenu}
  <ContextMenu x={calMenu.x} y={calMenu.y} label={calMenu.label} items={calMenu.items} onClose={() => (calMenu = null)} />
{/if}

{#if importing}
  {@const imp = importing}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && !imp.busy && (importing = null)}>
    <div class="detail io" role="dialog" aria-modal="true" aria-labelledby="import-title" use:modal={{ onClose: () => !imp.busy && (importing = null) }}>
      <header><h2 id="import-title">{t("Import events")}</h2></header>
      {#if imp.done}
        <p>{summaryText(imp.done)}</p>
        {#each imp.done.errors as e (e)}<p class="muted small">{e}</p>{/each}
        <div class="actions"><button onclick={() => (importing = null)}>{t("Done")}</button></div>
      {:else}
        <p class="muted">{t("Events from an iCalendar file (.ics). Events that are already in your calendar (the same event ID) are updated, not added twice.")}</p>
        <label class="field">
          <span>{t("Into calendar")}</span>
          <select bind:value={imp.target} disabled={imp.busy}>
            {#each importTargets as c (c.account + c.id)}
              <option value="{c.account}|{c.id}">{calName(c)}{several ? ` (${accountLabel(accountOf(c.account))})` : ""}</option>
            {/each}
          </select>
        </label>
        <div class="file-line">
          <button class="secondary" disabled={imp.busy} onclick={chooseImportFile}><Icon name="file" size={15} />{imp.file ? t("Choose another file…") : t("Choose file…")}</button>
          {#if imp.file}<span>{imp.file.fileName} · {tn("{n} event", "{n} events", imp.file.events)}</span>{/if}
        </div>
        {#if imp.error}<p class="error" role="alert">{imp.error}</p>{/if}
        <div class="actions">
          <button class="ghost" disabled={imp.busy} onclick={() => (importing = null)}>{t("Cancel")}</button>
          <button disabled={!imp.file || imp.busy} onclick={runImport}>{imp.busy ? t("Importing…") : t("Import")}</button>
        </div>
      {/if}
    </div>
  </div>
{/if}

{#if subscribing}
  {@const sub = subscribing}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && !sub.busy && (subscribing = null)}>
    <div class="detail io" role="dialog" aria-modal="true" aria-labelledby="subscribe-title" use:modal={{ onClose: () => !sub.busy && (subscribing = null) }}>
      <header><h2 id="subscribe-title">{t("Subscribe to a calendar")}</h2></header>
      {#if sub.done}
        <p>{summaryText(sub.done)}</p>
        <p class="muted small">{t("Tern checks it for changes every 12 hours. It's kept on your mail server, so your other devices see it too.")}</p>
        <div class="actions"><button onclick={() => (subscribing = null)}>{t("Done")}</button></div>
      {:else}
        <p class="muted">{t("Holidays, sports fixtures, someone's public calendar: paste its address (https:// or webcal://). The events are read-only.")}</p>
        <form
          onsubmit={(e) => {
            e.preventDefault();
            void runSubscribe();
          }}
        >
          <label class="field">
            <span>{t("Calendar address")}</span>
            <!-- svelte-ignore a11y_autofocus -->
            <input type="url" bind:value={sub.url} placeholder="webcal://…" autofocus disabled={sub.busy} />
          </label>
          <label class="field">
            <span>{t("Name (optional)")}</span>
            <input bind:value={sub.name} placeholder={t("The calendar's own name")} disabled={sub.busy} />
          </label>
          {#if ownAccounts.length > 1}
            <label class="field">
              <span>{t("Account")}</span>
              <select bind:value={sub.account} disabled={sub.busy}>
                {#each ownAccounts as a (a)}<option value={a}>{accountLabel(accountOf(a))}</option>{/each}
              </select>
            </label>
          {/if}
          {#if sub.error}<p class="error" role="alert">{sub.error}</p>{/if}
          <div class="actions">
            <button type="button" class="ghost" disabled={sub.busy} onclick={() => (subscribing = null)}>{t("Cancel")}</button>
            <button type="submit" disabled={!sub.url.trim() || sub.busy}>{sub.busy ? t("Subscribing…") : t("Subscribe")}</button>
          </div>
        </form>
      {/if}
    </div>
  </div>
{/if}

{#if unsubscribing}
  {@const c = unsubscribing}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onclick={(e) => e.target === e.currentTarget && !busy && (unsubscribing = null)}>
    <div class="detail io" role="alertdialog" aria-modal="true" aria-labelledby="unsub-title" use:modal={{ onClose: () => !busy && (unsubscribing = null) }}>
      <header><h2 id="unsub-title">{t("Unsubscribe from {name}?", { name: calName(c) })}</h2></header>
      <p>{t("The calendar and its events are removed from your mail server, on all your devices.")}</p>
      <div class="actions">
        <button class="ghost" disabled={busy} onclick={() => (unsubscribing = null)}>{t("Cancel")}</button>
        <button class="danger" disabled={busy} onclick={runUnsubscribe}>{t("Unsubscribe")}</button>
      </div>
    </div>
  </div>
{/if}

{#if editing}
  <EventEditor
    account={editing.account}
    event={editing.event}
    recurrenceId={editing.recurrenceId}
    calendars={calendars}
    onSaved={() => {
      editing = null;
      void load();
    }}
    onCancel={() => (editing = null)}
  />
{/if}

<style>
  .layout {
    display: grid;
    grid-template-columns: minmax(13rem, 15rem) 1fr;
    height: var(--app-h, 100vh);
    background: var(--bg);
  }
  .side {
    display: flex;
    flex-direction: column;
    gap: 0.8rem;
    padding: 0 0.75rem 1rem;
    overflow-y: auto;
    background: var(--sidebar);
  }
  .side h2 {
    margin: 0;
    padding: 1.1rem 0.4rem 0;
    font-size: 1.1rem;
  }
  .new {
    padding: 0.65rem 1rem;
    border-radius: var(--radius);
    box-shadow: 0 4px 14px color-mix(in srgb, var(--accent) 30%, transparent);
  }
  .mini-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-weight: 600;
    font-size: 0.88em;
  }
  .mini-grid {
    display: grid;
    grid-template-columns: repeat(7, 1fr);
    text-align: center;
    font-size: 0.78em;
  }
  .wd {
    color: var(--faint);
    padding: 0.2rem 0;
  }
  .md {
    position: relative;
    padding: 0.28rem 0;
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    border-radius: 6px;
  }
  .md:hover {
    background: var(--hover);
  }
  .md.other {
    color: var(--faint);
  }
  .md.today {
    color: var(--accent);
    font-weight: 800;
  }
  .md.chosen {
    background: var(--accent-soft);
  }
  .md.has::after {
    content: "";
    position: absolute;
    left: 50%;
    bottom: 2px;
    width: 3px;
    height: 3px;
    border-radius: 50%;
    background: var(--muted);
    transform: translateX(-50%);
  }
  .cals {
    display: grid;
    gap: 2px;
  }
  .acc {
    margin: 0.5rem 0.4rem 0.1rem;
    font-size: 0.75em;
    font-weight: 700;
    letter-spacing: 0.03em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .cal {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.3rem 0.4rem;
    border-radius: var(--radius-sm);
    cursor: pointer;
  }
  .cal:hover {
    background: var(--hover);
  }
  .cal-row {
    display: flex;
    align-items: center;
  }
  .cal-row .cal {
    flex: 1;
    min-width: 0;
  }
  .cal .name {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .feed {
    display: inline-flex;
    color: var(--muted);
  }
  .cal-more {
    opacity: 0;
  }
  .cal-row:hover .cal-more,
  .cal-more:focus-visible {
    opacity: 1;
  }
  .cal-tools {
    display: grid;
    gap: 0.15rem;
  }
  .cal-tools button {
    justify-content: flex-start;
    gap: 0.5rem;
    font-size: 0.85rem;
  }
  .notice {
    display: flex;
    align-items: flex-start;
    gap: 0.3rem;
    margin: 0;
    padding: 0.5rem 0.6rem;
    border-radius: var(--radius-sm);
    background: var(--hover);
    font-size: 0.8rem;
    overflow-wrap: anywhere;
  }
  .io {
    width: min(30rem, 92vw);
  }
  .io p {
    margin: 0;
  }
  .small {
    font-size: 0.8rem;
  }
  .io form {
    display: grid;
    gap: 0.6rem;
  }
  .field {
    display: grid;
    gap: 0.25rem;
    font-size: 0.85rem;
  }
  .file-line {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    flex-wrap: wrap;
    font-size: 0.85rem;
  }
  .io .actions {
    justify-content: flex-end;
  }
  .cal input {
    accent-color: var(--c);
  }
  .sw {
    display: none;
  }
  .cal .name {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .main {
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
    margin: 0.5rem 0.5rem 0.5rem 0;
    border: 1px solid var(--pane-border);
    border-radius: var(--radius);
    background: var(--pane-bg);
    box-shadow: var(--pane-shadow);
    overflow: hidden;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.65rem 0.9rem;
    border-bottom: 1px solid var(--border);
  }
  .bar h1 {
    flex: 1;
    margin: 0 0 0 0.4rem;
    font-size: 1.2rem;
    letter-spacing: -0.01em;
  }
  .views button {
    padding: 0.3rem 0.75rem;
  }
  .pad {
    margin: 0.5rem 0.9rem 0;
  }
  .tiny {
    padding: 0.15rem 0.3rem;
  }
  /* month */
  .month {
    flex: 1;
    display: grid;
    grid-template-columns: repeat(7, minmax(0, 1fr));
    grid-template-rows: auto repeat(6, minmax(0, 1fr));
    min-height: 0;
  }
  .mh {
    padding: 0.4rem 0.6rem;
    color: var(--faint);
    font-size: 0.78em;
    font-weight: 600;
    text-transform: uppercase;
    border-bottom: 1px solid var(--border);
  }
  .cell {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-height: 0;
    overflow: hidden;
    padding: 0.25rem;
    border-right: 1px solid var(--border);
    border-bottom: 1px solid var(--border);
  }
  .cell.other {
    background: var(--surface-2);
  }
  .cell.other .num {
    color: var(--faint);
  }
  .num {
    align-self: flex-start;
    min-width: 1.6rem;
    padding: 0.1rem 0.35rem;
    background: transparent;
    color: var(--fg);
    font-size: 0.82em;
    font-weight: 600;
    border-radius: 999px;
  }
  .cell.today .num {
    background: var(--accent);
    color: var(--accent-fg);
  }
  .chip {
    display: block;
    width: 100%;
    padding: 0.1rem 0.4rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: left;
    font-size: 0.78em;
    font-weight: 500;
    border-radius: 5px;
    background: transparent;
    color: var(--fg);
    border-left: 3px solid var(--c);
  }
  .chip:hover {
    background: var(--hover);
  }
  .chip.all {
    background: color-mix(in srgb, var(--c) 22%, transparent);
    border-left: 0;
  }
  .chip.pending {
    border-left-style: dashed;
  }
  .chip .t {
    margin-right: 0.3rem;
    color: var(--muted);
  }
  .more {
    align-self: flex-start;
    padding: 0 0.4rem;
    background: transparent;
    color: var(--muted);
    font-size: 0.75em;
  }
  /* week / day */
  .week {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-height: 0;
  }
  .wk-head,
  .wk-allday {
    display: grid;
    grid-template-columns: 3.5rem repeat(var(--days), minmax(0, 1fr));
    border-bottom: 1px solid var(--border);
  }
  .wk-head,
  .wk-allday {
    padding-right: var(--scrollbar, 0px);
  }
  .wk-allday {
    background-color: var(--surface-2);
  }
  .wk-day {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0;
    padding: 0.35rem 0;
    background: transparent;
    color: var(--muted);
    font-weight: 500;
    font-size: 0.8em;
  }
  .wk-day strong {
    font-size: 1.35em;
    color: var(--fg);
  }
  .wk-day.today strong {
    color: var(--accent);
  }
  .gutter.label {
    padding: 0.3rem 0.4rem;
    color: var(--faint);
    font-size: 0.7em;
    text-align: right;
  }
  .ad-cell {
    display: grid;
    gap: 2px;
    align-content: start;
    min-height: 1.6rem;
    padding: 2px;
    border-left: 1px solid var(--border);
  }
  .wk-grid {
    flex: 1;
    display: grid;
    grid-template-columns: 3.5rem repeat(var(--days), minmax(0, 1fr));
    overflow-y: auto;
  }
  .hour {
    position: relative;
    padding-right: 0.4rem;
    text-align: right;
    font-size: 0.7em;
    color: var(--faint);
    transform: translateY(-0.5em);
  }
  .col {
    position: relative;
    border-left: 1px solid var(--border);
    user-select: none;
  }
  .col.picking {
    cursor: ns-resize;
  }
  .slot-hover,
  .slot-pick {
    position: absolute;
    left: 1px;
    right: 1px;
    pointer-events: none;
  }
  .slot-hover {
    background-color: var(--hover);
    border-radius: 4px;
  }
  .slot-pick {
    z-index: 3;
    padding: 0.1rem 0.35rem;
    overflow: hidden;
    border-radius: 6px;
    border: 1px solid var(--accent);
    background-color: var(--accent-soft);
    color: var(--fg);
    font-size: 0.72em;
    font-weight: 600;
    white-space: nowrap;
  }
  .line {
    position: absolute;
    left: 0;
    right: 0;
    border-top: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .now {
    position: absolute;
    left: 0;
    right: 0;
    z-index: 2;
    border-top: 2px solid var(--danger);
  }
  .now::before {
    content: "";
    position: absolute;
    left: -4px;
    top: -5px;
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--danger);
  }
  /* Dragging an event: the original fades, a preview shows where it lands. */
  .ev.draggable {
    cursor: grab;
  }
  .ev.draggable::after {
    content: "";
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    height: 7px;
    cursor: ns-resize;
  }
  .ev.dragging {
    opacity: 0.35;
  }
  .ev-drop {
    position: absolute;
    left: 2px;
    right: 2px;
    z-index: 3;
    display: flex;
    flex-direction: column;
    padding: 0.15rem 0.35rem;
    border-radius: 6px;
    border-left: 3px solid var(--c);
    background: color-mix(in srgb, var(--c) 40%, var(--surface));
    box-shadow: 0 6px 18px rgba(0, 0, 0, 0.25);
    font-size: 0.76em;
    pointer-events: none;
  }
  .ev {
    position: absolute;
    z-index: 1;
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    justify-content: flex-start;
    gap: 0;
    padding: 0.15rem 0.35rem;
    overflow: hidden;
    border-radius: 6px;
    border-left: 3px solid var(--c);
    background: color-mix(in srgb, var(--c) 20%, var(--surface));
    color: var(--fg);
    font-size: 0.76em;
    font-weight: normal;
    text-align: left;
  }
  .ev:hover {
    background: color-mix(in srgb, var(--c) 30%, var(--surface));
  }
  .ev strong {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    max-width: 100%;
  }
  .ev span {
    color: var(--muted);
  }
  .ev.pending {
    background: repeating-linear-gradient(135deg, color-mix(in srgb, var(--c) 14%, var(--surface)) 0 6px, var(--surface) 6px 12px);
  }
  .ev.declined {
    opacity: 0.5;
    text-decoration: line-through;
  }
  /* agenda */
  .agenda {
    flex: 1;
    overflow-y: auto;
    padding: 0.5rem 1rem 1rem;
  }
  .ag-day {
    display: grid;
    grid-template-columns: 4rem 1fr;
    gap: 0.8rem;
    padding: 0.6rem 0;
    border-bottom: 1px solid var(--border);
  }
  .ag-date {
    display: grid;
    justify-items: center;
    color: var(--muted);
    font-size: 0.8em;
  }
  .ag-date strong {
    font-size: 1.6em;
    color: var(--fg);
  }
  .ag-day.today .ag-date strong {
    color: var(--accent);
  }
  .ag-list {
    display: grid;
    gap: 2px;
  }
  .ag-item {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.7rem;
    padding: 0.4rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .ag-item:hover {
    background: var(--hover);
  }
  .ag-item .sw,
  .detail .sw {
    display: block;
    width: 0.65rem;
    height: 0.65rem;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--c);
  }
  .ag-time {
    width: 9rem;
    color: var(--muted);
    font-size: 0.88em;
  }
  .ag-title {
    flex: 1;
  }
  .ag-title small {
    color: var(--muted);
  }
  .tag {
    padding: 0.05rem 0.5rem;
    border-radius: 999px;
    background: var(--accent-soft);
    font-size: 0.75em;
  }
  .empty {
    color: var(--muted);
    padding: 2rem;
    text-align: center;
  }
  /* detail */
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.35);
  }
  .detail {
    display: grid;
    gap: 0.5rem;
    width: min(26rem, 92vw);
    padding: 1.1rem 1.3rem;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.18s var(--ease);
  }
  .detail header {
    display: flex;
    align-items: flex-start;
    gap: 0.6rem;
  }
  .detail .sw.big {
    width: 0.9rem;
    height: 0.9rem;
    margin-top: 0.35rem;
    border-radius: 4px;
  }
  .detail h2 {
    flex: 1;
    margin: 0;
    font-size: 1.15rem;
    overflow-wrap: anywhere;
  }
  .detail .info-line {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    margin: 0;
    color: var(--muted);
    font-size: 0.9em;
  }
  .people {
    display: grid;
    gap: 0.25rem;
    padding: 0.4rem 0;
    font-size: 0.9em;
  }
  .person {
    display: flex;
    align-items: center;
    gap: 0.5rem;
  }
  .person span:nth-child(2) {
    flex: 1;
  }
  .st {
    width: 0.55rem;
    height: 0.55rem;
    border-radius: 50%;
    background: var(--faint);
  }
  .st.accepted {
    background: var(--ok);
  }
  .st.declined {
    background: var(--danger);
  }
  .st.tentative {
    background: #f59e0b;
  }
  .muted {
    color: var(--muted);
  }
  .desc {
    margin: 0;
    white-space: pre-wrap;
    font-size: 0.9em;
    user-select: text;
  }
  .rsvp {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding-top: 0.4rem;
    border-top: 1px solid var(--border);
  }
  .rsvp span {
    flex: 1;
    font-weight: 600;
  }
  .rsvp button {
    padding: 0.35rem 0.8rem;
  }
  .ask {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
    padding-top: 0.5rem;
    border-top: 1px solid var(--border);
  }
  .ask p {
    flex-basis: 100%;
    margin: 0 0 0.2rem;
  }
  .actions {
    display: flex;
    gap: 0.4rem;
    padding-top: 0.4rem;
    border-top: 1px solid var(--border);
  }
  .danger-text {
    color: var(--danger);
  }
  .quick-add {
    display: flex;
    flex: 1;
    align-items: center;
    gap: 0.4rem;
    min-width: 10rem;
    max-width: 26rem;
    margin: 0 0.5rem;
    padding: 0 0.6rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background-color: var(--surface-2);
    color: var(--muted);
  }
  .quick-add input {
    flex: 1;
    min-width: 0;
    border: 0;
    background: transparent;
    box-shadow: none;
    padding: 0.4rem 0;
  }
  .quick-add input:focus {
    outline: none;
  }
  .quick-add:focus-within {
    border-color: var(--accent);
  }
  .ag-call {
    margin-left: 0.4rem;
    color: var(--muted);
    vertical-align: -0.1em;
  }
  /* Phone layout: always the same three rows: menu, title and arrows; Today and
     the views; quick add. */
  :global(:root[data-compact]) .bar {
    flex-wrap: wrap;
    row-gap: 0.45rem;
  }
  :global(:root[data-compact]) .bar h1 {
    order: 1;
    flex: 1 1 0;
    min-width: 0;
    overflow: hidden;
    font-size: 1.1rem;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  :global(:root[data-compact]) .bar > button.ghost:not(.drawer-button) {
    order: 2;
  }
  .row-break {
    order: 3;
    flex-basis: 100%;
    height: 0;
  }
  :global(:root[data-compact]) .bar .today-button {
    order: 4;
  }
  :global(:root[data-compact]) .bar .views {
    order: 5;
    flex: 1 1 auto;
    display: flex;
  }
  :global(:root[data-compact]) .bar .views button {
    flex: 1 1 0;
    padding: 0.3rem 0.4rem;
  }
  :global(:root[data-compact]) .bar .quick-add {
    order: 10;
    flex: 1 1 100%;
  }
</style>
