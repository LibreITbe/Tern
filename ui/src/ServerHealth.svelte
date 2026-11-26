<script lang="ts">
  // Settings › Server: how the account's mail server is doing, for people
  // who run their own. Read-only; DNS is only looked up when asked.
  import { accountLabel, accounts } from "./accounts.svelte";
  import { checkServerDns, translateMessage, toCommandError, type DnsReport, type DnsResolver, type Finding, type HealthLevel, type RecordCheck } from "./api";
  import { findingText, health, refreshHealth } from "./health.svelte";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import { fileSize, usage } from "./format";
  import Icon from "./Icon.svelte";

  let { account = $bindable(accounts.list.find((a) => !a.sharedFrom)?.key ?? "") }: { account?: string } = $props();

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom));
  const report = $derived(health.reports[account]);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let resolver = $state<DnsResolver>((localStorage.getItem("tern.dohResolver") as DnsResolver) ?? "cloudflare");
  let selector = $state("");
  let dns = $state<Record<string, DnsReport>>({});
  let dnsBusy = $state(false);
  let dnsError = $state<string | null>(null);
  let copied = $state<string | null>(null);

  $effect(() => {
    if (account) void load(account, false);
  });

  async function load(key: string, refresh: boolean) {
    busy = true;
    error = null;
    const r = await refreshHealth(key, refresh);
    if (!r) error = t("Couldn't check the server.");
    busy = false;
  }

  async function lookUp() {
    dnsBusy = true;
    dnsError = null;
    localStorage.setItem("tern.dohResolver", resolver);
    try {
      dns[account] = await checkServerDns(account, resolver, selector.trim() || null);
    } catch (e) {
      dnsError = translateMessage(toCommandError(e).message);
    }
    dnsBusy = false;
  }

  async function copy(text: string) {
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      const area = document.createElement("textarea");
      area.value = text;
      document.body.append(area);
      area.select();
      document.execCommand("copy");
      area.remove();
    }
    copied = text;
    setTimeout(() => copied === text && (copied = null), 1500);
  }

  const RESOLVERS: [DnsResolver, string][] = [
    ["cloudflare", "Cloudflare"],
    ["quad9", "Quad9"],
    ["google", "Google"],
  ];

  function featureName(id: string): string {
    switch (id) {
      case "mail": return t("Mail");
      case "submission": return t("Sending");
      case "calendars": return t("Calendars");
      case "contacts": return t("Contacts");
      case "files": return t("Files");
      case "sieve": return t("Filters");
      case "vacation": return t("Out of office");
      case "quota": return t("Storage quota");
      case "mdn": return t("Read receipts");
      case "sharing": return t("Sharing");
      case "websocket": return t("WebSocket push");
      default: return id;
    }
  }

  function purposeName(p: string): string {
    switch (p) {
      case "mx": return t("Mail delivery (MX)");
      case "spf": return "SPF";
      case "dkim": return "DKIM";
      case "dmarc": return "DMARC";
      case "mtaSts": return "MTA-STS";
      case "tlsRpt": return t("TLS reports");
      case "srv": return t("Service discovery (SRV)");
      case "autoconfig": return t("Automatic setup");
      default: return t("Other");
    }
  }

  function managementName(kind: string): string {
    switch (kind) {
      case "Manual": return t("Manual");
      case "Automatic": return t("Automatic");
      case "": return t("Not set");
      default: return kind;
    }
  }

  function statusLevel(): HealthLevel {
    const s = report?.status.state;
    return s === "online" ? "ok" : s === "offline" ? "problem" : s === "stopped" ? "warning" : "info";
  }

  function statusText(): string {
    const s = report?.status;
    if (!s || s.state === "connecting") return t("Connecting…");
    if (s.state === "offline") return t("Offline: {reason}", { reason: translateMessage(s.message) });
    if (s.state === "stopped") return t("Not connected");
    return t("Connected");
  }

  function when(unix: number): string {
    return dateFormat({ dateStyle: "medium", timeStyle: "short" }).format(new Date(unix * 1000));
  }

  function day(unix: number): string {
    return dateFormat({ dateStyle: "long" }).format(new Date(unix * 1000));
  }

  function recordStatus(r: RecordCheck): string {
    if (r.error) return t("Couldn't look it up");
    if (r.status === "same") return t("Matches");
    if (r.status === "different") return t("Different from what the server expects");
    return t("Missing");
  }

  const dnsReport = $derived(dns[account]);
  const ownChecks = $derived.by((): [string, Finding][] => {
    const o = dnsReport?.own;
    return o ? [["SPF", o.spf], ["DKIM", o.dkim], ["DMARC", o.dmarc], ["MX", o.mx]] : [];
  });
</script>

{#snippet dot(level: HealthLevel)}
  <span class="dot {level}" role="img" aria-label={level === "ok" ? t("OK") : level === "warning" ? t("Warning") : level === "problem" ? t("Problem") : t("Information")}></span>
{/snippet}

{#if own.length === 0}
  <p class="empty">{t("Add an account to see how its server is doing.")}</p>
{:else}
  <p class="hint">{t("How your mail server is doing, for people who run their own. Tern only reads; nothing on the server is changed.")}</p>
  {#if own.length > 1}
    <div class="row">
      <label class="label" for="health-account">{t("Account")}</label>
      <select id="health-account" bind:value={account}>
        {#each own as a (a.key)}<option value={a.key}>{accountLabel(a)}</option>{/each}
      </select>
    </div>
  {/if}
  <div class="toolbar">
    <button class="secondary" disabled={busy} onclick={() => load(account, true)}><Icon name="refresh" size={16} />{busy ? t("Checking…") : t("Check again")}</button>
    {#if report}<span class="muted">{t("Checked {when}", { when: when(report.checkedAt) })}</span>{/if}
  </div>
  {#if error}<p class="error" role="alert">{error}</p>{/if}

  {#if report}
    <h4>{t("Connection")}</h4>
    <div class="row">
      <span class="label">{t("Server")}</span>
      <div class="value">{@render dot(statusLevel())}<span><code>{report.server}</code><br /><span class="muted">{statusText()}</span></span></div>
    </div>
    <div class="row">
      <span class="label">{t("Live updates")}</span>
      <div class="value">
        {@render dot(report.status.state === "online" ? "ok" : "warning")}
        <span>{report.status.state === "online" ? t("On: new mail appears at once") : t("Off while not connected")}
          {#if report.websocketPush}<br /><span class="muted">{t("The server also offers push over WebSocket.")}</span>{/if}</span>
      </div>
    </div>
    <div class="row">
      <span class="label">{t("Last sync")}</span>
      <div class="value">{report.lastSync ? when(report.lastSync) : t("Not since the app started")}</div>
    </div>
    <div class="row">
      <span class="label">{t("Server software")}</span>
      <div class="value">
        <span>{report.software ?? t("Not named by the server")}
          <br /><span class="muted">{t("The server doesn't publish its version number.")}</span></span>
      </div>
    </div>
    <div class="row top">
      <span class="label">{t("Features")}</span>
      <ul class="features">
        {#each report.features as f (f.id)}
          <li class:off={!f.available}><Icon name={f.available ? "check" : "close"} size={14} />{featureName(f.id)}<span class="sr">{f.available ? t("available") : t("not available")}</span></li>
        {/each}
      </ul>
    </div>

    <h4>{t("Certificate")}</h4>
    <div class="row top">
      <span class="label">{t("TLS certificate")}</span>
      <div class="value">
        {@render dot(report.tls.level)}
        <span>
          {findingText(report.tls)}
          {#if report.certificate}
            <br /><span class="muted">{t("Issued by {issuer} for {name}, valid until {date}", { issuer: report.certificate.issuer || "?", name: report.certificate.subject || "?", date: day(report.certificate.notAfter) })}</span>
          {:else if report.tls.code === "certError" && report.tls.detail}
            <br /><span class="muted">{translateMessage(report.tls.detail)}</span>
          {/if}
        </span>
      </div>
    </div>

    <h4>{t("Storage")}</h4>
    <div class="row">
      <span class="label">{t("Used")}</span>
      <div class="value">
        {#if report.quota}
          {@render dot(report.storage?.level ?? "info")}
          <span>{report.quota.limit ? usage(report.quota.used, report.quota.limit) : t("{usage} used", { usage: fileSize(report.quota.used) })}
            {#if report.storage}<br /><span class="muted">{findingText(report.storage)}</span>{/if}</span>
        {:else}
          <span class="muted">{t("Not known yet (connect first)")}</span>
        {/if}
      </div>
    </div>

    <h4>{t("Mail authentication (DNS)")}</h4>
    <p class="hint">
      {#if report.domain}
        {t("Checks SPF, DKIM, DMARC and MX of {domain} as other mail servers see them.", { domain: report.domain })}
      {/if}
      {t("Looking these up asks a public DNS resolver, which learns which domains you look up. Nothing is sent until you choose Check DNS.")}
    </p>
    <div class="row">
      <div class="label" id="doh-resolver">{t("Resolver")}</div>
      <div class="segmented" role="radiogroup" aria-labelledby="doh-resolver">
        {#each RESOLVERS as [id, name] (id)}
          <button role="radio" aria-checked={resolver === id} onclick={() => (resolver = id)}>{name}</button>
        {/each}
      </div>
    </div>
    {#if report.domain}
      <div class="row">
        <label class="label" for="dkim-selector">{t("DKIM selector")}</label>
        <input id="dkim-selector" bind:value={selector} placeholder={t("Optional, e.g. default")} autocomplete="off" spellcheck="false" />
      </div>
    {/if}
    <div class="toolbar">
      <button disabled={dnsBusy || (!report.domain && !report.admin)} onclick={lookUp}><Icon name="search" size={16} />{dnsBusy ? t("Looking up…") : t("Check DNS")}</button>
      {#if dnsReport}<span class="muted">{t("Checked {when}", { when: when(dnsReport.checkedAt) })}</span>{/if}
    </div>
    {#if dnsError}<p class="error" role="alert">{dnsError}</p>{/if}
    {#if dnsReport?.own}
      {#each ownChecks as [name, f] (name)}
        <div class="row top">
          <span class="label">{name}</span>
          <div class="value">
            {@render dot(f.level)}
            <span>{findingText(f)}
              {#if f.detail}<br /><code class="record">{f.code === "dnsError" ? translateMessage(f.detail) : f.detail}</code>{/if}
              {#if name === "DKIM" && dnsReport.own.selectors.length}<br /><span class="muted">{t("Selectors: {list}", { list: dnsReport.own.selectors.join(", ") })}</span>{/if}
            </span>
          </div>
        </div>
      {/each}
    {/if}

    {#if report.admin}
      <h4>{t("Server administration")}</h4>
      <p class="hint">{t("You're signed in as an administrator, so Tern also reads the server's management data (it never changes it).")}</p>
      <div class="row top">
        <span class="label">{t("Outgoing queue")}</span>
        <div class="value">
          {#if report.queue && report.admin.queue}
            {@render dot(report.queue.level)}
            <span>{findingText(report.queue)}
              {#if report.admin.queue.oldest}<br /><span class="muted">{t("Oldest since {when}", { when: when(report.admin.queue.oldest) })}</span>{/if}
              {#each report.admin.queue.failing as f (f.domain)}
                <br /><span class="muted">{tn("{domain}: {n} retry", "{domain}: {n} retries", f.retries, { domain: f.domain || "?" })}{#if f.reason} · {f.reason}{/if}</span>
              {/each}
            </span>
          {:else}
            <span class="muted">{t("Not readable with this sign-in")}</span>
          {/if}
        </div>
      </div>
      <div class="row">
        <span class="label">{t("Reports received")}</span>
        <div class="value">
          {#if report.admin.reports}
            {t("DMARC: {dmarc} · TLS: {tls} · Abuse: {arf}", { dmarc: report.admin.reports.dmarc, tls: report.admin.reports.tls, arf: report.admin.reports.arf })}
          {:else}
            <span class="muted">{t("Not readable with this sign-in")}</span>
          {/if}
        </div>
      </div>
      <div class="row">
        <span class="label">{t("Disk use")}</span>
        <div class="value">
          {#if report.admin.storage}
            {tn("{size} in {n} account", "{size} in {n} accounts", report.admin.storage.accounts, { size: fileSize(report.admin.storage.used) })}{report.admin.storage.partial ? "+" : ""}
          {:else}
            <span class="muted">{t("Not readable with this sign-in")}</span>
          {/if}
        </div>
      </div>

      {#each report.admin.domains as d (d.name)}
        {@const checked = dnsReport?.domains.find((x) => x.name === d.name.toLowerCase())}
        <div class="domain">
          <div class="domain-head">
            <strong>{d.name}</strong>
            <span class="muted">{t("Certificates: {mode} · DNS: {dns} · DKIM keys: {dkim}", { mode: managementName(d.certificateManagement), dns: managementName(d.dnsManagement), dkim: managementName(d.dkimManagement) })}</span>
          </div>
          {#if !checked}
            <p class="muted small">{tn("The server expects {n} DNS record. Choose Check DNS to compare them with what the internet sees.", "The server expects {n} DNS records. Choose Check DNS to compare them with what the internet sees.", d.zone.length)}</p>
          {:else}
            <ul class="records">
              {#each checked.records as r, i (i)}
                <li>
                  {@render dot(r.level)}
                  <div class="record-body">
                    <div><strong>{purposeName(r.purpose)}</strong> <span class="muted">{r.rtype} · <code>{r.name}</code></span></div>
                    <div class="muted">{recordStatus(r)}{#if r.error} ({translateMessage(r.error)}){/if}</div>
                    {#if r.status !== "same"}
                      <div class="expected">
                        <code class="record">{r.expected}</code>
                        <button class="secondary small" aria-label={t("Copy the expected value of {name}", { name: r.name })} onclick={() => copy(r.expected)}>{copied === r.expected ? t("Copied") : t("Copy")}</button>
                      </div>
                      {#each r.live as l, j (j)}<div class="muted small">{t("Now in DNS:")} <code class="record">{l}</code></div>{/each}
                    {/if}
                  </div>
                </li>
              {/each}
            </ul>
          {/if}
        </div>
      {/each}
    {/if}
  {:else if busy}
    <p class="muted">{t("Checking…")}</p>
  {/if}
{/if}

<style>
  /* Same row layout as the other Settings tabs (name left, value right). */
  .row {
    display: grid;
    grid-template-columns: 11rem 1fr;
    align-items: center;
    gap: 1.2rem;
    padding: 0.75rem 0;
    border-bottom: 1px solid color-mix(in srgb, var(--border) 70%, transparent);
  }
  .row.top {
    align-items: start;
  }
  .row select,
  .row .segmented,
  .row input {
    justify-self: start;
    max-width: 100%;
  }
  .label {
    color: var(--fg);
    font-weight: 550;
  }
  .value {
    display: flex;
    align-items: flex-start;
    gap: 0.6rem;
    min-width: 0;
    overflow-wrap: anywhere;
  }
  .hint,
  .empty {
    margin: 0 0 0.8rem;
    color: var(--muted);
  }
  .muted {
    color: var(--muted);
    font-size: 0.9em;
  }
  .small {
    font-size: 0.85em;
  }
  h4 {
    margin: 2rem 0 0.4rem;
    color: var(--muted);
    font-size: 0.74rem;
    font-weight: 700;
    letter-spacing: 0.07em;
    text-transform: uppercase;
  }
  .toolbar {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.8rem;
    margin: 0.6rem 0;
  }
  .dot {
    flex-shrink: 0;
    width: 0.65rem;
    height: 0.65rem;
    margin-top: 0.35em;
    border-radius: 50%;
    background-color: var(--muted);
  }
  .dot.ok {
    background-color: var(--ok);
  }
  .dot.warning {
    background-color: var(--warning, #d97706);
  }
  .dot.problem {
    background-color: var(--danger);
  }
  .features {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .features li {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0.15rem 0.6rem;
    border-radius: 999px;
    font-size: 0.85em;
    background-color: color-mix(in srgb, var(--ok) 14%, transparent);
    color: var(--fg);
  }
  .features li.off {
    background-color: var(--hover);
    color: var(--muted);
  }
  .sr {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
  }
  code {
    font-size: 0.88em;
  }
  code.record {
    overflow-wrap: anywhere;
    word-break: break-all;
  }
  .domain {
    margin-top: 1rem;
    padding: 0.9rem 1rem;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background-color: var(--surface-2);
  }
  .domain-head {
    display: grid;
    gap: 0.2rem;
    margin-bottom: 0.4rem;
  }
  .records {
    display: grid;
    gap: 0.6rem;
    margin: 0.4rem 0 0;
    padding: 0;
    list-style: none;
  }
  .records li {
    display: flex;
    gap: 0.6rem;
    align-items: flex-start;
  }
  .record-body {
    display: grid;
    gap: 0.2rem;
    min-width: 0;
  }
  .expected {
    display: flex;
    align-items: flex-start;
    gap: 0.5rem;
  }
  .expected code {
    flex: 1;
    min-width: 0;
  }
  button.small {
    padding: 0.2rem 0.6rem;
    font-size: 0.85em;
  }
  .error {
    color: var(--danger);
  }
</style>
