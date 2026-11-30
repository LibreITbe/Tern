<script lang="ts">
  // Today's "Keep in touch": spaces and people you asked to hear from every so
  // often (a space's rhythm in its editor, a person's in Flock), when the last mail
  // is older than that. Write opens a new message with an opener about the last
  // topic; Later hides it for a week (this device).
  import { onDestroy } from "svelte";
  import { keepInTouchDue, onAppEvent, type Address, type TouchDue } from "./api";
  import Avatar from "./Avatar.svelte";
  import { escapeHtml } from "./format";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { prefs } from "./prefs.svelte";
  import { inSpace } from "./spacematch";

  let {
    count = $bindable(0),
    onWrite,
    onOpenSpace,
  }: {
    count?: number;
    /** A new message to `to` (from `account`) starting with `introHtml`. */
    onWrite: (to: Address, account: string | null, introHtml: string) => void;
    onOpenSpace?: (id: string) => void;
  } = $props();

  const SNOOZE = "tern.touchSnoozed";
  let snoozed = $state<Record<string, number>>(JSON.parse(localStorage.getItem(SNOOZE) ?? "{}"));
  let due = $state<TouchDue[]>([]);
  async function load() {
    due = await keepInTouchDue().catch(() => []);
  }
  void load();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const unlisten = onAppEvent((e) => {
    if (e.type !== "synced" && e.type !== "settingsChanged") return;
    clearTimeout(timer);
    timer = setTimeout(() => void load(), 3000);
  });
  onDestroy(() => {
    clearTimeout(timer);
    void unlisten.then((f) => f());
  });
  // A rhythm changed elsewhere (space editor, Flock): ask again.
  $effect(() => {
    void JSON.stringify(prefs.value.keepInTouch ?? []);
    void (prefs.value.spaces ?? []).map((s) => s.cadenceDays ?? 0).join();
    clearTimeout(timer);
    timer = setTimeout(() => void load(), 300);
  });

  const now = Date.now() / 1000;
  const shown = $derived(due.filter((d) => !(snoozed[d.id] > now)));
  $effect(() => {
    count = shown.length;
  });

  function later(d: TouchDue) {
    const next = Object.fromEntries(Object.entries(snoozed).filter(([, until]) => until > now));
    next[d.id] = now + 7 * 86_400;
    snoozed = next;
    localStorage.setItem(SNOOZE, JSON.stringify(next));
  }

  /** "every 3 weeks", "every 2 months", "every 10 days". */
  function rhythm(days: number): string {
    if (days % 30 === 0) return tn("every month", "every {n} months", days / 30);
    if (days % 7 === 0) return tn("every week", "every {n} weeks", days / 7);
    return tn("every day", "every {n} days", days);
  }

  /** Who to write to: the person, or the space's person in its newest conversation. */
  function recipient(d: TouchDue): Address | null {
    if (!d.isSpace) return { name: d.name !== d.email ? d.name : null, email: d.email ?? "" };
    const space = (prefs.value.spaces ?? []).find((s) => s.id === d.id);
    const people = d.last ? [...d.last.from, ...d.last.to] : [];
    return (space && people.find((a) => inSpace(space, a.email))) || null;
  }

  function write(d: TouchDue) {
    const to = recipient(d);
    if (!to) return onOpenSpace?.(d.id);
    const first = (to.name?.trim().split(/\s+/)[0] || to.email.split(/[.@_-]/)[0]).trim();
    const subject = d.last?.subject?.replace(/^((re|fwd?|aw|antw|tr)\s*:\s*)+/i, "").trim();
    const intro = subject
      ? t("Hi {name},<br><br>It's been a while! How are things going since “{subject}”?", { name: escapeHtml(first), subject: escapeHtml(subject) })
      : t("Hi {name},<br><br>It's been a while! How are things going?", { name: escapeHtml(first) });
    onWrite(to, d.last?.account ?? null, `<p>${intro}</p>`);
  }
</script>

{#if shown.length}
  <article class="card touch">
    <h2><Icon name="contacts" size={16} />{t("Keep in touch")}</h2>
    <ul>
      {#each shown as d (d.id)}
        {@const space = d.isSpace ? (prefs.value.spaces ?? []).find((s) => s.id === d.id) : null}
        <li>
          {#if space}
            <span class="badge" style:--sc={space.color || "var(--accent)"}>{space.name.slice(0, 1).toUpperCase()}</span>
          {:else}
            <Avatar address={{ name: d.name, email: d.email ?? "" }} size={30} />
          {/if}
          <span class="body">
            {#if space && onOpenSpace}
              <button class="name" onclick={() => onOpenSpace(d.id)}>{d.name}</button>
            {:else}
              <strong>{d.name}</strong>
            {/if}
            <span class="why">
              {d.sinceDays === null
                ? t("No mail with them on this device (you wanted {rhythm})", { rhythm: rhythm(d.days) })
                : tn("No mail for {n} day (you wanted {rhythm})", "No mail for {n} days (you wanted {rhythm})", d.sinceDays, { rhythm: rhythm(d.days) })}
            </span>
            {#if d.last}<span class="last">{t("Last: {subject}", { subject: d.last.subject || t("(no subject)") })}</span>{/if}
          </span>
          <span class="actions">
            <button class="small" onclick={() => write(d)}>{t("Write")}</button>
            <button class="ghost small" title={t("Remind me in a week")} onclick={() => later(d)}>{t("Later")}</button>
          </span>
        </li>
      {/each}
    </ul>
  </article>
{/if}

<style>
  .card {
    min-width: 0;
    padding: 0.9rem 1rem 0.7rem;
    border: 1px solid var(--border);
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
    gap: 0.5rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    align-items: center;
    column-gap: 0.6rem;
    row-gap: 0.3rem;
  }
  .badge {
    display: grid;
    place-items: center;
    flex: none;
    width: 30px;
    height: 30px;
    border-radius: 9px;
    background: var(--sc);
    color: #fff;
    font-weight: 750;
  }
  .body {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .body > * {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .last {
    white-space: nowrap;
  }
  .name {
    padding: 0;
    background: none;
    color: var(--fg);
    font-weight: 700;
    text-align: start;
    justify-content: flex-start;
  }
  .name:hover {
    text-decoration: underline;
  }
  .why {
    color: color-mix(in srgb, #d97706 80%, var(--fg));
    font-size: 0.82em;
  }
  .last {
    color: var(--muted);
    font-size: 0.82em;
  }
  /* Under the text (Today's cards are narrow). */
  .actions {
    display: flex;
    grid-column: 2;
    gap: 0.25rem;
  }
</style>
