<script lang="ts">
  // The digest on top of a long conversation: where things stand without
  // scrolling through every reply. Open questions to you (asked after your last
  // message), promises on both sides, dates still ahead, who joined along the way,
  // and the latest version of each attachment. From the cached text
  // (`thread_digest`); folded to one line until opened (remembered on this device).
  import { saveAttachment, threadDigest, type Digest, type EmailView, type EventHint } from "./api";
  import { displayName, shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { documentKey } from "./spacematch";

  let {
    account,
    threadId,
    emails,
    onJump,
    onEventFrom,
  }: {
    account: string;
    threadId: string;
    emails: EmailView[];
    /** Show this message of the conversation. */
    onJump: (emailId: string) => void;
    onEventFrom?: (title: string, description: string, when?: EventHint) => void;
  } = $props();

  const KEY = "tern.digestOpen";
  let open = $state(localStorage.getItem(KEY) === "1");
  let digest = $state<Digest | null>(null);
  $effect(() => {
    void emails.length;
    const [a, th] = [account, threadId];
    void threadDigest(a, th)
      .then((d) => a === account && th === threadId && (digest = d))
      .catch(() => (digest = null));
  });
  function toggle() {
    open = !open;
    localStorage.setItem(KEY, open ? "1" : "0");
  }

  /** The newest version of each attachment (by document name). */
  const documents = $derived.by(() => {
    const newest = new Map<string, { emailId: string; at: number; from: string; blobId: string; name: string; size: number }>();
    for (const e of emails) {
      for (const a of e.attachments) {
        if (!a.name) continue;
        const k = documentKey(a.name);
        const known = newest.get(k);
        if (!known || e.receivedAt > known.at)
          newest.set(k, { emailId: e.id, at: e.receivedAt, from: e.from[0] ? displayName(e.from[0]) : "", blobId: a.blobId, name: a.name, size: a.size });
      }
    }
    return [...newest.values()].sort((a, b) => b.at - a.at);
  });

  const openPromises = $derived((digest?.promises ?? []).filter((p) => !p.followed));
  const summary = $derived.by(() => {
    const d = digest;
    if (!d) return "";
    const parts: string[] = [];
    if (d.questions.length) parts.push(tn("{n} open question", "{n} open questions", d.questions.length));
    if (openPromises.length) parts.push(tn("{n} open promise", "{n} open promises", openPromises.length));
    if (d.dates.length) parts.push(tn("{n} date", "{n} dates", d.dates.length));
    if (d.joined.length) parts.push(tn("{n} joined later", "{n} joined later", d.joined.length));
    if (documents.length) parts.push(tn("{n} document", "{n} documents", documents.length));
    return parts.join(" · ");
  });
  const whoLabel = (who: string) => who || t("You");
  const dateLabel = (at: number) => dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(at * 1000));
  const subject = $derived(emails[0]?.subject ?? "");
</script>

{#if digest && summary}
  <section class="digest" aria-label={t("Where this conversation stands")}>
    <button class="head" aria-expanded={open} onclick={toggle}>
      <Icon name="sparkle" size={14} />
      <strong>{t("Where it stands")}</strong>
      <span class="sum">{summary}</span>
      <span class="chev" class:open><Icon name="chevron" size={14} /></span>
    </button>
    {#if open}
      <div class="body">
        {#if digest.questions.length}
          <div class="block">
            <h3>{t("Open questions to you")}</h3>
            {#each digest.questions as q (q.emailId + q.text)}
              <button class="line" onclick={() => onJump(q.emailId)}><span class="who">{whoLabel(q.who)}</span><span class="q">{q.text}</span></button>
            {/each}
          </div>
        {/if}
        {#if digest.promises.length}
          <div class="block">
            <h3>{t("Promises")}</h3>
            {#each digest.promises as p (p.emailId + p.text)}
              <button class="line" class:kept={!!p.followed} onclick={() => onJump(p.emailId)}>
                <span class="who">{whoLabel(p.who)}</span>
                <span class="q">“{p.text}”</span>
                {#if p.due}<span class="tag">{t("due {date}", { date: dateLabel(p.due) })}</span>{/if}
                {#if p.followed}<span class="tag ok">{t("wrote again {date}", { date: shortDate(p.followed) })}</span>{/if}
              </button>
            {/each}
          </div>
        {/if}
        {#if digest.dates.length}
          <div class="block">
            <h3>{t("Dates mentioned")}</h3>
            <div class="chips">
              {#each digest.dates as d (d.at)}
                <button
                  class="chip"
                  title={onEventFrom ? t("Add to calendar") : d.text}
                  onclick={() => (onEventFrom ? onEventFrom(subject, "", { start: new Date(d.at * 1000) }) : onJump(d.emailId))}
                >
                  <Icon name="calendar" size={12} />{dateLabel(d.at)} <span class="muted">“{d.text}”</span>
                </button>
              {/each}
            </div>
          </div>
        {/if}
        {#if digest.joined.length}
          <div class="block">
            <h3>{t("Joined along the way")}</h3>
            <p class="plain">{digest.joined.map((j) => `${j.name ?? j.email} (${shortDate(j.at)})`).join(", ")}</p>
          </div>
        {/if}
        {#if documents.length}
          <div class="block">
            <h3>{t("Latest documents")}</h3>
            {#each documents.slice(0, 6) as a (a.blobId)}
              <div class="doc">
                <button class="line" onclick={() => onJump(a.emailId)}><Icon name="paperclip" size={13} /><span class="q">{a.name}</span><span class="tag">{a.from} · {shortDate(a.at)}</span></button>
                <button class="ghost" aria-label={t("Save")} title={t("Save")} onclick={() => void saveAttachment(account, a.blobId, a.name)}><Icon name="download" size={14} /></button>
              </div>
            {/each}
          </div>
        {/if}
        {#if digest.unreadTexts}
          <p class="plain small">{tn("{n} message isn't on this device yet; open it to include it.", "{n} messages aren't on this device yet; open them to include them.", digest.unreadTexts)}</p>
        {/if}
      </div>
    {/if}
  </section>
{/if}

<style>
  .digest {
    margin: 0.4rem 1.1rem 0.6rem;
    border: 1px solid color-mix(in srgb, var(--accent) 30%, var(--border));
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--accent) 5%, var(--surface));
  }
  .head {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    width: 100%;
    padding: 0.5rem 0.8rem;
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .head strong {
    flex: none;
  }
  .sum {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    color: var(--muted);
    font-size: 0.88em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .chev {
    display: inline-grid;
    transition: transform 0.15s;
  }
  .chev.open {
    transform: rotate(180deg);
  }
  .body {
    display: grid;
    gap: 0.7rem;
    padding: 0 0.8rem 0.7rem;
  }
  h3 {
    margin: 0 0 0.25rem;
    color: var(--muted);
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    text-transform: uppercase;
  }
  .line {
    display: flex;
    align-items: baseline;
    gap: 0.5rem;
    width: 100%;
    padding: 0.2rem 0.3rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .line:hover {
    background: var(--hover);
  }
  .line.kept {
    opacity: 0.65;
  }
  .who {
    flex: none;
    font-weight: 650;
    font-size: 0.88em;
  }
  .q {
    flex: 1;
    min-width: 0;
  }
  .tag {
    flex: none;
    padding: 0 0.45rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--muted);
    font-size: 0.78em;
  }
  .tag.ok {
    background: color-mix(in srgb, #16a34a 14%, transparent);
    color: color-mix(in srgb, #16a34a 75%, var(--fg));
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.15rem 0.6rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 14%, transparent);
    color: var(--fg);
    font-size: 0.85em;
    font-weight: 600;
  }
  .chip .muted {
    color: var(--muted);
    font-weight: 400;
  }
  .doc {
    display: flex;
    align-items: center;
  }
  .plain {
    margin: 0;
    font-size: 0.9em;
  }
  .small {
    color: var(--muted);
    font-size: 0.8em;
  }
</style>
