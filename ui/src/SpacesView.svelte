<script lang="ts">
  // Spaces: a page per client or project. A space is its people (domains and single
  // addresses, `Settings::spaces`, synced); the page gathers from the cache what Tern
  // knows about them: conversations, meetings, notes and tasks on one timeline, plus
  // who's who, what's waiting for your answer, their attachments and the linked folder
  // in Files. Opening anything goes to the module where it lives.
  import { onDestroy, untrack } from "svelte";
  import {
    listAttachments,
    listFiles,
    listTasks,
    meetingNoteKey,
    onAppEvent,
    saveTask,
    spaceHandover,
    spaceOverview,
    spacePromises,
    spaceSuggestions,
    toCommandError,
    type Address,
    type AttachmentRow,
    type EventParticipant,
    type FileNode,
    type OccurrenceRow,
    type Row,
    type Space,
    type SpaceOverview,
    type SpaceSuggestion,
    type TaskRow,
  } from "./api";
  import { accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { fromUnix, timeLabel } from "./caltime";
  import { compact } from "./compact.svelte";
  import { modal } from "./dialog";
  import { displayName, fileSize, shortDate } from "./format";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import Icon from "./Icon.svelte";
  import { notes, startNotes } from "./notes.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import SpaceEditor from "./SpaceEditor.svelte";
  import FlockView from "./FlockView.svelte";
  import SpaceDocuments from "./SpaceDocuments.svelte";
  import SpacePromises from "./SpacePromises.svelte";
  import SpaceAgreements from "./SpaceAgreements.svelte";
  import SpaceMoney from "./SpaceMoney.svelte";
  import SpacePulse from "./SpacePulse.svelte";
  import { groupDocuments, spaceAttachments } from "./spacematch";
  import { isAndroid } from "./compact.svelte";

  let {
    active,
    onOpen,
    onOpenAttachment,
    onOpenEvent,
    onOpenMeeting,
    onOpenFile,
    onWrite,
    onPlanMeeting,
    onSearch,
  }: {
    active: boolean;
    onOpen: (row: Row) => void;
    onOpenAttachment: (row: AttachmentRow) => void;
    onOpenEvent: (row: OccurrenceRow) => void;
    /** The meeting companion page (falls back to the calendar). */
    onOpenMeeting?: (row: OccurrenceRow) => void;
    onOpenFile: (account: string, parentId: string | null, id: string, isFolder: boolean) => void;
    onWrite: (account: string, to: Address) => void;
    onPlanMeeting: (title: string, description: string, participants: EventParticipant[]) => void;
    /** Flock's "Their mail": a search in Mail. */
    onSearch: (query: string, title: string) => void;
  } = $props();
  startNotes();

  /** Show this space (the meeting page's links to a space). */
  export function openSpace(id: string, tab?: Tab) {
    selectedId = id;
    if (tab) view = tab;
  }
  type Tab = "overview" | "flock" | "pulse" | "documents";
  let view = $state<Tab>("overview");
  const openMeeting = (r: OccurrenceRow) => (onOpenMeeting ? onOpenMeeting(r) : onOpenEvent(r));

  const spaces = $derived(prefs.value.spaces ?? []);
  let selectedId = $state<string | null>(localStorage.getItem("tern.space"));
  const selected = $derived(spaces.find((s) => s.id === selectedId) ?? null);
  $effect(() => {
    if (selectedId) localStorage.setItem("tern.space", selectedId);
  });

  let editing = $state<Space | null>(null);
  let suggestions = $state<SpaceSuggestion[]>([]);
  let overview = $state<SpaceOverview | null>(null);
  let attachments = $state<AttachmentRow[]>([]);
  let tasks = $state<TaskRow[]>([]);
  let files = $state<FileNode[] | null>(null);
  let loading = $state(false);
  let error = $state<string | null>(null);
  let now = $state(Date.now() / 1000);

  const ownAccount = $derived(accounts.list.find((a) => !a.sharedFrom)?.key ?? "");

  async function loadSuggestions() {
    suggestions = await spaceSuggestions(spaces).catch(() => []);
  }

  /** Everything for the selected space (cache only, so it's quick and works offline). */
  async function load() {
    const s = selected;
    if (!s) return;
    loading = !overview;
    error = null;
    now = Date.now() / 1000;
    const terms = [...s.domains, ...s.addresses];
    try {
      const [o, lists, allTasks, folder] = await Promise.all([
        spaceOverview(s),
        Promise.all(terms.map((x) => listAttachments(null, `from:${x}`, null, 0, 12).catch(() => null))),
        listTasks().catch(() => [] as TaskRow[]),
        s.folder ? listFiles(s.folder.account, s.folder.id).catch(() => null) : Promise.resolve(null),
      ]);
      if (selected?.id !== s.id) return;
      overview = o;
      const seen = new Set<string>();
      attachments = lists
        .flatMap((l) => l?.items ?? [])
        .filter((a) => !seen.has(a.account + a.blobId) && (seen.add(a.account + a.blobId), true))
        .sort((a, b) => b.receivedAt - a.receivedAt)
        .slice(0, 9);
      const marker = `Space: ${s.name}`.toLowerCase();
      tasks = allTasks.filter((x) => {
        const d = (x.description + " " + x.title).toLowerCase();
        return !x.done && (d.includes(marker) || terms.some((term) => d.includes(term)));
      });
      files = folder ? [...folder.items].sort((a, b) => Number(b.isFolder) - Number(a.isFolder) || b.modified - a.modified) : null;
    } catch (e) {
      error = toCommandError(e).message;
    } finally {
      loading = false;
    }
  }

  // Reload when the space (or its definition) changes, when the view comes back,
  // and after syncs while it's on screen.
  // (untrack: load() reads state it also writes; only these inputs should rerun it.)
  $effect(() => {
    void selected;
    untrack(() => {
      overview = null;
      files = null;
      void load();
    });
  });
  $effect(() => {
    if (active) untrack(() => (void loadSuggestions(), void load()));
  });
  let timer: ReturnType<typeof setTimeout> | undefined;
  const unlisten = onAppEvent((e) => {
    if (!active || (e.type !== "synced" && e.type !== "notesChanged")) return;
    clearTimeout(timer);
    timer = setTimeout(() => void load(), 1500);
  });
  onDestroy(() => {
    clearTimeout(timer);
    void unlisten.then((f) => f());
  });

  async function saveSpace(s: Space, close = true) {
    const list = spaces.some((x) => x.id === s.id) ? spaces.map((x) => (x.id === s.id ? s : x)) : [...spaces, s];
    try {
      await updatePrefs({ spaces: list });
      selectedId = s.id;
      if (close) editing = null;
      void loadSuggestions();
    } catch (e) {
      error = toCommandError(e).message;
    }
  }

  async function deleteSpace(id: string) {
    await updatePrefs({ spaces: spaces.filter((x) => x.id !== id) }).catch((e) => (error = toCommandError(e).message));
    if (selectedId === id) selectedId = null;
    editing = null;
    void loadSuggestions();
  }

  function newSpace(from?: SpaceSuggestion): Space {
    const label = from ? niceName(from) : "";
    return { id: crypto.randomUUID(), name: label, color: "", domains: from ? [from.domain] : [], addresses: [], folder: null, created: 0 };
  }
  /** "acme-corp.com" → "Acme Corp" (the editor lets the user change it). */
  function niceName(s: SpaceSuggestion): string {
    const base = s.domain.split(".").slice(0, -1).join(" ") || s.domain;
    return base.replace(/[-_]/g, " ").replace(/\b\w/g, (c) => c.toUpperCase());
  }

  // --- The page ----------------------------------------------------------------

  const DAY = 86_400;
  const ago = (at: number) => Math.max(0, Math.floor((now - at) / DAY));
  const lastLabel = (at: number) => {
    const d = ago(at);
    return d === 0 ? t("today") : d === 1 ? t("yesterday") : tn("{n} day ago", "{n} days ago", d);
  };

  type Item = { kind: "mail"; at: number; row: Row } | { kind: "meeting"; at: number; row: OccurrenceRow };

  /** Your private notes on their conversations, shown on the conversation's row. */
  const noteByThread = $derived(new Map(notes.rows.filter((n) => n.text).map((n) => [`${n.account}|${n.threadId}`, n.text])));
  const coming = $derived((overview?.meetings ?? []).filter((m) => m.endUtc > now));
  const timeline = $derived.by((): Item[] => {
    if (!overview) return [];
    const items: Item[] = [
      ...overview.threads.map((row) => ({ kind: "mail" as const, at: row.receivedAt, row })),
      ...overview.meetings.filter((m) => m.endUtc <= now).map((row) => ({ kind: "meeting" as const, at: row.startUtc, row })),
    ];
    return items.sort((a, b) => b.at - a.at);
  });
  /** Month headings in the timeline ("November 2026"). */
  const monthOf = (at: number) => dateFormat({ month: "long", year: "numeric" }).format(new Date(at * 1000));
  const waitingKeys = $derived(new Set((overview?.waiting ?? []).map((r) => `${r.account}|${r.threadId}`)));

  /** People (who's who): contacts with their job title, company and phone, and the
   * other addresses seen in the conversations; the ones you mail most first. */
  interface SpacePerson {
    name: string | null;
    email: string;
    account: string;
    contact: boolean;
    title: string;
    organization: string;
    phone: string;
    /** Conversations they're in (of the ones loaded). */
    count: number;
  }
  const people = $derived.by((): SpacePerson[] => {
    const s = selected;
    if (!overview || !s) return [];
    const out = new Map<string, SpacePerson>();
    const inIt = (lower: string) => {
      const host = lower.split("@")[1] ?? "";
      return s.addresses.includes(lower) || s.domains.some((d) => host === d || host.endsWith("." + d));
    };
    for (const c of overview.contacts) {
      const e = c.emails.find((x) => inIt(x.value.toLowerCase()));
      if (e) {
        const phone = c.phones.find((p) => p.label === "mobile") ?? c.phones.find((p) => p.label === "work") ?? c.phones[0];
        out.set(e.value.toLowerCase(), {
          name: c.displayName || null,
          email: e.value,
          account: c.account,
          contact: true,
          title: c.title ?? "",
          organization: c.organization ?? "",
          phone: phone?.value ?? "",
          count: 0,
        });
      }
    }
    for (const r of overview.threads) {
      const seen = new Set<string>();
      for (const a of [...r.from, ...r.to]) {
        const lower = a.email.toLowerCase();
        if (!inIt(lower) || seen.has(lower)) continue;
        seen.add(lower);
        const p = out.get(lower);
        if (p) p.count++;
        else
          out.set(lower, { name: a.name ?? null, email: a.email, account: r.account, contact: false, title: "", organization: "", phone: "", count: 1 });
      }
    }
    return [...out.values()].sort((a, b) => b.count - a.count || Number(b.contact) - Number(a.contact)).slice(0, 12);
  });

  let writeMenu = $state(false);
  let newTask = $state("");
  async function addTask(e: SubmitEvent) {
    e.preventDefault();
    const s = selected;
    if (!s || !newTask.trim() || !ownAccount) return;
    try {
      await saveTask(ownAccount, { id: "", calendarId: "", title: newTask.trim(), due: null, timeZone: null, done: false, description: `Space: ${s.name}` });
      newTask = "";
      void load();
    } catch (err) {
      error = toCommandError(err).message;
    }
  }
  async function completeTask(task: TaskRow) {
    tasks = tasks.filter((x) => x !== task);
    await saveTask(task.account, { ...task, done: true }).catch(() => void load());
  }

  // --- Since you were last here ---------------------------------------------------

  const SEEN = "tern.spaceSeen";
  /** The previous visit of the open space (captured when it opens), if long enough ago. */
  let lastVisit = $state<number | null>(null);
  let sinceDismissed = $state(false);
  $effect(() => {
    const id = selected?.id;
    if (!id || !active) return;
    untrack(() => {
      const seen: Record<string, number> = JSON.parse(localStorage.getItem(SEEN) ?? "{}");
      const at = Math.floor(Date.now() / 1000);
      // Away for at least two hours: worth a summary.
      lastVisit = seen[id] && at - seen[id] >= 2 * 3600 ? seen[id] : null;
      sinceDismissed = false;
      seen[id] = at;
      localStorage.setItem(SEEN, JSON.stringify(seen));
    });
  });
  const since = $derived.by(() => {
    const at = lastVisit;
    if (!at || !overview || sinceDismissed) return null;
    const rows = overview.threads.filter((r) => r.receivedAt > at);
    const fromThem = rows.filter((r) => r.from.some((a) => selected && inSpaceOf(selected, a.email)));
    const docs = attachments.filter((a) => a.receivedAt > at);
    const soon = coming.filter((m) => m.startUtc < now + 7 * DAY);
    const answers = (overview.waiting ?? []).filter((r) => r.receivedAt > at);
    if (!rows.length && !docs.length && !soon.length) return null;
    return { at, rows, fromThem, docs, soon, answers };
  });
  function inSpaceOf(sp: Space, email: string) {
    const e = email.toLowerCase();
    const host = e.split("@")[1] ?? "";
    return sp.addresses.includes(e) || sp.domains.some((d) => host === d || host.endsWith("." + d));
  }
  const awayLabel = (at: number) => {
    const d = Math.floor((now - at) / DAY);
    return d < 1 ? t("earlier today") : d === 1 ? t("yesterday") : tn("{n} day ago", "{n} days ago", d);
  };

  // --- Plan a meeting: pick who to invite first -------------------------------

  let planning = $state(false);
  let invite = $state<Set<string>>(new Set());
  function startPlanning() {
    writeMenu = false;
    // The people you mail most there are ticked (the first three).
    invite = new Set(people.slice(0, 3).map((p) => p.email.toLowerCase()));
    planning = true;
  }
  function planWith() {
    const s = selected;
    if (!s) return;
    const chosen: EventParticipant[] = people
      .filter((p) => invite.has(p.email.toLowerCase()))
      .map((p) => ({ key: null, name: p.name ?? "", email: p.email, role: "required", status: "needs-action" }));
    planning = false;
    onPlanMeeting(t("Meeting with {name}", { name: s.name }), `Space: ${s.name}`, chosen);
  }

  // --- Handover pack -----------------------------------------------------------

  let moreMenu = $state(false);
  let handover = $state<"idle" | "busy" | string>("idle");
  /** Markdown: who they are, where things stand, what's open; the files go beside it. */
  async function handoverPack() {
    const s = selected;
    const o = overview;
    if (!s || !o) return;
    moreMenu = false;
    handover = "busy";
    try {
      const snap = $state.snapshot(s) as Space;
      const [rows, promises] = await Promise.all([spaceAttachments(snap), spacePromises(snap).catch(() => [])]);
      const docs = groupDocuments(rows).slice(0, 60).map((g) => g.versions[0]);
      const date = (x: number) => dateFormat({ day: "numeric", month: "short", year: "numeric" }).format(new Date(x * 1000));
      const lines: string[] = [];
      lines.push(`# ${s.name}`, "", t("Handover pack made by Tern on {date}.", { date: date(now) }), "");
      lines.push(`**${t("Who")}:** ${[...s.domains, ...s.addresses].join(", ")}`);
      lines.push(`**${t("Conversations")}:** ${o.total}${o.last ? ` · ${t("Last contact {when}", { when: date(o.last) })}` : ""}`, "");
      lines.push(`## ${t("People")}`, "");
      for (const p of people) lines.push(`- ${p.name ? `${p.name} <${p.email}>` : p.email}${p.contact ? "" : ` (${t("not in contacts")})`}`);
      if (o.waiting.length) {
        lines.push("", `## ${t("Waiting for an answer")}`, "");
        for (const r of o.waiting) lines.push(`- ${date(r.receivedAt)}: ${r.from.map(displayName).join(", ")} — ${r.subject || t("(no subject)")}`);
      }
      const openPromises = promises.filter((p) => !p.due || p.due > now - 60 * DAY);
      if (openPromises.length) {
        lines.push("", `## ${t("Promises")}`, "");
        for (const p of openPromises)
          lines.push(`- ${p.mine ? t("We") : p.from ? displayName(p.from) : t("They")}, ${date(p.at)}: “${p.text}”${p.due ? ` (${t("due {date}", { date: date(p.due) })})` : ""}`);
      }
      if (coming.length) {
        lines.push("", `## ${t("Coming up")}`, "");
        for (const m of coming) lines.push(`- ${when(m)}: ${m.title || t("(no title)")}`);
      }
      if (tasks.length) {
        lines.push("", `## ${t("Tasks")}`, "");
        for (const x of tasks) lines.push(`- [ ] ${x.title}`);
      }
      const noted = o.threads.filter((r) => noteByThread.get(`${r.account}|${r.threadId}`));
      if (noted.length) {
        lines.push("", `## ${t("Notes")}`, "");
        for (const r of noted) lines.push(`- **${r.subject || t("(no subject)")}**: ${noteByThread.get(`${r.account}|${r.threadId}`)!.replace(/\n/g, " ")}`);
      }
      lines.push("", `## ${t("Recent conversations")}`, "");
      for (const r of o.threads.slice(0, 30)) lines.push(`- ${date(r.receivedAt)} · ${r.from.map(displayName).join(", ")} — ${r.subject || t("(no subject)")}`);
      if (docs.length) {
        lines.push("", `## ${t("Documents (newest versions)")}`, "");
        for (const d of docs) lines.push(`- ${d.name} (${date(d.receivedAt)}${d.from ? `, ${displayName(d.from)}` : ""})`);
      }
      lines.push("");
      const result = await spaceHandover(
        snap,
        lines.join("\n"),
        o.threads.slice(0, 60).map((r) => [r.account, r.id] as [string, string]),
        docs.map((d) => ({ account: d.account, blobId: d.blobId, name: d.name ?? "document", size: d.size })),
      );
      handover = !result
        ? "idle"
        : result.failed
          ? t("Handover pack saved in the folder “{folder}”: {written} files; {failed} couldn't be downloaded (offline?).", { ...result })
          : t("Handover pack saved in the folder “{folder}”: {written} files.", { ...result });
    } catch (e) {
      handover = toCommandError(e).message;
    }
  }

  const when = (m: OccurrenceRow) =>
    m.allDay
      ? dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(m.startUtc * 1000))
      : `${dateFormat({ weekday: "short", day: "numeric", month: "short" }).format(new Date(m.startUtc * 1000))} · ${timeLabel(fromUnix(m.startUtc))}`;
</script>

{#snippet mailRow(r: Row)}
  {@const note = noteByThread.get(`${r.account}|${r.threadId}`)}
  <button class="item mail" onclick={() => onOpen(r)}>
    <Avatar address={r.from[0]} size={28} />
    <span class="item-body">
      <span class="item-top">
        <span class="who" class:unread={!r.seen}>{r.from.map(displayName).join(", ") || t("(no sender)")}</span>
        {#if waitingKeys.has(`${r.account}|${r.threadId}`)}<span class="tag hot">{t("Waiting for your answer")}</span>{/if}
        <time>{shortDate(r.receivedAt)}</time>
      </span>
      <span class="subject">{r.subject || t("(no subject)")}</span>
      {#if note}<span class="note-text"><Icon name="note" size={13} />{note}</span>{/if}
    </span>
  </button>
{/snippet}

<section class="wide-view spaces" class:picked={!!selected || selectedId === "flock"} aria-label={t("Spaces")}>
  <aside class="list">
    <header class="list-head">
      <h1>{t("Spaces")}</h1>
      <button class="ghost" aria-label={t("New space")} title={t("New space")} onclick={() => (editing = newSpace())}><Icon name="plus" size={18} /></button>
    </header>
    <button class="space flock-entry" class:selected={!selected} onclick={() => (selectedId = "flock")}>
      <span class="flock-ic"><Icon name="sparkle" size={15} /></span>
      <span class="space-text"><strong>{t("Flock")}</strong><span class="muted">{t("Everyone you mail with")}</span></span>
    </button>
    {#if !spaces.length}
      <p class="list-hint">{t("A space gathers everything about the people of one client or project: conversations, meetings, notes, tasks, attachments and their folder in Files, on one timeline. You only tell Tern who belongs to it (their email domain, or single addresses).")}</p>
    {/if}
    <ul aria-label={t("Spaces")}>
      {#each spaces as s (s.id)}
        <li>
          <button class="space" class:selected={s.id === selectedId} style:--sc={s.color || "var(--accent)"} onclick={() => (selectedId = s.id)}>
            <span class="dot"></span>
            <span class="space-text">
              <strong>{s.name}</strong>
              <span class="muted">{[...s.domains, ...s.addresses].join(", ")}</span>
            </span>
          </button>
        </li>
      {/each}
    </ul>
    {#if suggestions.length}
      <h2 class="small-head">{t("Suggested")}</h2>
      <ul class="suggestions">
        {#each suggestions as g (g.domain)}
          <li>
            <span class="space-text">
              <strong>{g.domain}</strong>
              <span class="muted">{tn("{n} conversation", "{n} conversations", g.conversations)} · {tn("{n} person", "{n} people", g.people)}</span>
            </span>
            <button class="small secondary" onclick={() => (editing = newSpace(g))}>{t("Create")}</button>
          </li>
        {/each}
      </ul>
    {/if}
  </aside>

  <div class="page" class:sky-page={!selected} class:fill={!!selected && view === "flock"} style:--sc={selected?.color || "var(--accent)"}>
    {#if !selected}
      {#if compact.on}
        <button class="ghost back-flock" aria-label={t("All spaces")} onclick={() => (selectedId = null)}><Icon name="left" size={18} /></button>
      {/if}
      <FlockView {onWrite} {onSearch} {onOpen} onOpenSpace={(id) => (selectedId = id)} />
    {:else}
      {@const s = selected}
      <header class="page-head" style:--sc={s.color || "var(--accent)"}>
        {#if compact.on}
          <button class="ghost" aria-label={t("All spaces")} onclick={() => (selectedId = null)}><Icon name="left" size={18} /></button>
        {/if}
        <span class="badge" aria-hidden="true">{s.name.slice(0, 1).toUpperCase()}</span>
        <div class="title">
          <h1>{s.name}</h1>
          <p class="facts">
            {#if overview}
              {#if overview.last}{t("Last contact {when}", { when: lastLabel(overview.last) })} · {/if}
              {tn("{n} conversation", "{n} conversations", overview.total)}
              {#if overview.thisYear !== overview.total}({tn("{n} this year", "{n} this year", overview.thisYear)}){/if}
              {#if coming[0]} · {t("next meeting {when}", { when: when(coming[0]) })}{/if}
            {:else if loading}{t("Loading…")}{/if}
          </p>
        </div>
        <div class="head-actions">
          <div class="menu-wrap">
            <button class="secondary" disabled={!people.length} onclick={() => (writeMenu = !writeMenu)} aria-expanded={writeMenu}><Icon name="compose" size={16} />{t("Write")}</button>
            {#if writeMenu}
              <ul class="menu" role="menu">
                {#each people as p (p.email)}
                  <li role="none">
                    <button role="menuitem" onclick={() => ((writeMenu = false), onWrite(p.account, { name: p.name, email: p.email }))}>{p.name ? `${p.name} <${p.email}>` : p.email}</button>
                  </li>
                {/each}
              </ul>
            {/if}
          </div>
          <button class="secondary" onclick={startPlanning}><Icon name="calendar" size={16} />{t("Plan a meeting")}</button>
          <div class="menu-wrap">
            <button class="ghost" aria-label={t("More")} title={t("More")} aria-expanded={moreMenu} onclick={() => (moreMenu = !moreMenu)}><Icon name="more" size={17} /></button>
            {#if moreMenu}
              <ul class="menu" role="menu">
                <li role="none"><button role="menuitem" onclick={() => ((moreMenu = false), onSearch(`space:"${s.name}"`, s.name))}>{t("All mail with them")}</button></li>
                {#if !isAndroid}
                  <li role="none"><button role="menuitem" disabled={!overview || handover === "busy"} onclick={() => void handoverPack()}>{t("Handover pack…")}</button></li>
                {/if}
                <li role="none"><button role="menuitem" onclick={() => ((moreMenu = false), (editing = s))}>{t("Edit space")}</button></li>
              </ul>
            {/if}
          </div>
        </div>
      </header>

      <nav class="tabs" aria-label={t("Views of this space")}>
        {#each [["overview", t("Overview"), "inbox"], ["flock", t("Flock"), "sparkle"], ["pulse", t("Pulse"), "chart"], ["documents", t("Documents"), "file"]] as [id, label, icon] (id)}
          <button class:on={view === id} aria-current={view === id ? "page" : undefined} onclick={() => (view = id as Tab)}><Icon name={icon} size={15} />{label}</button>
        {/each}
      </nav>

      {#if error}<p class="error" role="alert">{error}</p>{/if}
      {#if handover === "busy"}
        <p class="notice" role="status">{t("Making the handover pack…")}</p>
      {:else if handover !== "idle"}
        <p class="notice" role="status">{handover} <button class="link-inline" onclick={() => (handover = "idle")}>{t("OK")}</button></p>
      {/if}

      {#if view === "flock"}
        <div class="space-sky">
          <FlockView
            space={s}
            {onWrite}
            {onSearch}
            {onOpen}
            onOpenSpace={() => {}}
            onAddToSpace={(email) => void saveSpace({ ...s, addresses: [...s.addresses, email] }, false)}
          />
        </div>
      {:else if view === "pulse"}
        <SpacePulse space={s} meetings={overview?.meetings ?? []} />
      {:else if view === "documents"}
        <SpaceDocuments space={s} {onOpenAttachment} />
      {:else}
      <div class="grid">
        <div class="main">
          {#if since}
            <article class="card since">
              <h2>
                <Icon name="sparkle" size={15} />{t("Since you were last here")} <span class="away">({awayLabel(since.at)})</span>
                <button class="link" onclick={() => (sinceDismissed = true)}>{t("Got it")}</button>
              </h2>
              <ul class="since-list">
                {#if since.rows.length}
                  <li>{tn("{n} conversation with new mail", "{n} conversations with new mail", since.rows.length)}{since.fromThem.length ? ` · ${tn("{n} from them", "{n} from them", since.fromThem.length)}` : ""}</li>
                {/if}
                {#if since.answers.length}
                  <li class="hot">{tn("{n} waits for your answer", "{n} wait for your answer", since.answers.length)}</li>
                {/if}
                {#if since.docs.length}
                  <li>{tn("{n} new document", "{n} new documents", since.docs.length)}: {since.docs.slice(0, 3).map((d) => d.name).join(", ")}</li>
                {/if}
                {#if since.soon.length}
                  <li>{tn("{n} meeting this week", "{n} meetings this week", since.soon.length)}: {since.soon.map((m) => `${m.title} (${when(m)})`).join(", ")}</li>
                {/if}
              </ul>
              {#each since.rows.slice(0, 4) as r (r.account + r.id)}{@render mailRow(r)}{/each}
            </article>
          {/if}

          {#if overview?.waiting.length}
            <article class="card waiting">
              <h2><Icon name="reply" size={15} />{t("Waiting for your answer")}</h2>
              {#each overview.waiting as r (r.account + r.id)}{@render mailRow(r)}{/each}
            </article>
          {/if}

          {#if coming.length}
            <article class="card">
              <h2><Icon name="calendar" size={15} />{t("Coming up")}</h2>
              {#each coming as m (m.account + m.eventId + (m.recurrenceId ?? ""))}
                <button class="item meeting" onclick={() => openMeeting(m)}>
                  <span class="when">{when(m)}</span>
                  <span class="subject strong">{m.title || t("(no title)")}</span>
                </button>
              {/each}
            </article>
          {/if}

          <SpacePromises space={s} rows={overview?.threads ?? []} {ownAccount} {onOpen} {onSearch} onTaskAdded={() => void load()} />

          <SpaceAgreements space={s} rows={overview?.threads ?? []} {onOpen} {onSearch} version={`${overview?.total}|${overview?.last}`} />

          <article class="card timeline">
            <h2><Icon name="clock" size={15} />{t("Timeline")}</h2>
            {#if !overview}
              <p class="muted">{loading ? t("Loading…") : ""}</p>
            {:else if !timeline.length}
              <p class="muted">{t("No mail with them in the mail saved on this device yet.")}</p>
            {:else}
              {#each timeline as item, i (item.kind + i)}
                {#if i === 0 || monthOf(timeline[i - 1].at) !== monthOf(item.at)}
                  <h3 class="month">{monthOf(item.at)}</h3>
                {/if}
                {#if item.kind === "mail"}
                  {@render mailRow(item.row)}
                {:else}
                  {@const meetingNote = noteByThread.get(`${item.row.account}|${meetingNoteKey(item.row)}`)}
                  <button class="item meeting" onclick={() => openMeeting(item.row)}>
                    <span class="icon-cell"><Icon name="calendar" size={16} /></span>
                    <span class="item-body">
                      <span class="item-top"><span class="who">{item.row.title || t("(no title)")}</span><time>{shortDate(item.row.startUtc)}</time></span>
                      <span class="subject">{t("Meeting")}{item.row.location ? ` · ${item.row.location}` : ""}</span>
                      {#if meetingNote}<span class="note-text"><Icon name="note" size={13} />{meetingNote.split("\n")[0]}</span>{/if}
                    </span>
                  </button>
                {/if}
              {/each}
              {#if overview.total > overview.threads.length}
                <p class="muted more">{t("Showing the {n} newest conversations.", { n: overview.threads.length })}</p>
              {/if}
            {/if}
          </article>
        </div>

        <div class="side">
          <article class="card">
            <h2><Icon name="contacts" size={15} />{t("People")}</h2>
            {#if !people.length}
              <p class="muted">{t("Nobody yet.")}</p>
            {/if}
            {#each people as p (p.email)}
              {@const role = [p.title, p.organization].filter(Boolean).join(" · ")}
              <div class="person">
                <Avatar address={{ name: p.name, email: p.email }} size={26} />
                <span class="item-body">
                  <span class="who">{p.name || p.email}</span>
                  {#if role}<span class="role small">{role}</span>{/if}
                  {#if p.name}<span class="muted small">{p.email}</span>{/if}
                  {#if p.phone}<span class="muted small phone">{p.phone}</span>{/if}
                </span>
                {#if p.count}<span class="count" title={tn("In {n} conversation", "In {n} conversations", p.count)}>{p.count}</span>{/if}
                {#if p.contact}<span class="tag" title={t("In your contacts")}><Icon name="user" size={12} /></span>{/if}
              </div>
            {/each}
          </article>

          <SpaceMoney space={s} rows={overview?.threads ?? []} {onOpen} {onSearch} version={`${overview?.total}|${overview?.last}`} />

          <article class="card">
            <h2><Icon name="check" size={15} />{t("Tasks")}</h2>
            {#each tasks as task (task.account + task.id)}
              <label class="task">
                <input type="checkbox" onchange={() => void completeTask(task)} aria-label={t("Done: {task}", { task: task.title })} />
                <span>{task.title}</span>
              </label>
            {/each}
            <form class="add-task" onsubmit={addTask}>
              <input bind:value={newTask} placeholder={t("New task")} aria-label={t("New task for this space")} />
              <button class="small secondary" disabled={!newTask.trim()}>{t("Add")}</button>
            </form>
          </article>

          {#if s.folder}
            <article class="card">
              <h2>
                <Icon name="cloud" size={15} />{s.folder.name}
                <button class="link" onclick={() => onOpenFile(s.folder!.account, null, s.folder!.id, true)}>{t("Open in Files")}</button>
              </h2>
              {#if files === null}
                <p class="muted">{t("The folder isn't available (offline, or it was deleted).")}</p>
              {:else if !files.length}
                <p class="muted">{t("The folder is empty.")}</p>
              {/if}
              {#each (files ?? []).slice(0, 10) as f (f.id)}
                <button class="item file" onclick={() => onOpenFile(s.folder!.account, f.parentId, f.id, f.isFolder)}>
                  <Icon name={f.isFolder ? "folder" : "file"} size={15} />
                  <span class="subject strong">{f.name}</span>
                  {#if !f.isFolder}<time>{fileSize(f.size)}</time>{/if}
                </button>
              {/each}
            </article>
          {/if}

          {#if attachments.length}
            <article class="card">
              <h2><Icon name="paperclip" size={15} />{t("Attachments")}</h2>
              {#each attachments as a (a.account + a.blobId)}
                <button class="item file" onclick={() => onOpenAttachment(a)} title={a.subject}>
                  <Icon name="file" size={15} />
                  <span class="subject strong">{a.name || t("(no name)")}</span>
                  <time>{shortDate(a.receivedAt)}</time>
                </button>
              {/each}
            </article>
          {/if}
        </div>
      </div>
      {/if}
    {/if}
  </div>
</section>

{#if planning && selected}
  <div class="backdrop" role="presentation" onclick={(e) => e.target === e.currentTarget && (planning = false)}>
    <div class="dialog" role="dialog" aria-modal="true" aria-labelledby="plan-title" use:modal={{ onClose: () => (planning = false) }}>
      <h2 id="plan-title">{t("Who do you want to invite?")}</h2>
      <p class="muted">{t("People of {space}; you can still change it in the calendar.", { space: selected.name })}</p>
      <ul class="pick">
        {#each people as p (p.email)}
          {@const key = p.email.toLowerCase()}
          <li>
            <label>
              <input
                type="checkbox"
                checked={invite.has(key)}
                onchange={(e) => {
                  const next = new Set(invite);
                  if (e.currentTarget.checked) next.add(key);
                  else next.delete(key);
                  invite = next;
                }}
              />
              <Avatar address={{ name: p.name, email: p.email }} size={26} />
              <span class="item-body"><span class="who">{p.name || p.email}</span>{#if p.name}<span class="muted small">{p.email}</span>{/if}</span>
            </label>
          </li>
        {:else}
          <li class="muted">{t("Nobody yet.")}</li>
        {/each}
      </ul>
      <div class="dialog-buttons">
        <button class="secondary" onclick={() => (planning = false)}>{t("Cancel")}</button>
        <button onclick={planWith}><Icon name="calendar" size={15} />{invite.size ? tn("Plan with {n} person", "Plan with {n} people", invite.size) : t("Plan without invitations")}</button>
      </div>
    </div>
  </div>
{/if}

{#if editing}
  {@const e = editing}
  <SpaceEditor
    space={e}
    onSave={(x) => void saveSpace(x)}
    onDelete={spaces.some((x) => x.id === e.id) ? () => void deleteSpace(e.id) : undefined}
    onClose={() => (editing = null)}
  />
{/if}

<style>
  .spaces {
    display: flex;
    flex-direction: row;
    height: calc(var(--app-h, 100vh) - 2 * var(--pane-gap));
    box-sizing: border-box;
    overflow: hidden;
  }
  .list {
    display: flex;
    flex-direction: column;
    width: 17rem;
    flex-shrink: 0;
    min-height: 0;
    overflow-y: auto;
    padding: 1.1rem 0.6rem;
    border-right: 1px solid var(--border);
  }
  .list-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0 0.4rem 0.6rem 0.6rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 2px;
  }
  .space {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    width: 100%;
    padding: 0.5rem 0.6rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .space:hover {
    background: var(--hover);
  }
  .space.selected {
    background: var(--nav-selected-bg);
    color: var(--nav-selected-fg);
    box-shadow: var(--nav-selected-shadow);
  }
  .dot {
    flex: none;
    width: 0.7rem;
    height: 0.7rem;
    border-radius: 50%;
    background: var(--sc);
  }
  .space-text {
    display: grid;
    min-width: 0;
  }
  .space-text > * {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .muted {
    color: var(--muted);
    font-size: 0.85em;
  }
  .small {
    font-size: 0.8em;
  }
  .small-head {
    margin: 1.4rem 0.6rem 0.4rem;
    color: var(--muted);
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  .suggestions li {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.35rem 0.6rem;
  }
  .suggestions .space-text {
    flex: 1;
  }
  .page {
    flex: 1;
    min-width: 0;
    min-height: 0;
    overflow-y: auto;
    padding: 1.3rem 1.6rem 2rem;
  }
  /* Flock fills the page (it scrolls its own side panel). */
  .page.sky-page {
    display: flex;
    flex-direction: column;
    padding: 0;
    overflow: hidden;
  }
  .flock-entry {
    margin-bottom: 0.6rem;
  }
  .flock-ic {
    display: grid;
    place-items: center;
    flex: none;
    width: 1.6rem;
    height: 1.6rem;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 18%, transparent);
    color: var(--accent);
  }
  .list-hint {
    margin: 0 0.6rem 0.6rem;
    color: var(--muted);
    font-size: 0.82em;
  }
  .back-flock {
    align-self: flex-start;
    margin: 0.4rem;
  }
  .page-head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.9rem;
    margin-bottom: 1.2rem;
  }
  .badge {
    display: grid;
    place-items: center;
    width: 3rem;
    height: 3rem;
    border-radius: 14px;
    background: linear-gradient(135deg, var(--sc), color-mix(in srgb, var(--sc) 55%, #000));
    color: #fff;
    font-size: 1.4rem;
    font-weight: 750;
  }
  .title {
    flex: 1;
    min-width: 12rem;
  }
  .facts {
    margin: 0.15rem 0 0;
    color: var(--muted);
  }
  .head-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }
  .head-actions button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .menu-wrap {
    position: relative;
  }
  .menu {
    position: absolute;
    z-index: 5;
    right: 0;
    top: calc(100% + 4px);
    min-width: 16rem;
    padding: 0.3rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  .menu button {
    width: 100%;
    padding: 0.4rem 0.6rem;
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .menu button:hover {
    background: var(--hover);
  }
  .tabs {
    display: flex;
    flex-wrap: wrap;
    gap: 0.25rem;
    margin: -0.4rem 0 1rem;
    padding-bottom: 0.5rem;
    border-bottom: 1px solid var(--border);
  }
  .tabs button {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.35rem 0.8rem;
    border-radius: 999px;
    background: transparent;
    color: var(--muted);
    font-weight: 600;
  }
  .tabs button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .tabs button.on {
    background: color-mix(in srgb, var(--sc, var(--accent)) 16%, transparent);
    color: var(--fg);
  }
  .page.fill {
    overflow: hidden;
  }
  /* The space's flock fills what's left of the page. */
  .space-sky {
    display: flex;
    height: calc(var(--app-h, 100vh) - 2 * var(--pane-gap) - 12rem);
    min-height: 26rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    overflow: hidden;
  }
  .notice {
    margin: 0 0 0.8rem;
    color: var(--accent);
  }
  .link-inline {
    padding: 0 0.3rem;
    background: none;
    color: var(--accent);
    font-weight: 700;
  }
  .card.since {
    border-color: color-mix(in srgb, var(--sc, var(--accent)) 50%, var(--border));
    background: color-mix(in srgb, var(--sc, var(--accent)) 6%, var(--surface));
  }
  .away {
    font-weight: 500;
    letter-spacing: 0;
    text-transform: none;
  }
  .since-list {
    display: grid;
    gap: 0.2rem;
    margin: 0 0 0.4rem;
    padding-left: 1.2rem;
    list-style: disc;
  }
  .since-list .hot {
    color: var(--accent);
    font-weight: 600;
  }
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    background: rgb(0 0 0 / 0.35);
  }
  .dialog {
    width: min(26rem, calc(100vw - 2rem));
    max-height: 80vh;
    overflow-y: auto;
    padding: 1.1rem 1.2rem;
    border-radius: var(--radius);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
  }
  .dialog h2 {
    margin: 0 0 0.3rem;
    font-size: 1.1rem;
  }
  .pick {
    display: grid;
    gap: 0.1rem;
    margin: 0.8rem 0;
  }
  .pick label {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 0.3rem 0.3rem;
    border-radius: var(--radius-sm);
    cursor: pointer;
  }
  .pick label:hover {
    background: var(--hover);
  }
  .dialog-buttons {
    display: flex;
    justify-content: flex-end;
    gap: 0.5rem;
  }
  .dialog-buttons button {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }
  .grid {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(15rem, 20rem);
    gap: 1rem;
    align-items: start;
  }
  .main,
  .side {
    display: grid;
    gap: 1rem;
    min-width: 0;
  }
  /* The side column stays in view while the timeline scrolls. */
  .side {
    position: sticky;
    top: 0;
    max-height: calc(var(--app-h, 100vh) - 4rem);
    overflow-y: auto;
    overscroll-behavior: contain;
  }
  .card {
    min-width: 0;
    padding: 0.8rem 0.9rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: color-mix(in srgb, var(--surface) 70%, transparent);
  }
  .card.waiting {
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
  .link {
    margin-left: auto;
    padding: 0;
    background: none;
    color: var(--accent);
    font-size: 0.95em;
    letter-spacing: 0;
    text-transform: none;
  }
  .month {
    margin: 0.9rem 0 0.3rem 0.4rem;
    color: var(--muted);
    font-size: 0.82rem;
    font-weight: 650;
    text-transform: capitalize;
  }
  .month:first-of-type {
    margin-top: 0.2rem;
  }
  .item {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    width: 100%;
    min-width: 0;
    padding: 0.4rem 0.45rem;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--fg);
    font-weight: 400;
    text-align: start;
    justify-content: flex-start;
  }
  .item:hover {
    background: var(--hover);
  }
  .item-body {
    display: grid;
    flex: 1;
    min-width: 0;
  }
  .item-top {
    display: flex;
    align-items: baseline;
    gap: 0.5rem;
    min-width: 0;
  }
  .who {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .who.unread {
    font-weight: 700;
  }
  time {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.8em;
  }
  .subject {
    min-width: 0;
    overflow: hidden;
    color: var(--muted);
    font-size: 0.9em;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .subject.strong {
    flex: 1;
    color: var(--fg);
  }
  .note-text {
    display: flex;
    gap: 0.3rem;
    align-items: baseline;
    color: color-mix(in srgb, #d97706 70%, var(--fg));
    font-size: 0.85em;
  }
  .icon-cell {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    flex: none;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 14%, transparent);
    color: var(--accent);
  }
  .meeting .when {
    flex: none;
    min-width: 7.5rem;
    color: var(--muted);
    font-size: 0.85em;
  }
  .tag {
    flex: none;
    padding: 0 0.4rem;
    border-radius: 999px;
    color: var(--muted);
    font-size: 0.75em;
  }
  .tag.hot {
    background: color-mix(in srgb, var(--accent) 15%, transparent);
    color: var(--accent);
    font-weight: 600;
  }
  .person {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    padding: 0.3rem 0.2rem;
  }
  .person .role {
    color: color-mix(in srgb, var(--accent) 70%, var(--fg));
    font-weight: 500;
  }
  .person .phone {
    user-select: text;
  }
  .person .count {
    flex: none;
    min-width: 1.4rem;
    padding: 0 0.35rem;
    border-radius: 999px;
    background: var(--hover);
    color: var(--muted);
    font-size: 0.75em;
    font-weight: 600;
    text-align: center;
  }
  .task {
    display: flex;
    align-items: flex-start;
    gap: 0.5rem;
    padding: 0.25rem 0.2rem;
  }
  .add-task {
    display: flex;
    gap: 0.35rem;
    margin-top: 0.4rem;
  }
  .add-task input {
    flex: 1;
    min-width: 0;
  }
  .more {
    margin: 0.6rem 0.4rem 0.2rem;
  }
  .error {
    color: var(--danger);
  }
  /* Narrow windows: one column; phones: the list or the page. */
  @media (max-width: 1100px) {
    .grid {
      grid-template-columns: minmax(0, 1fr);
    }
    .side {
      position: static;
      max-height: none;
    }
  }
  :global(:root[data-compact]) .list {
    width: 100%;
    border-right: 0;
  }
  :global(:root[data-compact]) .spaces.picked .list,
  :global(:root[data-compact]) .spaces:not(.picked) .page {
    display: none;
  }
</style>
