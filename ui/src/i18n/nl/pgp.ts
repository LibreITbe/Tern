// Dutch for OpenPGP: Settings › Security (EncryptionPane), the passphrase
// dialog, the reader's badge (PgpBadge), the composer's toggles (PgpToggles)
// and messages from Rust (src-tauri/src/pgp.rs, tern-pgp).
export default {
  Encryption: "Versleuteling",
  Security: "Beveiliging",
  // EncryptionPane
  "The passphrases don't match.": "De wachtzinnen komen niet overeen.",
  "Your key was created. Back up the private key somewhere safe: without it, encrypted mail can't be read.":
    "Je sleutel is gemaakt. Bewaar een reservekopie van de privésleutel op een veilige plek: zonder die sleutel is versleutelde mail niet te lezen.",
  "That file is too large for a key.": "Dat bestand is te groot voor een sleutel.",
  "Your key was imported.": "Je sleutel is geïmporteerd.",
  "Key imported for {addresses}.": "Sleutel geïmporteerd voor {addresses}.",
  "Found a key for {address}. Compare its fingerprint with them before you mark it verified.":
    "Sleutel gevonden voor {address}. Vergelijk de vingerafdruk met die persoon voordat je hem als geverifieerd markeert.",
  "Your public key is on the clipboard.": "Je openbare sleutel staat op het klembord.",
  "No key yet for this account.": "Nog geen sleutel voor dit account.",
  "Private key missing": "Privésleutel ontbreekt",
  Unlocked: "Ontgrendeld",
  "Passphrase protected": "Beveiligd met wachtzin",
  "Expires {date}": "Verloopt op {date}",
  "Export public key…": "Openbare sleutel exporteren…",
  "Copy public key": "Openbare sleutel kopiëren",
  "Back up private key…": "Reservekopie van privésleutel…",
  Unlock: "Ontgrendelen",
  "Delete for good": "Definitief verwijderen",
  "Without this key, mail encrypted to it can't be read anymore. Back it up first if you might need it.":
    "Zonder deze sleutel is mail die ermee versleuteld is niet meer te lezen. Maak eerst een reservekopie als je hem misschien nog nodig hebt.",
  "Create a key": "Een sleutel maken",
  For: "Voor",
  Type: "Soort",
  "Ed25519 / Cv25519 (recommended)": "Ed25519 / Cv25519 (aanbevolen)",
  "RSA 4096 (for old software)": "RSA 4096 (voor oude software)",
  "Passphrase (optional)": "Wachtzin (optioneel)",
  "Repeat passphrase": "Wachtzin herhalen",
  "A passphrase protects the key if someone gets hold of it; Tern then asks for it when it's needed.":
    "Een wachtzin beschermt de sleutel als iemand hem in handen krijgt; Tern vraagt erom wanneer hij nodig is.",
  "Create key": "Sleutel maken",
  "Import a private key…": "Een privésleutel importeren…",
  "Import your private key": "Je privésleutel importeren",
  "Key file (.asc)": "Sleutelbestand (.asc)",
  "Private key": "Privésleutel",
  Passphrase: "Wachtzin",
  "The address in the key": "Het adres in de sleutel",
  "Attach my public key to messages I send (Autocrypt), so others can write to me encrypted":
    "Mijn openbare sleutel meesturen met berichten (Autocrypt), zodat anderen me versleuteld kunnen schrijven",
  "Passphrases forgotten.": "Wachtzinnen vergeten.",
  "Forget passphrases now": "Wachtzinnen nu vergeten",
  "Encryption on the server": "Versleuteling op de server",
  "On: new mail is stored encrypted with key {fingerprint}.": "Aan: nieuwe mail wordt versleuteld opgeslagen met sleutel {fingerprint}.",
  "Encryption on the server is off. Mail stored encrypted stays encrypted.":
    "Versleuteling op de server staat uit. Versleuteld opgeslagen mail blijft versleuteld.",
  "Turn off": "Uitzetten",
  "Create or import a key first.": "Maak of importeer eerst een sleutel.",
  Key: "Sleutel",
  "New mail will be stored encrypted.": "Nieuwe mail wordt versleuteld opgeslagen.",
  "Encrypt mail stored on the server with this key": "Mail op de server versleuteld opslaan met deze sleutel",
  "Keep a backup of the private key: if it's lost, mail stored this way can't be read by anyone.":
    "Bewaar een reservekopie van de privésleutel: als die verloren gaat, kan niemand de zo opgeslagen mail nog lezen.",
  "Keys come from their mail (Autocrypt), from their domain when you look one up, or from a file. Compare the fingerprint with the person (in person or by phone) before you mark a key verified.":
    "Sleutels komen uit hun mail (Autocrypt), van hun domein als je er een opzoekt, of uit een bestand. Vergelijk de vingerafdruk met de persoon (persoonlijk of telefonisch) voordat je een sleutel als geverifieerd markeert.",
  "No keys yet.": "Nog geen sleutels.",
  "Can't be used to encrypt": "Niet bruikbaar om te versleutelen",
  "This key changed (it was {fingerprint}). If you didn't expect that, check with them.":
    "Deze sleutel is gewijzigd (het was {fingerprint}). Als je dat niet verwachtte, vraag het dan na.",
  "Their mail carried a different key: {fingerprint}. Your verified key is still used.":
    "Hun mail bevatte een andere sleutel: {fingerprint}. Je geverifieerde sleutel wordt nog gebruikt.",
  "Use the new key": "De nieuwe sleutel gebruiken",
  "Keep mine": "De mijne houden",
  "I compared the fingerprint: verified": "Ik heb de vingerafdruk vergeleken: geverifieerd",
  "Look up a key": "Een sleutel opzoeken",
  "Asks the person's mail domain for their published key (Web Key Directory). Only when you click: it tells that domain whose key you looked for.":
    "Vraagt het maildomein van de persoon om diens gepubliceerde sleutel (Web Key Directory). Alleen als je klikt: dat domein ziet dan wiens sleutel je zocht.",
  "Email address to look up": "E-mailadres om op te zoeken",
  "Look up key": "Sleutel opzoeken",
  "Import someone's public key": "De openbare sleutel van iemand importeren",
  "Public key": "Openbare sleutel",
  Imported: "Geïmporteerd",
  "From their mail (Autocrypt)": "Uit hun mail (Autocrypt)",
  "From their domain (WKD)": "Van hun domein (WKD)",
  // PassphraseDialog
  "Passphrase for your key": "Wachtzin voor je sleutel",
  "Remember until Tern closes": "Onthouden tot Tern sluit",
  "Tern never saves your passphrase. It is kept in memory only.": "Tern slaat je wachtzin nooit op. Hij blijft alleen in het geheugen.",
  // PgpBadge
  "Bad signature": "Ongeldige handtekening",
  "Signed with an unknown key": "Ondertekend met een onbekende sleutel",
  "Signed by {signer}, not the sender": "Ondertekend door {signer}, niet door de afzender",
  "Signed (verified key)": "Ondertekend (geverifieerde sleutel)",
  "Signed (unverified key)": "Ondertekend (niet-geverifieerde sleutel)",
  "Encrypted on your server": "Versleuteld op je server",
  Encrypted: "Versleuteld",
  "Enter your passphrase to read this message.": "Voer je wachtzin in om dit bericht te lezen.",
  "Can't decrypt: none of your keys can open this message.": "Kan niet ontsleutelen: geen van je sleutels kan dit bericht openen.",
  "Couldn't open the encryption: {reason}": "De versleuteling kon niet worden geopend: {reason}",
  "The message was changed after it was signed, or the signature is broken. Don't trust its contents.":
    "Het bericht is na het ondertekenen gewijzigd, of de handtekening is beschadigd. Vertrouw de inhoud niet.",
  "You don't have the key that signed this message. Import it in Settings › Security to check the signature.":
    "Je hebt de sleutel niet waarmee dit bericht is ondertekend. Importeer hem in Instellingen › Beveiliging om de handtekening te controleren.",
  "Signed with the key you verified for {signer}.": "Ondertekend met de sleutel die je voor {signer} hebt geverifieerd.",
  "The signature is valid, but you haven't confirmed that the key really belongs to {signer}. Compare the fingerprint with them (in person or by phone), then mark it verified.":
    "De handtekening is geldig, maar je hebt nog niet bevestigd dat de sleutel echt van {signer} is. Vergelijk de vingerafdruk met die persoon (persoonlijk of telefonisch) en markeer hem dan als geverifieerd.",
  Fingerprint: "Vingerafdruk",
  "Mark key as verified": "Sleutel als geverifieerd markeren",
  "This message is encrypted to your key.": "Dit bericht is versleuteld voor jouw sleutel.",
  // PgpToggles
  "There's no OpenPGP key for {address}. Create or import one in Settings › Security.":
    "Er is geen OpenPGP-sleutel voor {address}. Maak of importeer er een in Instellingen › Beveiliging.",
  "No key to encrypt to: {addresses}": "Geen sleutel om voor te versleutelen: {addresses}",
  "Sign with your OpenPGP key, so recipients can check it's from you and unchanged":
    "Ondertekenen met je OpenPGP-sleutel, zodat ontvangers kunnen controleren dat het van jou komt en ongewijzigd is",
  Sign: "Ondertekenen",
  "Encrypt for the recipients and you (OpenPGP). The draft stays on this device.":
    "Versleutelen voor de ontvangers en jezelf (OpenPGP). Het concept blijft op dit apparaat.",
  "Add recipients to encrypt": "Voeg ontvangers toe om te versleutelen",
  Encrypt: "Versleutelen",
  "No key for:": "Geen sleutel voor:",
  "Ask {domain} for this person's published key": "{domain} vragen om de gepubliceerde sleutel van deze persoon",
  "Looking…": "Zoeken…",
  "The key changed recently for: {addresses}": "De sleutel is onlangs gewijzigd voor: {addresses}",
  "Your key signs the message.": "Je sleutel ondertekent het bericht.",
  // From Rust (translated whole or per ": " part)
  "wrong passphrase": "verkeerde wachtzin",
  "your key needs its passphrase": "je sleutel heeft zijn wachtzin nodig",
  "no key to encrypt to": "geen sleutel om voor te versleutelen",
  "no OpenPGP key for this address": "geen OpenPGP-sleutel voor dit adres",
  "this key is protected: enter its passphrase": "deze sleutel is beveiligd: voer de wachtzin in",
  "the key has no email address": "de sleutel heeft geen e-mailadres",
  "this key is no longer on this computer": "deze sleutel staat niet meer op deze computer",
  "your key is no longer on this computer": "je sleutel staat niet meer op deze computer",
  "not an address to look up": "geen adres om op te zoeken",
  "no key published for this address": "geen sleutel gepubliceerd voor dit adres",
  "choose a sending address": "kies een afzenderadres",
  "parts of an encrypted message can only be saved to this computer":
    "delen van een versleuteld bericht kunnen alleen op deze computer worden opgeslagen",
  "your mail server doesn't offer encryption at rest": "je mailserver biedt geen versleuteling van opgeslagen mail",
  "this is a private key: import it as your own key": "dit is een privésleutel: importeer hem als je eigen sleutel",
  "no public key found": "geen openbare sleutel gevonden",
  "that key is too large": "die sleutel is te groot",
  "not a usable OpenPGP key": "geen bruikbare OpenPGP-sleutel",
  "not a usable OpenPGP private key": "geen bruikbare OpenPGP-privésleutel",
  "the encrypted part isn't available offline": "het versleutelde deel is offline niet beschikbaar",
  "the signature can't be checked offline": "de handtekening kan offline niet worden gecontroleerd",
  "none of your keys can open this message": "geen van je sleutels kan dit bericht openen",
  // Settings › Security: the two standards
  "Signing and encrypting mail": "Mail ondertekenen en versleutelen",
  "Signing shows recipients that a message really comes from you and wasn't changed; encrypting makes sure only the recipients can read it. There are two standards for this, and they don't work together: use the one the people you write to use. You can set up both; the composer then lets you choose per message.":
    "Ondertekenen toont ontvangers dat een bericht echt van jou komt en niet gewijzigd is; versleutelen zorgt dat alleen de ontvangers het kunnen lezen. Daar bestaan twee standaarden voor, en die werken niet met elkaar samen: gebruik de standaard die de mensen gebruiken aan wie je schrijft. Je kunt ze allebei instellen; bij het schrijven kies je dan per bericht.",
  "Sign new messages by default (with OpenPGP or S/MIME, whichever the sender has)":
    "Nieuwe berichten standaard ondertekenen (met OpenPGP of S/MIME, wat de afzender heeft)",
  Standard: "Standaard",
  "Keys you make yourself, free. Used by Thunderbird, Proton Mail, GnuPG and many privacy-minded people.":
    "Sleutels die je zelf maakt, gratis. Gebruikt door Thunderbird, Proton Mail, GnuPG en veel privacybewuste mensen.",
  "A certificate from a certificate provider. Used by many companies and governments, Outlook and Apple Mail.":
    "Een certificaat van een certificaatleverancier. Gebruikt door veel bedrijven en overheden, Outlook en Apple Mail.",
  "{n} key": "{n} sleutel",
  "{n} keys": "{n} sleutels",
  "{n} certificate": "{n} certificaat",
  "{n} certificates": "{n} certificaten",
  "Not set up": "Niet ingesteld",
  "Create a key here (or import one you already have). Your private key stays in your system's keyring on this device; give people your public key, or let Tern attach it to your mail.":
    "Maak hier een sleutel (of importeer er een die je al hebt). Je privésleutel blijft in de sleutelbos van je systeem op dit apparaat; geef mensen je openbare sleutel, of laat Tern hem aan je mail toevoegen.",
  "Your OpenPGP keys": "Je OpenPGP-sleutels",
  "Other people's OpenPGP keys": "OpenPGP-sleutels van anderen",
  "OpenPGP options": "OpenPGP-opties",
  "Your mail server can encrypt every message it receives with your OpenPGP public key before storing it. Then only apps with your private key can read your stored mail, and the server can't search its contents. Mail already stored stays as it is.":
    "Je mailserver kan elk bericht dat binnenkomt met je openbare OpenPGP-sleutel versleutelen voordat het wordt opgeslagen. Dan kunnen alleen apps met je privésleutel je opgeslagen mail lezen, en kan de server de inhoud niet doorzoeken. Mail die al is opgeslagen blijft zoals hij is.",
  "Your password, two-step verification and app passwords are on the {page} page.":
    "Je wachtwoord, tweestapsverificatie en app-wachtwoorden staan op de pagina {page}.",
};
