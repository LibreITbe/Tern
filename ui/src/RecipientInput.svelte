<script lang="ts">
  // A recipients field ("Name <a@b>, c@d") that suggests addresses for the
  // one being typed: contacts and people written to (all accounts, from Rust).
  import { suggestAddresses, type Suggestion } from "./api";
  import Avatar from "./Avatar.svelte";
  import Icon from "./Icon.svelte";
  import { t, tn } from "./i18n.svelte";

  let {
    value = $bindable(""),
    label,
    onchange,
  }: {
    value: string;
    label: string;
    onchange: () => void;
  } = $props();

  let input = $state<HTMLInputElement | null>(null);
  let suggestions = $state<Suggestion[]>([]);
  let active = $state(0);
  let token = { start: 0, end: 0 };
  let timer: ReturnType<typeof setTimeout> | undefined;
  let asked = 0;

  /** The address being typed: between the commas around the caret. */
  function currentToken(): { start: number; end: number; text: string } {
    const caret = input?.selectionStart ?? value.length;
    const start = value.lastIndexOf(",", caret - 1) + 1;
    const next = value.indexOf(",", caret);
    const end = next === -1 ? value.length : next;
    return { start, end, text: value.slice(start, end).trim() };
  }

  function typed() {
    onchange();
    const tok = currentToken();
    token = tok;
    clearTimeout(timer);
    // Already a full "Name <address>": nothing to suggest.
    if (tok.text.length < 1 || tok.text.includes("<")) {
      suggestions = [];
      return;
    }
    const ticket = ++asked;
    timer = setTimeout(async () => {
      const found = await suggestAddresses(tok.text).catch(() => []);
      if (ticket !== asked) return;
      suggestions = found;
      active = 0;
    }, 120);
  }

  function format(s: { name: string | null; email: string }): string {
    if (!s.name) return s.email;
    // Quote names with characters that mean something in an address list.
    const name = /[",;<>@()[\]:\\]/.test(s.name) ? `"${s.name.replaceAll("\\", "\\\\").replaceAll('"', '\\"')}"` : s.name;
    return `${name} <${s.email}>`;
  }

  function accept(s: Suggestion) {
    const before = value.slice(0, token.start);
    const after = value.slice(token.end).replace(/^\s*,?\s*/, "");
    const lead = before.trim() ? " " : "";
    // A group adds its members (expanded here: no server-side lists),
    // except addresses already in the field.
    const present = value.toLowerCase();
    const text = s.members
      ? s.members
          .filter((m) => !present.includes(m.email.toLowerCase()))
          .map(format)
          .join(", ")
      : format(s);
    const inserted = text ? `${lead}${text}, ` : lead;
    value = before + inserted + after;
    suggestions = [];
    onchange();
    const caret = (before + inserted).length;
    queueMicrotask(() => {
      input?.focus();
      input?.setSelectionRange(caret, caret);
    });
  }

  function onKeydown(e: KeyboardEvent) {
    if (!suggestions.length) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      active = (active + 1) % suggestions.length;
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      active = (active - 1 + suggestions.length) % suggestions.length;
    } else if (e.key === "Enter" || e.key === "Tab") {
      e.preventDefault();
      accept(suggestions[active]);
    } else if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      suggestions = [];
    }
  }

  /** Puts the caret in the field (a new message starts here). */
  export function focus() {
    input?.focus();
  }
</script>

<div class="field">
  <input
    bind:this={input}
    bind:value
    aria-label={label}
    autocomplete="off"
    spellcheck="false"
    role="combobox"
    aria-expanded={suggestions.length > 0}
    aria-controls="{label}-suggestions"
    aria-autocomplete="list"
    oninput={typed}
    onkeydown={onKeydown}
    onblur={() => setTimeout(() => (suggestions = []), 150)}
  />
  {#if suggestions.length}
    <ul class="menu" id="{label}-suggestions" role="listbox">
      {#each suggestions as s, i (s.members ? `group:${s.name}:${i}` : s.email)}
        <li role="option" aria-selected={i === active}>
          <button
            type="button"
            class:active={i === active}
            onmousedown={(e) => e.preventDefault()}
            onmouseenter={() => (active = i)}
            onclick={() => accept(s)}
          >
            {#if s.members}
              <span class="group-icon" aria-hidden="true"><Icon name="contacts" size={15} /></span>
              <span class="text">
                <span class="name">{s.name}</span>
                <span class="email">{tn("{n} member", "{n} members", s.members.length)}</span>
              </span>
              <span class="tag">{t("group")}</span>
            {:else}
              <Avatar address={{ name: s.name, email: s.email }} size={26} />
              <span class="text">
                {#if s.name}<span class="name">{s.name}</span>{/if}
                <span class="email">{s.email}</span>
              </span>
              {#if s.contact}<span class="tag">{t("contact")}</span>{/if}
            {/if}
          </button>
        </li>
      {/each}
    </ul>
  {/if}
</div>

<style>
  .field {
    position: relative;
    flex: 1;
    display: flex;
  }
  input {
    flex: 1;
    border: 0;
    border-radius: 0;
    background-color: transparent;
    padding: 0.55rem 0.2rem;
  }
  input:focus {
    box-shadow: none;
  }
  .menu {
    position: absolute;
    top: calc(100% + 2px);
    left: 0;
    z-index: 30;
    width: min(26rem, 100%);
    margin: 0;
    padding: 0.3rem;
    list-style: none;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    animation: fade-in 0.12s var(--ease);
  }
  .menu button {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 0.6rem;
    width: 100%;
    padding: 0.4rem 0.5rem;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
  }
  .menu button.active {
    background: var(--accent-soft);
  }
  .text {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .name {
    font-weight: 600;
  }
  .email {
    color: var(--muted);
    font-size: 0.88em;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .group-icon {
    display: grid;
    place-content: center;
    width: 26px;
    height: 26px;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--accent-soft);
    color: var(--accent);
  }
  .tag {
    font-size: 0.72em;
    color: var(--faint);
  }
</style>
