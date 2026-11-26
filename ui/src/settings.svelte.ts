// App-wide preferences, loaded once and applied to the document.
import { getSettings, saveSettings, type Settings } from "./api";
import { setLanguage } from "./i18n.svelte";

const defaults: Settings = {
  theme: "system",
  accent: "#4f46e5",
  density: "comfortable",
  previewLines: 1,
  markRead: "immediately",
  markReadDelay: 3,
  defaultIdentity: null,
  replyPosition: "above",
  includeQuote: true,
  unifiedViews: true,
  undoSendSecs: 10,
  readReceipts: "ask",
  threaded: true,
  agendaPanel: false,
  language: "system",
  textScale: 100,
  sidebarWidth: 0,
};

export const prefs = $state<{ value: Settings }>({ value: { ...defaults } });

const darkQuery = window.matchMedia("(prefers-color-scheme: dark)");

function apply(s: Settings) {
  const root = document.documentElement;
  root.dataset.theme = s.theme;
  // The effective theme, for styles that differ beyond the colour tokens.
  root.dataset.resolvedTheme = s.theme === "system" ? (darkQuery.matches ? "dark" : "light") : s.theme;
  root.dataset.density = s.density;
  root.style.setProperty("--accent", s.accent);
  root.style.setProperty("--text-scale", String((s.textScale || 100) / 100));
  setLanguage(s.language);
}

darkQuery.addEventListener("change", () => apply(prefs.value));

export async function loadPrefs() {
  try {
    prefs.value = await getSettings();
  } catch {
    prefs.value = { ...defaults };
  }
  apply(prefs.value);
}

export async function updatePrefs(change: Partial<Settings>) {
  const next = { ...prefs.value, ...change };
  prefs.value = next;
  apply(next);
  prefs.value = await saveSettings(next);
  apply(prefs.value);
}

apply(defaults);
