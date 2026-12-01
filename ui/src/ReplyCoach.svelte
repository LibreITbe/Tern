<script lang="ts">
  // Reply coach (Composer, replies): the questions and requests of the message
  // being answered, ticked off as the reply covers them (`coachmatch.ts`).
  // "Answer here" quotes one at the caret so the answer goes right under it;
  // the tick marks one as handled by hand. Sending with open ones asks first.
  import type { Ask } from "./api";
  import { t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";

  let {
    asks,
    done,
    who,
    onAnswerHere,
    onToggle,
  }: {
    asks: Ask[];
    /** Which asks count as answered (automatically or ticked). */
    done: (a: Ask) => boolean;
    /** Who asked (the sender's name). */
    who: string;
    onAnswerHere: (a: Ask) => void;
    onToggle: (a: Ask) => void;
  } = $props();

  const KEY = "tern.coachOpen";
  let open = $state(localStorage.getItem(KEY) !== "0");
  function toggleOpen() {
    open = !open;
    localStorage.setItem(KEY, open ? "1" : "0");
  }
  const answered = $derived(asks.filter((a) => done(a)).length);
  const all = $derived(answered === asks.length);
</script>

<section class="coach" class:all aria-label={t("Reply coach")}>
  <button class="head" aria-expanded={open} onclick={toggleOpen}>
    <Icon name={all ? "check" : "sparkle"} size={15} />
    <strong>{t("Reply coach")}</strong>
    <span class="summary">
      {tn("{name} asked {n} thing", "{name} asked {n} things", asks.length, { name: who })} ·
      {all ? t("all answered") : tn("{n} answered", "{n} answered", answered)}
    </span>
    <span class="meter" aria-hidden="true"><i style:width={`${(answered / asks.length) * 100}%`}></i></span>
    <span class="chev" class:open><Icon name="chevron" size={14} /></span>
  </button>
  {#if open}
    <ul>
      {#each asks as a (a.text)}
        {@const ok = done(a)}
        <li class:ok>
          <button
            class="tick"
            role="checkbox"
            aria-checked={ok}
            aria-label={ok ? t("Answered: {ask}", { ask: a.text }) : t("Not answered yet: {ask}", { ask: a.text })}
            title={ok ? t("Answered") : t("Mark as answered")}
            onclick={() => onToggle(a)}
          >
            {#if ok}<Icon name="check" size={12} />{/if}
          </button>
          <span class="kind">{a.kind === "question" ? t("Question") : t("Request")}</span>
          <span class="text">{a.text}</span>
          {#if !ok}
            <button class="ghost small here" title={t("Quote it here and answer right under it")} onclick={() => onAnswerHere(a)}>{t("Answer here")}</button>
          {/if}
        </li>
      {/each}
    </ul>
  {/if}
</section>

<style>
  .coach {
    flex: none;
    margin: 0.2rem 1rem 0.4rem;
    border: 1px solid color-mix(in srgb, #d97706 35%, var(--border));
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, #d97706 5%, transparent);
    font-size: 0.88em;
  }
  .coach.all {
    border-color: color-mix(in srgb, #16a34a 35%, var(--border));
    background: color-mix(in srgb, #16a34a 5%, transparent);
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.5rem;
    width: 100%;
    padding: 0.4rem 0.7rem;
    border: none;
    background: none;
    color: inherit;
    text-align: left;
    cursor: pointer;
  }
  .head > :global(svg:first-child) {
    color: #d97706;
  }
  .all .head > :global(svg:first-child) {
    color: #16a34a;
  }
  .summary {
    color: var(--muted);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meter {
    flex: none;
    width: 4rem;
    height: 0.3rem;
    margin-left: auto;
    border-radius: 999px;
    background: var(--hover);
    overflow: hidden;
  }
  .meter i {
    display: block;
    height: 100%;
    background: #16a34a;
    transition: width 0.25s var(--ease);
  }
  .chev {
    display: inline-flex;
    color: var(--muted);
  }
  .chev.open {
    transform: rotate(180deg);
  }
  ul {
    display: grid;
    gap: 0.15rem;
    max-height: 10rem;
    overflow-y: auto;
    margin: 0;
    padding: 0 0.7rem 0.5rem;
    list-style: none;
  }
  li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    min-height: 1.9rem;
  }
  .tick {
    flex: none;
    display: grid;
    place-items: center;
    width: 1.05rem;
    height: 1.05rem;
    padding: 0;
    border: 1.5px solid var(--faint);
    border-radius: 50%;
    background: none;
    color: #fff;
    cursor: pointer;
  }
  li.ok .tick {
    border-color: #16a34a;
    background: #16a34a;
  }
  .kind {
    flex: none;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--muted);
    font-size: 0.85em;
  }
  .text {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  li.ok .text {
    color: var(--muted);
    text-decoration: line-through;
    text-decoration-color: color-mix(in srgb, var(--muted) 50%, transparent);
  }
  .here {
    flex: none;
  }
</style>
