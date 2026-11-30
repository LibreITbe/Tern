<script lang="ts">
  // Rich-text editing shared by the composer and the signature editor.
  // contenteditable + execCommand for formatting; inserted HTML always goes
  // through Rust sanitizers and the Range API (WebKitGTK bakes computed styles into execCommand inserts).
  import { onMount } from "svelte";
  import { cleanHtml as cleanForEditor, cleanPaste, imageDataUrl, pickInlineImage, signatureImage, toCommandError } from "./api";
  import Icon from "./Icon.svelte";
  import { prefs, theme } from "./prefs.svelte";
  import { t } from "./i18n.svelte";

  let {
    initialHtml = "",
    compact = false,
    minHeight = "12rem",
    onChange,
    onFiles,
    onAttach,
    onError,
    signature = false,
    shortcuts,
  }: {
    initialHtml?: string;
    /** Fewer tools (signature editor). */
    compact?: boolean;
    /** The signature editor: images from the web (https) may be added. */
    signature?: boolean;
    minHeight?: string;
    onChange: () => void;
    /** Non-image files pasted or dropped (the composer attaches them). */
    onFiles?: (files: File[]) => void;
    /** Shows the attach button. */
    onAttach?: () => void;
    /** Text shortcuts: `;name` + space / Tab / Enter becomes this HTML (templates). */
    shortcuts?: () => Record<string, string>;
    onError?: (message: string) => void;
  } = $props();

  let editor = $state<HTMLDivElement | null>(null);
  let linkUrl = $state<string | null>(null);
  let tableSize = $state<{ rows: number; cols: number } | null>(null);
  let savedRange: Range | null = null;

  const FONTS = ["System", "Arial", "Georgia", "Times New Roman", "Courier New", "Verdana"];
  const SIZES: [string, string][] = [
    ["2", "Small"],
    ["3", "Normal"],
    ["4", "Large"],
    ["6", "Huge"],
  ];

  const cleanHtml = (html: string) => cleanForEditor(html, signature);

  // Web images (only ever the user's own signature images: the sanitizer drops
  // others) can't load in the webview. Show a copy fetched by Rust and remember
  // the real link, which is what getHtml() returns and what gets sent.
  const REMOTE = "data-tern-remote";
  async function previewImages() {
    const images = [...(editor?.querySelectorAll<HTMLImageElement>('img[src^="https://"]') ?? [])];
    await Promise.all(
      images.map(async (img) => {
        const url = img.getAttribute("src")!;
        img.setAttribute(REMOTE, url);
        const preview = await signatureImage(url).catch(() => null);
        if (preview && img.getAttribute(REMOTE) === url) img.setAttribute("src", preview);
      }),
    );
  }

  const fail = (e: unknown) => onError?.(typeof e === "string" ? e : toCommandError(e).message);

  // --- API for the parent ---------------------------------------------------------

  export function getHtml(): string {
    if (!editor) return "";
    if (!editor.querySelector(`[${REMOTE}]`)) return editor.innerHTML;
    const copy = editor.cloneNode(true) as HTMLElement;
    for (const img of copy.querySelectorAll(`img[${REMOTE}]`)) {
      img.setAttribute("src", img.getAttribute(REMOTE)!);
      img.removeAttribute(REMOTE);
    }
    return copy.innerHTML;
  }

  /** Replace the editor's content (sanitized) and put the caret at the start. */
  export async function setHtml(html: string) {
    if (!editor) return;
    editor.innerHTML = await cleanHtml(html);
    void previewImages();
    focusStart();
  }

  /** `;name` right before the caret + space / Tab / Enter: replace it with the template. */
  function expandShortcut(e: KeyboardEvent) {
    if (!shortcuts || !(e.key === " " || e.key === "Tab" || e.key === "Enter") || e.shiftKey || e.ctrlKey || e.altKey || e.metaKey) return;
    const sel = getSelection();
    if (!sel || !sel.isCollapsed || !sel.rangeCount) return;
    const node = sel.anchorNode;
    if (!node || node.nodeType !== Node.TEXT_NODE || !editor?.contains(node)) return;
    const before = (node.textContent ?? "").slice(0, sel.anchorOffset);
    const m = before.match(/(?:^|\s);([\p{L}\p{N}][\p{L}\p{N}_-]*)$/u);
    if (!m) return;
    const html = shortcuts()[m[1].toLowerCase()];
    if (!html) return;
    e.preventDefault();
    const range = document.createRange();
    range.setStart(node, sel.anchorOffset - m[1].length - 1);
    range.setEnd(node, sel.anchorOffset);
    range.deleteContents();
    sel.removeAllRanges();
    sel.addRange(range);
    rememberSelection();
    void insertHtml(html);
  }

  /** Insert HTML (e.g. a template) at the caret, sanitized on the way in. */
  export function insertAtCaret(html: string): Promise<void> {
    return insertHtml(html);
  }

  export function focusStart() {
    if (!editor) return;
    editor.focus();
    const range = document.createRange();
    range.setStart(editor, 0);
    range.collapse(true);
    getSelection()?.removeAllRanges();
    getSelection()?.addRange(range);
    rememberSelection();
  }

  /** Put the caret at the start of the paragraph after the last top-level quote
   * (replying below the quote). */
  export function focusAfterQuote() {
    const quote = editor ? [...editor.children].filter((c) => c.tagName === "BLOCKQUOTE").pop() : null;
    const target = quote?.nextElementSibling;
    if (!editor || !target) return focusStart();
    editor.focus();
    const range = document.createRange();
    range.setStart(target, 0);
    range.collapse(true);
    getSelection()?.removeAllRanges();
    getSelection()?.addRange(range);
    rememberSelection();
  }

  /** Swap the `.tern-signature` block (or remove it when `html` is empty).
   * Without one yet, it goes after the paragraph the user writes in. */
  export async function replaceSignature(html: string, below = false) {
    if (!editor) return;
    const block = editor.querySelector("div.tern-signature");
    const clean = html ? await cleanHtml(`<div class="tern-signature">${html}</div>`) : "";
    const template = document.createElement("template");
    template.innerHTML = clean;
    if (block) block.replaceWith(template.content);
    else if (clean) {
      const quote = below ? [...editor.children].filter((c) => c.tagName === "BLOCKQUOTE").pop() : null;
      const anchor = quote ? quote.nextElementSibling : editor.firstElementChild;
      if (anchor) anchor.after(template.content);
      else editor.append(template.content);
    }
    void previewImages();
    onChange();
  }

  // --- editing -------------------------------------------------------------------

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
    onChange();
  }

  /**
   * Insert sanitized HTML at the caret via the DOM. (execCommand("insertHTML")
   * copies the app's computed styles onto the content in WebKit.)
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
    void previewImages();
    rememberSelection();
    onChange();
  }

  async function chooseImage() {
    rememberSelection();
    try {
      const url = await pickInlineImage();
      if (url) exec("insertImage", url);
    } catch (e) {
      fail(e);
    }
  }

  function applyLink() {
    if (linkUrl && /^(https?:|mailto:)/i.test(linkUrl.trim())) exec("createLink", linkUrl.trim());
    else if (linkUrl) fail(t("Links must start with https://, http:// or mailto:"));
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
    try {
      exec("insertImage", await imageDataUrl(new Uint8Array(await file.arrayBuffer())));
    } catch (e) {
      fail(e);
    }
  }

  // Pasted/dropped content never goes into the editor unsanitized. Listeners
  // are attached in capture phase in onMount (Svelte's onpaste attribute didn't
  // receive WebKitGTK's paste events). A DataTransfer is only readable during
  // the event, so read it synchronously.
  function readTransfer(data: DataTransfer) {
    return {
      images: [...data.files].filter((f) => f.type.startsWith("image/")),
      others: [...data.files].filter((f) => !f.type.startsWith("image/")),
      html: data.getData("text/html"),
      text: data.getData("text/plain"),
    };
  }

  async function insertTransfer(d: ReturnType<typeof readTransfer>) {
    if (d.images.length || d.others.length) {
      for (const f of d.images) await imageFromFile(f);
      if (d.others.length) {
        if (onFiles) onFiles(d.others);
        else fail(t("Files can't be added here."));
      }
    } else if (d.html) {
      // WebKitGTK bakes computed styles into foreign HTML: keep structure only.
      await insertHtml(await cleanPaste(d.html));
    } else if (d.text) {
      exec("insertText", d.text);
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

  function onBeforeInput(e: InputEvent) {
    if (e.inputType !== "insertFromPaste" && e.inputType !== "insertFromDrop") return;
    e.preventDefault();
    rememberSelection();
    if (e.dataTransfer) void insertTransfer(readTransfer(e.dataTransfer));
  }

  onMount(async () => {
    editor?.addEventListener("paste", onPaste, { capture: true });
    editor?.addEventListener("drop", onDrop, { capture: true });
    editor?.addEventListener("beforeinput", onBeforeInput, { capture: true });
    document.execCommand("styleWithCSS", false, "false");
    if (editor && initialHtml) {
      editor.innerHTML = await cleanHtml(initialHtml);
      void previewImages();
    }
  });

  const select = (e: Event) => e.currentTarget as HTMLSelectElement;
</script>

<div class="rich">
  <div class="toolbar" role="toolbar" aria-label={t("Formatting")}>
    {#if !compact}
      <select
        aria-label={t("Paragraph style")}
        onmousedown={rememberSelection}
        onchange={(e) => {
          exec("formatBlock", select(e).value);
          select(e).value = "";
        }}
      >
        <option value="">{t("Style")}</option>
        <option value="<p>">{t("Normal")}</option>
        <option value="<h1>">{t("Heading 1")}</option>
        <option value="<h2>">{t("Heading 2")}</option>
        <option value="<h3>">{t("Heading 3")}</option>
        <option value="<blockquote>">{t("Quote")}</option>
        <option value="<pre>">{t("Code")}</option>
      </select>
      <select
        aria-label={t("Font")}
        onmousedown={rememberSelection}
        onchange={(e) => {
          exec("fontName", select(e).value === "System" ? "system-ui" : select(e).value);
          select(e).value = "";
        }}
      >
        <option value="">{t("Font")}</option>
        {#each FONTS as f (f)}<option value={f}>{f === "System" ? t("System") : f}</option>{/each}
      </select>
      <select
        aria-label={t("Size")}
        onmousedown={rememberSelection}
        onchange={(e) => {
          exec("fontSize", select(e).value);
          select(e).value = "";
        }}
      >
        <option value="">{t("Size")}</option>
        {#each SIZES as [v, label] (v)}<option value={v}>{t(label)}</option>{/each}
      </select>
      <span class="sep"></span>
    {/if}
    {#each [["bold", "B", "Bold"], ["italic", "I", "Italic"], ["underline", "U", "Underline"], ["strikeThrough", "S", "Strikethrough"]] as [cmd, label, title] (cmd)}
      <button type="button" class="ghost tool {cmd}" title={t(title)} aria-label={t(title)} onmousedown={(e) => e.preventDefault()} onclick={() => exec(cmd)}
        >{label}</button
      >
    {/each}
    <label class="tool color" title={t("Text color")}>
      <span aria-hidden="true">A</span>
      <input
        type="color"
        aria-label={t("Text color")}
        onmousedown={rememberSelection}
        onchange={(e) => exec("foreColor", (e.currentTarget as HTMLInputElement).value)}
      />
    </label>
    <span class="sep"></span>
    <button type="button" class="ghost tool" title={t("Bulleted list")} aria-label={t("Bulleted list")} onmousedown={(e) => e.preventDefault()} onclick={() => exec("insertUnorderedList")}>•≡</button>
    <button type="button" class="ghost tool" title={t("Numbered list")} aria-label={t("Numbered list")} onmousedown={(e) => e.preventDefault()} onclick={() => exec("insertOrderedList")}>1≡</button>
    <button
      type="button"
      class="ghost tool"
      title={t("Link")}
      aria-label={t("Link")}
      onmousedown={(e) => {
        e.preventDefault();
        rememberSelection();
      }}
      onclick={() => (linkUrl = "https://")}>🔗</button
    >
    {#if !compact}
      <button
        type="button"
        class="ghost tool"
        title={t("Table")}
        aria-label={t("Table")}
        onmousedown={(e) => {
          e.preventDefault();
          rememberSelection();
        }}
        onclick={() => (tableSize = { rows: 2, cols: 2 })}>▦</button
      >
    {/if}
    <button type="button" class="ghost tool" title={t("Insert image")} aria-label={t("Insert image")} onmousedown={(e) => e.preventDefault()} onclick={chooseImage}>🖼</button>
    <button type="button" class="ghost tool" title={t("Clear formatting")} aria-label={t("Clear formatting")} onmousedown={(e) => e.preventDefault()} onclick={() => exec("removeFormat")}>Tx</button>
    {#if onAttach}
      <span class="sep"></span>
      <button type="button" class="ghost tool" title={t("Attach files")} aria-label={t("Attach files")} onclick={onAttach}>
        <Icon name="paperclip" size={16} />
      </button>
    {/if}
  </div>

  {#if linkUrl !== null}
    <div class="inline-form">
      <!-- svelte-ignore a11y_autofocus -->
      <input bind:value={linkUrl} aria-label={t("Link address")} autofocus onkeydown={(e) => e.key === "Enter" && (e.preventDefault(), applyLink())} />
      <button type="button" class="secondary small" onclick={applyLink}>{t("Add link")}</button>
      <button type="button" class="ghost small" onclick={() => (linkUrl = null)}>{t("Cancel")}</button>
    </div>
  {/if}
  {#if tableSize}
    <div class="inline-form">
      <label>{t("Rows")} <input type="number" min="1" max="20" bind:value={tableSize.rows} /></label>
      <label>{t("Columns")} <input type="number" min="1" max="10" bind:value={tableSize.cols} /></label>
      <button type="button" class="secondary small" onclick={applyTable}>{t("Insert table")}</button>
      <button type="button" class="ghost small" onclick={() => (tableSize = null)}>{t("Cancel")}</button>
    </div>
  {/if}

  <!-- Dark theme: the text is written dark-on-light-agnostic (no colours are
       stored), so the editor can follow the theme; quoted designed mail stays on paper. -->
  <div
    class="editor"
    class:dark={theme.dark && prefs.value.darkMessages}
    style:min-height={minHeight}
    bind:this={editor}
    contenteditable="true"
    spellcheck={prefs.value.spellCheck}
    role="textbox"
    aria-multiline="true"
    aria-label={t("Message")}
    tabindex="0"
    oninput={onChange}
    onkeydown={expandShortcut}
    onkeyup={rememberSelection}
    onmouseup={rememberSelection}
    onblur={rememberSelection}
    ondragover={(e) => e.preventDefault()}
  ></div>
</div>

<style>
  .rich {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-height: 0;
  }
  .toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.15rem;
    padding: 0.35rem 0.6rem;
    border-bottom: 1px solid var(--border);
  }
  .toolbar select {
    font-size: 0.85em;
    padding: 0.25rem 1.6rem 0.25rem 0.5rem;
    background-color: transparent;
    background-position: right 0.4rem center;
    border-color: transparent;
  }
  .toolbar select:hover {
    background-color: var(--hover);
  }
  .tool {
    min-width: 2rem;
    padding: 0.3rem 0.45rem;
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
    min-width: 2rem;
    height: 1.9rem;
    border-radius: var(--radius-sm);
    color: var(--muted);
    font-weight: 600;
    cursor: pointer;
  }
  .color:hover {
    background: var(--hover);
    color: var(--fg);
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
    margin: 0 0.3rem;
  }
  .inline-form {
    display: flex;
    gap: 0.5rem;
    align-items: center;
    padding: 0.45rem 0.8rem;
    border-bottom: 1px solid var(--border);
    background: var(--surface-2);
  }
  .inline-form input {
    padding: 0.3rem 0.5rem;
  }
  .inline-form input[type="number"] {
    width: 4rem;
  }
  button.small {
    padding: 0.25rem 0.6rem;
    font-size: 0.85em;
  }
  .editor {
    flex: 1;
    overflow-y: auto;
    padding: 1.1rem 1.25rem;
    background: #fff;
    color: #1b1f23;
    font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    line-height: 1.5;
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
  .editor :global(.tern-signature) {
    color: #555;
  }
  .editor.dark {
    color-scheme: dark;
    background: var(--surface);
    color: var(--fg);
  }
  .editor.dark :global(a) {
    color: #a5b4fc;
  }
  .editor.dark :global(blockquote) {
    border-left-color: #3a404c;
    color: #b4bac5;
  }
  .editor.dark :global(.tern-signature) {
    color: var(--muted);
  }
  /* Quoted or pasted parts that bring their own colours keep them, on paper. */
  .editor.dark :global(blockquote:has([style*="color"], [bgcolor], font[color])) {
    padding: 0.6rem 0.8rem;
    border-radius: 6px;
    background: #fff;
    color: #1b1f23;
  }
  /* Phone layout: one row that scrolls sideways instead of several lines. */
  :global(:root[data-compact]) .toolbar {
    flex-wrap: nowrap;
    overflow-x: auto;
    scrollbar-width: none;
  }
  :global(:root[data-compact]) .toolbar > :global(*) {
    flex: none;
  }
</style>
