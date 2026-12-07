<script lang="ts">
  // Today's "Birthdays": contacts with a birthday today or in the coming six days
  // (`list_birthdays`, from the contacts on this device), with a button to write
  // to them. The greeting is in the app's language.
  import { getContact, listBirthdays, type Address, type BirthdayRow } from "./api";
  import { dateFormat, t, tn } from "./i18n.svelte";
  import TodayCard from "./TodayCard.svelte";

  let {
    count = $bindable(0),
    onWrite,
  }: {
    count?: number;
    onWrite: (to: Address, account: string | null, introHtml: string) => void;
  } = $props();

  let rows = $state<BirthdayRow[]>([]);
  const start = new Date();
  start.setHours(0, 0, 0, 0);
  const from = Math.floor(start.getTime() / 1000);
  void listBirthdays(from, from + 7 * 86_400)
    .then((r) => (rows = r.sort((a, b) => a.startUtc - b.startUtc).slice(0, 6)))
    .catch(() => {});
  $effect(() => {
    count = rows.length;
  });

  const ymd = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  const today = ymd(start);
  const tomorrow = ymd(new Date(start.getTime() + 86_400_000));
  const when = (r: BirthdayRow) =>
    r.date === today ? t("Today") : r.date === tomorrow ? t("Tomorrow") : dateFormat({ weekday: "long" }).format(new Date(r.date + "T12:00:00"));

  let error = $state<string | null>(null);
  async function write(r: BirthdayRow) {
    error = null;
    const c = await getContact(r.account, r.contactId).catch(() => null);
    const email = c?.emails[0]?.value;
    if (!email) {
      error = t("{name} has no email address in your contacts.", { name: r.name });
      return;
    }
    const first = (c?.given || r.name).split(" ")[0];
    const esc = first.replace(/[&<>"]/g, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[ch]!);
    onWrite({ name: r.name, email }, r.account, `<p>${t("Happy birthday, {name}!", { name: esc })}</p><p><br></p>`);
  }
</script>

{#if rows.length}
  <TodayCard icon="cake" title={t("Birthdays")}>
    {#each rows as r (r.account + r.contactId)}
      <li>
        <button class="tc-row" onclick={() => void write(r)} title={t("Write to {name}", { name: r.name })}>
          <span class="tc-top">
            <span class="tc-title">{r.name}</span>
            <span class="tc-side">{when(r)}</span>
          </span>
          <span class="tc-sub">{r.age !== null ? tn("Turns {n}", "Turns {n}", r.age) + " · " : ""}{t("Write to them")}</span>
        </button>
      </li>
    {/each}
    {#if error}<li class="error" role="alert">{error}</li>{/if}
  </TodayCard>
{/if}

<style>
  .error {
    color: var(--danger);
    font-size: 0.85em;
  }
</style>
