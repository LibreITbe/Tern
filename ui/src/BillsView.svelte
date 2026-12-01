<script lang="ts">
  // Mail › Bills & renewals (a wide view): bills to pay read from invoices
  // (amount, due date, IBAN, structured reference; copy buttons, Paid = keyword
  // `$tern-paid` on the conversation) and contracts / subscriptions that renew,
  // with the last day to cancel ("Add task"). Read on this device from the mail
  // and its attachments (Rust `money.rs`); unsure readings say "check the PDF".
  import { onDestroy } from "svelte";
  import { emailAction, money, moneyRefresh, onAppEvent, saveTask, toCommandError, type BillRow, type Money, type RenewalRow } from "./api";
  import { inboxOf } from "./accounts.svelte";
  import Avatar from "./Avatar.svelte";
  import { displayName, shortDate } from "./format";
  import Icon from "./Icon.svelte";
  import { dateFormat, lang, t, tn } from "./i18n.svelte";
  import { PAID } from "./labels.svelte";

  let {
    onOpen,
    onToast,
  }: {
    onOpen: (to: { account: string; emailId: string; threadId: string }) => void;
    onToast: (message: string, isError?: boolean) => void;
  } = $props();

  let data = $state<Money | null>(null);
  let reading = $state(false);
  let error = $state<string | null>(null);
  let tab = $state<"bills" | "renewals">("bills");
  let showPaid = $state(false);
  /** Hidden by the user (not a bill / not a contract): localStorage. */
  let hidden = $state<string[]>(JSON.parse(localStorage.getItem("tern.moneyHidden") ?? "[]"));
  const keyOf = (r: { account: string; emailId: string }) => `${r.account}|${r.emailId}`;
  function hide(r: { account: string; emailId: string }) {
    hidden = [...hidden, keyOf(r)].slice(-500);
    localStorage.setItem("tern.moneyHidden", JSON.stringify(hidden));
  }

  async function load(refresh: boolean) {
    error = null;
    try {
      data = await money();
      if (refresh) {
        reading = true;
        data = await moneyRefresh();
      }
    } catch (e) {
      if (!data) error = toCommandError(e).message;
    } finally {
      reading = false;
    }
  }
  void load(true);
  let last = 0;
  const unlisten = onAppEvent((e) => {
    if (e.type === "synced" && e.emails && Date.now() - last > 30_000) {
      last = Date.now();
      void load(false);
    }
  });
  onDestroy(() => void unlisten.then((f) => f()));

  const today = new Date().toISOString().slice(0, 10);
  const visible = <T extends { account: string; emailId: string }>(rows: T[]) => rows.filter((r) => !hidden.includes(keyOf(r)));
  const toPay = $derived(visible(data?.bills ?? []).filter((b) => !b.paid));
  const paid = $derived(visible(data?.bills ?? []).filter((b) => b.paid));
  const renewals = $derived(visible(data?.renewals ?? []));
  const dueTotal = $derived(toPay.filter((b) => b.amount !== null && b.currency === "EUR").reduce((n, b) => n + (b.amount ?? 0), 0));

  const money$ = (cents: number, currency: string) =>
    new Intl.NumberFormat(lang.value === "nl" ? "nl-BE" : "en-GB", { style: "currency", currency }).format(cents / 100);
  const day = (ymd: string) => dateFormat({ weekday: "short", day: "numeric", month: "short", year: "numeric" }).format(new Date(ymd + "T12:00:00"));
  const daysUntil = (ymd: string) => Math.round((new Date(ymd + "T12:00:00").getTime() - new Date(today + "T12:00:00").getTime()) / 86_400_000);
  function dueText(ymd: string): string {
    const n = daysUntil(ymd);
    if (n < 0) return tn("{n} day overdue", "{n} days overdue", -n);
    if (n === 0) return t("due today");
    return tn("due in {n} day", "due in {n} days", n);
  }

  /** For a cancel date: "in 10 days", "today", "3 days ago". */
  function inDays(ymd: string): string {
    const n = daysUntil(ymd);
    if (n < 0) return tn("{n} day ago", "{n} days ago", -n);
    if (n === 0) return t("today");
    return tn("in {n} day", "in {n} days", n);
  }

  let copied = $state<string | null>(null);
  async function copy(text: string, what: string) {
    try {
      await navigator.clipboard.writeText(text);
      copied = what;
      setTimeout(() => copied === what && (copied = null), 1500);
    } catch {
      onToast(t("Couldn't copy."));
    }
  }

  async function setPaid(b: BillRow, value: boolean) {
    const inbox = inboxOf(b.account);
    if (!inbox) return;
    try {
      await emailAction(b.account, { type: "label", threadIds: [b.threadId], mailboxId: inbox.id, keyword: PAID, value });
      if (data) data = { ...data, bills: data.bills.map((x) => (x === b ? { ...x, paid: value } : x)) };
    } catch (e) {
      onToast(toCommandError(e).message);
    }
  }

  async function remind(r: RenewalRow) {
    try {
      const by = r.cancelBy ?? r.date;
      await saveTask(r.account, {
        id: "",
        calendarId: "",
        title: t("Cancel or renew: {subject}", { subject: r.subject || displayName(r.from ?? { name: null, email: "" }) }),
        due: `${by}T09:00:00`,
        timeZone: null,
        done: false,
        description: `${r.phrase}\nEmail: "${r.subject}"`,
      });
      onToast(t("Added to your tasks."), false);
    } catch (e) {
      onToast(toCommandError(e).message);
    }
  }
</script>

{#snippet who(r: BillRow | RenewalRow)}
  <Avatar address={r.from ?? undefined} size={32} />
  <button class="open" onclick={() => onOpen(r)}>
    <strong>{r.from ? displayName(r.from) : t("(no sender)")}</strong>
    <span class="sub">{r.subject || t("(no subject)")} · {shortDate(r.receivedAt)}</span>
  </button>
{/snippet}

<section class="wide-view bills" aria-label={t("Bills & renewals")}>
  <header class="bar">
    <div>
      <h1>{t("Bills & renewals")}</h1>
      <p class="hint">{t("Read from your invoices and contracts on this device. Always check before you pay.")}</p>
    </div>
    <button class="ghost" aria-label={t("Look again")} title={t("Look again")} disabled={reading} onclick={() => void load(true)}><Icon name="refresh" /></button>
  </header>
  <div class="tabs" role="tablist">
    <button role="tab" aria-selected={tab === "bills"} class:on={tab === "bills"} onclick={() => (tab = "bills")}>
      {t("Bills to pay")}{#if toPay.length}<span class="n">{toPay.length}</span>{/if}
    </button>
    <button role="tab" aria-selected={tab === "renewals"} class:on={tab === "renewals"} onclick={() => (tab = "renewals")}>
      {t("Renewals")}{#if renewals.length}<span class="n">{renewals.length}</span>{/if}
    </button>
    {#if reading}<span class="reading">{t("Reading new invoices and contracts…")}</span>{/if}
  </div>

  <div class="scroll">
    {#if error}
      <p class="placeholder" role="alert">{error}</p>
    {:else if !data}
      <p class="placeholder">{t("Loading…")}</p>
    {:else if tab === "bills"}
      {#if toPay.length}
        <p class="total">
          {tn("{n} bill to pay", "{n} bills to pay", toPay.length)}{#if dueTotal} · {money$(dueTotal, "EUR")}{/if}
        </p>
        <ul>
          {#each toPay as b (keyOf(b))}
            {@const late = b.due && daysUntil(b.due) < 0}
            <li class:late>
              {@render who(b)}
              <div class="facts">
                <span class="amount">{b.amount !== null ? money$(b.amount, b.currency) : t("amount?")}</span>
                {#if b.due}
                  <span class="due" title={day(b.due)}>{dueText(b.due)}</span>
                {:else}
                  <span class="due unsure">{t("no due date found")}</span>
                {/if}
                {#if !b.sure}<span class="check" title={t("Tern isn't sure about everything here: check the invoice.")}>{t("check the invoice")}</span>{/if}
              </div>
              <div class="copy">
                {#if b.iban}
                  <button class="small secondary" title={t("Copy IBAN")} onclick={() => void copy(b.iban!.replace(/ /g, ""), keyOf(b) + "iban")}>
                    <Icon name={copied === keyOf(b) + "iban" ? "check" : "copy"} size={13} /><code>{b.iban}</code>
                  </button>
                {/if}
                {#if b.amount !== null}
                  <button class="small secondary" title={t("Copy amount")} onclick={() => void copy((b.amount! / 100).toFixed(2), keyOf(b) + "amount")}>
                    <Icon name={copied === keyOf(b) + "amount" ? "check" : "copy"} size={13} />{t("Amount")}
                  </button>
                {/if}
                {#if b.reference ?? b.invoiceNumber}
                  {@const ref = (b.reference ?? b.invoiceNumber)!}
                  <button class="small secondary" title={t("Copy reference")} onclick={() => void copy(ref, keyOf(b) + "ref")}>
                    <Icon name={copied === keyOf(b) + "ref" ? "check" : "copy"} size={13} /><code>{ref}</code>
                  </button>
                {/if}
              </div>
              <div class="act">
                <button class="small" onclick={() => void setPaid(b, true)}><Icon name="check" size={14} />{t("Paid")}</button>
                <button class="ghost tiny" aria-label={t("Not a bill")} title={t("Not a bill")} onclick={() => hide(b)}><Icon name="close" size={13} /></button>
              </div>
            </li>
          {/each}
        </ul>
      {:else}
        <p class="placeholder">{data.unread && reading ? t("Reading new invoices and contracts…") : t("No bills to pay. 🎉")}</p>
      {/if}
      {#if paid.length}
        <button class="ghost more" onclick={() => (showPaid = !showPaid)}>
          <Icon name="chevron" size={13} />{tn("{n} paid", "{n} paid", paid.length)}
        </button>
        {#if showPaid}
          <ul class="paid">
            {#each paid as b (keyOf(b))}
              <li>
                {@render who(b)}
                <div class="facts"><span class="amount">{b.amount !== null ? money$(b.amount, b.currency) : ""}</span></div>
                <div class="act"><button class="small secondary" onclick={() => void setPaid(b, false)}>{t("Not paid")}</button></div>
              </li>
            {/each}
          </ul>
        {/if}
      {/if}
    {:else if renewals.length}
      <ul>
        {#each renewals as r (keyOf(r))}
          {@const by = r.cancelBy ?? r.date}
          {@const soon = daysUntil(by) <= 30}
          <li class:late={soon}>
            {@render who(r)}
            <div class="facts wide">
              <span class="amount">{r.automatic ? t("Renews {date}", { date: day(r.date) }) : t("Ends {date}", { date: day(r.date) })}</span>
              {#if r.cancelBy}
                <span class="due">{t("Cancel by {date}", { date: day(r.cancelBy) })} · {inDays(r.cancelBy)}</span>
              {/if}
              <span class="phrase" title={r.phrase}>“{r.phrase}”</span>
            </div>
            <div class="act">
              <button class="small secondary" onclick={() => void remind(r)}><Icon name="check" size={14} />{t("Add task")}</button>
              <button class="ghost tiny" aria-label={t("Not a contract")} title={t("Not a contract")} onclick={() => hide(r)}><Icon name="close" size={13} /></button>
            </div>
          </li>
        {/each}
      </ul>
    {:else}
      <p class="placeholder">{t("No contracts or subscriptions renewing soon.")}</p>
    {/if}
  </div>
</section>

<style>
  .bar {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 1rem;
    padding: 1.1rem 1.3rem 0.6rem;
  }
  h1 {
    margin: 0;
    font-size: var(--title-size, 1.6rem);
  }
  .hint,
  .total,
  .reading {
    margin: 0.2rem 0 0;
    color: var(--muted);
  }
  .reading {
    margin: 0 0 0 0.5rem;
    font-size: 0.9em;
  }
  .total {
    margin: 0.2rem 0.6rem 0.6rem;
    font-weight: 600;
    color: var(--fg);
  }
  .tabs {
    display: flex;
    align-items: center;
    gap: 0.3rem;
    padding: 0 1.3rem 0.5rem;
  }
  .tabs button {
    padding: 0.3rem 0.8rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    background: none;
    color: var(--muted);
    cursor: pointer;
  }
  .tabs button.on {
    border-color: var(--accent);
    background: var(--accent-soft);
    color: var(--fg);
  }
  .n {
    margin-left: 0.4rem;
    font-weight: 700;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 0.3rem 0.8rem 1.2rem;
  }
  .placeholder {
    margin: 2rem 1rem;
    color: var(--muted);
  }
  ul {
    display: grid;
    gap: 2px;
    margin: 0;
    padding: 0;
    list-style: none;
  }
  li {
    display: grid;
    grid-template-columns: auto minmax(10rem, 1.3fr) minmax(8rem, 1fr) minmax(0, 1.6fr) auto;
    align-items: center;
    gap: 0.4rem 0.9rem;
    padding: 0.55rem 0.6rem;
    border-left: 3px solid transparent;
    border-radius: var(--radius-sm);
  }
  li:hover {
    background: var(--hover);
  }
  li.late {
    border-left-color: var(--danger);
  }
  .open {
    display: grid;
    justify-content: start;
    justify-items: start;
    min-width: 0;
    padding: 0;
    border: none;
    background: none;
    color: inherit;
    text-align: left;
    cursor: pointer;
  }
  .open > * {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .sub {
    color: var(--muted);
    font-size: 0.85em;
  }
  .facts {
    display: grid;
    min-width: 0;
  }
  .facts.wide {
    grid-column: span 2;
  }
  .amount {
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
  .due {
    color: var(--muted);
    font-size: 0.87em;
  }
  li.late .due {
    color: var(--danger);
    font-weight: 600;
  }
  .unsure,
  .check {
    color: #d97706;
    font-size: 0.82em;
  }
  .phrase {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.85em;
  }
  .copy {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem;
    min-width: 0;
  }
  .copy code {
    font-size: 0.92em;
  }
  .act {
    display: flex;
    align-items: center;
    gap: 0.3rem;
  }
  .more {
    margin: 0.8rem 0.4rem 0.3rem;
    color: var(--muted);
  }
  .paid li {
    opacity: 0.75;
  }
  @media (max-width: 70rem) {
    li {
      grid-template-columns: auto minmax(0, 1fr) auto;
    }
    .copy,
    .facts {
      grid-column: 2 / -1;
    }
  }
  :global(:root[data-compact]) h1 {
    display: none;
  }
</style>
