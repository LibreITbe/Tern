// Focus mode (Mail): only the reader or composer shows. UI state for this run only.
export const focusMode = $state({ on: false });

export function setFocusMode(on = !focusMode.on) {
  focusMode.on = on;
}

/** Reduced motion asked for: JS-driven (Svelte) animations use this; CSS ones are off globally in app.css. */
export const reducedMotion = (): boolean => window.matchMedia("(prefers-reduced-motion: reduce)").matches;
