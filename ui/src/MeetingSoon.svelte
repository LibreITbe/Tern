<script lang="ts">
  // "Design sync starts in 4 minutes · Open the meeting page": a quiet card (bottom
  // right) from 10 minutes before a meeting with other people until 5 minutes after
  // it began. Dismissed per meeting for this session. From the cache only.
  import { onDestroy } from "svelte";
  import { cancelSend, discardDraft, getEvent, listOccurrences, runningLate, toCommandError, translateMessage, type OccurrenceRow, type SendResult } from "./api";
  import { lang, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import JoinButton from "./JoinButton.svelte";

  let { onOpen }: { onOpen: (row: OccurrenceRow) => void } = $props();

  const KEY = "tern.meetingSoonDismissed";
  let dismissed = $state<string[]>(JSON.parse(sessionStorage.getItem(KEY) ?? "[]"));
  let soon = $state<OccurrenceRow | null>(null);
  let now = $state(Date.now() / 1000);
  /** Event id → has other people (asked once per event). */
  const withPeople = new Map<string, boolean>();
  const id = (r: OccurrenceRow) => `${r.account}|${r.eventId}|${r.recurrenceId ?? ""}|${r.startUtc}`;

  async function check() {
    now = Date.now() / 1000;
    const rows = await listOccurrences(Math.floor(now - 300), Math.floor(now + 600)).catch(() => [] as OccurrenceRow[]);
    for (const r of rows) {
      if (r.allDay || r.status === "cancelled" || r.myStatus === "declined") continue;
      if (r.startUtc > now + 600 || r.startUtc < now - 300 || dismissed.includes(id(r))) continue;
      const k = `${r.account}|${r.eventId}`;
      if (!withPeople.has(k)) {
        const e = await getEvent(r.account, r.eventId).catch(() => null);
        withPeople.set(k, (e?.participants.length ?? 0) >= 2);
      }
      if (withPeople.get(k)) {
        soon = r;
        return;
      }
    }
    soon = null;
  }
  void check();
  const timer = setInterval(() => void check(), 30_000);
  onDestroy(() => clearInterval(timer));

  function dismiss() {
    if (!soon) return;
    dismissed = [...dismissed, id(soon)];
    sessionStorage.setItem(KEY, JSON.stringify(dismissed));
    soon = null;
  }
  const minutes = $derived(soon ? Math.round((soon.startUtc - now) / 60) : 0);

  // "Running late": 5 / 10 / 15 minutes → a note to everyone else, held for undo send.
  let lateOpen = $state(false);
  let lateBusy = $state(false);
  let lateError = $state<string | null>(null);
  /** The note sent for a meeting (by card id): Undo while held. */
  let late = $state<{ id: string; account: string; sent: SendResult; people: number } | null>(null);
  let tick = $state(Date.now());
  const ticker = setInterval(() => (tick = Date.now()), 1000);
  onDestroy(() => clearInterval(ticker));
  const held = $derived(!!late && late.sent.sendAt !== null && late.sent.sendAt * 1000 > tick);

  async function sendLate(r: OccurrenceRow, n: number) {
    lateBusy = true;
    lateError = null;
    try {
      const res = await runningLate(r.account, r.eventId, n, lang.value === "nl");
      late = { id: id(r), ...res };
      lateOpen = false;
    } catch (e) {
      lateError = translateMessage(toCommandError(e).message);
    } finally {
      lateBusy = false;
    }
  }
  async function undoLate() {
    const l = late;
    if (!l) return;
    late = null;
    try {
      const draft = await cancelSend(l.account, l.sent.emailId, l.sent.threadId, l.sent.submissionId);
      await discardDraft(l.account, draft.id);
    } catch (e) {
      lateError = translateMessage(toCommandError(e).message);
    }
  }
</script>

{#if soon}
  {@const r = soon}
  <aside class="soon" role="status" aria-label={t("A meeting is about to start")}>
    <div class="text">
      <strong>{r.title || t("(no title)")}</strong>
      <span>{minutes > 0 ? tn("starts in {n} minute", "starts in {n} minutes", minutes) : minutes === 0 ? t("starts now") : t("has started")}</span>
    </div>
    <div class="buttons">
      <button class="small" onclick={() => (dismiss(), onOpen(r))}><Icon name="note" size={14} />{t("Open the meeting page")}</button>
      {#if r.meeting}<JoinButton meeting={r.meeting} small />{/if}
      {#if late?.id !== id(r)}
        <button class="small secondary" aria-expanded={lateOpen} onclick={() => ((lateOpen = !lateOpen), (lateError = null))}><Icon name="clock" size={14} />{t("Running late")}</button>
      {/if}
      <button class="ghost small" aria-label={t("Dismiss")} title={t("Dismiss")} onclick={dismiss}><Icon name="close" size={14} /></button>
    </div>
    {#if lateOpen && late?.id !== id(r)}
      <div class="buttons" role="group" aria-label={t("Running late")}>
        {#each [5, 10, 15] as n (n)}
          <button class="small secondary" disabled={lateBusy} onclick={() => void sendLate(r, n)}>{t("{n} min late", { n })}</button>
        {/each}
      </div>
    {/if}
    {#if late?.id === id(r)}
      <div class="late">
        <span>{tn("Late note sent to {n} person.", "Late note sent to {n} people.", late.people)}</span>
        {#if held}<button class="ghost small" onclick={() => void undoLate()}>{t("Undo")}</button>{/if}
      </div>
    {/if}
    {#if lateError}<p class="error">{lateError}</p>{/if}
  </aside>
{/if}

<style>
  .soon {
    position: fixed;
    right: 1.2rem;
    bottom: 1.2rem;
    z-index: 40;
    display: grid;
    gap: 0.5rem;
    max-width: 24rem;
    padding: 0.8rem 0.9rem;
    border: 1px solid color-mix(in srgb, var(--accent) 40%, var(--border));
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  .text {
    display: grid;
  }
  .text span {
    color: var(--muted);
    font-size: 0.88em;
  }
  .buttons {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }
  .late {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    color: var(--muted);
    font-size: 0.88em;
  }
  .error {
    margin: 0;
    color: var(--danger, #dc2626);
    font-size: 0.88em;
  }
  .buttons button {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }
</style>
