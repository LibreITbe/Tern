<script lang="ts">
  // The calendar's world clocks (sidebar): the time in the chosen places, how far
  // ahead or behind they are, and a picker to add more (synced preference).
  import { onDestroy } from "svelte";
  import Icon from "./Icon.svelte";
  import { t } from "./i18n.svelte";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { aheadLabel, aheadMinutes, allZones, otherDay, timeIn, validZone, zoneCity } from "./zones";

  /** Settings › Calendar shows the clocks under its own label. */
  let { heading = true }: { heading?: boolean } = $props();
  let now = $state(new Date());
  const ticker = setInterval(() => (now = new Date()), 30_000);
  onDestroy(() => clearInterval(ticker));

  let adding = $state(false);
  let zone = $state("");
  const zones = allZones();
  const ok = $derived(validZone(zone.trim()) && !prefs.value.worldClocks.includes(zone.trim()));

  function add(e: SubmitEvent) {
    e.preventDefault();
    if (!ok) return;
    void updatePrefs({ worldClocks: [...prefs.value.worldClocks, zone.trim()] });
    zone = "";
    adding = false;
  }
  const remove = (z: string) => void updatePrefs({ worldClocks: prefs.value.worldClocks.filter((x) => x !== z) });
</script>

<div class="clocks">
  <div class="head">
    <span>{heading ? t("World clock") : ""}</span>
    <button class="ghost tiny" aria-label={t("Add a place")} title={t("Add a place")} onclick={() => (adding = !adding)}><Icon name="plus" size={13} /></button>
  </div>
  {#each prefs.value.worldClocks as z (z)}
    {@const day = otherDay(z, now)}
    <div class="clock" title={z}>
      <span class="city">{zoneCity(z)}</span>
      <span class="time">{timeIn(z, now)}{#if day}<small> {day}</small>{/if}</span>
      <span class="diff">{aheadLabel(aheadMinutes(z, now))}</span>
      <button class="ghost tiny" aria-label={t("Remove {label}", { label: zoneCity(z) })} onclick={() => remove(z)}><Icon name="close" size={11} /></button>
    </div>
  {/each}
  {#if adding}
    <form onsubmit={add}>
      <!-- Return adds at once (WebKit's suggestion list otherwise takes the first one). -->
      <input
        list="tern-zones"
        bind:value={zone}
        onkeydown={(e) => e.key === "Enter" && (e.preventDefault(), e.currentTarget.form?.requestSubmit())} placeholder={t("e.g. America/New_York")} aria-label={t("Time zone")} />
      <datalist id="tern-zones">
        {#each zones as z (z)}<option value={z}></option>{/each}
      </datalist>
      <button class="secondary small" disabled={!ok}>{t("Add")}</button>
    </form>
  {:else if !prefs.value.worldClocks.length}
    <p class="hint">{t("See what time it is elsewhere.")}</p>
  {/if}
</div>

<style>
  .clocks {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    min-width: 0;
    gap: 0.15rem;
    padding: 0.4rem 0.2rem;
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    color: var(--muted);
    font-size: 0.8em;
    font-weight: 600;
    text-transform: uppercase;
    letter-spacing: 0.04em;
  }
  .clock {
    display: grid;
    grid-template-columns: 1fr auto auto auto;
    align-items: center;
    gap: 0.4rem;
    font-size: 0.9em;
  }
  .city {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .time {
    font-variant-numeric: tabular-nums;
    font-weight: 600;
  }
  .time small {
    font-weight: 400;
    color: var(--muted);
  }
  .diff {
    color: var(--muted);
    font-size: 0.85em;
    min-width: 3.2rem;
    text-align: right;
  }
  .clock button {
    opacity: 0;
  }
  .clock:hover button,
  .clock button:focus-visible {
    opacity: 1;
  }
  form {
    display: flex;
    gap: 0.3rem;
    margin-top: 0.2rem;
  }
  form input {
    flex: 1;
    width: 0;
    min-width: 0;
  }
  .hint {
    margin: 0;
    color: var(--muted);
    font-size: 0.85em;
  }
</style>
