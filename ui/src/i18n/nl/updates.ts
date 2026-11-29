// Dutch for UpdatePanel.svelte, UpdateBanner.svelte and DefaultMailApp.svelte
// (updates, Tern as the default mail app), plus their Rust messages.
export default {
  // Updates (Settings › Help, banner)
  Version: "Versie",
  Updates: "Updates",
  Update: "Update",
  "This copy of Tern is a Flatpak: your software centre or `flatpak update` keeps it up to date.":
    "Deze Tern is een Flatpak: je softwarecentrum of `flatpak update` houdt hem up-to-date.",
  "Check for updates automatically": "Automatisch op updates controleren",
  "Restart to update": "Herstarten om bij te werken",
  "Download from the website": "Downloaden van de website",
  "Download the update": "Update downloaden",
  "Checking…": "Bezig met controleren…",
  "Check now": "Nu controleren",
  "What's new": "Wat is er nieuw",
  "Downloading version {version}… {percent}%": "Versie {version} downloaden… {percent}%",
  "Downloading version {version}… {size}": "Versie {version} downloaden… {size}",
  "Installing the update…": "De update wordt geïnstalleerd…",
  "Version {version} is ready. It is installed when Tern restarts.": "Versie {version} staat klaar. Ze wordt geïnstalleerd als Tern herstart.",
  "Version {version} is available.": "Versie {version} is beschikbaar.",
  "Version {version} is available": "Versie {version} is beschikbaar",
  "Tern is up to date (checked {when}).": "Tern is up-to-date (gecontroleerd {when}).",
  "Download progress": "Voortgang van de download",
  "Tern asks github.com for the newest release; nothing about you or your mail is sent. Updates are signed and checked before they are installed.":
    "Tern vraagt github.com naar de nieuwste versie; er wordt niets over jou of je mail verstuurd. Updates zijn ondertekend en worden gecontroleerd voordat ze geïnstalleerd worden.",
  "This copy can't update itself (it wasn't installed from a package), so new versions are only announced.":
    "Deze Tern kan zichzelf niet bijwerken (hij is niet uit een pakket geïnstalleerd), dus nieuwe versies worden alleen gemeld.",
  Later: "Later",
  "Downloading… {percent}%": "Downloaden… {percent}%",
  "Downloading…": "Downloaden…",

  // Default mail app (Settings › Writing)
  "Mail links": "Maillinks",
  "Tern opens mail links (mailto:) on this computer.": "Tern opent maillinks (mailto:) op deze computer.",
  "Make Tern the default mail app": "Tern de standaard-mailapp maken",
  "Install Tern with its installer to use it for mail links.": "Installeer Tern met het installatieprogramma om het voor maillinks te gebruiken.",
  "Install Tern as a package (.deb, .rpm or Flatpak) to use it for mail links. This copy isn't installed, so your system can't start it for links.":
    "Installeer Tern als pakket (.deb, .rpm of Flatpak) om het voor maillinks te gebruiken. Deze Tern is niet geïnstalleerd, dus je systeem kan hem niet voor links starten.",
  "Choose Tern as the mail app in your system settings (Default applications).":
    "Kies Tern als mailapp in je systeeminstellingen (Standaardtoepassingen).",
  "In Windows Settings, choose Tern for MAILTO and come back.": "Kies in de Windows-instellingen Tern voor MAILTO en kom dan terug.",

  // Rust messages (updates.rs, mailto.rs)
  "could not check for updates": "kan niet op updates controleren",
  "could not download the update": "kan de update niet downloaden",
  "could not install the update": "kan de update niet installeren",
  "no update is ready to install": "er staat geen update klaar om te installeren",
  "could not run xdg-mime": "kan xdg-mime niet uitvoeren",
  "xdg-mime failed": "xdg-mime is mislukt",
  "could not open Settings": "kan Instellingen niet openen",
  "could not open the page": "kan de pagina niet openen",
};
