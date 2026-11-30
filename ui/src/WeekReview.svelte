<script lang="ts">
  // Week in review: a short look back (Friday afternoon, or any time from Today).
  // Your mail against your usual week, each space's week, promises kept and
  // missed, who has been waiting since the week began, and meetings that got no
  // mail afterwards. Cache only (`week_review`, `promises`). "Mail it to me" puts
  // the summary in a new message to yourself.
  import { allPromises, weekReview, type OccurrenceRow, type Row, type SpacePromise, type WeekReview } from "./api";
  import { accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { displayName, escapeHtml, shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { prefs } from "./prefs.svelte";
  import { isKept } from "./promisekeep.svelte";

  type Target = { account: string; emailId: string; threadId: string };
  let {
    onBack,
    onOpen,
    onOpenMail,
    onMeeting,
    onOpenSpace,
    onMailMe,
  }: {
    onBack: () => void;
    onOpen: (row: Row) => void;
    onOpenMail: (to: Target) => void;
    onMeeting: (row: OccurrenceRow) => void;
    onOpenSpace: (id: string) => void;
    /** A new message to yourself with this subject and body. */
    onMailMe: (to: string, subject: string, html: string) => void;
  } = $props();

  let weeksBack = $state(0);
  let review = $state<WeekReview | null>(null);
  let promises = $state<SpacePromise[]>([]);
  let failed = $state(false);
  $effect(() => {
    const w = weeksBack;
    review = null;
    failed = false;
    weekReview(w)
      .then((r) => w === weeksBack && (review = r))
      .catch(() => (failed = true));
  });
  void allPromises()
    .then((p) => (promises = p))
    .catch(() => {});

  const DAY = 86_400;
  const now = Date.now() / 1000;
  const range = $derived.by(() => {
    if (!review) return "";
    const f = dateFormat({ day: "numeric", month: "long" });
    return `${f.format(new Date(review.from * 1000))} – ${f.format(new Date((review.from + 6 * DAY) * 1000))}`;
  });

  // Promises with a date in this week: kept (written again, or ticked) or missed.
  const inWeek = $derived(review ? promises.filter((p) => p.due !== null && p.due >= review!.from && p.due < review!.from + 7 * DAY) : []);
  const kept = $derived(inWeek.filter((p) => p.followed || isKept(p)));
  const missed = $derived(inWeek.filter((p) => !p.followed && !isKept(p) && p.due! < now - DAY));
  const made = $derived(review ? promises.filter((p) => p.mine && p.at >= review!.from && p.at < review!.until).length : 0);

  const spaceOf = (id: string) => (prefs.value.spaces ?? []).find((s) => s.id === id);
  const maxSpace = $derived(Math.max(1, ...(review?.spaces ?? []).map((s) => s.received + s.sent)));

  function span(min: number | null): string {
    if (min === null) return "—";
    if (min < 60) return tn("{n} minute", "{n} minutes", Math.max(1, min));
    if (min < 48 * 60) return tn("{n} hour", "{n} hours", Math.round(min / 60));
    return tn("{n} day", "{n} days", Math.round(min / 1440));
  }
  /** "faster than usual" etc., only when clearly so. */
  function compare(nowMin: number | null, usual: number | null): string | null {
    if (nowMin === null || usual === null || Math.abs(nowMin - usual) < 30) return null;
    return nowMin < usual / 1.3 ? t("faster than usual ({usual})", { usual: span(usual) }) : nowMin > usual * 1.3 ? t("slower than usual ({usual})", { usual: span(usual) }) : null;
  }
  const meetingDay = (m: OccurrenceRow) => dateFormat({ weekday: "long", day: "numeric", month: "short" }).format(new Date(m.startUtc * 1000));

  /** The summary as simple HTML (for "Mail it to me"). */
  function summaryHtml(r: WeekReview): string {
    const li = (s: string) => `<li>${s}</li>`;
    const parts: string[] = [];
    parts.push(`<p>${escapeHtml(t("Week in review: {range}", { range }))}</p>`);
    parts.push(
      `<ul>${li(escapeHtml(t("{n} messages from people ({all} in all)", { n: r.mail.receivedPeople, all: r.mail.received })))}${li(
        escapeHtml(t("You sent {n} (usually {usual})", { n: r.mail.sent, usual: r.mail.usualSent })),
      )}${li(escapeHtml(t("Your reply time: {time}", { time: span(r.mail.replyMinutes) })))}</ul>`,
    );
    if (r.spaces.length)
      parts.push(
        `<p><b>${escapeHtml(t("Spaces"))}</b></p><ul>${r.spaces.map((s) => li(escapeHtml(`${spaceOf(s.id)?.name ?? s.id}: ${t("{received} from them, {sent} from you", { received: s.received, sent: s.sent })}`))).join("")}</ul>`,
      );
    if (missed.length)
      parts.push(`<p><b>${escapeHtml(t("Promises not kept yet"))}</b></p><ul>${missed.map((p) => li(escapeHtml(`${p.mine ? t("You") : p.from ? displayName(p.from) : t("They")}: “${p.text}”`))).join("")}</ul>`);
    if (r.waiting.length)
      parts.push(`<p><b>${escapeHtml(t("Waiting for your answer"))}</b></p><ul>${r.waiting.map((w) => li(escapeHtml(`${w.from.map(displayName).join(", ")} — ${w.subject}`))).join("")}</ul>`);
    if (r.meetingsWithoutFollowUp.length)
      parts.push(
        `<p><b>${escapeHtml(t("Meetings without follow-up"))}</b></p><ul>${r.meetingsWithoutFollowUp.map((m) => li(escapeHtml(`${meetingDay(m)}: ${m.title}`))).join("")}</ul>`,
      );
    return parts.join("");
  }
  function mailMe() {
    const me = accounts.list.find((a) => !a.sharedFrom)?.username;
    if (review && me) onMailMe(me, t("Week in review: {range}", { range }), summaryHtml(review));
  }
</script>

<section class="wide-view review" aria-label={t("Week in review")}>
  <div class="scroll">
    <header class="head">
      <button class="ghost" aria-label={t("Back")} title={t("Back")} onclick={onBack}><Icon name="left" size={18} /></button>
      <div class="title">
        <h1>{t("Week in review")}</h1>
        <p class="muted">{range}{weeksBack === 0 && review ? ` · ${t("so far")}` : ""}</p>
      </div>
      <div class="nav">
        <button class="ghost" aria-label={t("Previous week")} title={t("Previous week")} onclick={() => weeksBack++} disabled={weeksBack >= 52}><Icon name="left" size={16} /></button>
        <button class="ghost" aria-label={t("Next week")} title={t("Next week")} onclick={() => weeksBack--} disabled={weeksBack === 0}><Icon name="right" size={16} /></button>
        <button class="secondary" disabled={!review} onclick={mailMe}><Icon name="mail" size={15} />{t("Mail it to me")}</button>
      </div>
    </header>

    {#if failed}
      <p class="muted">{t("Couldn't read the mail on this device.")}</p>
    {:else if !review}
      <p class="muted">{t("Loading…")}</p>
    {:else}
      {@const r = review}
      <div class="tiles">
        <div class="tile">
          <span class="label">{t("From people")}</span>
          <strong>{r.mail.receivedPeople}</strong>
          <span class="muted">{t("{n} messages in all", { n: r.mail.received })}</span>
        </div>
        <div class="tile">
          <span class="label">{t("You sent")}</span>
          <strong>{r.mail.sent}</strong>
          <span class="muted">{t("usually {n} a week", { n: r.mail.usualSent })}</span>
        </div>
        <div class="tile">
          <span class="label">{t("Your reply time")}</span>
          <strong>{span(r.mail.replyMinutes)}</strong>
          <span class="muted">{compare(r.mail.replyMinutes, r.mail.usualReplyMinutes) ?? t("median this week")}</span>
        </div>
        <div class="tile">
          <span class="label">{t("Promises")}</span>
          <strong>{kept.length}/{inWeek.length}</strong>
          <span class="muted">{t("kept this week · {n} new from you", { n: made })}</span>
        </div>
      </div>

      <div class="grid">
        {#if r.spaces.length}
          <article class="card">
            <h2><Icon name="compass" size={15} />{t("Your spaces this week")}</h2>
            {#each r.spaces as w (w.id)}
              {@const s = spaceOf(w.id)}
              {#if s}
                <button class="bar-row" onclick={() => onOpenSpace(s.id)} style:--sc={s.color || "var(--accent)"}>
                  <span class="bar-name">{s.name}</span>
                  <span class="bar"><span style:width="{((w.received + w.sent) / maxSpace) * 100}%"></span></span>
                  <span class="muted small">{t("{received} in · {sent} out", { received: w.received, sent: w.sent })}</span>
                </button>
              {/if}
            {/each}
          </article>
        {/if}

        {#if missed.length}
          <article class="card warn">
            <h2><Icon name="pin" size={15} />{t("Promises not kept yet")}</h2>
            {#each missed as p (p.account + p.emailId + p.text)}
              <button class="row" onclick={() => onOpenMail({ account: p.account, emailId: p.emailId, threadId: p.threadId })}>
                <span class="who">{p.mine ? t("You promised") : t("{name} promised", { name: p.from ? displayName(p.from) : t("They") })}</span>
                <span class="quote">“{p.text}”</span>
              </button>
            {/each}
          </article>
        {/if}

        {#if r.waiting.length}
          <article class="card">
            <h2><Icon name="reply" size={15} />{t("Still waiting for your answer")}</h2>
            {#each r.waiting as w (w.account + w.id)}
              <button class="row mail" onclick={() => onOpen(w)}>
                <Avatar address={w.from[0]} size={26} />
                <span class="row-text"><span>{w.from.map(displayName).join(", ")}</span><span class="muted small">{w.subject || t("(no subject)")} · {shortDate(w.receivedAt)}</span></span>
              </button>
            {/each}
          </article>
        {/if}

        {#if r.meetings}
        <article class="card">
          <h2><Icon name="calendar" size={15} />{t("Meetings")}</h2>
          <p class="muted">{tn("{n} meeting with others", "{n} meetings with others", r.meetings)}</p>
          {#if r.meetingsWithoutFollowUp.length}
            <p class="sub">{t("No mail with them afterwards:")}</p>
            {#each r.meetingsWithoutFollowUp as m (m.account + m.eventId + (m.recurrenceId ?? ""))}
              <button class="row" onclick={() => onMeeting(m)}>
                <span class="who">{m.title || t("(no title)")}</span>
                <span class="muted small">{meetingDay(m)} · {t("send a summary")}</span>
              </button>
            {/each}
          {:else}
            <p class="muted small">{t("Every meeting had mail afterwards.")}</p>
          {/if}
        </article>
        {/if}
      </div>
      <p class="muted small foot">{t("Made from the mail on this device; nothing leaves your computer.")}</p>
    {/if}
  </div>
</section>

<style>
  .review {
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
    margin-bottom: 1.2rem;
  }
  .title {
    flex: 1;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .nav {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .nav .secondary {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    margin-left: 0.5rem;
  }
  .muted {
    margin: 0;
    color: var(--muted);
  }
  .small {
    font-size: 0.85em;
  }
  .tiles {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(12rem, 1fr));
    gap: 1rem;
    margin-bottom: 1rem;
  }
  .tile {
    display: grid;
    gap: 0.1rem;
    padding: 0.9rem 1rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .tile .label {
    color: var(--muted);
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .tile strong {
    font-size: 1.8rem;
  }
  .tile .muted {
    font-size: 0.85em;
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(20rem, 1fr));
    gap: 1rem;
    align-items: start;
  }
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card.warn {
    border-color: color-mix(in srgb, #f59e0b 45%, var(--border));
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
  .sub {
    margin: 0.5rem 0 0.2rem;
    font-weight: 600;
    font-size: 0.9em;
  }
  .bar-row,
  .row {
    display: grid;
    width: 100%;
    gap: 0.15rem;
    padding: 0.35rem 0.4rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: stretch;
  }
  .row.mail {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    justify-content: flex-start;
  }
  .bar-row:hover,
  .row:hover {
    background: var(--hover);
  }
  .bar-row {
    grid-template-columns: 8rem 1fr auto;
    align-items: center;
    gap: 0.6rem;
  }
  .bar-name {
    overflow: hidden;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .bar {
    height: 0.55rem;
    border-radius: 999px;
    background: var(--hover);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    border-radius: 999px;
    background: var(--sc);
  }
  .who {
    font-weight: 600;
    font-size: 0.88em;
  }
  .quote {
    font-style: italic;
  }
  .row-text {
    display: grid;
    min-width: 0;
  }
  .row-text > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .foot {
    margin-top: 1rem;
  }
</style>
