// The Aurora look's own background (per device, never synced): a picture
// stored by Rust (checked, given to us as a `data:` URL) or a built-in gradient.
import { backdropImage, pickBackdrop, removeBackdrop } from "./api";
import { prefs, updatePrefs } from "./settings.svelte";

export const backdrop = $state<{ url: string | null; loaded: boolean }>({ url: null, loaded: false });

/** Load the stored picture once (when the setting asks for it). */
export async function loadBackdrop() {
  if (backdrop.loaded) return;
  backdrop.loaded = true;
  try {
    backdrop.url = await backdropImage();
  } catch {
    backdrop.url = null;
  }
}

/** File dialog (in Rust); on success the picture becomes the background. */
export async function chooseBackdropImage() {
  const url = await pickBackdrop();
  if (!url) return;
  backdrop.url = url;
  backdrop.loaded = true;
  await updatePrefs({ auroraBackdrop: "image" });
}

/** Forget the picture (and stop using it). */
export async function removeBackdropImage() {
  await removeBackdrop();
  backdrop.url = null;
  if (prefs.value.auroraBackdrop === "image") await updatePrefs({ auroraBackdrop: "" });
}
