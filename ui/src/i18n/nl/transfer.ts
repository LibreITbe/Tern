// Import / export of mail (TransferPanel, Sidebar folder menu, Settings ›
// Accounts) and printing / saving messages (Reader "more actions" menu).
export default {
  // Import dialog
  "Import mail": "E-mail importeren",
  "Import mail…": "E-mail importeren…",
  "Choose .mbox or .eml files, or a whole Thunderbird folder (Local Folders, or a profile's Mail or ImapMail folder: Thunderbird keeps each folder as a file without extension).":
    "Kies .mbox- of .eml-bestanden, of een hele Thunderbird-map (Lokale mappen, of de map Mail of ImapMail van een profiel: Thunderbird bewaart elke map als een bestand zonder extensie).",
  Into: "Naar",
  "New top-level folders (single messages into the Inbox)": "Nieuwe mappen op het hoogste niveau (losse berichten naar de Inbox)",
  "Put each mbox file into a new subfolder named after the file": "Elk mbox-bestand in een nieuwe submap met de naam van het bestand zetten",
  "Read, answered and flagged states are kept where the files record them; other messages are imported as read. A folder tree always becomes new folders.":
    "Gelezen, beantwoord en gemarkeerd blijven behouden als de bestanden dat bijhouden; andere berichten worden als gelezen geïmporteerd. Een mappenstructuur wordt altijd als nieuwe mappen aangemaakt.",
  "Choose files…": "Kies bestanden…",
  "Choose a folder…": "Kies een map…",
  "From Thunderbird and other mail programs: mbox and .eml files": "Uit Thunderbird en andere mailprogramma's: mbox- en .eml-bestanden",

  // Progress
  "Import and export": "Importeren en exporteren",
  "Importing mail": "E-mail importeren",
  "Exporting mail": "E-mail exporteren",
  "Exporting to {file}": "Exporteren naar {file}",
  "Counting messages…": "Berichten tellen…",
  "Listing messages…": "Berichten opzoeken…",
  "Waiting for the server's upload limit to free up (it allows a certain amount per hour)…":
    "Wachten tot de uploadlimiet van de server weer ruimte geeft (die staat een bepaalde hoeveelheid per uur toe)…",
  "{done} of {total}": "{done} van {total}",
  "{n} message imported.": "{n} bericht geïmporteerd.",
  "{n} messages imported.": "{n} berichten geïmporteerd.",
  "{n} message exported.": "{n} bericht geëxporteerd.",
  "{n} messages exported.": "{n} berichten geëxporteerd.",
  "Cancelled after {n} message. What was imported stays.": "Geannuleerd na {n} bericht. Wat al geïmporteerd is, blijft staan.",
  "Cancelled after {n} messages. What was imported stays.": "Geannuleerd na {n} berichten. Wat al geïmporteerd is, blijft staan.",
  "Cancelled: no file was written.": "Geannuleerd: er is geen bestand geschreven.",
  "It stopped because of an error.": "Het is gestopt door een fout.",
  "{n} was already there.": "{n} stond er al.",
  "{n} were already there.": "{n} stonden er al.",
  "{n} deleted message skipped.": "{n} verwijderd bericht overgeslagen.",
  "{n} deleted messages skipped.": "{n} verwijderde berichten overgeslagen.",
  "{n} message failed.": "{n} bericht mislukt.",
  "{n} messages failed.": "{n} berichten mislukt.",
  "Couldn't export the folder": "Kon de map niet exporteren",

  // Folder menu
  "Import into this folder…": "Importeren in deze map…",
  "Export folder as mbox…": "Map exporteren als mbox…",
  "Connect to import or export mail": "Maak verbinding om e-mail te importeren of exporteren",

  // Reader
  "More actions": "Meer acties",
  "Print…": "Afdrukken…",
  "Print conversation…": "Gesprek afdrukken…",
  "Save as .eml…": "Opslaan als .eml…",

  // Messages from Rust
  "importing and exporting need a connection to your mail server":
    "importeren en exporteren kan alleen met een verbinding met je mailserver",
  "this account has no mail": "dit account heeft geen e-mail",
  "no mail found there: choose mbox or .eml files": "daar is geen e-mail gevonden: kies mbox- of .eml-bestanden",
  "that message is gone": "dat bericht bestaat niet meer",
  "that message is no longer available": "dat bericht is niet meer beschikbaar",
  "could not save the file": "kon het bestand niet opslaan",
  "could not write the file": "kon het bestand niet schrijven",
  "could not read the file": "kon het bestand niet lezen",
  "could not create the folder": "kon de map niet maken",
  "the connection was lost": "de verbinding is verbroken",
  "the server's upload limit didn't free up": "de uploadlimiet van de server kwam niet vrij",
  "the account has no Inbox": "het account heeft geen Inbox",
  "larger than the server allows": "groter dan de server toestaat",
  "empty message": "leeg bericht",
};
