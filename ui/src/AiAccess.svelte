<script lang="ts">
  // Settings › System: AI assistants on this computer (Claude Desktop, Copilot in
  // VS Code, …) may use Tern through MCP (src-tauri/src/mcp). Per device, off by
  // default; read-only unless drafts are allowed; nothing is ever sent.
  import { listen } from "@tauri-apps/api/event";
  import { onDestroy } from "svelte";
  import { aiForget, aiStatus, type AiEvent, type AiStatus } from "./api";
  import { accountLabel, accounts } from "./accounts.svelte";
  import { dateFormat, t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";

  let status = $state<AiStatus | null>(null);
  let copied = $state<string | null>(null);
  const on = $derived(prefs.value.aiAccess);

  async function refresh() {
    status = await aiStatus().catch(() => null);
  }
  void refresh();
  const unlisten = listen<AiEvent>("tern-ai", () => void refresh());
  onDestroy(() => void unlisten.then((f) => f()));

  async function setOn(aiAccess: boolean) {
    await updatePrefs({ aiAccess });
    await refresh();
  }

  /** Empty list = every account; unticking one keeps the others. */
  const shown = (key: string) => prefs.value.aiAccounts.length === 0 || prefs.value.aiAccounts.includes(key);
  function toggleAccount(key: string, show: boolean) {
    const all = accounts.list.map((a) => a.key);
    const now = new Set(prefs.value.aiAccounts.length ? prefs.value.aiAccounts : all);
    if (show) now.add(key);
    else now.delete(key);
    const list = all.filter((k) => now.has(k));
    void updatePrefs({ aiAccounts: list.length === all.length ? [] : list });
  }

  const command = $derived(status?.launch.command ?? "tern");
  const args = $derived(status?.launch.args ?? ["--mcp"]);
  // Compact but valid JSON: the server on one line, easy to paste into an existing file.
  const server = $derived(`"tern": { "command": ${JSON.stringify(command)}, "args": ${JSON.stringify(args)} }`);
  const claude = $derived(`{\n  "mcpServers": {\n    ${server}\n  }\n}`);
  const vscode = $derived(`{\n  "servers": {\n    ${server.replace("{ ", '{ "type": "stdio", ')}\n  }\n}`);

  async function copy(which: string, text: string) {
    await navigator.clipboard.writeText(text).catch(() => {});
    copied = which;
    setTimeout(() => (copied = copied === which ? null : copied), 2500);
  }

  const time = dateFormat({ day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
  const TOOLS: Record<string, string> = {
    search_mail: "Searched mail",
    list_inbox: "Looked at the inbox",
    read_conversation: "Read a conversation",
    agenda: "Looked at the agenda",
    find_contacts: "Looked up contacts",
    save_draft: "Saved a draft",
  };
</script>

<div class="row">
  <span class="label">{t("AI assistants")}</span>
  <div class="stack">
    <label class="check">
      <input type="checkbox" checked={on} onchange={(e) => void setOn(e.currentTarget.checked)} />
      {t("Let AI assistants on this computer use Tern")}
    </label>
    <span class="muted">
      {t("Apps such as Claude Desktop or Copilot in VS Code can then search and read your mail, agenda and contacts through MCP. Tern never sends, moves or deletes anything for them, and asks you the first time an app connects. What they read goes to the AI they use: a cloud AI's company sees it, a local model keeps it on this computer.")}
    </span>
    {#if on}
      <label class="check">
        <input type="checkbox" checked={prefs.value.aiDrafts} onchange={(e) => void updatePrefs({ aiDrafts: e.currentTarget.checked })} />
        {t("They may also save drafts (you check and send them yourself)")}
      </label>

      {#if accounts.list.length > 1}
        <div class="group">
          <span class="sub">{t("Accounts they may see")}</span>
          {#each accounts.list as a (a.key)}
            <label class="check">
              <input type="checkbox" checked={shown(a.key)} onchange={(e) => toggleAccount(a.key, e.currentTarget.checked)} />
              {accountLabel(a)}
            </label>
          {/each}
        </div>
      {/if}

      <div class="group">
        <span class="sub">{t("Connect an app")}</span>
        <span class="muted">{t("Add Tern to the app's MCP settings, then restart the app. Tern must be running.")}</span>
        <div class="setup">
          <div>
            <strong>Claude Desktop</strong>
            <span class="muted">{t("Settings › Developer › Edit Config, in claude_desktop_config.json:")}</span>
            <pre>{claude}</pre>
            <button class="secondary small" onclick={() => void copy("claude", claude)}>{copied === "claude" ? t("Copied") : t("Copy")}</button>
          </div>
          <div>
            <strong>{t("VS Code (GitHub Copilot)")}</strong>
            <span class="muted">{t("Command “MCP: Open User Configuration”, in mcp.json:")}</span>
            <pre>{vscode}</pre>
            <button class="secondary small" onclick={() => void copy("vscode", vscode)}>{copied === "vscode" ? t("Copied") : t("Copy")}</button>
          </div>
          <div>
            <strong>{t("Other apps")}</strong>
            <span class="muted">{t("A local (stdio) MCP server with this command:")}</span>
            <pre>{[command, ...args].join(" ")}</pre>
          </div>
        </div>
      </div>

      {#if status?.clients.length}
        <div class="group">
          <span class="sub">{t("Allowed apps")}</span>
          {#each status.clients as c (c)}
            <div class="client">
              <span>{c}</span>
              {#if status.connected.includes(c)}<span class="live">{t("connected")}</span>{/if}
              <button class="link" onclick={() => void aiForget(c).then(refresh)}>{t("Remove")}</button>
            </div>
          {/each}
        </div>
      {/if}

      {#if status?.log.length}
        <div class="group">
          <span class="sub">{t("Recent activity")}</span>
          <ul class="log">
            {#each status.log.slice(0, 25) as l, i (i)}
              <li class:failed={!l.ok}>
                <span class="when">{time.format(new Date(l.at * 1000))}</span>
                <span>{l.client}: {t(TOOLS[l.tool] ?? l.tool)} {l.detail}</span>
              </li>
            {/each}
          </ul>
        </div>
      {/if}
    {/if}
  </div>
</div>

<style>
  /* Same layout as the other Settings rows (Settings.svelte). */
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: start;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .label {
    color: var(--fg);
    padding-top: 0.15rem;
  }
  .stack,
  .group {
    display: grid;
    gap: 0.45rem;
    min-width: 0;
  }
  .group {
    margin-top: 0.5rem;
  }
  .sub {
    font-weight: 600;
  }
  .muted {
    color: var(--muted);
    font-size: 0.88em;
  }
  .setup {
    display: grid;
    gap: 0.9rem;
  }
  .setup > div {
    display: grid;
    gap: 0.3rem;
    justify-items: start;
    min-width: 0;
  }
  pre {
    margin: 0;
    padding: 0.5rem 0.7rem;
    max-width: 100%;
    overflow-x: auto;
    border-radius: 8px;
    background-color: var(--well, color-mix(in srgb, var(--fg) 6%, transparent));
    font-size: 0.85em;
    user-select: text;
  }
  .client {
    display: flex;
    align-items: center;
    gap: 0.6rem;
  }
  .live {
    color: var(--accent);
    font-size: 0.85em;
  }
  .link {
    background: none;
    border: none;
    padding: 0;
    color: var(--accent);
    cursor: pointer;
  }
  .log {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.2rem;
    font-size: 0.88em;
  }
  .log li {
    display: flex;
    gap: 0.6rem;
  }
  .when {
    color: var(--muted);
    font-variant-numeric: tabular-nums;
    min-width: 7.5rem;
  }
  .failed {
    color: var(--danger, #dc2626);
  }
</style>
