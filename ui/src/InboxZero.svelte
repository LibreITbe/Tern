<script lang="ts">
  // An empty Inbox: a tern in a quiet sky, a different scene each day. Static
  // (no animation: a mail client is open all day).
  import TernMark from "./TernMark.svelte";
  import { t } from "./i18n.svelte";

  const SCENES = [
    { sky: "linear-gradient(180deg, #ffd6a5 0%, #fdb4a6 45%, #c7b8ea 100%)", sun: "#fff3c4", tilt: -12, line: "All done. Enjoy the morning light." },
    { sky: "linear-gradient(180deg, #8ec5fc 0%, #c3e2ff 60%, #e0f2ff 100%)", sun: "#ffffff", tilt: 8, line: "Inbox zero. Clear skies ahead." },
    { sky: "linear-gradient(180deg, #fbc2eb 0%, #a6c1ee 100%)", sun: "#fff0f6", tilt: -4, line: "Nothing waiting. Time for something else." },
    { sky: "linear-gradient(180deg, #0f2027 0%, #203a43 55%, #2c5364 100%)", sun: "#e8f1ff", tilt: 14, line: "All quiet tonight." },
    { sky: "linear-gradient(180deg, #a1c4fd 0%, #c2e9fb 55%, #7fc8c2 100%)", sun: "#ffffff", tilt: -16, line: "Inbox zero. The tide is out." },
    { sky: "linear-gradient(180deg, #f6d365 0%, #fda085 100%)", sun: "#fffbe6", tilt: 4, line: "Everything's answered. Well flown." },
    { sky: "linear-gradient(180deg, #667eea 0%, #9f7aea 55%, #f6ad55 100%)", sun: "#fff7e0", tilt: -8, line: "Done for now. See you at the next wave." },
  ];
  const day = Math.floor(Date.now() / 86_400_000);
  const scene = SCENES[day % SCENES.length];
  const night = day % SCENES.length === 3;
</script>

<div class="zero">
  <div class="sky" style:background={scene.sky} aria-hidden="true">
    <span class="sun" style:background={scene.sun}></span>
    {#if night}
      {#each [[18, 22], [70, 16], [82, 40], [30, 52], [55, 30], [12, 70]] as [x, y] (x)}
        <span class="star" style:left="{x}%" style:top="{y}%"></span>
      {/each}
    {/if}
    <span class="wave"></span>
    <span class="bird" style:transform="rotate({scene.tilt}deg)"><TernMark size={64} /></span>
  </div>
  <p>{t(scene.line)}</p>
</div>

<style>
  .zero {
    display: grid;
    justify-items: center;
    gap: 0.9rem;
    padding: 2.5rem 1rem;
    text-align: center;
  }
  .sky {
    position: relative;
    width: min(16rem, 80%);
    aspect-ratio: 4 / 3;
    border-radius: 1.4rem;
    overflow: hidden;
    box-shadow: var(--shadow);
  }
  .sun {
    position: absolute;
    top: 16%;
    right: 18%;
    width: 18%;
    aspect-ratio: 1;
    border-radius: 50%;
    opacity: 0.9;
    box-shadow: 0 0 2.5rem 0.6rem color-mix(in srgb, white 45%, transparent);
  }
  .star {
    position: absolute;
    width: 3px;
    height: 3px;
    border-radius: 50%;
    background: #fff;
    opacity: 0.8;
  }
  .wave {
    position: absolute;
    left: -10%;
    right: -10%;
    bottom: -38%;
    height: 60%;
    border-radius: 50%;
    background: color-mix(in srgb, white 28%, transparent);
  }
  .bird {
    position: absolute;
    left: 50%;
    top: 46%;
    margin: -32px 0 0 -32px;
    color: #fff;
    filter: drop-shadow(0 4px 10px rgba(0, 0, 0, 0.18));
  }
  p {
    margin: 0;
    color: var(--muted);
    max-width: 20rem;
  }
</style>
