<script lang="ts">
  // Settings › Notifications: per own account, the folders whose new mail
  // notifies (Inbox by default; e.g. a "Clients" folder filled by a filter)
  // and the new-mail sound. Stored in the synced preferences
  // (`notifyFolders` / `notifySounds`, keyed by account; read by notify.rs).
  import { accountLabel, accounts } from "./accounts.svelte";
  import { flattenMailboxes, mailboxName } from "./mailboxTree";
  import { prefs, updatePrefs } from "./prefs.svelte";
  import { t } from "./i18n.svelte";
  import { isAndroid } from "./compact.svelte";

  let { onError }: { onError: (message: string) => void } = $props();

  /** Folders whose mail never needs a notification. */
  const SKIP = new Set(["drafts", "sent", "trash", "junk", "scheduled", "snoozed"]);

  const own = $derived(accounts.list.filter((a) => !a.sharedFrom && (accounts.mailboxes[a.key] ?? []).length));

  function chosen(key: string): string[] {
    const set = prefs.value.notifyFolders[key];
    if (set) return set;
    const inbox = (accounts.mailboxes[key] ?? []).find((m) => m.role === "inbox");
    return inbox ? [inbox.id] : [];
  }

  function toggle(key: string, id: string, on: boolean) {
    const now = chosen(key).filter((x) => x !== id);
    if (on) now.push(id);
    void updatePrefs({ notifyFolders: { ...prefs.value.notifyFolders, [key]: now } }).catch((e) => onError(String(e)));
  }

  function setSound(key: string, sound: string) {
    const next = { ...prefs.value.notifySounds };
    if (sound === "default") delete next[key];
    else next[key] = sound;
    void updatePrefs({ notifySounds: next }).catch((e) => onError(String(e)));
  }

  function summary(key: string): string {
    const boxes = accounts.mailboxes[key] ?? [];
    const names = chosen(key)
      .map((id) => boxes.find((m) => m.id === id))
      .filter((m) => !!m)
      .map((m) => mailboxName(m));
    return names.length ? names.join(", ") : t("No notifications");
  }
</script>

{#if own.length}
  <h4 class="sub">{t("Which folders notify")}</h4>
  <p class="hint">{t("New mail in these folders notifies you, e.g. a folder your filters sort clients into. Untick everything to keep an account quiet.")}</p>
  {#each own as a (a.key)}
    <details class="acct">
      <summary>
        <span class="name">{accountLabel(a)}</span>
        <span class="which">{summary(a.key)}</span>
      </summary>
      <div class="boxes">
        {#each flattenMailboxes(accounts.mailboxes[a.key] ?? []).filter((n) => !SKIP.has(n.mailbox.role ?? "")) as n (n.mailbox.id)}
          <label class="check" style:padding-left="{n.depth * 1.1}rem">
            <input
              type="checkbox"
              checked={chosen(a.key).includes(n.mailbox.id)}
              disabled={!prefs.value.notifyNewMail}
              onchange={(e) => toggle(a.key, n.mailbox.id, e.currentTarget.checked)}
            />
            {mailboxName(n.mailbox)}
          </label>
        {/each}
      </div>
      {#if !isAndroid}
        <label class="sound">
          {t("Sound")}
          <select
            value={prefs.value.notifySounds[a.key] ?? "default"}
            disabled={!prefs.value.notifyNewMail || !prefs.value.newMailSound}
            onchange={(e) => setSound(a.key, e.currentTarget.value)}
          >
            <option value="default">{t("New mail")}</option>
            <option value="bell">{t("Bell")}</option>
            <option value="none">{t("No sound")}</option>
          </select>
        </label>
      {/if}
    </details>
  {/each}
{/if}

<style>
  .hint {
    color: var(--muted);
    margin: 0 0 0.6rem;
    padding-right: 3.8rem;
    font-size: 0.88em;
  }
  .sub {
    margin: 1rem 0 0.2rem;
    font-size: 0.9rem;
  }
  .acct {
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    margin: 0.4rem 0;
    padding: 0.2rem 0.7rem;
  }
  .acct summary {
    display: flex;
    gap: 0.6rem;
    align-items: baseline;
    padding: 0.4rem 0;
    cursor: pointer;
  }
  .name {
    font-weight: 600;
    flex-shrink: 0;
  }
  .which {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--muted);
    font-size: 0.88rem;
  }
  .boxes {
    display: grid;
    gap: 0.1rem;
    padding: 0.1rem 0 0.5rem;
  }
  .boxes label.check {
    padding-top: 0.25rem;
    padding-bottom: 0.25rem;
    font-weight: 400;
  }
  .sound {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    padding: 0 0 0.6rem;
  }
</style>
