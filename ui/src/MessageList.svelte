<script lang="ts" module>
  import type { IconName } from "./Icon.svelte";

  /** A button in a row's hover bar (MailView decides which apply). */
  export type QuickAction = { icon: IconName; label: string; run: () => void; danger?: boolean };
</script>

<script lang="ts">
  import type { AttachmentHit, Row } from "./api";
  import { accounts, accountLabel } from "./accounts.svelte";
  import { haptic } from "./android.svelte";
  import { compact as phone } from "./compact.svelte";
  import Avatar from "./Avatar.svelte";
  import { displayName, shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { prefs } from "./prefs.svelte";
  import { t, tn } from "./i18n.svelte";
  import { cubicInOut, cubicOut } from "svelte/easing";
  import { reducedMotion } from "./focus.svelte";
  import { assigneeOf, isPinned, labelDef, labelName, replyingBy, shownLabels } from "./labels.svelte";
  import { spaceFor } from "./spacematch";
  import InboxZero from "./InboxZero.svelte";
  import { rowIsVip } from "./vip.svelte";
  import { noteFor, startNotes } from "./notes.svelte";
  import { mailDrag, startMailDrag } from "./maildrag.svelte";

  let {
    items,
    total,
    loading,
    selected,
    showAccount = false,
    outgoing = false,
    onSelect,
    onMenu,
    menuFor = null,
    onLoadMore,
    quickActions,
    onSwipe,
    emptyInbox = false,
    checked = [],
    onCheck,
    touchSelect = false,
    found,
  }: {
    items: Row[];
    total: number | null;
    loading: boolean;
    /** The open conversation. */
    selected: { account: string; threadId: string; emailId?: string } | null;
    /** Mark rows with their account's colour (lists spanning accounts). */
    showAccount?: boolean;
    /** Sent, Drafts, Scheduled: show who it's to, not who it's from. */
    outgoing?: boolean;
    onSelect: (e: Row) => void;
    /** Open the context menu for a row at a point (right click, menu key, Shift+F10). */
    onMenu?: (e: Row, x: number, y: number) => void;
    /** The row whose context menu is open. */
    menuFor?: Row | null;
    onLoadMore: () => void;
    /** Buttons shown over a row on hover (archive, delete, read, flag…). */
    quickActions?: (e: Row) => QuickAction[];
    /** Horizontal swipe on a row (two fingers on a touchpad, or a finger): left or right. */
    onSwipe?: (e: Row, direction: "left" | "right") => void;
    /** The list is an Inbox (or all inboxes): an empty one celebrates. */
    emptyInbox?: boolean;
    /** Selected rows (`account/id`): Ctrl+click, Shift+click, Shift+arrows, Ctrl+A. */
    checked?: string[];
    onCheck?: (keys: string[]) => void;
    /** Phone: a long press selects (instead of the menu), and while anything is
     * selected a tap adds or removes a row. */
    touchSelect?: boolean;
    /** Search results: where the words were found inside attachments (`account|id`). */
    found?: Record<string, AttachmentHit[]>;
  } = $props();
  /** A snippet in pieces: the matched words (between \u0002 and \u0003) marked. */
  function snippetParts(snippet: string): { text: string; hit: boolean }[] {
    return snippet.split(/(\u0002[^\u0003]*\u0003)/).filter(Boolean).map((p) =>
      p.startsWith("\u0002") ? { text: p.slice(1, -1), hit: true } : { text: p, hit: false },
    );
  }
  startNotes();
  /** Own login addresses: "is replying" marks of mine aren't shown. */
  const mine = $derived(accounts.list.filter((a) => !a.sharedFrom).map((a) => a.username.toLowerCase()));

  // --- Selecting several rows -------------------------------------------------------
  /** Where a Shift range starts (the last row clicked or moved to). */
  let anchor: string | null = null;
  const isChecked = (e: Row) => checked.includes(key(e));

  function range(from: string | null, to: Row): string[] {
    const keys = items.map(key);
    const a = from ? keys.indexOf(from) : -1;
    const b = keys.indexOf(key(to));
    if (a < 0) return [key(to)];
    return keys.slice(Math.min(a, b), Math.max(a, b) + 1);
  }

  /** The open row counts as selected when a selection starts from it. */
  const openKey = () => {
    const open = items.find((e) => isSelected(e));
    return open ? key(open) : null;
  };

  function rowClick(ev: MouseEvent, e: Row) {
    if (swallowClick) {
      swallowClick = false;
      return;
    }
    if (onCheck && touchSelect && checked.length) {
      const k = key(e);
      onCheck(checked.includes(k) ? checked.filter((x) => x !== k) : [...checked, k]);
      haptic("tick");
      return;
    }
    if (onCheck && (ev.ctrlKey || ev.metaKey)) {
      const base = checked.length ? checked : [openKey()].filter((k): k is string => !!k);
      const k = key(e);
      onCheck(base.includes(k) ? base.filter((x) => x !== k) : [...base, k]);
      anchor = k;
      return;
    }
    if (onCheck && ev.shiftKey) {
      onCheck(range(anchor ?? openKey(), e));
      return;
    }
    if (checked.length) onCheck?.([]);
    anchor = key(e);
    onSelect(e);
  }

  // --- Swipe (touchpad): horizontal wheel deltas move the row; far enough acts ---
  const SWIPE_AT = 110;
  let swipe = $state<{ key: string; x: number } | null>(null);
  let swipeTimer: ReturnType<typeof setTimeout> | undefined;
  let swipeDone = false;

  function onWheel(ev: WheelEvent, e: Row) {
    if (!onSwipe || !prefs.value.swipeActions) return;
    if (Math.abs(ev.deltaX) <= Math.abs(ev.deltaY) * 1.5 || ev.deltaX === 0) return;
    ev.preventDefault();
    clearTimeout(swipeTimer);
    const k = key(e);
    if (swipeDone) {
      // The gesture that already acted is still coasting: ignore it until it stops.
      swipeTimer = setTimeout(() => ((swipeDone = false), (swipe = null)), 220);
      return;
    }
    const x = allowed((swipe?.key === k ? swipe.x : 0) - ev.deltaX);
    swipe = { key: k, x: Math.max(-SWIPE_AT * 1.3, Math.min(SWIPE_AT * 1.3, x)) };
    if (Math.abs(x) >= SWIPE_AT) {
      swipeDone = true;
      swipe = null;
      onSwipe(e, x < 0 ? "left" : "right");
    }
    swipeTimer = setTimeout(() => ((swipeDone = false), (swipe = null)), 220);
  }
  const swipeX = (e: Row) => (swipe && swipe.key === key(e) ? swipe.x : 0);
  /** What each side does (Settings › Reading); "none" keeps the row from moving that way. */
  const swipeKind = (x: number) => (x < 0 ? prefs.value.swipeLeft : prefs.value.swipeRight);
  const SWIPE_ICON: Record<string, IconName> = {
    archive: "archive",
    delete: "trash",
    read: "check",
    flag: "star",
    snooze: "snooze",
    later: "clock",
  };
  /** The row's offset, held at 0 on a side that does nothing. */
  const allowed = (x: number) => (swipeKind(x) === "none" ? 0 : x);

  // --- Swipe (finger, phones and touch screens): the row follows the finger once the
  // move is clearly sideways (`touch-action: pan-y` leaves vertical scrolling to the
  // browser); letting go past SWIPE_AT acts, else the row slides back. ---
  let touch: { id: number; key: string; x0: number; y0: number; on: boolean } | null = null;
  /** The click that ends a finger swipe isn't a tap on the row. */
  let swallowClick = false;

  function touchDown(ev: PointerEvent, e: Row) {
    if (ev.pointerType !== "touch" || !onSwipe || !prefs.value.swipeActions) return;
    if (touchSelect && checked.length) return; // selecting: taps only
    touch = { id: ev.pointerId, key: key(e), x0: ev.clientX, y0: ev.clientY, on: false };
  }

  function touchMove(ev: PointerEvent) {
    if (!touch || ev.pointerId !== touch.id) return;
    const dx = ev.clientX - touch.x0;
    const dy = ev.clientY - touch.y0;
    if (!touch.on) {
      if (Math.abs(dy) > 12 && Math.abs(dy) >= Math.abs(dx)) {
        touch = null; // scrolling the list
        return;
      }
      if (Math.abs(dx) < 14 || Math.abs(dx) < Math.abs(dy) * 1.5) return;
      touch.on = true;
      (ev.currentTarget as HTMLElement).setPointerCapture?.(ev.pointerId);
    }
    ev.preventDefault();
    const was = swipe?.key === touch.key ? Math.abs(swipe.x) : 0;
    swipe = { key: touch.key, x: Math.max(-SWIPE_AT * 1.6, Math.min(SWIPE_AT * 1.6, allowed(dx))) };
    if (was < SWIPE_AT && Math.abs(swipe.x) >= SWIPE_AT) haptic("tick");
  }

  function touchEnd(ev: PointerEvent, e: Row) {
    if (!touch || ev.pointerId !== touch.id) return;
    const was = touch;
    touch = null;
    if (!was.on) return;
    swallowClick = true;
    setTimeout(() => (swallowClick = false), 350);
    const x = swipe?.key === was.key ? swipe.x : 0;
    swipe = null;
    if (ev.type === "pointerup" && Math.abs(x) >= SWIPE_AT) onSwipe?.(e, x < 0 ? "left" : "right");
  }

  /** Drag a message onto the side panel to make a task or an event of it. */
  function dragRow(ev: PointerEvent, e: Row) {
    if (ev.shiftKey || ev.ctrlKey || ev.metaKey) return; // selecting, not dragging
    // Dragging one of the selected rows drags the whole selection.
    const rows = isChecked(e) && checked.length > 1 ? items.filter(isChecked) : [e];
    startMailDrag(ev, {
      account: e.account,
      subject: e.subject,
      sender: e.from[0] ? displayName(e.from[0]) : "",
      email: e.from[0]?.email ?? "",
      rows: rows.map((r) => ({ account: r.account, threadId: r.threadId, id: r.id })),
    });
  }
  /** Moves a node to <body> (fixed positioning, whatever the panes do). */
  function portal(node: HTMLElement) {
    document.body.append(node);
    return { destroy: () => node.remove() };
  }

  const colors = $derived(Object.fromEntries(accounts.list.map((a) => [a.key, a.color])));
  const accountName = (key: string) => accountLabel(accounts.list.find((a) => a.key === key));
  const isSelected = (e: Row) =>
    !!selected && e.account === selected.account && e.threadId === selected.threadId && (!selected.emailId || e.id === selected.emailId);

  // Motion only for a few rows leaving or arriving within the same list (archive,
  // delete, new mail); never for a new folder, a search, paging or the first render.
  const key = (e: Row) => e.account + "/" + e.id;
  let motion = false;
  let before: string[] = [];
  $effect.pre(() => {
    const now = items.map(key);
    const was = new Set(before);
    const is = new Set(now);
    const removed = before.filter((k) => !is.has(k)).length;
    const added = now.filter((k) => !was.has(k));
    // Paging appends after the last row shown before.
    const appended = added.length > 0 && now.slice(now.length - added.length).every((k) => !was.has(k)) && removed === 0;
    motion = before.length > 0 && now.length > 0 && removed + added.length > 0 && removed <= 5 && added.length <= 5 && !appended && !reducedMotion();
    before = now;
  });
  // A leaving row slides out and then folds its own height away, so the rows
  // around it glide into the space: below it they move up, at the end of a
  // scrolled list the ones above move down — smoothly, never in a jump (no
  // absolutely positioned outro + flip, which made the list snap at the end).
  const leave = (node: Element) => {
    if (!motion) return { duration: 0 };
    const el = node as HTMLElement;
    const h = el.offsetHeight;
    const shift = Math.min(el.offsetWidth * 0.3, 72);
    return {
      duration: 380,
      easing: cubicInOut,
      css: (t: number, u: number) =>
        `overflow: hidden; height: ${Math.min(1, t * 1.25) * h}px; opacity: ${Math.min(1, t * 1.8)}; transform: translateX(${-u * shift}px)`,
    };
  };
  // Arriving rows (new mail) unfold and fade in the same way.
  const arrive = (node: Element) => {
    if (!motion) return { duration: 0 };
    const h = (node as HTMLElement).offsetHeight;
    return { duration: 340, easing: cubicOut, css: (t: number) => `overflow: hidden; height: ${t * h}px; opacity: ${t}` };
  };

  let hasMore = $derived(total === null ? false : items.length < total);
  let sentinel = $state<HTMLElement | null>(null);
  const compact = $derived(prefs.value.density === "compact");
  // Phones show two preview lines unless previews are off (more of the message
  // per row, like other phone mail apps; the setting stays per device).
  const lines = $derived(phone.on && prefs.value.previewLines > 0 ? 2 : prefs.value.previewLines);

  // Load the next page when the end of the list scrolls into view.
  $effect(() => {
    if (!sentinel || !hasMore) return;
    const observer = new IntersectionObserver((entries) => {
      if (entries.some((e) => e.isIntersecting) && !loading) onLoadMore();
    });
    observer.observe(sentinel);
    return () => observer.disconnect();
  });

  // Keep the selected row in view (keyboard navigation).
  $effect(() => {
    if (!selected) return;
    document.querySelector(".list .row.selected")?.scrollIntoView({ block: "nearest" });
  });

  // The row that takes Tab focus: the open one, else the first.
  const focusIndex = $derived(Math.max(0, items.findIndex((e) => isSelected(e))));

  function onListKey(ev: KeyboardEvent) {
    const keys: Record<string, (i: number) => number> = {
      ArrowDown: (i) => i + 1,
      ArrowUp: (i) => i - 1,
      Home: () => 0,
      End: () => items.length - 1,
    };
    if (onCheck && (ev.ctrlKey || ev.metaKey) && !ev.altKey && (ev.key === "a" || ev.key === "A")) {
      ev.preventDefault();
      onCheck(items.map(key));
      return;
    }
    if (onCheck && ev.key === "Escape" && checked.length) {
      ev.preventDefault();
      ev.stopPropagation();
      onCheck([]);
      return;
    }
    const step = keys[ev.key];
    if (!step || ev.altKey || ev.ctrlKey || ev.metaKey) return;
    const rows = [...(ev.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>("button.row")];
    const at = rows.indexOf(document.activeElement as HTMLButtonElement);
    const next = Math.min(Math.max(step(at < 0 ? focusIndex : at), 0), items.length - 1);
    if (next === at || !items[next]) return;
    ev.preventDefault();
    rows[next]?.focus();
    if (onCheck && ev.shiftKey) {
      // Shift+arrows grow the selection from where it started.
      const from = anchor ?? (at >= 0 && items[at] ? key(items[at]) : openKey());
      anchor = from;
      onCheck(range(from, items[next]));
      return;
    }
    if (checked.length) onCheck?.([]);
    anchor = key(items[next]);
    onSelect(items[next]);
  }

  function rowMenu(ev: MouseEvent, e: Row) {
    // A long press that turned into a swipe isn't a menu.
    if (touch?.on || swallowClick) return ev.preventDefault();
    // Phone: a long press selects the row (the menu stays in the "more" button).
    if (touchSelect && onCheck) {
      ev.preventDefault();
      const k = key(e);
      if (!checked.includes(k)) onCheck([...checked, k]);
      haptic("long");
      return;
    }
    if (!onMenu) return;
    ev.preventDefault();
    if (ev.clientX === 0 && ev.clientY === 0) {
      const r = (ev.currentTarget as HTMLElement).getBoundingClientRect();
      onMenu(e, r.left + 24, r.bottom);
    } else onMenu(e, ev.clientX, ev.clientY);
  }

  function rowKey(ev: KeyboardEvent, e: Row) {
    if (!onMenu || !(ev.key === "ContextMenu" || (ev.key === "F10" && ev.shiftKey))) return;
    ev.preventDefault();
    ev.stopPropagation();
    const r = (ev.currentTarget as HTMLElement).getBoundingClientRect();
    onMenu(e, r.left + 24, r.bottom);
  }

  const isMenuFor = (e: Row) => !!menuFor && menuFor.account === e.account && menuFor.id === e.id;

  function senders(e: Row): string {
    if (outgoing) return e.to.length ? t("To {names}", { names: e.to.map(displayName).join(", ") }) : t("(no recipients)");
    return e.from.length ? e.from.map(displayName).join(", ") : t("(no sender)");
  }
</script>

{#if mailDrag.current}
  <!-- The message being dragged follows the pointer. -->
  <div class="drag-ghost" class:over={!!mailDrag.current.over} use:portal style:left="{mailDrag.current.x + 14}px" style:top="{mailDrag.current.y + 10}px" aria-hidden="true">
    <Icon name="mail" size={14} />
    {#if (mailDrag.current.mail.rows?.length ?? 0) > 1}
      <span>{tn("{n} message", "{n} messages", mailDrag.current.mail.rows!.length)}</span>
    {:else}
      <span>{mailDrag.current.mail.subject || t("(no subject)")}</span>
    {/if}
  </div>
{/if}

<!-- One Tab stop for the whole list; arrow keys move between messages. -->
<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
<ul class="list" class:compact aria-label={t("Messages")} onkeydown={onListKey}>
  {#each items as e, i (key(e))}
    {@const sx = swipeX(e)}
    <li in:arrive out:leave class:swiping={sx !== 0} onwheel={(ev) => onWheel(ev, e)}>
      {#if sx !== 0}
        <!-- What the swipe will do (Settings › Reading). -->
        <span class="swipe-hint" class:left={sx < 0} class:ready={Math.abs(sx) >= SWIPE_AT * 0.8} aria-hidden="true">
          <Icon name={SWIPE_ICON[swipeKind(sx)] ?? "archive"} size={18} />
        </span>
      {/if}
      <button
        style:transform={sx ? `translateX(${sx}px)` : null}
        class="row"
        class:unread={!e.seen}
        class:selected={isSelected(e) && !checked.length}
        class:checked={isChecked(e)}
        class:tagged={showAccount}
        tabindex={i === focusIndex ? 0 : -1}
        style:--acc={colors[e.account]}
        class:menu-for={isMenuFor(e)}
        aria-current={isSelected(e) ? "true" : undefined}
        onclick={(ev) => rowClick(ev, e)}
        onpointerdown={(ev) => (touchDown(ev, e), dragRow(ev, e))}
        onpointermove={touchMove}
        onpointerup={(ev) => touchEnd(ev, e)}
        onpointercancel={(ev) => touchEnd(ev, e)}
        oncontextmenu={(ev) => rowMenu(ev, e)}
        onkeydown={(ev) => rowKey(ev, e)}
      >
        {#if !compact}<span class="ava"><Avatar address={outgoing ? (e.to[0] ?? e.from[0]) : e.from[0]} size={36} brand={outgoing ? null : e.brand} />{#if showAccount}<span class="acct" title={accountName(e.account)}></span>{/if}{#if isChecked(e)}<span class="tick" role="img" aria-label={t("Selected")}><Icon name="check" size={14} /></span>{/if}</span>{:else if isChecked(e)}<span class="tick small" role="img" aria-label={t("Selected")}><Icon name="check" size={12} /></span>{/if}
        <span class="body">
          <span class="top">
            {#if compact && showAccount}<span class="acct inline" title={accountName(e.account)}></span>{/if}
            {#if !e.seen}<span class="dot" aria-label={t("unread")}></span>{/if}
            <span class="from">{senders(e)}</span>
            {#if !outgoing && rowIsVip(e)}<span class="vip" title={t("VIP")}>VIP</span>{/if}
            {#if e.threadSize > 1 && prefs.value.threaded}<span class="badge" aria-label={tn("{n} message", "{n} messages", e.threadSize)}>{e.threadSize}</span>{/if}
            {#if isPinned(e.labels)}<span class="pinned" role="img" aria-label={t("Pinned")} title={t("Pinned")}><Icon name="pushpin" size={12} /></span>{/if}
            <time>{shortDate(e.receivedAt)}</time>
          </span>
          <span class="mid">
            <span class="subject">{e.subject || t("(no subject)")}</span>
            {#if e.code && Date.now() / 1000 - e.receivedAt < 86400}<span class="code-chip" title={t("One-time code")}><Icon name="key" size={12} />{e.code}</span>{/if}
            {#if e.followUp}<span class="follow-up" title={t("Nobody has replied yet")}>{t("Follow up")}</span>{/if}
            {#if assigneeOf(e.labels)}
              {@const who = assigneeOf(e.labels)!}
              <span class="assigned" title={t("Assigned to {name}", { name: who })}><Icon name="user" size={11} />{who.split("@")[0]}</span>
            {/if}
            {#if replyingBy(e.labels, mine)}
              {@const r = replyingBy(e.labels, mine)!}
              <span class="replying" title={t("{name} is writing a reply", { name: r.who })}><Icon name="compose" size={11} />{t("{name} is replying", { name: r.who.split("@")[0] })}</span>
            {/if}
            {#if spaceFor(outgoing ? e.to : e.from)}
              {@const sp = spaceFor(outgoing ? e.to : e.from)!}
              <span class="space-chip" style:--lc={sp.color || "var(--accent)"} title={t("Space: {name}", { name: sp.name })}>{sp.name}</span>
            {/if}
            {#each shownLabels(e.labels) as k (k)}
              {@const d = labelDef(k)}
              <span class="label-chip" style:--lc={d.color} title={labelName(d)}>{labelName(d)}</span>
            {/each}
            {#if noteFor(e.account, e.threadId)}<span class="icon note" title={noteFor(e.account, e.threadId)?.text} aria-label={t("has a note")}><Icon name="note" size={14} /></span>{/if}
            {#if e.hasAttachment}<span class="icon" title={t("Has attachments")} aria-label={t("has attachments")}><Icon name="paperclip" size={14} /></span>{/if}
            {#if e.flagged}<span class="icon flag" title={t("Flagged")} aria-label={t("flagged")}><Icon name="star" size={14} filled /></span>{/if}
          </span>
          {#if lines > 0 && e.preview}
            <span class="preview" style:-webkit-line-clamp={lines}>{e.preview}</span>
          {/if}
          {#if found?.[`${e.account}|${e.id}`]?.length}
            {@const h = found[`${e.account}|${e.id}`][0]}
            <span class="found" title={t("Found inside {name}", { name: h.name ?? t("an attachment") })}>
              <Icon name="paperclip" size={12} />
              <strong>{h.name ?? t("Attachment")}</strong>
              <span class="snip">{#each snippetParts(h.snippet) as p, i (i)}{#if p.hit}<mark>{p.text}</mark>{:else}{p.text}{/if}{/each}</span>
            </span>
          {/if}
        </span>
      </button>
      {#if quickActions}
        {@const quick = quickActions(e)}
        {#if quick.length}
          <!-- Hover bar: one click for the common actions (also reachable via the
               context menu and shortcuts, so it is not a Tab stop). -->
          <span class="quick" role="toolbar" aria-label={t("Quick actions")}>
            {#each quick as q (q.label)}
              <button tabindex="-1" class:danger={q.danger} aria-label={q.label} title={q.label} onclick={(ev) => (ev.stopPropagation(), q.run())}>
                <Icon name={q.icon} size={15} />
              </button>
            {/each}
          </span>
        {/if}
      {/if}
    </li>
  {:else}
    {#if !loading}
      {#if emptyInbox}
        <li><InboxZero /></li>
      {:else}
        <li class="empty">
          <Icon name="inbox" size={40} />
          <span>{t("Nothing here")}</span>
        </li>
      {/if}
    {/if}
  {/each}
  {#if hasMore}
    <li bind:this={sentinel} class="more">
      <button class="secondary" disabled={loading} onclick={onLoadMore}>
        {loading ? t("Loading…") : t("Load more")}
      </button>
    </li>
  {:else if loading}
    <li class="more">{t("Loading…")}</li>
  {/if}
</ul>

<style>
  .list {
    list-style: none;
    margin: 0;
    padding: 0.3rem 0.5rem 0.6rem;
    display: grid;
    gap: 3px;
  }
  .list > li {
    position: relative;
  }
  /* Phone: rows use the width (the sheet already keeps a margin). */
  :global(:root[data-compact]) .list {
    padding: 0.2rem 0.15rem 0.6rem;
  }
  :global(:root[data-compact]) .row {
    padding-inline: 0.6rem;
  }
  .drag-ghost {
    position: fixed;
    z-index: 1000;
    display: flex;
    align-items: center;
    gap: 0.4rem;
    max-width: 18rem;
    padding: 0.35rem 0.7rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background-color: var(--surface);
    color: var(--fg);
    box-shadow: var(--shadow-lg);
    font-size: 0.85em;
    font-weight: 600;
    pointer-events: none;
  }
  .drag-ghost span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .drag-ghost.over {
    border-color: var(--accent);
  }
  /* Hover bar: in the row's top right corner, over the date (not the subject or
     preview); a solid surface so it stays readable on translucent looks. */
  .quick {
    position: absolute;
    top: 0.3rem;
    right: 0.45rem;
    z-index: 1;
    display: flex;
    gap: 0;
    padding: 0.1rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background-color: var(--surface);
    box-shadow: var(--shadow);
    opacity: 0;
    pointer-events: none;
    transition: opacity 0.12s var(--ease);
  }
  li:hover > .quick {
    opacity: 1;
    pointer-events: auto;
  }
  /* Touch screens (phones): taps leave a sticky hover; swipes and long press do this job. */
  @media (hover: none) {
    li:hover > .quick {
      display: none;
    }
  }
  li.swiping > .quick {
    display: none;
  }
  .quick button {
    display: grid;
    place-items: center;
    width: 1.65rem;
    height: 1.65rem;
    padding: 0;
    border-radius: 50%;
    background: transparent;
    color: var(--muted);
  }
  .quick button:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .quick button.danger:hover {
    color: var(--danger);
  }
  .vip {
    flex-shrink: 0;
    padding: 0 0.35rem;
    border-radius: 4px;
    font-size: 0.62em;
    font-weight: 800;
    letter-spacing: 0.04em;
    line-height: 1.6;
    background: color-mix(in srgb, #f59e0b 22%, transparent);
    color: color-mix(in srgb, #b45309 70%, var(--fg));
  }
  /* A space: an outlined chip with a dot (labels are filled). */
  .space-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    flex-shrink: 1;
    min-width: 0;
    max-width: 8rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    padding: 0 0.45rem;
    border: 1px solid color-mix(in srgb, var(--lc) 45%, transparent);
    border-radius: 999px;
    color: color-mix(in srgb, var(--lc) 70%, var(--fg));
    font-size: 0.72em;
    font-weight: 600;
    line-height: 1.4;
  }
  .space-chip::before {
    content: "";
    flex: none;
    width: 0.45em;
    height: 0.45em;
    border-radius: 50%;
    background: var(--lc);
  }
  .label-chip {
    flex-shrink: 1;
    min-width: 0;
    max-width: 7rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    padding: 0 0.45rem;
    border-radius: 999px;
    font-size: 0.72em;
    font-weight: 600;
    line-height: 1.5;
    background: color-mix(in srgb, var(--lc) 18%, transparent);
    color: color-mix(in srgb, var(--lc) 75%, var(--fg));
  }
  /* Swipe: the row follows the fingers; the action shows underneath. */
  /* Vertical finger moves scroll the list; sideways ones are the row's (swipe). */
  .row {
    touch-action: pan-y;
  }
  li.swiping > .row {
    transition: none;
    background: var(--surface);
  }
  .swipe-hint {
    position: absolute;
    inset: 0;
    display: flex;
    align-items: center;
    justify-content: flex-start;
    padding: 0 1.2rem;
    border-radius: calc(var(--radius-sm) + 2px);
    background: color-mix(in srgb, #f59e0b 22%, transparent);
    color: var(--fg);
  }
  .swipe-hint.left {
    justify-content: flex-end;
    background: color-mix(in srgb, var(--accent) 22%, transparent);
  }
  .swipe-hint.ready {
    background: color-mix(in srgb, #f59e0b 45%, transparent);
  }
  .swipe-hint.left.ready {
    background: color-mix(in srgb, var(--accent) 45%, transparent);
  }
  .row {
    display: flex;
    align-items: flex-start;
    gap: 0.75rem;
    width: 100%;
    padding: var(--row-pad) 0.75rem;
    border-radius: calc(var(--radius-sm) + 2px);
    background: transparent;
    color: var(--fg);
    font-weight: normal;
    text-align: left;
    justify-content: flex-start;
  }
  .row:hover {
    background: var(--hover);
  }
  .row:active {
    transform: none;
  }
  .row.menu-for {
    outline: 2px solid color-mix(in srgb, var(--accent) 55%, transparent);
    outline-offset: -2px;
  }
  /* The account's colour: a bar (Classic) or a small dot by the time (other looks). */
  .row.tagged {
    box-shadow: inset var(--tag-bar) 0 0 var(--acc);
  }
  .row.selected {
    background: var(--row-selected-bg);
    box-shadow: inset 0 0 0 1px var(--row-selected-ring);
  }
  .row.tagged.selected {
    box-shadow:
      inset var(--tag-bar) 0 0 var(--acc),
      inset 0 0 0 1px var(--row-selected-ring);
  }
  /* The account's colour in mixed lists (All inboxes, searches…), in every look: a dot on the
     avatar's corner (Classic also keeps its bar), or before the sender in compact rows, which
     have no avatar (there a short bar). Hovering it names the account. */
  .acct {
    position: absolute;
    right: -1px;
    bottom: -1px;
    width: 0.62rem;
    height: 0.62rem;
    border-radius: 50%;
    background: var(--acc);
    box-shadow: 0 0 0 2px var(--surface);
  }
  /* Compact: a short upright bar, so it never looks like the round unread dot beside it. */
  .acct.inline,
  :global(:root[data-style="business"]) .acct.inline {
    position: static;
    flex-shrink: 0;
    width: 4px;
    height: 0.9rem;
    border-radius: 2px;
    box-shadow: none;
  }
  /* Business is angular: a rounded square. */
  :global(:root[data-style="business"]) .acct {
    border-radius: 30%;
  }
  /* Wrapper for looks that decorate the avatar (Aurora: unread ring, account badge). */
  .ava {
    position: relative;
    display: inline-grid;
    flex-shrink: 0;
    border-radius: 50%;
  }
  .body {
    display: grid;
    gap: 0.1rem;
    flex: 1;
    min-width: 0;
  }
  .top,
  .mid {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
  }
  .from,
  .subject {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .from {
    font-weight: 500;
  }
  .unread .from,
  .unread .subject {
    font-weight: 700;
  }
  .subject {
    color: color-mix(in srgb, var(--fg) 85%, var(--muted));
  }
  .dot {
    width: 0.5rem;
    height: 0.5rem;
    flex-shrink: 0;
    border-radius: 50%;
    background: var(--accent);
  }
  time {
    flex-shrink: 0;
    color: var(--muted);
    font-size: 0.8em;
    font-variant-numeric: tabular-nums;
  }
  .unread time {
    color: var(--accent);
    font-weight: 600;
  }
  .found {
    display: flex;
    align-items: baseline;
    gap: 0.3rem;
    min-width: 0;
    margin-top: 0.15rem;
    color: var(--muted);
    font-size: 0.84em;
  }
  .found :global(svg) {
    flex: none;
    align-self: center;
  }
  .found strong {
    flex: none;
    max-width: 40%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--fg);
    font-weight: 600;
  }
  .found .snip {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .found mark {
    padding: 0 0.1rem;
    border-radius: 3px;
    background: color-mix(in srgb, #f59e0b 35%, transparent);
    color: var(--fg);
  }
  .preview {
    display: -webkit-box;
    -webkit-box-orient: vertical;
    overflow: hidden;
    color: var(--muted);
    font-size: 0.87em;
    line-height: 1.4;
  }
  .badge {
    flex-shrink: 0;
    font-size: 0.72em;
    font-weight: 600;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: var(--surface-2);
    border: 1px solid var(--border);
    color: var(--muted);
  }
  .code-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    flex-shrink: 0;
    font-size: 0.78em;
    font-weight: 650;
    letter-spacing: 0.06em;
    font-variant-numeric: tabular-nums;
    padding: 0 0.45rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 14%, transparent);
    color: var(--fg);
  }
  /* Selected for a bulk action. */
  .row.checked {
    background: color-mix(in srgb, var(--accent) 16%, transparent);
  }
  .tick {
    position: absolute;
    inset: 0;
    display: grid;
    place-items: center;
    border-radius: 50%;
    background: var(--accent);
    color: #fff;
  }
  .tick.small {
    position: static;
    width: 1.1rem;
    height: 1.1rem;
    flex-shrink: 0;
  }
  .icon.note {
    color: #ca8a04;
  }
  .assigned {
    flex-shrink: 0;
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
    font-size: 0.72em;
    font-weight: 600;
    padding: 0 0.45rem;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 14%, transparent);
    color: var(--fg);
    white-space: nowrap;
  }
  .replying {
    display: inline-flex;
    flex: none;
    align-items: center;
    gap: 0.2rem;
    padding: 0 0.4rem;
    border-radius: 999px;
    background: color-mix(in srgb, #d97706 18%, transparent);
    color: color-mix(in srgb, #d97706 75%, var(--fg));
    font-size: 0.78em;
    font-weight: 600;
    white-space: nowrap;
  }
  .pinned {
    flex-shrink: 0;
    display: inline-flex;
    color: var(--accent);
  }
  .follow-up {
    flex-shrink: 0;
    font-size: 0.72em;
    font-weight: 600;
    padding: 0 0.45rem;
    border-radius: 999px;
    border: 1px solid var(--accent);
    color: var(--fg);
    white-space: nowrap;
  }
  .icon {
    display: inline-flex;
    flex-shrink: 0;
    color: var(--muted);
  }
  .flag {
    color: #f59e0b;
  }
  .compact .row {
    border-radius: 6px;
  }
  .compact .body {
    gap: 0;
  }
  .empty {
    display: grid;
    justify-items: center;
    gap: 0.5rem;
    padding: 3rem 1rem;
    color: var(--faint);
  }
  .more {
    padding: 1rem;
    text-align: center;
    color: var(--muted);
  }
</style>
