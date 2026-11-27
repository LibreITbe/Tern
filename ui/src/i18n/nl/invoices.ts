// Invoice collector (Settings › Filters, toast) and its Rust messages.
export default {
  "{n} invoice filed.": "{n} factuur opgeborgen.",
  "{n} invoices filed.": "{n} facturen opgeborgen.",
  "Invoice collector": "Facturen verzamelen",
  "File incoming invoices in Files automatically": "Binnenkomende facturen automatisch in Bestanden opbergen",
  "A message with a PDF and a word like invoice, factuur or facture in its subject or file name counts. The PDF goes to {folder}/year/month; nothing is uploaded again.":
    "Een bericht met een pdf en een woord als factuur, invoice of facture in het onderwerp of de bestandsnaam telt. De pdf gaat naar {folder}/jaar/maand; er wordt niets opnieuw geüpload.",
  "For every account with Files: {accounts}.": "Voor elk account met Bestanden: {accounts}.",
  "None of your accounts has Files.": "Geen van je accounts heeft Bestanden.",
  "Also forward to": "Ook doorsturen naar",
  "e.g. your accountant (optional)": "bv. je boekhouder (optioneel)",
  "Collect earlier invoices too:": "Ook eerdere facturen verzamelen:",
  "Last 3 months": "Laatste 3 maanden",
  "Last year": "Afgelopen jaar",
  "Collecting…": "Verzamelen…",
  "{n} invoice filed in Files › {folder}.": "{n} factuur opgeborgen in Bestanden › {folder}.",
  "{n} invoices filed in Files › {folder}.": "{n} facturen opgeborgen in Bestanden › {folder}.",
  // From Rust
  "you're offline": "je bent offline",
  "connect to collect invoices": "maak verbinding om facturen te verzamelen",
} satisfies Record<string, string>;
