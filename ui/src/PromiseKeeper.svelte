<script lang="ts">
  // Today's promise keeper: promises in your mail (`promises`, cache only) that are
  // slipping. Yours that are due today, tomorrow or overdue; theirs that are overdue
  // with nothing from them since, with a ready-made, friendly reminder (Nudge).
  // A promise counts as kept when the promiser wrote again in the conversation,
  // or when it's ticked off (`promisekeep.svelte.ts`, shared with spaces).
  import { onDestroy } from "svelte";
  import { allPromises, onAppEvent, saveTask, toCommandError, type SpacePromise } from "./api";
  import { accounts } from "./accounts.svelte";
  import { displayName, escapeHtml } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import Avatar from "./Avatar.svelte";
  import { dueOf, isKept, markKept, promiseKey } from "./promisekeep.svelte";

  type Target = { account: string; emailId: string; threadId: string };
  let {
    count = $bindable(0),
    onOpen,
    onNudge,
  }: {
    /** How many are shown (Today's "nothing needs you" check). */
    count?: number;
    onOpen: (to: Target) => void;
    onNudge: (to: Target, introHtml: string) => void;
  } = $props();

  let all = $state<SpacePromise[]>([]);
  let notice = $state<string | null>(null);
  async function load() {
    all = await allPromises().catch(() => []);
  }
  void load();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const unlisten = onAppEvent((e) => {
    if (e.type !== "synced") return;
    clearTimeout(timer);
    timer = setTimeout(() => void load(), 3000);
  });
  onDestroy(() => {
    clearTimeout(timer);
    void unlisten.then((f) => f());
  });

  const DAY = 86_400;
  const startOfToday = (() => {
    const d = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime() / 1000;
  })();
  const open = (p: SpacePromise) => p.due !== null && !p.followed && !isKept(p);
  const mine = $derived(all.filter((p) => p.mine && open(p) && p.due! < startOfToday + 2 * DAY).sort((a, b) => a.due! - b.due!));
  const theirs = $derived(all.filter((p) => !p.mine && open(p) && p.due! < startOfToday).sort((a, b) => a.due! - b.due!));
  $effect(() => {
    count = mine.length + theirs.length;
  });

  const ownAccount = $derived(accounts.list.find((a) => !a.sharedFrom)?.key ?? "");
  const day = (d: number) => dateFormat({ weekday: "long", day: "numeric", month: "short" }).format(new Date(d * 1000));
  function when(p: SpacePromise): string {
    const days = Math.floor((startOfToday - p.due!) / DAY);
    if (p.due! >= startOfToday + DAY) return t("due tomorrow");
    if (p.due! >= startOfToday) return t("due today");
    return tn("{n} day late", "{n} days late", Math.max(1, days + 1));
  }
  const name = (p: SpacePromise) => (p.from ? displayName(p.from) : t("They"));
  const first = (p: SpacePromise) => (p.from?.name?.trim().split(/\s+/)[0] || p.from?.email.split(/[.@_-]/)[0] || "").trim();
  const target = (p: SpacePromise): Target => ({ account: p.account, emailId: p.emailId, threadId: p.threadId });

  function nudge(p: SpacePromise) {
    const intro = t("Hi {name},<br><br>Just checking in: you wrote “{promise}” Any news on that?", {
      name: escapeHtml(first(p)),
      promise: escapeHtml(p.text),
    });
    onNudge(target(p), `<p>${intro}</p>`);
  }

  async function toTask(p: SpacePromise) {
    if (!ownAccount) return;
    notice = null;
    try {
      await saveTask(ownAccount, {
        id: "",
        calendarId: "",
        title: p.text.length > 120 ? p.text.slice(0, 117) + "…" : p.text,
        due: p.due === null ? null : dueOf(p.due),
        timeZone: null,
        done: false,
        description: `${t("You promised")}: "${p.text}"\nEmail: "${p.subject}"`,
      });
      markKept(p, true);
      notice = t("Added to your tasks.");
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }
</script>

{#if count}
  <article class="card promises">
    <h2><Icon name="pin" size={16} />{t("Promises")}</h2>
    {#if notice}<p class="notice" role="status">{notice}</p>{/if}
    <ul>
      {#each mine as p (promiseKey(p))}
        <li class="promise mine">
          <input type="checkbox" aria-label={t("Kept")} title={t("Kept")} onchange={() => markKept(p, true)} />
          <button class="body" onclick={() => onOpen(target(p))} title={p.subject}>
            <span class="top"><strong>{t("You promised")}</strong><span class="age" class:late={p.due! < startOfToday}>{when(p)}</span></span>
            <span class="text">“{p.text}”</span>
          </button>
          <span class="actions"><button class="ghost small" onclick={() => void toTask(p)}><Icon name="check" size={14} />{t("Make it a task")}</button></span>
        </li>
      {/each}
      {#each theirs as p (promiseKey(p))}
        <li class="promise">
          <input type="checkbox" aria-label={t("Kept")} title={t("Kept")} onchange={() => markKept(p, true)} />
          <button class="body" onclick={() => onOpen(target(p))} title={p.subject}>
            <span class="top">
              {#if p.from}<Avatar address={p.from} size={20} />{/if}
              <strong>{t("{name} promised", { name: name(p) })}</strong>
              <span class="age late">{t("by {day} · nothing since", { day: day(p.due!) })}</span>
            </span>
            <span class="text">“{p.text}”</span>
          </button>
          <span class="actions"><button class="small secondary" title={t("Reply with a friendly reminder")} onclick={() => nudge(p)}><Icon name="reply" size={14} />{t("Nudge")}</button></span>
        </li>
      {/each}
    </ul>
  </article>
{/if}

<style>
  .card {
    min-width: 0;
    padding: 0.9rem 1rem 0.7rem;
    border: 1px solid color-mix(in srgb, #f59e0b 45%, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin: 0 0 0.6rem;
    color: var(--muted);
    font-size: 0.8rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  ul {
    display: grid;
    gap: 0.25rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .promise {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    align-items: start;
    column-gap: 0.55rem;
    row-gap: 0.25rem;
    padding: 0.35rem 0.4rem;
    border-left: 3px solid color-mix(in srgb, var(--fg) 15%, transparent);
    border-radius: var(--radius-sm);
  }
  .promise.mine {
    border-left-color: var(--accent);
  }
  .promise input {
    margin-top: 0.25rem;
  }
  .body {
    display: grid;
    flex: 1;
    min-width: 0;
    gap: 0.1rem;
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: stretch;
  }
  .actions {
    display: flex;
    grid-column: 2;
    gap: 0.3rem;
  }
  .actions button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
  .top {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
    font-size: 0.85em;
  }
  .age {
    margin-left: auto;
    flex: none;
    color: var(--muted);
    font-size: 0.9em;
  }
  .age.late {
    color: color-mix(in srgb, #d97706 85%, var(--fg));
    font-weight: 600;
  }
  .text {
    overflow: hidden;
    font-style: italic;
    text-overflow: ellipsis;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
  }
  .body:hover .text {
    text-decoration: underline;
  }
  .notice {
    margin: 0 0 0.4rem;
    color: var(--accent);
    font-size: 0.85em;
  }
</style>
