<script lang="ts" module>
  import type { Ask } from "./api";

  export type Answer = "yes" | "no" | "check" | "willDo" | "done" | "cant";

  /** Questions get yes / no / I'll check, requests will do / done / can't. */
  export const answerChoices = (a: Ask): Answer[] => (a.kind === "question" ? ["yes", "no", "check"] : ["willDo", "done", "cant"]);

  const SENTENCES: Record<Answer, [string, string]> = {
    yes: ["Yes, that works.", "Ja, dat is goed."],
    no: ["No, sorry, that doesn't work for me.", "Nee, helaas lukt dat niet."],
    check: ["I'll check and get back to you.", "Ik kijk het na en laat het je weten."],
    willDo: ["Will do.", "Doe ik."],
    done: ["Done.", "Is gebeurd."],
    cant: ["Sorry, I can't do that.", "Sorry, dat lukt me niet."],
  };

  const esc = (s: string) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");

  /**
   * The reply, in the message's language (not the app's: it goes to them): a greeting with the
   * sender's first name, each answered ask quoted with its answer under it (the composer's reply
   * coach then counts it as covered), a sign-off. Escaped HTML for the composer's intro.
   */
  export function replyHtml(answered: [Ask, Answer][], name: string | null | undefined, dutch: boolean): string {
    const first = name
      ?.trim()
      .split(/[\s,]+/)
      .find((w) => /\p{L}/u.test(w))
      ?.replace(/^["']+|["']+$/g, "");
    const who = name && !name.includes("@") && first ? ` ${first}` : "";
    const greeting = (dutch ? "Hoi" : "Hi") + who + ",";
    const items = answered.map(([q, a]) => `<blockquote>${esc(q.text)}</blockquote><p>${esc(SENTENCES[a][dutch ? 1 : 0])}</p>`).join("");
    return `<p>${esc(greeting)}</p>${items}<p>${esc(dutch ? "Groeten," : "Best regards,")}</p>`;
  }
</script>

<script lang="ts">
  import Icon from "./Icon.svelte";
  import { messageAsks, type EmailView } from "./api";
  import { lang, t, tn } from "./i18n.svelte";

  /**
   * Smart reply drafts: when the open message asks things (the reply coach's questions and
   * requests), a quiet line offers "Draft a reply"; it opens the asks with answers to pick, and
   * "Write reply" starts a reply with them worded above the quote. Nothing for own mail or
   * automated senders (Rust says so with no asks).
   */
  let { account, email, onWrite }: { account: string; email: EmailView; onWrite: (html: string) => void } = $props();

  let found = $state<{ id: string; asks: Ask[]; dutch: boolean } | null>(null);
  let opened = $state(false);
  let answers = $state<Record<number, Answer>>({});

  $effect(() => {
    const id = email.id;
    const threadId = email.threadId;
    const dutch = lang.value === "nl";
    opened = false;
    answers = {};
    void messageAsks(account, id, threadId, dutch)
      .then((r) => {
        if (email.id === id) found = { id, ...r };
      })
      .catch(() => {});
  });

  const asks = $derived(found?.id === email.id ? found.asks : []);

  const label = (a: Answer) =>
    ({ yes: t("Yes"), no: t("No"), check: t("I'll check"), willDo: t("Will do"), done: t("Done"), cant: t("Can't") })[a];

  function write() {
    const picked = asks.flatMap((q, i): [Ask, Answer][] => (answers[i] ? [[q, answers[i]]] : []));
    if (!picked.length || !found) return;
    const from = email.from[0];
    onWrite(replyHtml(picked, from?.name ?? null, found.dutch));
    opened = false;
  }
</script>

{#if asks.length}
  {#if !opened}
    <div class="quiet-line" role="status">
      <Icon name="sparkle" size={15} />
      <span>{tn("This message asks one thing.", "This message asks {n} things.", asks.length)}</span>
      <button class="ghost small" onclick={() => (opened = true)}>{t("Draft a reply")}</button>
    </div>
  {:else}
    <div class="smart" role="group" aria-label={t("Draft a reply")}>
      <p class="hint">{t("Pick an answer for each; Tern writes the reply for you to check.")}</p>
      {#each asks as q, i (i)}
        <div class="ask">
          <blockquote>{q.text}</blockquote>
          <div class="choices">
            {#each answerChoices(q) as a (a)}
              <button
                class="small chip"
                class:secondary={answers[i] !== a}
                aria-pressed={answers[i] === a}
                onclick={() => {
                  if (answers[i] === a) delete answers[i];
                  else answers[i] = a;
                }}>{label(a)}</button
              >
            {/each}
          </div>
        </div>
      {/each}
      <div class="actions">
        <button class="small" disabled={!Object.keys(answers).length} onclick={write}><Icon name="reply" size={14} />{t("Write reply")}</button>
        <button class="small secondary" onclick={() => (opened = false)}>{t("Cancel")}</button>
      </div>
    </div>
  {/if}
{/if}

<style>
  /* As the reader's quiet lines. */
  .quiet-line {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    margin: 0 1.1rem 0.45rem;
    color: var(--muted);
    font-size: 0.84em;
  }
  .quiet-line > span {
    flex: 1 1 0;
    min-width: 0;
  }
  .quiet-line > :global(svg) {
    color: var(--accent);
    flex: none;
  }
  .quiet-line > button {
    flex: none;
  }
  .smart {
    margin: 0 1.1rem 0.6rem;
    padding: 0.75rem 0.9rem;
    border: 1px solid var(--border);
    border-radius: 0.6rem;
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.85rem;
  }
  blockquote {
    margin: 0 0 0.35rem;
    padding-left: 0.6rem;
    border-left: 3px solid var(--border);
    font-style: italic;
  }
  .choices,
  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .chip {
    border-radius: 999px;
  }
</style>
