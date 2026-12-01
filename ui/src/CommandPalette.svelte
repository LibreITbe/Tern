<script lang="ts" module>
  export type Module = "today" | "mail" | "spaces" | "calendar" | "contacts" | "files" | "stats" | "meeting" | "review" | "welcome";

  /** Subsequence match of `q` in `text` (both lower case, no accents); null = no match. Higher is better. */
  export function fuzzyScore(q: string, text: string): number | null {
    if (!q) return 0;
    let qi = 0;
    let score = 0;
    let last = -2;
    let first = -1;
    for (let i = 0; i < text.length && qi < q.length; i++) {
      if (text[i] !== q[qi]) continue;
      if (first < 0) first = i;
      let points = 1;
      if (i === last + 1) points += 3; // consecutive
      if (i === 0 || /[\s\-/:(.,]/.test(text[i - 1])) points += 4; // start of a word
      score += points;
      last = i;
      qi++;
    }
    if (qi < q.length) return null;
    return score + (text.startsWith(q) ? 10 : 0) - first * 0.1 - text.length * 0.01;
  }

  export const fold = (s: string) => s.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase();
</script>

<script lang="ts">
  import { onDestroy, tick } from "svelte";
  import { modal } from "./dialog";
  import Icon, { iconForRole } from "./Icon.svelte";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { CALENDARS_CAPABILITY, searchAll, searchEverything, suggestAddresses, syncNow, type Everything, type Row, type Settings, type Suggestion } from "./api";
  import { notes as allNotes, startNotes } from "./notes.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { focusMode, setFocusMode } from "./focus.svelte";
  import { displayName, shortDate } from "./format";
  import { dateFormat, t } from "./i18n.svelte";
  import { startTour } from "./tour.svelte";
  import type MailView from "./MailView.svelte";
  import type CalendarView from "./CalendarView.svelte";
  import type FilesView from "./FilesView.svelte";

  let {
    mail,
    calendar,
    files = null,
    module,
    modules,
    onModule,
    onClose,
    onOpenSpace,
  }: {
    mail: MailView | null;
    calendar: CalendarView | null;
    files?: FilesView | null;
    module: Module;
    /** The modules shown in the rail (label already translated). */
    modules: { id: Module; label: string; icon: string; hint: string }[];
    onModule: (m: Module) => void;
    onClose: () => void;
    /** Open a space (Spaces module). */
    onOpenSpace?: (id: string) => void;
  } = $props();

  type Group = "recent" | "actions" | "goto" | "people" | "messages" | "events" | "tasks" | "files" | "notes";
  interface Item {
    id: string;
    group: Group;
    label: string;
    detail?: string;
    hint?: string;
    icon: string;
    /** Folded text matched against the query. */
    text: string;
    run: () => unknown;
  }

  const GROUP_LABELS: Record<Group, string> = {
    recent: "Recently used",
    actions: "Actions",
    goto: "Go to",
    people: "People",
    messages: "Messages",
    events: "Events",
    tasks: "Tasks",
    files: "Files",
    notes: "Notes",
  };

  const RECENT_KEY = "tern.paletteRecent";
  const recent: string[] = (() => {
    try {
      const v = JSON.parse(localStorage.getItem(RECENT_KEY) ?? "[]");
      return Array.isArray(v) ? v.filter((x) => typeof x === "string") : [];
    } catch {
      return [];
    }
  })();

  let query = $state("");
  let activeIndex = $state(0);
  let listEl = $state<HTMLElement | null>(null);
  let people = $state<Suggestion[]>([]);
  let messages = $state<Row[]>([]);
  let found = $state<Everything>({ events: [], tasks: [], files: [] });
  startNotes();

  const item = (group: Group, id: string, label: string, icon: string, run: () => unknown, hint?: string, detail?: string): Item => ({
    id,
    group,
    label,
    icon,
    run,
    hint,
    detail,
    text: fold(detail ? `${label} ${detail}` : label),
  });

  // What the mail module allows right now (asked once: the palette is modal).
  // svelte-ignore state_referenced_locally
  const ctx = mail?.paletteState() ?? null;

  function inMail(run: () => unknown) {
    return () => {
      onModule("mail");
      return run();
    };
  }

  function setTextScale(next: number) {
    const now = prefs.value.textScale || 100;
    next = Math.min(150, Math.max(80, next));
    if (next !== now) void updatePrefs({ textScale: next });
  }

  const actions = $derived.by((): Item[] => {
    const a: Item[] = [];
    const add = (id: string, label: string, icon: string, run: () => unknown, hint?: string) => a.push(item("actions", id, label, icon, run, hint));
    if (mail) add("new-message", t("New message"), "compose", inMail(() => mail.newMessage()), "c");
    if (calendar) add("new-event", t("New event"), "calendar", () => (onModule("calendar"), calendar.startNewEvent()), module === "calendar" ? "c" : undefined);
    const o = module === "mail" ? ctx?.open : null;
    if (mail && o) {
      if (o.canReply) {
        add("reply", t("Reply"), "reply", () => mail.command("reply"), "r");
        add("reply-all", t("Reply all"), "replyAll", () => mail.command("replyAll"), "a");
        add("forward", t("Forward"), "forward", () => mail.command("forward"), "f");
      }
      if (o.canArchive) add("archive", t("Archive"), "archive", () => mail.command("archive"), "e");
      add("delete", o.forever ? t("Delete forever…") : t("Delete"), "trash", () => mail.command("delete"), o.forever ? undefined : "#");
      if (o.seen) add("mark-unread", t("Mark unread"), "mail", () => mail.command("unread"), "u");
      else add("mark-read", t("Mark read"), "check", () => mail.command("read"));
      add("flag", o.flagged ? t("Unflag") : t("Flag"), "star", () => mail.command("flag"), "s");
      if (o.canSnooze) add("snooze", t("Snooze…"), "snooze", () => mail.command("snooze"), "b");
    }
    if (mail && accounts.list.some((x) => x.capabilities.includes(CALENDARS_CAPABILITY)))
      add("side-panel", prefs.value.agendaPanel ? t("Hide side panel") : t("Show side panel"), "calendar", inMail(() => updatePrefs({ agendaPanel: !prefs.value.agendaPanel })));
    if (mail) add("focus", focusMode.on ? t("Leave focus mode") : t("Focus mode"), "popOut", inMail(() => setFocusMode()), "z");
    const looks: [Settings["style"], string][] = [
      ["aurora", t("Look: Aurora")],
      ["glass", t("Look: Glass")],
      ["classic", t("Look: Classic")],
      ["minimal", t("Look: Minimal")],
    ];
    for (const [style, label] of looks) if (prefs.value.style !== style) add(`look-${style}`, label, "settings", () => updatePrefs({ style }));
    const themes: [Settings["theme"], string, string][] = [
      ["light", t("Light theme"), "sun"],
      ["dark", t("Dark theme"), "moon"],
      ["system", t("Theme: same as the system"), "settings"],
    ];
    for (const [theme, label, icon] of themes) if (prefs.value.theme !== theme) add(`theme-${theme}`, label, icon, () => updatePrefs({ theme }));
    const scale = prefs.value.textScale || 100;
    if (scale < 150) add("text-larger", t("Larger text"), "plus", () => setTextScale(scale + 10), "Ctrl +");
    if (scale > 80) add("text-smaller", t("Smaller text"), "close", () => setTextScale(scale - 10), "Ctrl −");
    if (scale !== 100) add("text-reset", t("Normal text size"), "refresh", () => setTextScale(100), "Ctrl 0");
    if (mail) {
      add("settings", t("Open Settings"), "settings", inMail(() => mail.openSettings()), ",");
      const tabs: [NonNullable<Parameters<MailView["openSettings"]>[0]>, string][] = [
        ["appearance", t("Settings: Appearance")],
        ["reading", t("Settings: Reading")],
        ["writing", t("Settings: Writing")],
        ["calendar", t("Settings: Calendar")],
        ["notifications", t("Settings: Notifications")],
        ["vacation", t("Settings: Out of office")],
        ["rules", t("Settings: Filters")],
        ["sharing", t("Settings: Sharing")],
        ["encryption", t("Settings: Security")],
        ["accounts", t("Settings: Accounts")],
        ["system", t("Settings: System")],
      ];
      for (const [tab, label] of tabs) add(`settings-${tab}`, label, "settings", inMail(() => mail.openSettings(tab)));
      add("shortcuts", t("Keyboard shortcuts"), "keyboard", inMail(() => mail.showShortcuts()), "?");
      add("tour", t("Show the welcome tour"), "book", inMail(() => startTour()));
      add("masked", t("New masked address…"), "shield", inMail(() => mail.openSettings("rules")));
      const panes: [Settings["readingPane"], string][] = [
        ["right", t("Reading pane: right")],
        ["bottom", t("Reading pane: bottom")],
        ["off", t("Reading pane: off")],
      ];
      for (const [readingPane, label] of panes)
        if ((prefs.value.readingPane ?? "right") !== readingPane) add(`pane-${readingPane}`, label, "mail", inMail(() => updatePrefs({ readingPane })));
    }
    add("sync", t("Sync now"), "refresh", () => syncNow());
    return a;
  });

  /** Places from the sidebar that aren't folders (combined views and the like), as it shows them. */
  function sidebarPlaces(): Item[] {
    const root = document.querySelector("aside.sidebar .folders");
    if (!root) return [];
    const out: Item[] = [];
    for (const b of root.querySelectorAll<HTMLButtonElement>("button")) {
      // Folders come from the account data below; account headers and notices aren't places.
      if (b.closest("nav") || b.closest(".signin") || b.classList.contains("account-head") || b.classList.contains("away")) continue;
      const label = (b.querySelector(".name")?.textContent ?? b.getAttribute("aria-label") ?? b.textContent ?? "").trim();
      if (!label) continue;
      out.push(item("goto", `place-${out.length}`, label, "inbox", inMail(() => b.isConnected && b.click())));
    }
    return out;
  }

  const places = $derived.by((): Item[] => {
    const out: Item[] = modules.map((m) => item("goto", `module-${m.id}`, m.label, m.icon, () => onModule(m.id), m.hint));
    out.push(item("goto", "module-review", t("Week in review"), "chart", () => onModule("review")));
    out.push(item("goto", "module-welcome", t("Catch up (welcome back)"), "sparkle", () => onModule("welcome")));
    if (!mail) return out;
    out.push(...sidebarPlaces());
    // Mail pages reached from the Inbox (not in the sidebar).
    out.push(
      item("goto", "place-newsletters", t("Newsletters"), "book", inMail(() => mail.goTo({ kind: "newsletters" }))),
      item("goto", "place-notes", t("Notes"), "note", inMail(() => mail.goTo({ kind: "notes" }))),
      item("goto", "place-orders", t("Orders & trips"), "archive", inMail(() => mail.goTo({ kind: "orders" }))),
      item("goto", "place-bills", t("Bills & renewals"), "file", inMail(() => mail.goTo({ kind: "bills" }))),
      item("goto", "place-cleanup", t("Clean up"), "broom", inMail(() => mail.goTo({ kind: "cleanup" }))),
      item("goto", "place-triage", t("Triage"), "sparkle", inMail(() => mail.goTo({ kind: "triage" }))),
    );
    // Spaces: the page, and all mail with its people (search `space:`).
    for (const s of prefs.value.spaces ?? []) {
      if (onOpenSpace) out.push(item("goto", `space-${s.id}`, s.name, "compass", () => onOpenSpace(s.id), undefined, t("Space")));
      out.push(item("goto", `space-mail-${s.id}`, t("Mail with {space}", { space: s.name }), "mail", inMail(() => mail.searchFor(`space:"${s.name}"`, s.name))));
    }
    const several = accounts.list.length > 1;
    for (const account of accounts.list) {
      const boxes = accounts.mailboxes[account.key] ?? [];
      const byId = new Map(boxes.map((m) => [m.id, m]));
      for (const { mailbox: m } of flattenMailboxes(boxes)) {
        // "Parent / Child" for subfolders.
        const path: string[] = [];
        for (let x: typeof m | undefined = m; x && path.length < 8; x = x.parentId ? byId.get(x.parentId) : undefined) path.unshift(mailboxName(x));
        out.push(
          item(
            "goto",
            `mailbox-${account.key}-${m.id}`,
            path.join(" / "),
            iconForRole[m.role ?? ""] ?? "folder",
            inMail(() => mail.goTo({ kind: "mailbox", account: account.key, mailboxId: m.id })),
            undefined,
            several ? accountLabel(account) : undefined,
          ),
        );
      }
    }
    return out;
  });

  // People and messages: asked when the query changes (debounced; messages from 2 characters).
  let timer: ReturnType<typeof setTimeout> | undefined;
  let token = 0;
  $effect(() => {
    const q = query.trim();
    clearTimeout(timer);
    const mine = ++token;
    if (!q) {
      people = [];
      messages = [];
      found = { events: [], tasks: [], files: [] };
      return;
    }
    timer = setTimeout(() => {
      if (mail) {
        void suggestAddresses(q, 5)
          // Contact groups expand only in recipient fields.
          .then((r) => mine === token && (people = r.filter((p) => !p.members)))
          .catch(() => {});
      }
      if (mail && q.length >= 2) {
        void searchAll(q, 0, 5)
          .then((r) => mine === token && (messages = r.items.slice(0, 5)))
          .catch(() => mine === token && (messages = []));
      } else messages = [];
      if (q.length >= 2) {
        void searchEverything(q, 5)
          .then((r) => mine === token && (found = r))
          .catch(() => {});
      } else found = { events: [], tasks: [], files: [] };
    }, 250);
  });
  onDestroy(() => clearTimeout(timer));

  const groups = $derived.by((): { group: Group; items: Item[] }[] => {
    const q = fold(query.trim());
    if (!q) {
      const recentItems = recent.map((id) => actions.find((a) => a.id === id)).filter((a): a is Item => !!a).slice(0, 5);
      const used = new Set(recentItems.map((a) => a.id));
      return [
        { group: "recent" as Group, items: recentItems.map((a) => ({ ...a, group: "recent" as Group })) },
        { group: "actions" as Group, items: actions.filter((a) => !used.has(a.id)) },
        { group: "goto" as Group, items: places },
      ].filter((g) => g.items.length);
    }
    const ranked = (list: Item[], max: number) =>
      list
        .map((i) => ({ i, s: fuzzyScore(q, i.text) }))
        .filter((x): x is { i: Item; s: number } => x.s !== null)
        .sort((a, b) => b.s - a.s)
        .slice(0, max);
    const a = ranked(actions, 8);
    const g = ranked(places, 8);
    // The better match comes first.
    const top = (a[0]?.s ?? -Infinity) >= (g[0]?.s ?? -Infinity) ? [a, g] : [g, a];
    const out = top.map((list) => ({ group: list === a ? ("actions" as Group) : ("goto" as Group), items: list.map((x) => x.i) }));
    out.push({
      group: "people",
      items: people.map((p) =>
        item("people", `person-${p.email}`, t("Write to {name}", { name: p.name || p.email }), p.contact ? "contacts" : "mail", inMail(() => mail?.writeTo({ name: p.name, email: p.email })), undefined, p.name ? p.email : undefined),
      ),
    });
    out.push({
      group: "messages",
      items: messages.map((r) =>
        item("messages", `message-${r.account}-${r.id}`, r.subject || t("(no subject)"), "mail", inMail(() => mail?.openMessage(r)), shortDate(r.receivedAt), r.from.map(displayName).join(", ")),
      ),
    });
    const when = (secs: number, allDay: boolean) =>
      dateFormat(allDay ? { weekday: "short", day: "numeric", month: "short", year: "numeric" } : { weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" }).format(new Date(secs * 1000));
    if (calendar) {
      out.push({
        group: "events",
        items: found.events.map((r) =>
          item("events", `event-${r.account}-${r.eventId}`, r.title || t("(no title)"), "calendar", () => (onModule("calendar"), calendar.showEvent(r)), undefined, when(r.startUtc, r.allDay) + (r.location ? ` · ${r.location}` : "")),
        ),
      });
      out.push({
        group: "tasks",
        items: found.tasks.map((k) =>
          item("tasks", `task-${k.account}-${k.id}`, k.title || t("(no title)"), k.done ? "check" : "clock", () => onModule("today"), undefined, k.done ? t("Done") : k.due ? k.due.slice(0, 10) : undefined),
        ),
      });
    }
    if (files) {
      out.push({
        group: "files",
        items: found.files.map((f) =>
          item("files", `file-${f.account}-${f.id}`, f.name, f.isFolder ? "folder" : "file", () => (onModule("files"), files.reveal(f.account, f.parentId, f.id, f.isFolder)), undefined, f.folder || undefined),
        ),
      });
    }
    const words = q.split(/\s+/).filter(Boolean);
    out.push({
      group: "notes",
      items: allNotes.rows
        .filter((n) => n.newest && words.every((w) => fold(`${n.text} ${n.subject}`).includes(w)))
        .slice(0, 5)
        .map((n) => item("notes", `note-${n.account}-${n.threadId}`, n.subject || t("(no subject)"), "note", inMail(() => mail?.openMessage({ ...n.newest!, account: n.account })), undefined, n.text.slice(0, 80))),
    });
    return out.filter((x) => x.items.length);
  });

  const flat = $derived(groups.flatMap((g) => g.items));

  // A new query starts at the top.
  $effect(() => {
    void query;
    activeIndex = 0;
  });
  $effect(() => {
    if (activeIndex >= flat.length) activeIndex = Math.max(0, flat.length - 1);
  });
  // Keep the highlighted row in view.
  $effect(() => {
    void activeIndex;
    listEl?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: "nearest" });
  });

  function choose(i: Item) {
    if (i.group === "actions" || i.group === "recent") {
      const next = [i.id, ...recent.filter((x) => x !== i.id)].slice(0, 8);
      localStorage.setItem(RECENT_KEY, JSON.stringify(next));
    }
    onClose();
    // After the palette is gone (focus is back where it was), so dialogs opened by the action keep it.
    void tick().then(() => i.run());
  }

  function onInputKey(e: KeyboardEvent) {
    const n = flat.length;
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      if (n) activeIndex = (activeIndex + (e.key === "ArrowDown" ? 1 : -1) + n) % n;
    } else if (e.key === "Home" && e.ctrlKey) {
      e.preventDefault();
      activeIndex = 0;
    } else if (e.key === "End" && e.ctrlKey) {
      e.preventDefault();
      activeIndex = Math.max(0, n - 1);
    } else if (e.key === "Enter") {
      e.preventDefault();
      const it = flat[activeIndex];
      if (it) choose(it);
    }
  }

  const optionId = (i: number) => `palette-option-${i}`;
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={(e) => e.target === e.currentTarget && onClose()}>
  <div class="palette" role="dialog" aria-modal="true" aria-label={t("Command palette")} use:modal={{ onClose }}>
    <div class="field">
      <Icon name="search" size={18} />
      <!-- svelte-ignore a11y_autofocus -->
      <input
        type="text"
        autofocus
        bind:value={query}
        placeholder={t("Type a command, folder, person or message…")}
        aria-label={t("Command palette")}
        role="combobox"
        aria-expanded="true"
        aria-controls="palette-list"
        aria-autocomplete="list"
        aria-activedescendant={flat.length ? optionId(activeIndex) : undefined}
        onkeydown={onInputKey}
        spellcheck="false"
        autocomplete="off"
      />
      <kbd>Esc</kbd>
    </div>
    <div class="list" id="palette-list" role="listbox" aria-label={t("Results")} bind:this={listEl}>
      {#each groups as g (g.group)}
        {@const offset = flat.indexOf(g.items[0])}
        <div class="group" role="group" aria-labelledby="palette-group-{g.group}">
          <div class="heading" id="palette-group-{g.group}">{t(GROUP_LABELS[g.group])}</div>
          {#each g.items as it, j (it.id)}
            {@const index = offset + j}
            <div
              class="option"
              id={optionId(index)}
              role="option"
              tabindex="-1"
              aria-selected={index === activeIndex}
              onmousemove={() => (activeIndex = index)}
              onclick={() => choose(it)}
            >
              <span class="icon"><Icon name={it.icon} size={16} /></span>
              <span class="label">{it.label}</span>
              {#if it.detail}<span class="detail">{it.detail}</span>{/if}
              {#if it.hint}<kbd>{it.hint}</kbd>{/if}
            </div>
          {/each}
        </div>
      {:else}
        <p class="none">{query.trim() ? t("Nothing found") : ""}</p>
      {/each}
    </div>
    <div class="foot" aria-hidden="true">
      <span><kbd>↑</kbd><kbd>↓</kbd> {t("move")}</span>
      <span><kbd>Enter</kbd> {t("choose")}</span>
    </div>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 80;
    display: grid;
    justify-items: center;
    align-items: start;
    padding-top: 14vh;
    background: rgba(10, 12, 18, 0.4);
    backdrop-filter: blur(3px);
  }
  .palette {
    display: flex;
    flex-direction: column;
    width: min(38rem, 92vw);
    max-height: 70vh;
    overflow: hidden;
    border: 1px solid var(--pane-border, var(--border));
    border-radius: var(--radius);
    background: var(--float-bg);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
    backdrop-filter: blur(22px) saturate(160%);
    animation: fade-in 0.15s var(--ease);
  }
  .field {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 0.35rem 0.9rem;
    border-bottom: 1px solid var(--border);
    color: var(--faint);
  }
  .field input {
    flex: 1;
    min-width: 0;
    border: 0;
    background: transparent;
    padding: 0.65rem 0;
    font-size: 1.05rem;
    color: var(--fg);
  }
  .field input:focus {
    box-shadow: none;
    outline: none;
  }
  .list {
    overflow-y: auto;
    padding: 0.35rem;
  }
  .heading {
    padding: 0.55rem 0.65rem 0.25rem;
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--muted);
  }
  .option {
    display: flex;
    align-items: center;
    gap: 0.65rem;
    padding: 0.45rem 0.65rem;
    border-radius: var(--radius-sm);
    cursor: default;
  }
  .option[aria-selected="true"] {
    background: var(--row-selected-bg, var(--hover));
    box-shadow: inset 0 0 0 1px var(--row-selected-ring, transparent);
  }
  .icon {
    display: inline-flex;
    flex-shrink: 0;
    color: var(--muted);
  }
  .label {
    flex-shrink: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .detail {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.85em;
  }
  .option kbd {
    margin-left: auto;
    flex-shrink: 0;
  }
  .none {
    margin: 0;
    padding: 1.2rem;
    text-align: center;
    color: var(--muted);
  }
  .none:empty {
    display: none;
  }
  .foot {
    display: flex;
    gap: 1rem;
    padding: 0.4rem 0.9rem;
    border-top: 1px solid var(--border);
    font-size: 0.78rem;
    color: var(--muted);
  }
  .foot kbd {
    margin-right: 0.15rem;
  }
</style>
