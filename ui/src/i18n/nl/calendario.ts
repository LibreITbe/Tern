// Dutch for calendar import / export / subscriptions (CalendarView) and
// availability when inviting people (EventEditor), plus the Rust messages
// from calendar_io.rs, feeds.rs and tern-calendar's feed addresses.
export default {
  // CalendarView: summaries
  "{n} event added": "{n} afspraak toegevoegd",
  "{n} events added": "{n} afspraken toegevoegd",
  "{n} updated": "{n} bijgewerkt",
  "{n} already up to date": "{n} al bijgewerkt",
  "{n} removed": "{n} verwijderd",
  "{n} refused by the server": "{n} geweigerd door de server",
  "Saved as {path}": "Opgeslagen als {path}",
  "Refreshing {name}…": "{name} wordt vernieuwd…",
  // CalendarView: menu and sidebar
  "Export…": "Exporteren…",
  "Refresh now": "Nu vernieuwen",
  "Unsubscribe…": "Abonnement opzeggen…",
  "Subscribed: read-only, refreshed every 12 hours": "Abonnement: alleen-lezen, elke 12 uur vernieuwd",
  "More for {name}": "Meer voor {name}",
  "Import events…": "Afspraken importeren…",
  "Subscribe to calendar…": "Abonneren op agenda…",
  // CalendarView: import dialog
  "Import events": "Afspraken importeren",
  "Events from an iCalendar file (.ics). Events that are already in your calendar (the same event ID) are updated, not added twice.":
    "Afspraken uit een iCalendar-bestand (.ics). Afspraken die al in je agenda staan (dezelfde afspraak-ID) worden bijgewerkt, niet dubbel toegevoegd.",
  "Into calendar": "In agenda",
  "Choose another file…": "Ander bestand kiezen…",
  "{n} event": "{n} afspraak",
  "{n} events": "{n} afspraken",
  // CalendarView: subscribe dialog
  "Subscribe to a calendar": "Abonneren op een agenda",
  "Tern checks it for changes every 12 hours. It's kept on your mail server, so your other devices see it too.":
    "Tern kijkt elke 12 uur of er iets veranderd is. De agenda staat op je mailserver, dus je andere apparaten zien hem ook.",
  "Holidays, sports fixtures, someone's public calendar: paste its address (https:// or webcal://). The events are read-only.":
    "Feestdagen, wedstrijdschema's, iemands openbare agenda: plak het adres (https:// of webcal://). De afspraken zijn alleen-lezen.",
  "Calendar address": "Adres van de agenda",
  "Name (optional)": "Naam (optioneel)",
  "The calendar's own name": "De eigen naam van de agenda",
  "Subscribing…": "Abonneren…",
  Subscribe: "Abonneren",
  "Unsubscribe from {name}?": "Abonnement op {name} opzeggen?",
  "The calendar and its events are removed from your mail server, on all your devices.":
    "De agenda en de afspraken erin worden van je mailserver verwijderd, op al je apparaten.",
  // EventEditor: availability
  You: "Jij",
  Availability: "Beschikbaarheid",
  "availability unknown": "beschikbaarheid onbekend",
  "No time in the next two weeks (working hours) when everyone is free.":
    "Geen moment in de komende twee weken (werktijden) waarop iedereen vrij is.",
  "Everyone whose calendar Tern can see is free then.": "Iedereen van wie Tern de agenda kan zien, is dan vrij.",
  "Everyone is free from {time}.": "Iedereen is vrij vanaf {time}.",
  "Use this time": "Dit tijdstip gebruiken",
  "Tern can't see some people's calendars (on other servers, or when your server doesn't let Tern look people up).":
    "Tern kan de agenda van sommige mensen niet zien (op andere servers, of als je server Tern geen mensen laat opzoeken).",
  "Checking availability…": "Beschikbaarheid controleren…",
  // Rust messages (calendar_io.rs, feeds.rs, tern-calendar)
  "this works for your own calendars only": "dit kan alleen met je eigen agenda's",
  "that file is too big to import (more than 10 MB)": "dat bestand is te groot om te importeren (meer dan 10 MB)",
  "that isn't a calendar file (iCalendar, .ics)": "dat is geen agendabestand (iCalendar, .ics)",
  "try again": "probeer het opnieuw",
  "choose the file again": "kies het bestand opnieuw",
  "that calendar is gone": "die agenda bestaat niet meer",
  "you're already subscribed to this calendar": "je bent al op deze agenda geabonneerd",
  "that calendar isn't a subscription": "die agenda is geen abonnement",
  "couldn't download the calendar": "de agenda kon niet worden gedownload",
  "the calendar's server answered": "de server van de agenda antwoordde",
  "that address isn't valid": "dat adres is niet geldig",
  "use an https:// or webcal:// address": "gebruik een adres met https:// of webcal://",
  "the calendar address redirects somewhere Tern won't go": "het adres van de agenda verwijst door naar een plek waar Tern niet heen gaat",
  "there's no calendar at that address (any more)": "op dat adres staat (niet meer) een agenda",
  "that calendar is too big (more than 5 MB)": "die agenda is te groot (meer dan 5 MB)",
  "that address doesn't give a calendar (iCalendar)": "dat adres geeft geen agenda (iCalendar)",
  "enter the calendar's address": "vul het adres van de agenda in",
  "addresses with a user name or password aren't supported": "adressen met een gebruikersnaam of wachtwoord worden niet ondersteund",
};
