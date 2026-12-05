// Nederlandse inhoud van de website. Zelfde vorm als en.mjs.
import { home, features } from "./nl-tour.mjs";

export default {
  lang: "nl",
  dir: "nl/",
  name: "Nederlands",
  meta: {
    description:
      "Tern is een snel, privé mailprogramma voor Linux, Windows en Android, gemaakt voor Stalwart en JMAP: mail, agenda, contacten en bestanden in één app.",
  },
  android: {
    title: "Tern voor Android: je mail, agenda en contacten op je telefoon",
  },
  nav: {
    features: "Functies",
    android: "Android",
    stalwart: "Stalwart",
    privacy: "Privacy",
    faq: "Vragen",
    about: "Over",
    download: "Downloaden",
    language: "English",
    skip: "Naar de inhoud",
    github: "Tern op GitHub",
    menu: "Menu",
    zoom: "Vergrote schermafbeelding",
    close: "Sluiten",
    prev: "Vorige",
    next: "Volgende",
  },
  footer: {
    tagline: "Een mailprogramma voor Stalwart, op je computer en je telefoon. Vrije software, GPL-3.0-or-later.",
    source: "Broncode",
    releases: "Versies",
    issues: "Probleem melden",
    made: "Gemaakt in België door LibreIT.",
    shots: "Schermafbeeldingen tonen voorbeeldgegevens op een testserver.",
  },
  home,
  features,
  download: {
    get: "Downloaden",
    title: "Downloaden — Tern",
    heading: "Tern downloaden",
    lead: "Tern is gratis. Kies het pakket voor je systeem; elke versie staat met toelichting op GitHub.",
    latest: "Nieuwste versie op GitHub",
    linux: {
      title: "Linux",
      items: [
        ["AppImage", "Werkt op de meeste distributies zonder installatie. Tern biedt aan zichzelf aan je menu toe te voegen."],
        [".deb", "Voor Debian, Ubuntu en afgeleiden."],
        [".rpm", "Voor Fedora, openSUSE en afgeleiden."],
        ["Flatpak", "Een afgeschermde bundel, voor systemen die Flatpak verkiezen."],
      ],
    },
    windows: {
      title: "Windows 10 en 11",
      items: [
        ["Installatie (.exe)", "Installeert alleen voor jou, zonder beheerdersrechten."],
        ["MSI", "Installeert voor alle gebruikers; voor bedrijven en uitrolsoftware."],
      ],
    },
    android: {
      title: "Android",
      items: [["APK", "Voor telefoons en tablets met Android 8 of nieuwer (64-bit). Je browser of bestandsbeheer vraagt één keer of het apps mag installeren."]],
      note: 'Updates: installeer een nieuwe APK over de oude, of laat <a href="https://github.com/ImranR98/Obtainium">Obtainium</a> (een gratis app) de versies van Tern op GitHub volgen en elke update aanbieden. Tern voor Android is nieuw: laat ons op GitHub weten wat werkt en wat niet.',
    },
    updates: {
      title: "Updates",
      text: "Tern zoekt om de paar uur naar updates en installeert ze wanneer je herstart. Updates zijn ondertekend; Tern weigert een update die dat niet is. Uitzetten kan in Instellingen › Systeem.",
    },
    need: {
      title: "Wat je nodig hebt",
      text: "Een account op een Stalwart-mailserver (versie 1.2 of nieuwer). Meld je aan met je adres en wachtwoord, een app-wachtwoord of via je browser (OAuth, ook met tweestapsverificatie).",
    },
    source: {
      title: "Zelf bouwen",
      text: "Tern is geschreven in Rust en Svelte. In de README staat hoe je het zelf bouwt.",
      link: "Bouwen vanuit de broncode",
    },
  },
  stalwart: {
    title: "Stalwart en JMAP — Tern",
    heading: "Gemaakt voor Stalwart",
    lead: "Tern probeert niet elke mailserver te ondersteunen. Het doet één ding goed: het beste programma voor Stalwart zijn.",
    blocks: [
      {
        title: "Wat is Stalwart?",
        text: "Stalwart is een moderne, open-source mailserver, geschreven in Rust. Eén programma doet mail (SMTP, IMAP, JMAP), agenda's, contacten, bestanden, spamfilter en meer. Je kunt hem zelf draaien of laten hosten.",
      },
      {
        title: "Waarom JMAP?",
        text: "JMAP is de moderne standaard voor mail, agenda's en contacten. In plaats van het tientallen jaren oude IMAP en SMTP doet één efficiënt protocol over HTTPS alles: alleen ophalen wat veranderde, wijzigingen meteen doorsturen en veel acties in één verzoek bundelen. Daardoor is Tern snel.",
      },
      {
        title: "Alles op je server",
        text: "Handtekeningen, filters, afwezigheidsbericht, labels, sjablonen, notities en zelfs de instellingen van Tern staan op je Stalwart-server, met standaard JMAP en Sieve. Webmail en andere apps zien hetzelfde, en een nieuwe computer is in een minuut klaar.",
      },
      {
        title: "Werkt samen met Bulwark Webmail",
        text: "Bulwark is een webmail voor Stalwart die ook JMAP spreekt. Gebruik Tern op je computer en Bulwark in de browser: ze delen dezelfde mappen, afzenderadressen en handtekeningen, contacten en agenda's, omdat beide ze op je server bewaren. Een handtekening die je in Bulwark aanpast, staat binnen enkele seconden in de opsteller van Tern, en omgekeerd.",
      },
    ],
    uses: {
      title: "Wat Tern gebruikt",
      items: [
        ["Mail", "mappen, gesprekken, zoeken, versturen, verzenden ongedaan maken en later versturen, leesbevestigingen"],
        ["Agenda's", "afspraken, uitnodigingen, beschikbaarheid, gedeelde agenda's, taken"],
        ["Contacten", "adresboeken, groepen, vCard-import"],
        ["Bestanden", "bladeren, uploaden, instellingen, notities, facturen"],
        ["Sieve", "filters, afwezigheid, de Screener, afgeschermde adressen"],
        ["Delen", "gedeelde mappen en agenda's, teampostvak"],
        ["Push", "directe updates via EventSource"],
        ["Quota", "opslaggebruik per account"],
      ],
    },
    admin: {
      title: "Tips voor beheerders",
      items: [
        "Accounts met tweestapsverificatie melden zich aan via de aanmeldpagina van Stalwart zelf (OAuth), of met een app-wachtwoord.",
        "Om mappen te delen op adres, sta adresboekopzoekingen toe in de deelinstellingen van Stalwart; anders kunnen mensen niet worden opgezocht.",
        "Stel per account een schijfquotum in en Tern toont een opslagbalk.",
        "Beheerders zien de gezondheid van hun server in Tern: certificaat, DNS-records, wachtrij en rapporten.",
      ],
    },
    other: "Andere JMAP-servers werken misschien, maar worden niet getest. Tern ondersteunt geen IMAP of POP.",
  },
  privacy: {
    title: "Privacy — Tern",
    heading: "Privacy",
    lead: "Tern is gemaakt door mensen die hun eigen mailserver draaien. Kort gezegd: je mail blijft tussen jou en je server.",
    blocks: [
      {
        title: "Geen telemetrie, geen account bij ons",
        text: "Tern verzamelt geen gebruiksgegevens, crashrapporten of statistieken, en heeft geen eigen account of clouddienst. Wij weten niet wie Tern gebruikt.",
      },
      {
        title: "Waarmee Tern verbinding maakt",
        list: [
          "<strong>Je mailserver.</strong> Daar staan je mail, agenda, contacten en bestanden.",
          "<strong>GitHub</strong>, om naar updates te zoeken (uit te zetten in Instellingen › Systeem).",
          "<strong>Afbeeldingen in mail</strong>, alleen als je ze toestaat voor een bericht of afzender. Bekende trackers worden nooit geladen.",
          "<strong>Gravatar</strong>, alleen als je het aanzet, en alleen voor mensen aan wie je schreef of die in je contacten staan.",
          "<strong>Een DNS-dienst naar keuze</strong>, alleen als je op de serverpagina op \"DNS controleren\" klikt.",
          "<strong>Sleutelmappen (WKD)</strong>, alleen als je iemands OpenPGP-sleutel opzoekt.",
        ],
      },
      {
        title: "Op je computer",
        text: "Tern bewaart een kopie van je mail in een lokale database, zodat het offline werkt. Wachtwoorden en tokens gaan naar de sleutelbos van je systeem (Secret Service op Linux, Referentiebeheer op Windows), nooit naar een bestand. Ontsleutelde OpenPGP- en S/MIME-berichten blijven alleen in het geheugen.",
      },
      {
        title: "Veilig met onbetrouwbare mail",
        text: "Elk bericht wordt opgeschoond voor het getoond wordt, scripts draaien nooit en het berichtkader heeft geen toegang tot de app. Links openen in je browser; bijlagen worden bewaard, nooit uitgevoerd.",
      },
      {
        title: "Deze website",
        text: "Deze site heeft geen cookies, geen statistieken en geen externe lettertypes of scripts; één klein eigen script vergroot de schermafbeeldingen, wisselt de stijlen en zorgt voor wat rustige beweging (uit als je systeem om minder beweging vraagt). Ze staat op GitHub Pages, dat gewone serverlogs bijhoudt.",
      },
    ],
  },
  faq: {
    title: "Vragen — Tern",
    heading: "Vragen en antwoorden",
    items: [
      ["Werkt Tern met Gmail, Outlook of mijn provider?", "Nee. Tern spreekt alleen JMAP en is gemaakt voor Stalwart. Als je provider Stalwart gebruikt, werkt het. IMAP en POP worden bewust niet ondersteund."],
      ["Kan ik Tern samen met Bulwark Webmail gebruiken?", "Ja. Tern en Bulwark bewaren allebei alles op je Stalwart-server met JMAP, dus mappen, afzenderadressen, handtekeningen, contacten en agenda's zijn in beide hetzelfde. Een wijziging in de ene zie je meteen in de andere."],
      ["Is Tern gratis?", "Ja. Tern is vrije software onder de licentie GPL-3.0-or-later. Je mag het gebruiken, de code lezen en aanpassen."],
      ["Werkt het op macOS of iPhone?", "Nog niet. Tern is gemaakt voor Linux, Windows en Android. Versies voor macOS en iPhone komen misschien later."],
      ["Mijn account gebruikt tweestapsverificatie. Kan ik aanmelden?", "Ja: kies aanmelden via de browser. Je vult je code in op de eigen pagina van je server. Je kunt ook een app-wachtwoord maken in Stalwart (of in Tern, Instellingen › Accounts) en dat gebruiken."],
      ["Werkt Tern offline?", "Ja. Alles wat je opende blijft op je computer. Je kunt lezen, zoeken, archiveren, verwijderen en schrijven; Tern stuurt je wijzigingen door zodra je weer online bent. Versturen zelf vraagt een verbinding."],
      ["Waar staan mijn instellingen?", "Op je eigen server, in een verborgen map .tern in je Bestanden, zodat je andere computers ze oppikken. Uitzetten kan in Instellingen › Accounts."],
      ["Kan ik meerdere accounts gebruiken?", "Ja, zoveel je wilt, ook op verschillende servers. Ze staan naast elkaar en Alle inboxen voegt ze samen."],
      ["Is mijn mail versleuteld?", "De verbinding met je server altijd. Voor end-to-end-versleuteling ondersteunt Tern OpenPGP en S/MIME. Stalwart kan je bewaarde mail ook versleutelen met je eigen sleutel; Tern kan dat voor je aanzetten."],
      ["Kan ik mijn oude mail importeren?", "Ja. Tern importeert mbox-bestanden, het formaat dat Thunderbird en veel andere programma's exporteren, en kan mappen exporteren als mbox of als volledige back-up."],
      ["Hoe meld ik een probleem of vraag ik een functie?", "Open een issue op GitHub. Vermeld je versie van Tern en je systeem, en stuur nooit wachtwoorden of privémail mee."],
    ],
  },
  about: {
    title: "Over — Tern",
    heading: "Over Tern",
    blocks: [
      {
        title: "Waarom Tern?",
        text: "We draaien onze eigen mail op Stalwart en wilden een programma dat alles gebruikt wat Stalwart kan: snel als een echte app, rustig als een goed notitieboek en privé zonder moeite. Tern is het resultaat.",
      },
      {
        title: "De naam",
        text: "Een stern (in het Engels \"tern\") is een zeevogel die verder vliegt dan bijna elke andere: de noordse stern vliegt elk jaar van pool tot pool. Licht, snel en overal thuis, en dat willen we ook voor je mail.",
      },
      {
        title: "Wie het maakt",
        text: "Tern wordt gemaakt door LibreIT in België.",
      },
      {
        title: "Open source",
        text: "Tern is vrije software onder de GNU General Public License, versie 3 of later. De broncode, issues en versies staan op GitHub. Bijdragen zijn welkom.",
      },
    ],
    contact: "Vragen? Open een issue op GitHub of ga naar libreit.be.",
  },
};
