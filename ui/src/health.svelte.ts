// "My server" health reports per account (Settings › Server, and the
// account menu's warning chip). Rust caches the network checks for six
// hours; this asks once per account when it comes online, again after six hours.
import { serverHealth, type Finding, type HealthReport } from "./api";
import { t, tn } from "./i18n.svelte";

export const health = $state<{ reports: Record<string, HealthReport> }>({ reports: {} });

const EVERY_MS = 6 * 3600 * 1000;
const asked: Record<string, number> = {};

/** Fetch the report unless it was asked for recently (no network checks are forced). */
export function ensureHealth(key: string) {
  if (asked[key] && Date.now() - asked[key] < EVERY_MS) return;
  asked[key] = Date.now();
  void refreshHealth(key, false);
}

/** `refresh`: redo the network checks now ("Check again"). */
export async function refreshHealth(key: string, refresh: boolean): Promise<HealthReport | null> {
  try {
    const r = await serverHealth(key, refresh);
    health.reports[key] = r;
    return r;
  } catch {
    return null;
  }
}

/** Forget accounts that are gone. */
export function pruneHealth(keys: Set<string>) {
  for (const k of Object.keys(health.reports)) if (!keys.has(k)) delete health.reports[k];
}

const n = (f: Finding) => Number(f.detail ?? 0);

/** A short sentence for a finding (the details panel shows `detail` itself). */
export function findingText(f: Finding): string {
  switch (f.code) {
    // Certificate
    case "certNone":
      return t("No TLS (a local test server over plain http)");
    case "certValid":
      return tn("Valid for {n} more day", "Valid for {n} more days", n(f));
    case "certExpiresSoon":
      return n(f) <= 0 ? t("The certificate expires today") : tn("The certificate expires in {n} day", "The certificate expires in {n} days", n(f));
    case "certExpired":
      return t("The certificate has expired");
    case "certNotYetValid":
      return t("The certificate isn't valid yet (check the computer's clock)");
    case "certError":
      return t("The secure connection failed");
    // Storage
    case "storageOk":
      return t("{percent}% used", { percent: f.detail ?? "" });
    case "storageAlmostFull":
      return t("Storage is almost full ({percent}% used)", { percent: f.detail ?? "" });
    case "storageFull":
      return t("Storage is full ({percent}% used): new mail may be refused", { percent: f.detail ?? "" });
    case "storageNoLimit":
      return t("No storage limit is set for this account");
    // Outgoing queue
    case "queueEmpty":
      return t("Nothing waiting to be sent");
    case "queueBusy":
      return tn("{n} message waiting to be sent", "{n} messages waiting to be sent", n(f));
    case "queueOld":
      return t("Messages have been waiting to be sent for more than a day");
    case "queueRetrying":
      return tn("Delivery to {n} recipient is being retried", "Delivery to {n} recipients is being retried", n(f));
    case "queueBounced":
      return tn("Delivery to {n} recipient failed", "Delivery to {n} recipients failed", n(f));
    // SPF
    case "spfMissing":
      return t("No SPF record: other servers can't tell which servers may send for this domain");
    case "spfMultiple":
      return t("Several SPF records: only one is allowed, so SPF fails");
    case "spfPassAll":
      return t("SPF allows every server in the world to send for this domain (+all)");
    case "spfNeutral":
      return t("SPF doesn't end in -all or ~all, so it doesn't reject other senders");
    case "spfStrict":
      return t("SPF is set up and rejects other senders (-all)");
    case "spfSoft":
      return t("SPF is set up and marks other senders as suspicious (~all)");
    case "spfRedirect":
      return t("SPF is set up (delegated with redirect=)");
    // DMARC
    case "dmarcMissing":
      return t("No DMARC record: forged mail from this domain isn't refused");
    case "dmarcMultiple":
      return t("Several DMARC records: receivers ignore them all");
    case "dmarcMonitorOnly":
      return t("DMARC only monitors (p=none): forged mail is still delivered");
    case "dmarcNoReports":
      return t("DMARC protects the domain but asks for no reports (rua=)");
    case "dmarcPartial":
      return t("DMARC applies to only part of the mail (pct= below 100)");
    case "dmarcGood":
      return t("DMARC refuses forged mail and asks for reports");
    // DKIM
    case "dkimFound":
      return t("DKIM key published");
    case "dkimSomeMissing":
      return t("Some DKIM keys the server signs with aren't published");
    case "dkimRevoked":
      return t("The DKIM key is published empty (revoked)");
    case "dkimNoSelector":
      return t("No DKIM selector known to look up");
    case "dkimMissing":
      return t("The DKIM key the server signs with isn't published");
    case "dkimNotFound":
      return t("No DKIM key found under the usual names: enter the selector your server uses");
    // MX
    case "mxMissing":
      return t("No MX record: other servers may not find where to deliver mail");
    case "mxNull":
      return t("The MX record says this domain accepts no mail");
    case "mxOk":
      return t("Mail for this domain is delivered to the listed servers");
    case "dnsError":
      return t("The DNS lookup failed");
    default:
      return f.code;
  }
}
