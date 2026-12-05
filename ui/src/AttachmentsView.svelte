<script lang="ts">
  import { onDestroy } from "svelte";
  import {
    attachmentThumbnail,
    FILES_CAPABILITY,
    listAttachments,
    onAppEvent,
    saveAttachment,
    saveAttachmentToFiles,
    toCommandError,
    viewPdf,
    type AttachmentKind,
    type AttachmentRow,
  } from "./api";
  import ImageViewer from "./ImageViewer.svelte";
  import { theme } from "./prefs.svelte";
  import { accountLabel, accountOf, accounts } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import FolderPicker from "./FolderPicker.svelte";
  import { displayName, fileSize, longDate, shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { lang, t } from "./i18n.svelte";

  let { onOpenConversation }: { onOpenConversation: (row: AttachmentRow) => void } = $props();

  const PAGE = 60;
  /** Thumbnails only for images up to this size (Rust checks again). */
  const MAX_THUMB = 512 * 1024;

  const KINDS: [AttachmentKind | null, string][] = [
    [null, "All"],
    ["image", "Images"],
    ["pdf", "PDFs"],
    ["document", "Documents"],
    ["spreadsheet", "Spreadsheets"],
    ["archive", "Archives"],
    ["other", "Other"],
  ];

  const mailAccounts = $derived(accounts.list.filter((a) => a.capabilities.includes("urn:ietf:params:jmap:mail")));
  const several = $derived(mailAccounts.length > 1);

  let account = $state<string>("");
  let searchText = $state("");
  let query = $state("");
  let kind = $state<AttachmentKind | null>(null);
  let items = $state<AttachmentRow[]>([]);
  let total = $state(0);
  let more = $state(false);
  let loading = $state(false);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let focused = $state(0);
  let savingToFiles = $state<AttachmentRow | null>(null);
  let thumbs = $state<Record<string, string | null>>({});
  let scrollEl = $state<HTMLElement | null>(null);
  let gridEl = $state<HTMLElement | null>(null);
  let token = 0;

  const anyOnline = $derived(mailAccounts.some((a) => accounts.statuses[a.key]?.state === "online"));
  const key = (r: AttachmentRow) => `${r.account}/${r.emailId}/${r.partId}`;

  async function load(position: number, limit = PAGE) {
    const req = ++token;
    loading = true;
    error = null;
    try {
      const page = await listAttachments(account || null, query, kind, position, limit);
      if (req !== token) return;
      if (position === 0) {
        items = page.items;
        focused = Math.min(focused, Math.max(0, page.items.length - 1));
      } else {
        const seen = new Set(items.map(key));
        items = [...items, ...page.items.filter((i) => !seen.has(key(i)))];
      }
      total = page.total;
      more = page.more;
    } catch (e) {
      if (req === token) error = toCommandError(e).message;
    } finally {
      if (req === token) loading = false;
    }
  }

  // Reload when the filters change (typing is debounced).
  let debounce: ReturnType<typeof setTimeout> | undefined;
  $effect(() => {
    const text = searchText;
    clearTimeout(debounce);
    debounce = setTimeout(() => (query = text.trim()), 250);
  });
  $effect(() => {
    void [account, query, kind];
    focused = 0;
    void load(0);
  });

  const unlisten = onAppEvent((e) => {
    // A refresh finished: reload what's shown (no new refresh: throttled in Rust).
    if (e.type === "attachmentsChanged" && (!account || e.account === account)) void load(0, Math.max(PAGE, items.length));
    else if (e.type === "accountsChanged" && account && !accountOf(account)) account = "";
  });
  onDestroy(() => {
    clearTimeout(debounce);
    void unlisten.then((f) => f());
    observer?.disconnect();
    sentinelObserver?.disconnect();
  });

  // --- loading more and thumbnails (only for visible cards) --------------------

  const canLoadMore = $derived(items.length < total || more);
  let sentinelObserver: IntersectionObserver | null = null;
  function sentinel(el: HTMLElement) {
    sentinelObserver = new IntersectionObserver(
      (entries) => {
        if (entries.some((x) => x.isIntersecting) && !loading && canLoadMore) void load(items.length);
      },
      { root: scrollEl, rootMargin: "300px" },
    );
    sentinelObserver.observe(el);
    return { destroy: () => sentinelObserver?.disconnect() };
  }
  // After a page loads, the sentinel may still be visible (short pages).
  $effect(() => {
    void items.length;
    if (loading || !canLoadMore || !scrollEl) return;
    const end = scrollEl.querySelector(".sentinel");
    if (end && end.getBoundingClientRect().top < scrollEl.getBoundingClientRect().bottom + 300) {
      // Only when the last request brought something or the server has more.
      if (more || items.length < total) void load(items.length);
    }
  });

  const wantsThumb = (r: AttachmentRow) => r.kind === "image" && r.size <= MAX_THUMB;
  let observer: IntersectionObserver | null = null;
  const pending = new Map<Element, AttachmentRow>();
  function lazyThumb(el: HTMLElement, row: AttachmentRow) {
    if (!wantsThumb(row)) return;
    observer ??= new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (!entry.isIntersecting) continue;
          const r = pending.get(entry.target);
          observer?.unobserve(entry.target);
          pending.delete(entry.target);
          if (!r || key(r) in thumbs) continue;
          thumbs[key(r)] = null;
          void attachmentThumbnail(r.account, r.blobId, r.mediaType, r.size)
            .then((url) => (thumbs[key(r)] = url))
            .catch(() => {});
        }
      },
      { root: scrollEl, rootMargin: "200px" },
    );
    pending.set(el, row);
    observer.observe(el);
    return {
      destroy() {
        observer?.unobserve(el);
        pending.delete(el);
      },
    };
  }

  // --- actions ----------------------------------------------------------------

  // Looking at a PDF or an image without leaving the view (like in a message).
  const isPdf = (r: AttachmentRow) => r.kind === "pdf" || r.mediaType.toLowerCase() === "application/pdf";
  const isPicture = (r: AttachmentRow) => r.kind === "image" && /^image\/(png|jpe?g|gif|webp|bmp)$/i.test(r.mediaType);
  const pictures = $derived(items.filter(isPicture));
  /** Index into `pictures` of the image being viewed. */
  let viewing = $state<number | null>(null);
  async function preview(r: AttachmentRow) {
    if (isPicture(r)) {
      viewing = pictures.indexOf(r);
      return;
    }
    notice = null;
    try {
      await viewPdf(r.account, r.blobId, r.name, r.size, theme.dark, lang.value, { emailId: r.emailId, threadId: r.threadId });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  async function save(r: AttachmentRow) {
    notice = null;
    try {
      const path = await saveAttachment(r.account, r.blobId, r.name);
      if (path) notice = t("Saved to {path}", { path });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  async function saveToFiles(parent: string | null) {
    const r = savingToFiles;
    savingToFiles = null;
    if (!r) return;
    notice = null;
    try {
      const used = await saveAttachmentToFiles(r.account, r.blobId, r.name, r.mediaType, parent);
      notice = t("Saved to Files as {name}.", { name: used });
    } catch (e) {
      notice = toCommandError(e).message;
    }
  }

  const filesFor = (r: AttachmentRow) => {
    const a = accountOf(r.account);
    return !!a && !a.sharedFrom && a.capabilities.includes(FILES_CAPABILITY);
  };

  function label(r: AttachmentRow): string {
    const name = r.name ?? "";
    const ext = name.includes(".") ? name.split(".").pop()!.toUpperCase() : "";
    if (ext && ext.length <= 5) return ext;
    // No extension: a known type's usual one ("text/calendar" → ICS, not "CALEN"), else the
    // subtype when it fits.
    const KNOWN: Record<string, string> = {
      "text/calendar": "ICS", "text/vcard": "VCF", "text/x-vcard": "VCF", "text/plain": "TXT", "text/html": "HTML",
      "message/rfc822": "EML", "application/pdf": "PDF", "application/zip": "ZIP", "application/ics": "ICS",
    };
    const known = KNOWN[r.mediaType.toLowerCase()];
    if (known) return known;
    const sub = r.mediaType.split("/").pop()?.replace(/^(x-|vnd\.)/, "").toUpperCase() ?? "";
    return sub.length <= 5 ? sub : "";
  }

  // --- keyboard: one Tab stop for the grid, arrows move ------------------------

  function columns(cards: HTMLElement[]): number {
    if (cards.length === 0) return 1;
    const top = cards[0].offsetTop;
    const n = cards.findIndex((c) => c.offsetTop !== top);
    return n < 0 ? cards.length : n;
  }

  function onGridKey(e: KeyboardEvent) {
    if (!gridEl || (e.target as HTMLElement).closest("button")) return;
    const cards = [...gridEl.querySelectorAll<HTMLElement>(".card")];
    const at = cards.indexOf(document.activeElement as HTMLElement);
    if (at < 0) return;
    if (e.key === "Enter") {
      e.preventDefault();
      if (items[at]) onOpenConversation(items[at]);
      return;
    }
    const cols = columns(cards);
    const step: Record<string, number> = { ArrowRight: 1, ArrowLeft: -1, ArrowDown: cols, ArrowUp: -cols };
    let next: number;
    if (e.key === "Home") next = 0;
    else if (e.key === "End") next = cards.length - 1;
    else if (e.key in step) next = Math.min(Math.max(at + step[e.key], 0), cards.length - 1);
    else return;
    e.preventDefault();
    focused = next;
    cards[next]?.focus();
  }

  function sender(r: AttachmentRow): string {
    return r.from ? displayName(r.from) : t("Unknown sender");
  }
</script>

<section class="attachments-view" aria-label={t("Attachments")}>
  <header class="bar">
    <h1>{t("Attachments")}</h1>
    <form class="search" role="search" onsubmit={(e) => (e.preventDefault(), (query = searchText.trim()))}>
      <Icon name="search" size={16} />
      <input
        type="search"
        spellcheck="false"
        bind:value={searchText}
        placeholder={t("Search files, senders, subjects")}
        title={t("Words, or from: and subject:")}
        aria-label={t("Search attachments")}
        onkeydown={(e) => {
          if (e.key === "Escape") searchText = "";
        }}
      />
    </form>
    {#if several}
      <select bind:value={account} aria-label={t("Account")}>
        <option value="">{t("All accounts")}</option>
        {#each mailAccounts as a (a.key)}
          <option value={a.key}>{accountLabel(a)}</option>
        {/each}
      </select>
    {/if}
  </header>
  <div class="chips" role="group" aria-label={t("File type")}>
    {#each KINDS as [k, text] (text)}
      <button class="chip" aria-pressed={kind === k} onclick={() => (kind = k)}>{t(text)}</button>
    {/each}
  </div>

  {#if !anyOnline}
    <p class="status" role="status"><Icon name="offline" size={14} /> {t("Offline: showing saved attachments.")}</p>
  {/if}
  {#if error}<p class="error pad" role="alert">{error}</p>{/if}
  {#if notice}<p class="notice pad" role="status">{notice}</p>{/if}

  <div class="scroll" bind:this={scrollEl}>
    {#if items.length === 0 && !loading}
      <div class="empty">
        <Icon name="paperclip" size={48} />
        <p>{query || kind ? t("No attachments match.") : canLoadMore ? t("Looking for attachments…") : t("No attachments yet.")}</p>
      </div>
    {:else}
      <!-- svelte-ignore a11y_interactive_supports_focus -->
      <div class="grid" role="grid" aria-label={t("Attachments")} bind:this={gridEl} onkeydown={onGridKey}>
        <div class="cards" role="row">
          {#each items as r, i (key(r))}
            {@const tab = i === focused ? 0 : -1}
            {@const thumb = thumbs[key(r)]}
            <div
              class="card"
              role="gridcell"
              tabindex={tab}
              aria-label={t("{name} from {sender}, {date}", { name: r.name ?? t("attachment"), sender: sender(r), date: longDate(r.receivedAt) })}
              onfocus={() => (focused = i)}
              ondblclick={() => onOpenConversation(r)}
            >
              <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
              <div class="thumb" class:viewable={isPdf(r) || isPicture(r)} use:lazyThumb={r} onclick={() => (isPdf(r) || isPicture(r)) && void preview(r)}>
                {#if thumb}
                  <img src={thumb} alt="" />
                {:else}
                  <Icon name="file" size={34} />
                  <span class="ext kind-{r.kind}">{label(r)}</span>
                {/if}
              </div>
              <div class="info">
                <span class="name" title={r.name ?? ""}>{r.name ?? t("attachment")}</span>
                <span class="meta">{fileSize(r.size)} · <time title={longDate(r.receivedAt)}>{shortDate(r.receivedAt)}</time></span>
                <span class="from" title={r.from?.email ?? ""}>
                  <Avatar address={r.from ?? undefined} size={18} />
                  <span class="who">{sender(r)}</span>
                </span>
                <span class="subject" title={r.subject}>{r.subject || t("(no subject)")}</span>
                {#if several && !account}
                  {@const acc = accountOf(r.account)}
                  <span class="account" style:--acc={acc?.color}><span class="dot"></span>{accountLabel(acc)}</span>
                {/if}
              </div>
              <div class="actions">
                {#if isPdf(r) || isPicture(r)}
                  <button class="ghost" tabindex={tab} title={t("View")} aria-label={t("View {name}", { name: r.name ?? t("attachment") })} onclick={() => void preview(r)}>
                    <Icon name="eye" size={16} />
                  </button>
                {/if}
                <button class="ghost" tabindex={tab} title={t("Save…")} aria-label={t("Save {name}…", { name: r.name ?? t("attachment") })} onclick={() => save(r)}>
                  <Icon name="download" size={16} />
                </button>
                {#if filesFor(r)}
                  <button class="ghost" tabindex={tab} title={t("Save to Files")} aria-label={t("Save {name} to Files", { name: r.name ?? t("attachment") })} onclick={() => (savingToFiles = r)}>
                    <Icon name="cloud" size={16} />
                  </button>
                {/if}
                <button class="ghost" tabindex={tab} title={t("Open conversation")} aria-label={t("Open conversation")} onclick={() => onOpenConversation(r)}>
                  <Icon name="mail" size={16} />
                </button>
              </div>
            </div>
          {/each}
        </div>
      </div>
    {/if}
    {#if canLoadMore}
      <div class="sentinel" use:sentinel>{#if loading}{t("Loading…")}{/if}</div>
    {/if}
  </div>
</section>

{#if savingToFiles}
  <FolderPicker
    account={savingToFiles.account}
    title={t("Save {name} to Files", { name: savingToFiles.name ?? t("attachment") })}
    action={t("Save here")}
    onPick={saveToFiles}
    onCancel={() => (savingToFiles = null)}
  />
{/if}

{#if viewing !== null && pictures[viewing]}
  <ImageViewer items={pictures} index={viewing} onClose={() => (viewing = null)} onSave={(i) => void save(i as AttachmentRow)} />
{/if}

<style>
  .thumb.viewable {
    cursor: zoom-in;
  }
  .attachments-view {
    grid-column: span 2;
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
    margin: var(--pane-gap);
    border: 1px solid var(--pane-border);
    border-radius: var(--radius);
    background-color: var(--pane-bg);
    box-shadow: var(--pane-shadow);
    overflow: hidden;
  }
  :global(:is([data-style="aurora"], [data-style="business"])) .attachments-view {
    margin: 0;
    border: 0;
    border-radius: 0;
    background-color: transparent;
    box-shadow: none;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 0.75rem;
    padding: 0.9rem 1.1rem 0.5rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.25rem);
    flex: 0 0 auto;
  }
  .search {
    flex: 1;
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0 0.6rem;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background-color: var(--surface);
    color: var(--muted);
    max-width: 32rem;
  }
  .search input {
    flex: 1;
    border: 0;
    background: transparent;
    padding: 0.45rem 0;
    outline: none;
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
    padding: 0.2rem 1.1rem 0.6rem;
  }
  .chip {
    padding: 0.25rem 0.75rem;
    border-radius: 999px;
    border: 1px solid var(--border);
    background: transparent; /* not just the colour: buttons default to a gradient image */
    color: var(--muted);
    font-weight: 500;
  }
  .chip:hover {
    background: var(--hover);
    color: var(--fg);
  }
  .chip[aria-pressed="true"] {
    background: var(--accent-soft);
    border-color: var(--accent);
    color: var(--fg);
  }
  .status,
  .pad {
    margin: 0 1.1rem 0.5rem;
  }
  .status {
    display: flex;
    gap: 0.4rem;
    align-items: center;
    color: var(--muted);
    font-size: 0.85em;
  }
  .scroll {
    flex: 1;
    overflow-y: auto;
    padding: 0.2rem 1.1rem 1rem;
  }
  .cards {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(12rem, 1fr));
    gap: 0.8rem;
  }
  .card {
    display: flex;
    flex-direction: column;
    min-width: 0;
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    background-color: var(--surface);
    overflow: hidden;
  }
  .card:hover {
    border-color: var(--accent-soft);
  }
  .card:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: 1px;
  }
  .thumb {
    position: relative;
    display: flex;
    align-items: center;
    justify-content: center;
    height: 7.5rem;
    background-color: var(--well);
    color: var(--muted);
  }
  .thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .ext {
    position: absolute;
    bottom: 0.5rem;
    right: 0.5rem;
    padding: 0.05rem 0.4rem;
    border-radius: 4px;
    font-size: 0.7em;
    font-weight: 700;
    background-color: var(--count-bg);
    color: var(--count-fg);
  }
  .info {
    display: grid;
    gap: 0.15rem;
    padding: 0.55rem 0.65rem 0.2rem;
    min-width: 0;
  }
  .name {
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta,
  .subject,
  .account {
    color: var(--muted);
    font-size: 0.8em;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .from {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    min-width: 0;
    font-size: 0.85em;
  }
  .who {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .account {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .dot {
    width: 0.5rem;
    height: 0.5rem;
    border-radius: 50%;
    background-color: var(--acc, var(--accent));
    flex: 0 0 auto;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: 0.1rem;
    padding: 0.1rem 0.35rem 0.35rem;
  }
  .actions button {
    padding: 0.3rem;
  }
  .empty {
    display: grid;
    justify-items: center;
    gap: 0.5rem;
    padding: 4rem 1rem;
    color: var(--muted);
  }
  .sentinel {
    min-height: 2rem;
    padding: 0.6rem;
    text-align: center;
    color: var(--muted);
  }
  select {
    max-width: 14rem;
  }
  /* Phone layout: the title is in the bar above (MailView). */
  :global(:root[data-compact]) h1 {
    display: none;
  }
</style>
