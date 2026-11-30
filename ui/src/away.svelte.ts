// Welcome back: when were you away? Either Tern wasn't open on this device for
// three days or more (localStorage `tern.lastActive`, stamped while the window is
// visible), or an out-of-office on the server ended in the last two weeks (its
// dates, checked once a day). Each away period is offered once (`tern.welcomeDone`).
import { getFilters } from "./api";
import { accounts } from "./accounts.svelte";

const ACTIVE = "tern.lastActive";
const DONE = "tern.welcomeDone";
const CHECKED = "tern.vacationChecked";
const DAY = 86_400;

/** The previous visit, read before this run stamps its own. */
const previous = Number(localStorage.getItem(ACTIVE) ?? 0);
let started = false;

export const away = $state<{ since: number | null }>({ since: null });

function stamp() {
  if (document.visibilityState === "visible") localStorage.setItem(ACTIVE, String(Math.floor(Date.now() / 1000)));
}

/** Start stamping, and work out whether this is a return from being away. */
export function startPresence() {
  if (started) return;
  started = true;
  const now = Math.floor(Date.now() / 1000);
  const done = Number(localStorage.getItem(DONE) ?? 0);
  if (previous && now - previous >= 3 * DAY && previous > done) away.since = previous;
  stamp();
  setInterval(stamp, 5 * 60_000);
  document.addEventListener("visibilitychange", stamp);
  void checkVacation(done);
}

/** UTC midnight of "YYYY-MM-DD". */
function day(s: string | null): number | null {
  if (!s || !/^\d{4}-\d{2}-\d{2}/.test(s)) return null;
  return Date.parse(s.slice(0, 10) + "T00:00:00Z") / 1000;
}

async function checkVacation(done: number) {
  const today = new Date().toISOString().slice(0, 10);
  if (localStorage.getItem(CHECKED) === today) return;
  localStorage.setItem(CHECKED, today);
  const now = Math.floor(Date.now() / 1000);
  for (const a of accounts.list.filter((x) => !x.sharedFrom && x.capabilities.some((c) => c.includes("sieve")))) {
    try {
      const v = (await getFilters(a.key)).filters.vacation;
      const from = day(v.fromDate);
      const to = day(v.toDate);
      if (from && to && to + DAY <= now && now - to <= 14 * DAY && from > done) {
        away.since = Math.min(away.since ?? from, from);
      }
    } catch {
      // Offline or no filters: the last-active check still works.
    }
  }
}

/** The welcome for this away period was seen (or dismissed). */
export function welcomeDone() {
  localStorage.setItem(DONE, String(Math.floor(Date.now() / 1000)));
  away.since = null;
}
