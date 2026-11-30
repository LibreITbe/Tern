<script lang="ts">
  // Welcome back: everything that came into your inboxes while you were away,
  // sorted (`catch_up`, from the cache): what needs you, what got solved without
  // you, and what was only for your information. One button archives the last two
  // (with Undo; "Keep" leaves a conversation in the Inbox), so what's left is the
  // short list. Plus what changed: promises made to you, meetings planned or
  // moved, new documents.
  import { allPromises, catchUp, listAttachments, toCommandError, type AttachmentRow, type CatchItem, type CatchUp, type OccurrenceRow, type Row, type SpacePromise } from "./api";
  import { fromUnix, timeLabel } from "./caltime";
  import Avatar from "./Avatar.svelte";
  import { displayName, shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { spaceFor } from "./spacematch";

  type Target = { account: string; emailId: string; threadId: string };
  let {
    since: initialSince,
    onBack,
    onOpen,
    onOpenMail,
    onArchive,
    onTriage,
    onMeeting,
    onOpenAttachment,
  }: {
    since: number;
    onBack: () => void;
    onOpen: (row: Row) => void;
    onOpenMail: (to: Target) => void;
    /** Archive these (returns the undo). */
    onArchive: (rows: Row[]) => Promise<(() => Promise<void>) | null>;
    onTriage: () => void;
    onMeeting: (row: OccurrenceRow) => void;
    onOpenAttachment: (row: AttachmentRow) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let since = $state(initialSince);
  let data = $state<CatchUp | null>(null);
  let promises = $state<SpacePromise[]>([]);
  let documents = $state<AttachmentRow[]>([]);
  let error = $state<string | null>(null);
  let keep = $state<Set<string>>(new Set());
  let archived = $state<{ n: number; undo: (() => Promise<void>) | null } | null>(null);
  let busy = $state(false);
  let openFyi = $state<string | null>(null);

  const ymd = (s: number) => {
    const d = new Date(s * 1000);
    const pad = (n: number) => String(n).padStart(2, "0");
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  };
  async function load() {
    error = null;
    const s = since;
    try {
      const [c, p, docs] = await Promise.all([
        catchUp(s),
        allPromises().catch(() => [] as SpacePromise[]),
        listAttachments(null, `after:${ymd(s)}`, null, 0, 40).catch(() => null),
      ]);
      if (s !== since) return;
      data = c;
      promises = p.filter((x) => !x.mine && x.at >= s && !x.followed);
      // Real documents only: no pictures, invitations (.ics) or unnamed parts.
      documents = (docs?.items ?? []).filter((d) => d.name && ["pdf", "document", "spreadsheet"].includes(d.kind)).slice(0, 8);
    } catch (e) {
      error = toCommandError(e).message;
    }
  }
  $effect(() => {
    void since;
    data = null;
    archived = null;
    void load();
  });

  const key = (i: CatchItem) => `${i.row.account}/${i.row.threadId}`;
  const total = $derived(data ? data.needs.length + data.solved.length + data.fyi.length : 0);
  const toArchive = $derived(data ? [...data.solved, ...data.fyi].filter((i) => !keep.has(key(i))) : []);
  const fyiGroups = $derived.by(() => {
    const groups = new Map<string, CatchItem[]>();
    for (const i of data?.fyi ?? []) groups.set(i.reason, [...(groups.get(i.reason) ?? []), i]);
    return [...groups.entries()].sort((a, b) => b[1].length - a[1].length);
  });

  function toggleKeep(i: CatchItem) {
    const next = new Set(keep);
    if (next.has(key(i))) next.delete(key(i));
    else next.add(key(i));
    keep = next;
  }

  async function archiveAll() {
    busy = true;
    const rows = toArchive.map((i) => i.row);
    try {
      const undo = await onArchive(rows);
      archived = { n: rows.length, undo };
      if (data) {
        const gone = new Set(toArchive.map(key));
        data = { ...data, solved: data.solved.filter((i) => !gone.has(key(i))), fyi: data.fyi.filter((i) => !gone.has(key(i))) };
      }
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      busy = false;
    }
  }
  async function undo() {
    const u = archived?.undo;
    archived = null;
    if (u) await u();
    await load();
  }

  function why(i: CatchItem): string {
    switch (i.reason) {
      case "question":
        return t("Asks you something");
      case "onlyYou":
        return t("Only to you");
      case "youReplied":
        return t("You already replied");
      case "sorted":
        return t("{name} says it's sorted", { name: i.detail ?? "" });
      case "answeredBy":
        return t("{name} answered", { name: i.detail ?? "" });
      case "notYou":
        return t("You were in Cc");
      case "group":
        return t("Sent to a group");
      case "newsletters":
        return t("Newsletters");
      default:
        return t("Notifications");
    }
  }
  const day = (s: number) => dateFormat({ weekday: "long", day: "numeric", month: "long" }).format(new Date(s * 1000));
  const when = (m: OccurrenceRow) => `${dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(m.startUtc * 1000))}${m.allDay ? "" : " · " + timeLabel(fromUnix(m.startUtc))}`;
</script>

{#snippet row(i: CatchItem, keepable: boolean)}
  {@const sp = spaceFor(i.row.from)}
  <li class="item" class:kept={keep.has(key(i))}>
    <button class="open" onclick={() => onOpen(i.row)}>
      <Avatar address={i.row.from[0]} size={28} />
      <span class="text">
        <span class="top">
          <strong class:unread={!i.row.seen}>{i.row.from.map(displayName).join(", ") || t("(no sender)")}</strong>
          {#if sp}<span class="space" style:--sc={sp.color || "var(--accent)"}>{sp.name}</span>{/if}
          <time>{shortDate(i.row.receivedAt)}</time>
        </span>
        <span class="subject">{i.row.subject || t("(no subject)")}</span>
        <span class="why" class:q={i.reason === "question"}>
          {why(i)}{#if i.reason === "question" && i.detail}: “{i.detail}”{/if}
        </span>
      </span>
    </button>
    {#if keepable}
      <button class="ghost small keep" aria-pressed={keep.has(key(i))} title={t("Keep it in the Inbox")} onclick={() => toggleKeep(i)}>
        {keep.has(key(i)) ? t("Kept") : t("Keep")}
      </button>
    {/if}
  </li>
{/snippet}

<section class="wide-view welcome" aria-label={t("Welcome back")}>
  <div class="scroll">
    <header class="head">
      <button class="ghost" aria-label={t("Back")} title={t("Back")} onclick={onBack}><Icon name="left" size={18} /></button>
      <div class="title">
        <h1>{t("Welcome back")}</h1>
        <p class="muted">
          {t("Since {day}", { day: day(since) })}
          <label class="since">
            <span class="sr">{t("Since")}</span>
            <input type="date" value={ymd(since)} max={ymd(Date.now() / 1000)} onchange={(e) => e.currentTarget.value && (since = new Date(e.currentTarget.value + "T00:00:00").getTime() / 1000)} />
          </label>
        </p>
      </div>
    </header>

    {#if error}<p class="error" role="alert">{error}</p>{/if}
    {#if !data}
      <p class="muted">{t("Sorting what came in…")}</p>
    {:else if !total}
      <div class="calm"><Icon name="sparkle" size={40} /><p>{t("Nothing came in while you were away. Enjoy!")}</p></div>
    {:else}
      <div class="hero">
        <p class="big">
          {tn("{n} of {total} conversation needs you.", "{n} of {total} conversations need you.", data.needs.length, { total })}
        </p>
        <p class="muted">
          {tn("{n} got solved without you", "{n} got solved without you", data.solved.length)} · {tn("{n} was only for your information", "{n} were only for your information", data.fyi.length)}
        </p>
        <div class="hero-actions">
          {#if archived}
            <span class="done">{tn("{n} conversation archived.", "{n} conversations archived.", archived.n)}</span>
            {#if archived.undo}<button class="secondary" onclick={() => void undo()}>{t("Undo")}</button>{/if}
          {:else if toArchive.length}
            <button disabled={busy} onclick={() => void archiveAll()}><Icon name="archive" size={16} />{tn("Archive the solved and FYI one ({n})", "Archive the solved and FYI ones ({n})", toArchive.length)}</button>
          {/if}
          {#if data.needs.length}
            <button class="secondary" onclick={onTriage}><Icon name="sparkle" size={16} />{t("Go through them one by one")}</button>
          {/if}
        </div>
      </div>

      <div class="grid">
        <article class="card needs">
          <h2><Icon name="reply" size={15} />{t("Needs you")} <span class="count">{data.needs.length}</span></h2>
          {#if !data.needs.length}<p class="muted">{t("Nothing waits for you.")}</p>{/if}
          <ul>{#each data.needs as i (key(i))}{@render row(i, false)}{/each}</ul>
        </article>

        <div class="col">
          {#if promises.length || data.meetings.length || documents.length}
            <article class="card">
              <h2><Icon name="sparkle" size={15} />{t("What changed")}</h2>
              {#each promises as p (p.account + p.emailId + p.text)}
                <button class="line" onclick={() => onOpenMail({ account: p.account, emailId: p.emailId, threadId: p.threadId })}>
                  <Icon name="pin" size={13} /><span><strong>{t("{name} promised", { name: p.from ? displayName(p.from) : t("They") })}</strong> “{p.text}”</span>
                </button>
              {/each}
              {#each data.meetings as m (m.account + m.eventId + (m.recurrenceId ?? ""))}
                <button class="line" onclick={() => onMeeting(m)}>
                  <Icon name="calendar" size={13} /><span><strong>{m.title || t("(no title)")}</strong> · {when(m)} <span class="muted">{t("planned or moved")}</span></span>
                </button>
              {/each}
              {#each documents as d (d.account + d.blobId)}
                <button class="line" onclick={() => onOpenAttachment(d)}>
                  <Icon name="paperclip" size={13} /><span><strong>{d.name}</strong> <span class="muted">{d.from ? displayName(d.from) : ""} · {shortDate(d.receivedAt)}</span></span>
                </button>
              {/each}
            </article>
          {/if}

          <article class="card">
            <h2><Icon name="check" size={15} />{t("Solved without you")} <span class="count">{data.solved.length}</span></h2>
            {#if !data.solved.length}<p class="muted">{t("None this time.")}</p>{/if}
            <ul>{#each data.solved as i (key(i))}{@render row(i, true)}{/each}</ul>
          </article>

          <article class="card">
            <h2><Icon name="inbox" size={15} />{t("For your information")} <span class="count">{data.fyi.length}</span></h2>
            {#each fyiGroups as [reason, items] (reason)}
              <button class="group" aria-expanded={openFyi === reason} onclick={() => (openFyi = openFyi === reason ? null : reason)}>
                <span>{why(items[0])}</span><span class="count">{items.length}</span><span class="chev" class:open={openFyi === reason}><Icon name="chevron" size={13} /></span>
              </button>
              {#if openFyi === reason}
                <ul>{#each items as i (key(i))}{@render row(i, true)}{/each}</ul>
              {/if}
            {/each}
          </article>
        </div>
      </div>
      <p class="muted small foot">{t("Sorted on this device from the mail it has; nothing leaves your computer.")}</p>
    {/if}
  </div>
</section>

<style>
  .welcome {
    height: calc(var(--app-h, 100vh) - 2 * var(--pane-gap));
    box-sizing: border-box;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 1.4rem 1.8rem 2rem;
  }
  .head {
    display: flex;
    align-items: center;
    gap: 0.8rem;
    margin-bottom: 1rem;
  }
  .title {
    flex: 1;
  }
  h1 {
    margin: 0;
    font-size: calc(var(--title-size, 1.6rem) * 1.1);
  }
  .muted {
    margin: 0;
    color: var(--muted);
  }
  .small {
    font-size: 0.85em;
  }
  .since {
    margin-left: 0.5rem;
  }
  .since input {
    padding: 0.1rem 0.4rem;
    font-size: 0.9em;
  }
  .sr {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
  }
  .hero {
    margin-bottom: 1.2rem;
    padding: 1.1rem 1.2rem;
    border: 1px solid color-mix(in srgb, var(--accent) 35%, var(--border));
    border-radius: var(--radius);
    background: linear-gradient(135deg, color-mix(in srgb, var(--accent) 14%, var(--surface)), color-mix(in srgb, var(--surface) 80%, transparent));
  }
  .big {
    margin: 0 0 0.2rem;
    font-size: 1.5rem;
    font-weight: 700;
    letter-spacing: -0.01em;
  }
  .hero-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    margin-top: 0.8rem;
  }
  .hero-actions button {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
  .done {
    font-weight: 600;
  }
  .grid {
    display: grid;
    grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
    gap: 1rem;
    align-items: start;
  }
  .col {
    display: grid;
    gap: 1rem;
    min-width: 0;
  }
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card.needs {
    border-color: color-mix(in srgb, var(--accent) 45%, var(--border));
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
  .count {
    padding: 0 0.45rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--fg);
    font-size: 0.85em;
  }
  ul {
    display: grid;
    gap: 0.1rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .item {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .item.kept {
    background: color-mix(in srgb, var(--accent) 7%, transparent);
    border-radius: var(--radius-sm);
  }
  .open {
    display: flex;
    flex: 1;
    align-items: flex-start;
    gap: 0.6rem;
    min-width: 0;
    padding: 0.4rem 0.45rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .open:hover {
    background: var(--hover);
  }
  .text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .top {
    display: flex;
    align-items: baseline;
    gap: 0.4rem;
    min-width: 0;
  }
  .top strong {
    min-width: 0;
    overflow: hidden;
    font-weight: 500;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .top strong.unread {
    font-weight: 700;
  }
  .space {
    flex: none;
    padding: 0 0.4rem;
    border: 1px solid color-mix(in srgb, var(--sc) 45%, transparent);
    border-radius: 999px;
    color: color-mix(in srgb, var(--sc) 70%, var(--fg));
    font-size: 0.72em;
    font-weight: 600;
  }
  time {
    margin-left: auto;
    flex: none;
    color: var(--muted);
    font-size: 0.8em;
  }
  .subject {
    overflow: hidden;
    font-size: 0.9em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .why {
    overflow: hidden;
    color: var(--muted);
    font-size: 0.82em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .why.q {
    color: var(--accent);
  }
  .keep {
    flex: none;
  }
  .line {
    display: flex;
    align-items: baseline;
    gap: 0.45rem;
    width: 100%;
    padding: 0.3rem 0.4rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    font-size: 0.9em;
    text-align: start;
    justify-content: flex-start;
  }
  .line:hover {
    background: var(--hover);
  }
  .group {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    width: 100%;
    padding: 0.35rem 0.45rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 500;
    text-align: start;
    justify-content: flex-start;
  }
  .group > span:first-child {
    flex: 1;
  }
  .group:hover {
    background: var(--hover);
  }
  .chev {
    display: inline-grid;
    transition: transform 0.15s;
  }
  .chev.open {
    transform: rotate(180deg);
  }
  .calm {
    display: grid;
    place-items: center;
    gap: 0.5rem;
    padding: 3rem 1rem;
    color: var(--muted);
  }
  .foot {
    margin-top: 1rem;
  }
  .error {
    color: var(--danger);
  }
  @media (max-width: 1000px) {
    .grid {
      grid-template-columns: minmax(0, 1fr);
    }
  }
</style>
