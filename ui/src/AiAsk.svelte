<script lang="ts">
  // "<app> wants to use Tern": asked when an AI app connects for the first time
  // (src-tauri/src/mcp). Also says when an assistant saved a draft. Mounted
  // once in the main window (App.svelte).
  import { listen } from "@tauri-apps/api/event";
  import { onDestroy } from "svelte";
  import { aiAnswer, aiStatus, type AiEvent } from "./api";
  import { modal } from "./dialog";
  import { t } from "./i18n.svelte";
  import { prefs } from "./prefs.svelte";

  let asks = $state<{ id: number; client: string }[]>([]);
  let note = $state<string | null>(null);
  let noteTimer: ReturnType<typeof setTimeout> | undefined;
  const ask = $derived(asks[0]);

  // A question asked before this window listened (e.g. at start).
  void aiStatus()
    .then((s) => (asks = s.asking.map(([id, client]) => ({ id, client }))))
    .catch(() => {});

  const unlisten = listen<AiEvent>("tern-ai", (e) => {
    const p = e.payload;
    if (p.kind === "ask" && !asks.some((a) => a.id === p.id)) asks = [...asks, { id: p.id, client: p.client }];
    else if (p.kind === "asked") asks = asks.filter((a) => a.id !== p.id);
    else if (p.kind === "draft") {
      note = t("{app} saved a draft: “{subject}”. It's in Drafts for you to check and send.", { app: p.client, subject: p.subject || t("(no subject)") });
      clearTimeout(noteTimer);
      noteTimer = setTimeout(() => (note = null), 8000);
    }
  });
  onDestroy(() => {
    void unlisten.then((f) => f());
    clearTimeout(noteTimer);
  });

  function answer(allow: boolean) {
    if (!ask) return;
    const id = ask.id;
    asks = asks.filter((a) => a.id !== id);
    void aiAnswer(id, allow);
  }
</script>

{#if ask}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="backdrop" onkeydown={(e) => e.stopPropagation()}>
    <div class="box" role="dialog" aria-modal="true" aria-labelledby="ai-ask-title" use:modal={{ onClose: () => answer(false) }}>
      <h2 id="ai-ask-title">{t("{app} wants to use Tern", { app: ask.client })}</h2>
      <p>{t("It could search and read your mail, agenda and contacts.")}</p>
      {#if prefs.value.aiDrafts}
        <p>{t("It could also save drafts. It can't send, move or delete anything.")}</p>
      {:else}
        <p>{t("It can't send, move or delete anything.")}</p>
      {/if}
      <p class="muted">{t("What it reads goes to the AI it uses. Allow only apps you started yourself. You can remove it later in Settings › System.")}</p>
      <div class="actions">
        <button class="secondary" onclick={() => answer(false)}>{t("Don't allow")}</button>
        <button class="primary" onclick={() => answer(true)}>{t("Allow")}</button>
      </div>
    </div>
  </div>
{/if}

{#if note}
  <div class="note" role="status">{note}</div>
{/if}

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 80;
    display: grid;
    place-items: center;
    background: rgba(10, 12, 18, 0.45);
    backdrop-filter: blur(3px);
  }
  .box {
    width: min(28rem, 92vw);
    padding: 1.3rem 1.4rem;
    border-radius: 16px;
    background-color: var(--surface);
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
    display: grid;
    gap: 0.7rem;
  }
  h2 {
    margin: 0;
    font-size: 1.1rem;
    overflow-wrap: anywhere;
  }
  p {
    margin: 0;
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: 0.6rem;
    margin-top: 0.3rem;
  }
  .note {
    position: fixed;
    left: 50%;
    bottom: 1.2rem;
    transform: translateX(-50%);
    z-index: 70;
    max-width: min(34rem, 92vw);
    padding: 0.7rem 1rem;
    border-radius: 12px;
    background-color: var(--float-bg, var(--surface));
    border: 1px solid var(--border);
    box-shadow: var(--shadow-lg);
  }
</style>
