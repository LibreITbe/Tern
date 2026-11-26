// Dutch names for special folders (see mailboxTree.ts mailboxName). Keyed
// "folder:…" so they don't clash with the same words used as actions.
// Also: folder management in the sidebar.
export default {
  "folder:Inbox": "Inbox",
  "folder:Drafts": "Concepten",
  "folder:Sent": "Verzonden",
  "folder:Archive": "Archief",
  "folder:Junk": "Ongewenst",
  "folder:Trash": "Prullenbak",
  "folder:Scheduled": "Gepland",
  "folder:Snoozed": "Uitgesteld",

  // Folder management (Sidebar context menu, FolderDialog)
  "Folder “{name}”": "Map “{name}”",
  "New folder in “{name}”": "Nieuwe map in “{name}”",
  Create: "Maken",
  "New folder…": "Nieuwe map…",
  "New subfolder…": "Nieuwe submap…",
  "New top-level folder…": "Nieuwe map op het hoogste niveau…",
  "Connect to change folders": "Maak verbinding om mappen te wijzigen",
  "Rename…": "Naam wijzigen…",
  "Rename “{name}”": "Naam van “{name}” wijzigen",
  "Mark all as read": "Alles als gelezen markeren",
  "Couldn't mark the folder as read": "Kon de map niet als gelezen markeren",
  "Delete…": "Verwijderen…",
  "Delete “{name}”?": "“{name}” verwijderen?",
  "The folder and the mail in it will be deleted. This can't be undone.":
    "De map en de mail erin worden verwijderd. Dit kan niet ongedaan worden gemaakt.",
  "The folder, its subfolder and the mail in them will be deleted. This can't be undone.":
    "De map, de submap en de mail erin worden verwijderd. Dit kan niet ongedaan worden gemaakt.",
  "The folder, its {n} subfolders and the mail in them will be deleted. This can't be undone.":
    "De map, de {n} submappen en de mail erin worden verwijderd. Dit kan niet ongedaan worden gemaakt.",
} satisfies Record<string, string>;
