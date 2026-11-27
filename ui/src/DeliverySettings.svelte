<script lang="ts">
  // Settings › Reading: batched delivery and VIPs (synced preferences).
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { toggleVip } from "./vip.svelte";

  const on = $derived(prefs.value.deliveryTimes.length > 0);
  let newTime = $state("12:00");
  let newVip = $state("");

  const setTimes = (deliveryTimes: string[]) => void updatePrefs({ deliveryTimes });
  function addVip(ev: SubmitEvent) {
    ev.preventDefault();
    const v = newVip.trim().toLowerCase();
    if (!v.includes("@") || prefs.value.vips.includes(v)) return;
    void toggleVip(v);
    newVip = "";
  }
</script>

<h4>{t("Delivery times")}</h4>
<label class="check">
  <input type="checkbox" checked={on} onchange={(e) => setTimes(e.currentTarget.checked ? ["09:00", "13:00", "17:00"] : [])} />
  {t("Deliver new mail only at set times")}
</label>
<p class="hint">{t("New mail appears (and notifies) at these times, so it doesn't interrupt you in between. Mail from VIPs always comes through at once.")}</p>
{#if on}
  <div class="times">
    {#each prefs.value.deliveryTimes as time (time)}
      <span class="time">
        {time}
        <button class="ghost tiny" aria-label={t("Remove {label}", { label: time })} onclick={() => setTimes(prefs.value.deliveryTimes.filter((x) => x !== time))}><Icon name="close" size={12} /></button>
      </span>
    {/each}
    <input type="time" bind:value={newTime} aria-label={t("Add a delivery time")} />
    <button class="secondary small" disabled={!newTime || prefs.value.deliveryTimes.includes(newTime)} onclick={() => setTimes([...prefs.value.deliveryTimes, newTime])}>
      <Icon name="plus" size={14} />{t("Add")}
    </button>
  </div>
{/if}

<h4>{t("Do not disturb")}</h4>
<label class="check">
  <input type="checkbox" checked={prefs.value.quietHours} onchange={(e) => void updatePrefs({ quietHours: e.currentTarget.checked })} />
  {t("No new-mail notifications during quiet hours")}
</label>
{#if prefs.value.quietHours}
  <div class="times">
    <label class="inline">{t("From")} <input type="time" value={prefs.value.quietFrom} onchange={(e) => e.currentTarget.value && void updatePrefs({ quietFrom: e.currentTarget.value })} /></label>
    <label class="inline">{t("until")} <input type="time" value={prefs.value.quietTo} onchange={(e) => e.currentTarget.value && void updatePrefs({ quietTo: e.currentTarget.value })} /></label>
  </div>
  <label class="check">
    <input type="checkbox" checked={prefs.value.quietWeekends} onchange={(e) => void updatePrefs({ quietWeekends: e.currentTarget.checked })} />
    {t("Quiet all weekend")}
  </label>
  <label class="check">
    <input type="checkbox" checked={prefs.value.quietVips} onchange={(e) => void updatePrefs({ quietVips: e.currentTarget.checked })} />
    {t("VIPs still come through")}
  </label>
  <p class="hint">{t("Mail still arrives; only the notifications stay quiet. Calendar reminders still show.")}</p>
{/if}

<h4>{t("VIPs")}</h4>
<p class="hint">{t("Important people: a VIP badge, their own view in the sidebar, and their mail never waits for a delivery time.")}</p>
<label class="check">
  <input type="checkbox" checked={prefs.value.vipNotifyOnly} onchange={(e) => void updatePrefs({ vipNotifyOnly: e.currentTarget.checked })} />
  {t("Notify me only for mail from VIPs")}
</label>
{#if prefs.value.vips.length}
  <ul class="list vips">
    {#each prefs.value.vips as v (v)}
      <li><span>{v}</span><button class="ghost small" onclick={() => void toggleVip(v)}>{t("Remove")}</button></li>
    {/each}
  </ul>
{/if}
<form class="add" onsubmit={addVip}>
  <input type="email" bind:value={newVip} placeholder={t("name@example.com")} aria-label={t("Add a VIP")} />
  <button class="secondary" disabled={!newVip.includes("@")}><Icon name="plus" size={15} />{t("Add")}</button>
</form>

<style>
  .times {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    margin: 0.2rem 0 0.8rem;
  }
  .time {
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
    padding: 0.15rem 0.2rem 0.15rem 0.6rem;
    border: 1px solid var(--border);
    border-radius: 999px;
    font-variant-numeric: tabular-nums;
  }
  .vips li {
    display: flex;
    justify-content: space-between;
    align-items: center;
  }
  .add {
    display: flex;
    gap: 0.5rem;
    margin: 0.4rem 0 0.8rem;
  }
  .add input {
    flex: 1;
    max-width: 18rem;
  }
  .inline {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
  }
</style>
