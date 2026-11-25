<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import {
    addAttachmentBytes,
    addAttachments,
    cleanHtml,
    cleanPaste,
    discardDraft,
    imageDataUrl,
    listIdentities,
    parseAddresses,
    pickInlineImage,
    removeAttachment,
    saveDraft,
    sendDraft,
    toCommandError,
    type Address,
    type ComposeContext,
    type ComposeKind,
    type Draft,
    type Identity,
  } from "./api";
  import { addressList, escapeHtml, fileSize, longDate } from "./format";

  let {
    initial,
    context = null,
    kind = null,
    online = true,
    onClose,
  }: {
    initial: Draft;
    context?: ComposeContext | null;
    kind?: ComposeKind | null;
    online?: boolean;
    onClose: (sent: boolean) => void;
  } = $props();

  // svelte-ignore state_referenced_locally
  let draft = $state<Draft>(structuredClone($state.snapshot(initial)) as Draft);
  // svelte-ignore state_referenced_locally
  let toText = $state(addressList(initial.to));
  // svelte-ignore state_referenced_locally
  let ccText = $state(addressList(initial.cc));
  // svelte-ignore state_referenced_locally
  let bccText = $state(addressList(initial.bcc));
  // svelte-ignore state_referenced_locally
  let showCcBcc = $state(initial.cc.length > 0 || initial.bcc.length > 0);
  let identities = $state<Identity[]>([]);
  let editor = $state<HTMLDivElement | null>(null);
  let status = $state<"idle" | "dirty" | "saving" | "saved" | "error">("idle");
  let message = $state<string | null>(null);
  let sending = $state(false);
  let confirmDiscard = $state(false);
  let linkUrl = $state<string | null>(null);
  let tableSize = $state<{ rows: number; cols: number } | null>(null);
  let savedRange: Range | null = null;
  let saveTimer: ReturnType<typeof setTimeout> | undefined;
  let saving: Promise<void> = Promise.resolve();

  const FONTS = ["System", "Arial", "Georgia", "Times New Roman", "Courier New", "Verdana"];
  const SIZES: [string, string][] = [
    ["2", "Small"],
    ["3", "Normal"],
    ["4", "Large"],
    ["6", "Huge"],
  ];

  function attribution(ctx: ComposeContext): string {
    const who = ctx.originalFrom.map((a) => a.name ?? a.email).join(", ") || "someone";
    return `On ${escapeHtml(longDate(ctx.originalDate))}, ${escapeHtml(who)} wrote:`;
  }

  function forwardHeader(ctx: ComposeContext): string {
    const row = (k: string, v: string) => `${k}: ${escapeHtml(v)}<br>`;
    return (
      "<p>---------- Forwarded message ----------<br>" +
      row("From", addressList(ctx.originalFrom)) +
      row("Date", longDate(ctx.originalDate)) +
      row("Subject", ctx.originalSubject) +
      row("To", addressList(ctx.originalTo)) +
      "</p>"
    );
  }

  function signatureHtml(id: Identity | undefined): string {
    if (!id) return "";
    if (id.htmlSignature.trim()) return `<p>-- </p>${id.htmlSignature}`;
    if (id.textSignature.trim()) return `<p>-- <br>${escapeHtml(id.textSignature).replaceAll("\n", "<br>")}</p>`;
    return "";
  }

  async function initialBody(): Promise<string> {
    if (draft.html.trim()) return draft.html;
    const sig = signatureHtml(identities.find((i) => i.id === draft.identityId));
    let html = `<p><br></p>${sig}`;
    if (context) {
      html += kind === "forward"
        ? `<p><br></p>${forwardHeader(context)}${context.quotedHtml}`
        : `<p>${attribution(context)}</p><blockquote>${context.quotedHtml}</blockquote>`;
    }
    return cleanHtml(html);
  }

  onMount(async () => {
    editor?.addEventListener("paste", onPaste, { capture: true });
    editor?.addEventListener("drop", onDrop, { capture: true });
    editor?.addEventListener("beforeinput", onBeforeInput, { capture: true });
    identities = await listIdentities().catch(() => []);
    if (!draft.identityId && identities[0]) draft.identityId = identities[0].id;
    if (editor) {
      editor.innerHTML = await initialBody();
      document.execCommand("styleWithCSS", false, "false");
      editor.focus();
      const range = document.createRange();
      range.setStart(editor, 0);
      range.collapse(true);
      getSelection()?.removeAllRanges();
      getSelection()?.addRange(range);
    }
    // Reply/forward drafts are worth keeping right away; blank ones only once edited.
    if (context) changed();
  });

  onDestroy(() => {
    clearTimeout(saveTimer);
    // Don't lose the last keystrokes when the composer closes.
    if (status === "dirty") void save();
  });

  function changed() {
    status = "dirty";
    clearTimeout(saveTimer);
    saveTimer = setTimeout(() => void save(), 1200);
  }

  async function parseField(text: string, label: string): Promise<Address[]> {
    try {
      return await parseAddresses(text);
    } catch (e) {
      throw new Error(`${label}: ${toCommandError(e).message}`);
    }
  }

  /** Save the current state (serialized: one save at a time). */
  function save(): Promise<void> {
    saving = saving.then(async () => {
      clearTimeout(saveTimer);
      status = "saving";
      try {
        draft.to = await parseField(toText, "To");
        draft.cc = await parseField(ccText, "Cc");
        draft.bcc = await parseField(bccText, "Bcc");
        draft.html = editor?.innerHTML ?? draft.html;
        const stored = await saveDraft($state.snapshot(draft) as Draft);
        draft.updatedAt = stored.updatedAt;
        draft.serverEmailId = stored.serverEmailId;
        status = "saved";
        message = null;
      } catch (e) {
        status = "error";
        message = e instanceof Error ? e.message : toCommandError(e).message;
      }
    });
    return saving;
  }

  async function send() {
    sending = true;
    message = null;
    await save();
    if (status === "error") {
      sending = false;
      return;
    }
    try {
      await sendDraft(draft.id);
      onClose(true);
    } catch (e) {
      message = toCommandError(e).message;
      sending = false;
    }
  }

  async function discard() {
    clearTimeout(saveTimer);
    await saving;
    status = "idle";
    await discardDraft(draft.id).catch(() => {});
    onClose(false);
  }

  // --- editor commands ------------------------------------------------------------

  function rememberSelection() {
    const sel = getSelection();
    if (sel && sel.rangeCount > 0 && editor?.contains(sel.anchorNode)) {
      savedRange = sel.getRangeAt(0).cloneRange();
    }
  }

  function restoreSelection() {
    editor?.focus();
    if (savedRange) {
      const sel = getSelection();
      sel?.removeAllRanges();
      sel?.addRange(savedRange);
    }
  }

  function exec(command: string, value?: string) {
    restoreSelection();
    document.execCommand(command, false, value);
    rememberSelection();
    changed();
  }

  /**
   * Insert sanitized HTML at the caret via the DOM. (execCommand("insertHTML")
   * copies the app's computed styles onto the content in WebKit, e.g. the dark
   * theme's white text colour, which would also end up in the sent mail.)
   */
  async function insertHtml(html: string) {
    const clean = await cleanHtml(html);
    restoreSelection();
    const sel = getSelection();
    if (!editor || !sel) return;
    let range = sel.rangeCount ? sel.getRangeAt(0) : null;
    if (!range || !editor.contains(range.commonAncestorContainer)) {
      range = document.createRange();
      range.selectNodeContents(editor);
      range.collapse(false);
    }
    range.deleteContents();
    const template = document.createElement("template");
    template.innerHTML = clean;
    const last = template.content.lastChild;
    range.insertNode(template.content);
    if (last) {
      range.setStartAfter(last);
      range.collapse(true);
      sel.removeAllRanges();
      sel.addRange(range);
    }
    rememberSelection();
    changed();
  }

  async function insertImage(dataUrl: string) {
    exec("insertImage", dataUrl);
  }

  async function chooseImage() {
    rememberSelection();
    try {
      const url = await pickInlineImage();
      if (url) await insertImage(url);
    } catch (e) {
      message = toCommandError(e).message;
    }
  }

  function applyLink() {
    if (linkUrl && /^(https?:|mailto:)/i.test(linkUrl.trim())) exec("createLink", linkUrl.trim());
    else if (linkUrl) message = "Links must start with https://, http:// or mailto:";
    linkUrl = null;
  }

  function applyTable() {
    if (!tableSize) return;
    const rows = Math.min(Math.max(tableSize.rows, 1), 20);
    const cols = Math.min(Math.max(tableSize.cols, 1), 10);
    const cell = '<td style="border: 1px solid #999; padding: 4px">&nbsp;</td>';
    const row = `<tr>${cell.repeat(cols)}</tr>`;
    void insertHtml(
      `<table style="border-collapse: collapse; width: 100%"><tbody>${row.repeat(rows)}</tbody></table><p><br></p>`,
    );
    tableSize = null;
  }

  async function imageFromFile(file: File) {
    const data = new Uint8Array(await file.arrayBuffer());
    try {
      await insertImage(await imageDataUrl(data));
    } catch (e) {
      message = toCommandError(e).message;
    }
  }

  async function attachFile(file: File) {
    try {
      const data = new Uint8Array(await file.arrayBuffer());
      draft.attachments.push(await addAttachmentBytes(draft.id, file.name, data));
      changed();
    } catch (e) {
      message = toCommandError(e).message;
    }
  }

  // Pasted/dropped content never goes into the editor unsanitized. The
  // listeners are attached in capture phase in onMount (Svelte's onpaste
  // attribute didn't receive WebKitGTK's paste events). Read everything
  // synchronously: a DataTransfer is only readable during the event.
  function readTransfer(data: DataTransfer) {
    return {
      images: [...data.files].filter((f) => f.type.startsWith("image/")),
      others: [...data.files].filter((f) => !f.type.startsWith("image/")),
      html: data.getData("text/html"),
      text: data.getData("text/plain"),
    };
  }

  async function insertTransfer(t: ReturnType<typeof readTransfer>) {
    if (t.images.length || t.others.length) {
      for (const f of t.images) await imageFromFile(f);
      for (const f of t.others) await attachFile(f);
    } else if (t.html) {
      // WebKitGTK bakes computed styles into foreign HTML: keep structure only.
      await insertHtml(await cleanPaste(t.html));
    } else if (t.text) {
      exec("insertText", t.text);
    }
  }

  function onPaste(e: ClipboardEvent) {
    e.preventDefault();
    rememberSelection();
    if (e.clipboardData) void insertTransfer(readTransfer(e.clipboardData));
  }

  function onDrop(e: DragEvent) {
    e.preventDefault();
    rememberSelection();
    if (e.dataTransfer) void insertTransfer(readTransfer(e.dataTransfer));
  }

  // Fallback for engines that skip `paste`/`drop` but fire `beforeinput`.
  function onBeforeInput(e: InputEvent) {
    if (e.inputType !== "insertFromPaste" && e.inputType !== "insertFromDrop") return;
    e.preventDefault();
    rememberSelection();
    if (e.dataTransfer) void insertTransfer(readTransfer(e.dataTransfer));
  }

  async function attach() {
    try {
      const added = await addAttachments(draft.id);
      if (added.length) {
        draft.attachments.push(...added);
        changed();
      }
    } catch (e) {
      message = toCommandError(e).message;
    }
  }

  async function detach(id: string) {
    await removeAttachment(draft.id, id).catch(() => {});
    draft.attachments = draft.attachments.filter((a) => a.id !== id);
    changed();
  }

  const statusText = $derived(
    {
      idle: "",
      dirty: "Editing…",
      saving: "Saving…",
      saved: online ? "Saved" : "Saved on this device (you're offline)",
      error: "Not saved",
    }[status],
  );
</script>

<section class="composer" aria-label="New message">
  <div class="fields">
    <label>
      <span>From</span>
      <select bind:value={draft.identityId} onchange={changed}>
        {#each identities as i (i.id)}
          <option value={i.id}>{i.name && i.name !== i.email ? `${i.name} <${i.email}>` : i.email}</option>
        {/each}
      </select>
    </label>
    <label>
      <span>To</span>
      <input bind:value={toText} oninput={changed} autocomplete="off" spellcheck="false" />
      {#if !showCcBcc}
        <button class="link" onclick={() => (showCcBcc = true)}>Cc/Bcc</button>
      {/if}
    </label>
    {#if showCcBcc}
      <label><span>Cc</span><input bind:value={ccText} oninput={changed} autocomplete="off" spellcheck="false" /></label>
      <label><span>Bcc</span><input bind:value={bccText} oninput={changed} autocomplete="off" spellcheck="false" /></label>
    {/if}
    <label>
      <span>Subject</span>
      <input bind:value={draft.subject} oninput={changed} />
    </label>
  </div>

  <div class="toolbar" role="toolbar" aria-label="Formatting">
    <select
      aria-label="Paragraph style"
      onmousedown={rememberSelection}
      onchange={(e) => {
        exec("formatBlock", (e.currentTarget as HTMLSelectElement).value);
        (e.currentTarget as HTMLSelectElement).value = "";
      }}
    >
      <option value="">Style</option>
      <option value="<p>">Normal</option>
      <option value="<h1>">Heading 1</option>
      <option value="<h2>">Heading 2</option>
      <option value="<h3>">Heading 3</option>
      <option value="<blockquote>">Quote</option>
      <option value="<pre>">Code</option>
    </select>
    <select
      aria-label="Font"
      onmousedown={rememberSelection}
      onchange={(e) => {
        const v = (e.currentTarget as HTMLSelectElement).value;
        exec("fontName", v === "System" ? "system-ui" : v);
        (e.currentTarget as HTMLSelectElement).value = "";
      }}
    >
      <option value="">Font</option>
      {#each FONTS as f (f)}<option value={f}>{f}</option>{/each}
    </select>
    <select
      aria-label="Size"
      onmousedown={rememberSelection}
      onchange={(e) => {
        exec("fontSize", (e.currentTarget as HTMLSelectElement).value);
        (e.currentTarget as HTMLSelectElement).value = "";
      }}
    >
      <option value="">Size</option>
      {#each SIZES as [v, label] (v)}<option value={v}>{label}</option>{/each}
    </select>
    <span class="sep"></span>
    {#each [["bold", "B", "Bold"], ["italic", "I", "Italic"], ["underline", "U", "Underline"], ["strikeThrough", "S", "Strikethrough"]] as [cmd, label, title] (cmd)}
      <button class="tool {cmd}" {title} aria-label={title} onmousedown={(e) => e.preventDefault()} onclick={() => exec(cmd)}>{label}</button>
    {/each}
    <label class="tool color" title="Text color">
      <span aria-hidden="true">A</span>
      <input
        type="color"
        aria-label="Text color"
        onmousedown={rememberSelection}
        onchange={(e) => exec("foreColor", (e.currentTarget as HTMLInputElement).value)}
      />
    </label>
    <span class="sep"></span>
    <button class="tool" title="Bulleted list" aria-label="Bulleted list" onmousedown={(e) => e.preventDefault()} onclick={() => exec("insertUnorderedList")}>•≡</button>
    <button class="tool" title="Numbered list" aria-label="Numbered list" onmousedown={(e) => e.preventDefault()} onclick={() => exec("insertOrderedList")}>1≡</button>
    <button class="tool" title="Link" aria-label="Link" onmousedown={(e) => { e.preventDefault(); rememberSelection(); }} onclick={() => (linkUrl = "https://")}>🔗</button>
    <button class="tool" title="Table" aria-label="Table" onmousedown={(e) => { e.preventDefault(); rememberSelection(); }} onclick={() => (tableSize = { rows: 2, cols: 2 })}>▦</button>
    <button class="tool" title="Insert image" aria-label="Insert image" onmousedown={(e) => e.preventDefault()} onclick={chooseImage}>🖼</button>
    <button class="tool" title="Clear formatting" aria-label="Clear formatting" onmousedown={(e) => e.preventDefault()} onclick={() => exec("removeFormat")}>Tx</button>
    <span class="sep"></span>
    <button class="tool" title="Attach files" aria-label="Attach files" onclick={attach}>📎</button>
  </div>

  {#if linkUrl !== null}
    <div class="inline-form">
      <!-- svelte-ignore a11y_autofocus -->
      <input bind:value={linkUrl} aria-label="Link address" autofocus onkeydown={(e) => e.key === "Enter" && applyLink()} />
      <button class="secondary small" onclick={applyLink}>Add link</button>
      <button class="secondary small" onclick={() => (linkUrl = null)}>Cancel</button>
    </div>
  {/if}
  {#if tableSize}
    <div class="inline-form">
      <label>Rows <input type="number" min="1" max="20" bind:value={tableSize.rows} /></label>
      <label>Columns <input type="number" min="1" max="10" bind:value={tableSize.cols} /></label>
      <button class="secondary small" onclick={applyTable}>Insert table</button>
      <button class="secondary small" onclick={() => (tableSize = null)}>Cancel</button>
    </div>
  {/if}

  <div
    class="editor"
    bind:this={editor}
    contenteditable="true"
    role="textbox"
    aria-multiline="true"
    aria-label="Message"
    tabindex="0"
    oninput={changed}
    onkeyup={rememberSelection}
    onmouseup={rememberSelection}
    onblur={rememberSelection}
    ondragover={(e) => e.preventDefault()}
  ></div>

  {#if draft.attachments.length}
    <ul class="attachments" aria-label="Attachments">
      {#each draft.attachments as a (a.id)}
        <li>
          📎 {a.name} <span class="size">{fileSize(a.size)}</span>
          <button class="link" aria-label="Remove {a.name}" onclick={() => detach(a.id)}>✕</button>
        </li>
      {/each}
    </ul>
  {/if}

  <footer>
    <button onclick={send} disabled={sending}>{sending ? "Sending…" : "Send"}</button>
    {#if confirmDiscard}
      <button class="danger" onclick={discard}>Discard draft?</button>
      <button class="secondary" onclick={() => (confirmDiscard = false)}>Keep</button>
    {:else}
      <button class="secondary" onclick={() => (confirmDiscard = true)}>Discard</button>
    {/if}
    <button class="secondary" onclick={async () => { await save(); onClose(false); }}>Close</button>
    <span class="status" role="status">{statusText}</span>
    {#if message}<span class="error" role="alert">{message}</span>{/if}
  </footer>
</section>

<style>
  .composer {
    display: flex;
    flex-direction: column;
    height: 100%;
    min-height: 0;
  }
  .fields {
    padding: 0.6rem 1.1rem 0.2rem;
    border-bottom: 1px solid var(--border);
  }
  .fields label {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    padding: 0.25rem 0;
  }
  .fields label > span {
    width: 4.5rem;
    color: var(--muted);
    font-size: 0.9em;
  }
  .fields input,
  .fields select {
    flex: 1;
    font: inherit;
    padding: 0.35rem 0.5rem;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--fg);
  }
  .toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.25rem;
    padding: 0.4rem 1.1rem;
    border-bottom: 1px solid var(--border);
  }
  .toolbar select {
    font: inherit;
    font-size: 0.85em;
    padding: 0.2rem 0.3rem;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: transparent;
    color: var(--fg);
  }
  .tool {
    min-width: 2rem;
    padding: 0.2rem 0.45rem;
    border: 1px solid transparent;
    background: transparent;
    color: var(--fg);
    font-weight: normal;
  }
  .tool:hover {
    border-color: var(--border);
  }
  .bold {
    font-weight: 700;
  }
  .italic {
    font-style: italic;
  }
  .underline {
    text-decoration: underline;
  }
  .strikeThrough {
    text-decoration: line-through;
  }
  .color {
    position: relative;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    cursor: pointer;
    border-radius: 6px;
  }
  .color input {
    position: absolute;
    inset: 0;
    opacity: 0;
    cursor: pointer;
  }
  .sep {
    width: 1px;
    height: 1.3rem;
    background: var(--border);
    margin: 0 0.25rem;
  }
  .inline-form {
    display: flex;
    gap: 0.5rem;
    align-items: center;
    padding: 0.4rem 1.1rem;
    border-bottom: 1px solid var(--border);
  }
  .inline-form input {
    font: inherit;
    padding: 0.25rem 0.4rem;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--fg);
  }
  .inline-form input[type="number"] {
    width: 4rem;
  }
  .editor {
    flex: 1;
    overflow-y: auto;
    padding: 1rem 1.1rem;
    background: #fff;
    color: #1b1f23;
    font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    line-height: 1.45;
    outline: none;
    overflow-wrap: anywhere;
  }
  .editor :global(blockquote) {
    margin: 0.5rem 0 0.5rem 0.2rem;
    padding-left: 0.8rem;
    border-left: 3px solid #c8d1dc;
    color: #444;
  }
  .editor :global(img) {
    max-width: 100%;
    height: auto;
  }
  .editor :global(table) {
    border-collapse: collapse;
  }
  .attachments {
    display: flex;
    flex-wrap: wrap;
    gap: 0.6rem;
    margin: 0;
    padding: 0.5rem 1.1rem;
    list-style: none;
    border-top: 1px solid var(--border);
    font-size: 0.9em;
  }
  .size,
  .status {
    color: var(--muted);
    font-size: 0.85em;
  }
  footer {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
    padding: 0.6rem 1.1rem;
    border-top: 1px solid var(--border);
  }
  button.link {
    border: 0;
    background: none;
    color: var(--accent);
    padding: 0 0.3rem;
    font-weight: normal;
  }
  .danger {
    background: var(--danger);
    border-color: var(--danger);
    color: var(--surface);
  }
  button.small {
    padding: 0.2rem 0.55rem;
    font-size: 0.85em;
  }
</style>
