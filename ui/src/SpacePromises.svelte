<script lang="ts">
  // Promises in mail with a space: sentences where you or they commit to
  // something ("I'll send the quote by Friday"), read from the mail text on this
  // device (`space_promises`). Each can be ticked off (remembered on this device)
  // or turned into a task. Overdue ones stand out.
  import { saveTask, spacePromises, toCommandError, type Row, type Space, type SpacePromise } from "./api";
  import { displayName, shortDate } from "./format";
  import { dateFormat, t } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { dueOf, isKept, markKept, promiseKey } from "./promisekeep.svelte";

  let {
    space,
    rows,
    ownAccount,
    onOpen,
    onSearch,
    onTaskAdded,
  }: {
    space: Space;
    /** The space's conversations (to open the promise's one). */
    rows: Row[];
    ownAccount: string;
    onOpen: (row: Row) => void;
    onSearch: (query: string, title: string) => void;
    onTaskAdded: () => void;
  } = $props();

  let promises = $state<SpacePromise[] | null>(null);
  let showDone = $state(false);
  let error = $state<string | null>(null);

  $effect(() => {
    const s = $state.snapshot(space) as Space;
    promises = null;
    void spacePromises(s)
      .then((p) => s.id === space.id && (promises = p))
      .catch(() => (promises = []));
  });

  const keyOf = promiseKey;
  const mark = markKept;

  const now = Date.now() / 1000;
  const open = $derived((promises ?? []).filter((p) => !isKept(p)));
  const closed = $derived((promises ?? []).filter((p) => isKept(p)));
  const overdue = (p: SpacePromise) => p.due !== null && p.due < now - 86_400 && !p.followed;
  const dueLabel = (d: number) => dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(d * 1000));

  function openMail(p: SpacePromise) {
    const row = rows.find((r) => r.account === p.account && r.threadId === p.threadId);
    if (row) onOpen(row);
    else onSearch(`subject:"${p.subject.replace(/"/g, "")}"`, p.subject);
  }

  /** A task with the promise as its title and its date as due (all day). */
  async function toTask(p: SpacePromise) {
    if (!ownAccount) return;
    error = null;
    const due = p.due === null ? null : dueOf(p.due);
    const who = p.mine ? t("You promised") : t("{name} promised", { name: p.from ? displayName(p.from) : t("They") });
    try {
      await saveTask(ownAccount, {
        id: "",
        calendarId: "",
        title: p.text.length > 120 ? p.text.slice(0, 117) + "…" : p.text,
        due,
        timeZone: null,
        done: false,
        description: `${who}: "${p.text}"\nEmail: "${p.subject}"\nSpace: ${space.name}`,
      });
      mark(p, true);
      onTaskAdded();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
</script>

{#snippet promise(p: SpacePromise, isDone: boolean)}
  <li class="promise" class:mine={p.mine} class:late={!isDone && overdue(p)} class:done={isDone}>
    <input type="checkbox" checked={isDone} onchange={(e) => mark(p, e.currentTarget.checked)} aria-label={t("Kept")} title={t("Kept")} />
    <div class="body">
      <p class="who">
        {p.mine ? t("You promised") : t("{name} promised", { name: p.from ? displayName(p.from) : t("They") })}
        <span class="muted">· {shortDate(p.at)}</span>
        {#if p.due !== null}
          <span class="due" class:late={!isDone && overdue(p)}>{overdue(p) && !isDone ? t("was due {date}", { date: dueLabel(p.due) }) : t("due {date}", { date: dueLabel(p.due) })}</span>
        {/if}
      </p>
      <button class="text" onclick={() => openMail(p)} title={p.subject}>“{p.text}”</button>
      {#if p.followed && !isDone}
        <span class="followed">{p.mine ? t("You wrote again {date}", { date: shortDate(p.followed) }) : t("They wrote again {date}", { date: shortDate(p.followed) })}</span>
      {/if}
    </div>
    {#if !isDone && p.mine && ownAccount}
      <button class="ghost" aria-label={t("Make it a task")} title={t("Make it a task")} onclick={() => void toTask(p)}><Icon name="check" size={15} /></button>
    {/if}
  </li>
{/snippet}

<article class="card">
  <h2>
    <Icon name="pin" size={15} />{t("Promises")}
    {#if closed.length}
      <button class="link" onclick={() => (showDone = !showDone)}>{showDone ? t("Hide kept") : t("{n} kept", { n: closed.length })}</button>
    {/if}
  </h2>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  {#if promises === null}
    <p class="muted">{t("Loading…")}</p>
  {:else if !open.length && !closed.length}
    <p class="muted">{t("No promises found. Tern reads sentences like “I'll send the quote by Friday” in the mail on this device (last four months).")}</p>
  {:else}
    {#if !open.length}<p class="muted">{t("Every promise is kept.")}</p>{/if}
    <ul>
      {#each open as p (keyOf(p))}{@render promise(p, false)}{/each}
      {#if showDone}
        {#each closed as p (keyOf(p))}{@render promise(p, true)}{/each}
      {/if}
    </ul>
  {/if}
</article>

<style>
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card h2 {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 0 0.5rem;
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .link {
    margin-left: auto;
    padding: 0;
    background: none;
    color: var(--accent);
    font-size: 0.95em;
    letter-spacing: 0;
    text-transform: none;
  }
  ul {
    display: grid;
    gap: 0.2rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .promise {
    display: flex;
    align-items: flex-start;
    gap: 0.6rem;
    padding: 0.4rem 0.45rem;
    border-left: 3px solid color-mix(in srgb, var(--fg) 15%, transparent);
    border-radius: var(--radius-sm);
  }
  .promise.mine {
    border-left-color: var(--accent);
  }
  .promise.late {
    background: color-mix(in srgb, #f59e0b 10%, transparent);
  }
  .promise.done {
    opacity: 0.6;
  }
  .promise input {
    margin-top: 0.2rem;
  }
  .body {
    display: grid;
    flex: 1;
    min-width: 0;
    gap: 0.1rem;
  }
  .who {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: 0.35rem;
    margin: 0;
    font-size: 0.82em;
    font-weight: 600;
  }
  .muted {
    margin: 0;
    color: var(--muted);
    font-weight: 400;
  }
  .due {
    padding: 0 0.45rem;
    border-radius: 999px;
    background: var(--hover);
    font-weight: 600;
  }
  .due.late {
    background: color-mix(in srgb, #f59e0b 25%, transparent);
  }
  .text {
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 400;
    font-style: italic;
    text-align: start;
    justify-content: flex-start;
  }
  .followed {
    color: var(--muted);
    font-size: 0.8em;
  }
  .done .text {
    text-decoration: line-through;
  }
  .text:hover {
    text-decoration: underline;
  }
  .error {
    color: var(--danger);
  }
</style>
