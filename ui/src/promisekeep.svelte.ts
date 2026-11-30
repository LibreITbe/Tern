// Promises ticked off as kept (per device, localStorage `tern.promisesDone`),
// shared by a space's Promises card and Today's promise keeper.
import type { SpacePromise } from "./api";

const STORE = "tern.promisesDone";

function read(): Record<string, number> {
  try {
    return JSON.parse(localStorage.getItem(STORE) ?? "{}");
  } catch {
    return {};
  }
}

export const promiseTicks = $state<{ done: Record<string, number> }>({ done: read() });

export const promiseKey = (p: Pick<SpacePromise, "account" | "emailId" | "text">) => `${p.account}|${p.emailId}|${p.text.slice(0, 60)}`;

export const isKept = (p: SpacePromise) => !!promiseTicks.done[promiseKey(p)];

export function markKept(p: SpacePromise, value: boolean) {
  const next = { ...promiseTicks.done };
  if (value) next[promiseKey(p)] = Math.floor(Date.now() / 1000);
  else delete next[promiseKey(p)];
  // Forget ticks older than a year.
  const old = Date.now() / 1000 - 365 * 86_400;
  for (const [k, at] of Object.entries(next)) if (at < old) delete next[k];
  promiseTicks.done = next;
  localStorage.setItem(STORE, JSON.stringify(next));
}

/** Local "YYYY-MM-DDT09:00:00" of a unix time (a task's due). */
export function dueOf(unix: number): string {
  const d = new Date(unix * 1000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T09:00:00`;
}
