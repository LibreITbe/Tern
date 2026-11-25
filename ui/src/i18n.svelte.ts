// Translations. English text is the key: `t("Archive")`, with `{name}`
// placeholders: `t("Snoozed until {when}.", { when })`. Missing Dutch text
// falls back to English. Dutch lives in ./i18n/nl/*.ts (merged here).
// Reading `t()` in a template re-renders it when the language changes.

export type Language = "en" | "nl";

const fragments = import.meta.glob<{ default: Record<string, string> }>("./i18n/nl/*.ts", { eager: true });
const NL: Record<string, string> = Object.assign({}, ...Object.values(fragments).map((m) => m.default));

export const lang = $state<{ value: Language }>({ value: "en" });

/** "system" follows the computer's language (Dutch if it's Dutch, else English). */
export function setLanguage(pref: string) {
  const system = (navigator.language || "en").toLowerCase().startsWith("nl") ? "nl" : "en";
  lang.value = pref === "nl" || pref === "en" ? pref : system;
  document.documentElement.lang = lang.value;
}

export function t(text: string, params?: Record<string, string | number>): string {
  let s = lang.value === "nl" ? (NL[text] ?? text) : text;
  if (params) s = s.replace(/\{(\w+)\}/g, (m, k: string) => (k in params ? String(params[k]) : m));
  return s;
}

/** Singular or plural by count: `tn("{n} message", "{n} messages", n)`. */
export function tn(one: string, many: string, n: number, params?: Record<string, string | number>): string {
  return t(n === 1 ? one : many, { n, ...params });
}

/** Locale for dates and numbers: the chosen language (undefined = the computer's). */
export function locale(): string | undefined {
  const system = (navigator.language || "").toLowerCase();
  if (lang.value === "nl") return "nl-NL";
  return system.startsWith("en") ? undefined : "en-GB";
}

/** Cached Intl formatters per locale. */
const cache = new Map<string, Intl.DateTimeFormat>();
export function dateFormat(options: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
  const loc = locale();
  const key = `${loc}|${JSON.stringify(options)}`;
  let f = cache.get(key);
  if (!f) {
    f = new Intl.DateTimeFormat(loc, options);
    cache.set(key, f);
  }
  return f;
}
