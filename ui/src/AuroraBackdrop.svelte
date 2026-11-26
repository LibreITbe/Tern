<script lang="ts">
  // Aurora's own background on this device: a picture (blurred, under a tint
  // strong enough that text on the canvas keeps WCAG AA even over a black or
  // white photo) or a built-in gradient, always under the aurora glows.
  // Static: no animation.
  import { prefs } from "./settings.svelte";
  import { backdrop, loadBackdrop } from "./backdrop.svelte";

  const kind = $derived(prefs.value.style === "aurora" ? prefs.value.auroraBackdrop || "" : "");
  const url = $derived(kind === "image" ? backdrop.url : null);

  $effect(() => {
    if (kind === "image") void loadBackdrop();
  });
</script>

{#if kind && (kind !== "image" || url)}
  <div class="aurora-backdrop kind-{kind}" aria-hidden="true">
    {#if url}
      <div class="picture" style:background-image={`url("${url}")`}></div>
    {/if}
    <div class="glows"></div>
  </div>
{/if}

<style>
  /* Below the grain (body::before, z-index -1) and every pane; above the
     canvas, which it covers completely. */
  .aurora-backdrop {
    position: fixed;
    inset: 0;
    z-index: -2;
    pointer-events: none;
    overflow: hidden;
    background-color: #f4f2fb;
  }
  :global([data-resolved-theme="dark"]) .aurora-backdrop {
    background-color: #0b0a1c;
  }
  .picture {
    position: absolute;
    /* Room for the blur, so the edges don't fade to the colour behind. */
    inset: -80px;
    background-size: cover;
    background-position: center;
    filter: blur(40px) saturate(1.2);
  }
  /* The tint (over the picture) and the aurora glows. */
  .glows {
    position: absolute;
    inset: 0;
    background: var(--aurora-glows);
  }
  .kind-image .glows {
    background: var(--aurora-glows), linear-gradient(rgba(250, 249, 253, 0.9), rgba(250, 249, 253, 0.9));
  }
  :global([data-resolved-theme="dark"]) .kind-image .glows {
    background: var(--aurora-glows), linear-gradient(rgba(8, 8, 20, 0.88), rgba(8, 8, 20, 0.88));
  }

  /* Built-in gradients: light ones stay pale and dark ones deep, so text on
     them keeps AA without a tint. */
  .kind-northern {
    background:
      radial-gradient(70rem 22rem at 50% 18%, #c9f3e1, transparent 70%),
      linear-gradient(160deg, #dcf7ec, #d6eef8 50%, #e8e2fb);
  }
  .kind-sunset {
    background:
      radial-gradient(60rem 26rem at 80% 100%, #fcdccb, transparent 70%),
      linear-gradient(160deg, #fde7d9, #fbe0ea 50%, #efe3fb);
  }
  .kind-deepSea {
    background:
      radial-gradient(60rem 30rem at 20% 100%, #cfe9ef, transparent 70%),
      linear-gradient(160deg, #d9eef7, #d8e6f8 50%, #dcf3f1);
  }
  :global([data-resolved-theme="dark"]) .kind-northern {
    background:
      radial-gradient(70rem 22rem at 50% 18%, #052a25, transparent 70%),
      linear-gradient(165deg, #04211b, #061a24 50%, #120c2a);
  }
  :global([data-resolved-theme="dark"]) .kind-sunset {
    background:
      radial-gradient(60rem 26rem at 80% 100%, #33121a, transparent 70%),
      linear-gradient(165deg, #2a0f12, #220b22 50%, #130a26);
  }
  :global([data-resolved-theme="dark"]) .kind-deepSea {
    background:
      radial-gradient(60rem 30rem at 20% 100%, #032a33, transparent 70%),
      linear-gradient(165deg, #021627, #04192e 50%, #031c1f);
  }
</style>
