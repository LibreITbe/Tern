// Dutch for undo of actions, rules made from a message (SenderRuleDialog,
// Reader, MailView) and the phishing / risky attachment warnings (Reader).
export default {
  // MailView: undo toast
  "Archived.": "Gearchiveerd.",
  "Moved to Trash.": "Naar de prullenbak verplaatst.",
  "Moved to {folder}.": "Verplaatst naar {folder}.",
  "Moved.": "Verplaatst.",
  "Undone.": "Ongedaan gemaakt.",
  // Rules from a message
  "Rules for mail from {sender}": "Regels voor mail van {sender}",
  "Always move mail from {sender} to…": "Mail van {sender} altijd verplaatsen naar…",
  "Always move mail from {sender}": "Mail van {sender} altijd verplaatsen",
  "Always mark mail from {sender} as read": "Mail van {sender} altijd als gelezen markeren",
  "Always delete mail from {sender}": "Mail van {sender} altijd verwijderen",
  "Mail from {sender} to {folder}": "Mail van {sender} naar {folder}",
  "Your mail server does this for new mail, on all your devices. You can change it in Settings › Filters.":
    "Je mailserver doet dit voor nieuwe mail, op al je apparaten. Je kunt het wijzigen in Instellingen › Filters.",
  "Also mark their unread mail as read": "Ook hun ongelezen mail als gelezen markeren",
  "Also apply to their mail in the Inbox": "Ook toepassen op hun mail in Postvak IN",
  "Create rule": "Regel maken",
  "Rule created.": "Regel gemaakt.",
  "This rule already exists.": "Deze regel bestaat al.",
  "{n} existing message updated.": "{n} bestaand bericht bijgewerkt.",
  "{n} existing messages updated.": "{n} bestaande berichten bijgewerkt.",
  "Open filters": "Filters openen",
  // Reader: link and attachment warnings
  "This message has links that don't go where they say.": "Dit bericht heeft links die niet gaan waar ze zeggen.",
  "They're marked with the site they really open. Don't enter passwords or payment details there.":
    "Ze zijn gemarkeerd met de site die ze echt openen. Vul daar geen wachtwoorden of betaalgegevens in.",
  "It also has links that don't go where they say (marked in the message).":
    "Het heeft ook links die niet gaan waar ze zeggen (gemarkeerd in het bericht).",
  "Can run programs": "Kan programma's starten",
  "{name} can run programs on your computer. Only save it if you were expecting it from this sender.":
    "{name} kan programma's op je computer starten. Sla het alleen op als je het van deze afzender verwachtte.",
  "Save anyway": "Toch opslaan",
  // Errors from Rust (see errors.ts)
  "couldn't undo": "ongedaan maken lukte niet",
  "it's too late": "het is te laat",
  "this account has no Inbox": "dit account heeft geen Postvak IN",
  // Short menu labels (the full sentence with the sender is the tooltip)
  "Rule: always move to…": "Regel: altijd verplaatsen naar…",
  "Rule: always mark as read": "Regel: altijd als gelezen markeren",
  "Rule: always delete": "Regel: altijd verwijderen",
} satisfies Record<string, string>;
