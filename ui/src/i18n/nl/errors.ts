// Dutch for error messages from Rust (CommandError / JmapError messages).
// `toCommandError` in api.ts looks a message up whole, otherwise each part
// split on ": " separately, so dynamic details (names, server text) come
// after ": " in Rust and only the fixed parts are listed here.
export default {
  // Talking to the mail server (tern-jmap)
  "wrong username or password": "onjuiste gebruikersnaam of wachtwoord",
  'this account uses two-factor authentication: choose "Browser" on the sign-in screen, or use an app password (create one in your mail server\'s account settings)':
    'dit account gebruikt tweestapsverificatie: kies "Browser" op het inlogscherm, of gebruik een app-wachtwoord (maak er een aan in de accountinstellingen van je mailserver)',
  "could not reach the server": "kan de server niet bereiken",
  "this doesn't look like a JMAP server": "dit lijkt geen JMAP-server te zijn",
  "the server has no mail account for this user": "de server heeft geen mailaccount voor deze gebruiker",
  "server error": "serverfout",
  "the server refused the change": "de server heeft de wijziging geweigerd",
  "the list position was lost": "de positie in de lijst is verloren gegaan",
  "the server can no longer calculate changes since the stored state":
    "de server kan de wijzigingen sinds de opgeslagen status niet meer berekenen",
  "unexpected redirect": "onverwachte doorverwijzing",
  "invalid response": "ongeldig antwoord",
  "response without methodResponses": "antwoord zonder methodResponses",
  "created draft has no id": "aangemaakt concept heeft geen id",
  "created message has no id": "aangemaakt bericht heeft geen id",
  "created mailbox has no id": "aangemaakte map heeft geen id",
  "the signature couldn't be saved": "de handtekening kon niet worden opgeslagen",
  "the draft couldn't be saved": "het concept kon niet worden opgeslagen",
  "the message couldn't be created": "het bericht kon niet worden aangemaakt",
  "the message couldn't be sent": "het bericht kon niet worden verzonden",
  "could not create a folder": "kan geen map maken",
  refused: "geweigerd",
  "a file or folder with that name already exists here": "hier staat al een bestand of map met die naam",
  "the folder isn't empty": "de map is niet leeg",
  "too many files with that name here": "hier staan te veel bestanden met die naam",
  "this server doesn't support filters": "deze server ondersteunt geen filters",
  "Too late": "Te laat",
  "it has already been sent": "het is al verzonden",
  "it has already been sent.": "het is al verzonden.",
  "it wasn't sent, but couldn't go back to Drafts": "het is niet verzonden, maar kon niet terug naar Concepten",
  "Your mail server doesn't allow looking people up, so folders can't be shared from here. An administrator can allow principal queries.":
    "Je mailserver staat het opzoeken van personen niet toe, dus mappen kunnen hier niet worden gedeeld. Een beheerder kan dit toestaan (principal queries).",
  "push connection closed": "pushverbinding verbroken",

  // Local cache and sync
  "local database error": "fout in de lokale database",
  "corrupt cached JSON": "beschadigde JSON in de cache",
  "internal error": "interne fout",
  "store lock poisoned": "interne vergrendeling defect",
  "the draft no longer exists": "het concept bestaat niet meer",
  "add at least one recipient": "voeg minstens één ontvanger toe",
  "the server has no sending identity for this account": "de server heeft geen afzender voor dit account",
  "attachment missing": "bijlage ontbreekt",

  // Signing in, keyring (tern-auth, tern-core)
  "no system keyring is available (on Linux, a Secret Service such as GNOME Keyring or KWallet must be running)":
    "er is geen sleutelhanger van het systeem beschikbaar (op Linux moet een Secret Service zoals GNOME Keyring of KWallet actief zijn)",
  "keyring error": "fout in de sleutelhanger",
  "could not reach the sign-in server": "kan de inlogserver niet bereiken",
  "the sign-in server's configuration is invalid": "de configuratie van de inlogserver is ongeldig",
  "sign-in failed": "inloggen mislukt",
  "sign-in was cancelled in the browser": "inloggen is geannuleerd in de browser",
  "sign-in timed out; please try again": "inloggen duurde te lang; probeer het opnieuw",
  "the sign-in response didn't match this request (possible interference); please try again":
    "het inlogantwoord hoort niet bij dit verzoek (mogelijk is er iets tussengekomen); probeer het opnieuw",
  "your sign-in has expired; please sign in again": "je inlogsessie is verlopen; log opnieuw in",
  "no secure random source": "geen veilige bron van willekeurige getallen",
  "no discovery document": "geen discovery-document",
  "discovery document": "discovery-document",
  "the provider doesn't support PKCE (S256)": "de provider ondersteunt geen PKCE (S256)",
  "the issuer in the discovery document doesn't match": "de issuer in het discovery-document komt niet overeen",
  "the server doesn't support app registration": "de server ondersteunt geen app-registratie",
  "not an OAuth account": "geen OAuth-account",
  "could not open a local port": "kan geen lokale poort openen",
  "no authorization code": "geen autorisatiecode",
  "token response": "tokenantwoord",
  "unknown account; sign in again": "onbekend account; log opnieuw in",
  "not connected to the mail server": "niet verbonden met de mailserver",
  "not a colour": "geen kleur",
  "enter a username": "vul een gebruikersnaam in",
  "enter a password": "vul een wachtwoord in",
  "enter the client ID": "vul de client-ID in",
  "could not open the browser": "kan de browser niet openen",
  "sign-in cancelled": "inloggen geannuleerd",
  "the provider didn't issue a refresh token (for Authentik, allow the offline_access scope)":
    "de provider gaf geen refresh-token (sta bij Authentik de scope offline_access toe)",
  "the saved sign-in is missing from the keyring; sign in again":
    "de opgeslagen inloggegevens ontbreken in de sleutelhanger; log opnieuw in",
  "enter a server address": "vul een serveradres in",
  "not a valid server address": "geen geldig serveradres",
  "only https:// addresses are supported": "alleen https://-adressen worden ondersteund",
  "plain http is only allowed for localhost; use https://": "gewone http mag alleen voor localhost; gebruik https://",
  "server address must not contain a username or password": "het serveradres mag geen gebruikersnaam of wachtwoord bevatten",

  // Mail, writing
  "not a valid email address": "geen geldig e-mailadres",
  "this conversation isn't available offline yet": "dit gesprek is nog niet offline beschikbaar",
  "that isn't possible in a shared folder": "dat kan niet in een gedeelde map",
  "the message no longer exists": "het bericht bestaat niet meer",
  "attachments are larger than 25 MB in total": "de bijlagen zijn samen groter dan 25 MB",
  "can only be moved to another account while online": "kan alleen online naar een ander account worden verplaatst",
  "you're offline: the message is saved as a draft and can be sent once you're connected":
    "je bent offline: het bericht is opgeslagen als concept en wordt verstuurbaar zodra je verbinding hebt",
  "your mail server can't send that far ahead": "je mailserver kan niet zo ver vooruit verzenden",
  "larger than 25 MB": "groter dan 25 MB",
  "images in the message body can be at most 5 MB": "afbeeldingen in het bericht mogen maximaal 5 MB zijn",
  "only PNG, JPEG, GIF and WebP images can be inserted": "alleen PNG-, JPEG-, GIF- en WebP-afbeeldingen kunnen worden ingevoegd",
  "unknown sending address": "onbekend afzenderadres",
  "the signature is too long for the mail server (at most 2 KB including formatting)":
    "de handtekening is te lang voor de mailserver (maximaal 2 KB inclusief opmaak)",
  "no sending address": "geen afzenderadres",

  // Sharing
  "sharing needs a connection to your mail server": "voor delen is een verbinding met je mailserver nodig",
  "enter an email address": "vul een e-mailadres in",
  "no account on this mail server": "geen account op deze mailserver",
  "that's you": "dat ben jij",

  // Contacts
  "give the contact a name or an email address": "geef het contact een naam of een e-mailadres",
  "photos must be PNG, JPEG, GIF or WebP images up to 5 MB":
    "foto's moeten PNG-, JPEG-, GIF- of WebP-afbeeldingen van maximaal 5 MB zijn",

  // Calendar
  "your calendar is stored on your mail server: connect to change it":
    "je agenda staat op je mailserver: maak verbinding om hem te wijzigen",
  "that event is gone": "die afspraak bestaat niet meer",
  "give the event a title": "geef de afspraak een titel",
  "the start time isn't valid": "de begintijd is ongeldig",
  "the event ends before it starts": "de afspraak eindigt voordat hij begint",
  "there's no calendar to add it to": "er is geen agenda om hem aan toe te voegen",
  "you aren't invited to this event": "je bent niet uitgenodigd voor deze afspraak",
  "no event in this invitation": "geen afspraak in deze uitnodiging",
  "give the task a name": "geef de taak een naam",
  "there's no calendar for tasks": "er is geen agenda voor taken",

  // Files
  "your files are stored on your mail server: connect to change or download them":
    "je bestanden staan op je mailserver: maak verbinding om ze te wijzigen of te downloaden",
  "larger than the server allows": "groter dan de server toestaat",
  "a folder can't be moved into itself": "een map kan niet in zichzelf worden verplaatst",
  "that file is gone": "dat bestand bestaat niet meer",
  "attachments can be at most 25 MB in total": "bijlagen mogen samen maximaal 25 MB zijn",
  "give it a name": "geef het een naam",
  "not allowed as a name": "niet toegestaan als naam",
  "names can't contain this character": "namen mogen dit teken niet bevatten",
  "that name is too long": "die naam is te lang",

  // Filters and out of office ("Out of office" itself is in settings.ts)
  "filters and the out-of-office reply are stored on your mail server: connect to change them":
    "filters en het afwezigheidsbericht staan op je mailserver: maak verbinding om ze te wijzigen",
  "add a condition": "voeg een voorwaarde toe",
  "choose what to do": "kies wat er moet gebeuren",
  "choose a folder": "kies een map",
  "write the reply text": "schrijf de tekst van het antwoord",
  "not a date (YYYY-MM-DD)": "geen datum (JJJJ-MM-DD)",
  "the last day is before the first": "de laatste dag ligt voor de eerste",
  // Mail folders (src-tauri folders.rs, tern-jmap folders.rs)
  "folders are changed on your mail server: connect to change them":
    "mappen worden op je mailserver gewijzigd: maak verbinding om ze te wijzigen",
  "you aren't allowed to change this folder": "je mag deze map niet wijzigen",
  "a folder with that name already exists here": "hier staat al een map met die naam",
  "that folder no longer exists": "die map bestaat niet meer",
  "the folder has subfolders": "de map heeft submappen",
  "could not change the folder": "kon de map niet wijzigen",
  "could not mark the mail as read": "kon de mail niet als gelezen markeren",
} satisfies Record<string, string>;
