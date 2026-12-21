// App-wide preferences, loaded once and applied to the document.
import { androidAccent } from "./android.svelte";
import { getSettings, saveSettings, type Settings, systemAccent } from "./api";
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
  spellCheck: true,
  unifiedViews: true,
  undoSendSecs: 10,
  readReceipts: "ask",
  threaded: true,
  agendaPanel: false,
  language: "system",
  textScale: 100,
  sidebarWidth: 0,
  darkMessages: true,
  style: "glass",
  gravatar: false,
  brandLogos: false,
  notifyNewMail: true,
  closeToTray: false,
  stayConnected: true,
  appLock: false,
  lockAfter: 60,
  offlineDays: 30,
  offlineWifiOnly: true,
  ownLook: false,
  ownNotifications: false,
  labels: [
    { keyword: "$label1", name: "Important", color: "#e5484d" },
    { keyword: "$label2", name: "Work", color: "#f59e0b" },
    { keyword: "$label3", name: "Personal", color: "#16a34a" },
    { keyword: "$label4", name: "To Do", color: "#2563eb" },
    { keyword: "$label5", name: "Later", color: "#9333ea" },
  ],
  savedSearches: [],
  spaces: [],
  keepInTouch: [],
  newMailSound: false,
  swipeActions: true,
  swipeLeft: "archive",
  swipeRight: "snooze",
  vips: [],
  vipNotifyOnly: false,
  notifyPeopleOnly: false,
  notifyFolders: {},
  notifySounds: {},
  quietHours: false,
  quietFrom: "22:00",
  quietTo: "07:00",
  quietWeekends: true,
  quietVips: true,
  worldClocks: [],
  videoServer: "https://meet.jit.si",
  briefing: "",
  invoices: { enabled: false, folder: "Invoices", forwardTo: "" },
  composeShortcut: "",
  aiAccess: false,
  aiDrafts: false,
  aiAccounts: [],
  deliveryTimes: [],
  mica: true,
  // Rust decides the real default per platform (loaded before the UI mounts).
  titleBar: navigator.userAgent.includes("Windows") ? "integrated" : "system",
  splitInbox: true,
  syncSettings: true,
  syncAccount: null,
  readingPane: "right",
  readingSplit: 0,
  auroraBackdrop: "",
  tourSeen: false,
  checkUpdates: true,
};

export const prefs = $state<{ value: Settings }>({ value: { ...defaults } });

const darkQuery = window.matchMedia("(prefers-color-scheme: dark)");

/** The effective theme (system resolved), for components that render content themselves. */
export const theme = $state({ dark: false });

/** "auto": the desktop's accent colour (asked once per run; Tern's default until known). */
const system = $state<{ accent: string | null }>({ accent: null });
/** Plain (not reactive): set while templates are drawn. */
let systemAsked = false;
/** Android: Material You's colour, answered at once by the bridge. Plain, not
 *  reactive: it is first asked while a template is drawn (Settings' "auto" swatch),
 *  where writing state throws (state_unsafe_mutation) and Settings never opened. */
let phoneAccent: string | null = null;
export function resolvedAccent(s: Settings): string {
  if (s.accent !== "auto") return s.accent;
  if (!systemAsked) {
    systemAsked = true;
    // Android: Material You's colour from the wallpaper (asked from the bridge).
    phoneAccent = androidAccent();
    if (!phoneAccent)
      void systemAccent()
      .then((c) => {
        system.accent = c;
        if (prefs.value.accent === "auto") apply(prefs.value);
      })
      .catch(() => {});
  }
  return phoneAccent ?? system.accent ?? "#4f46e5";
}

function apply(s: Settings) {
  const root = document.documentElement;
  root.dataset.theme = s.theme;
  // The effective theme, for styles that differ beyond the colour tokens.
  root.dataset.resolvedTheme = s.theme === "system" ? (darkQuery.matches ? "dark" : "light") : s.theme;
  theme.dark = root.dataset.resolvedTheme === "dark";
  root.dataset.density = s.density;
  root.dataset.style = s.style || "glass";
  root.dataset.titlebar = s.titleBar === "integrated" ? "integrated" : "system";
  root.style.setProperty("--accent", resolvedAccent(s));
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
