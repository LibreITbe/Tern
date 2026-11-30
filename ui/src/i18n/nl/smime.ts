// Dutch for S/MIME: Settings › Encryption (SmimePane), the reader's badge and the
// composer's toggles (S/MIME wording), and messages from Rust (src-tauri/src/smime.rs).
export default {
  // Reader badge
  "Signed (expired certificate)": "Ondertekend (verlopen certificaat)",
  "Signed (S/MIME certificate)": "Ondertekend (S/MIME-certificaat)",
  "Signed (unknown certificate authority)": "Ondertekend (onbekende certificaatuitgever)",
  "Can't decrypt: none of your S/MIME certificates can open this message. Import yours in Settings › Encryption.":
    "Kan niet ontsleutelen: geen van je S/MIME-certificaten kan dit bericht openen. Importeer het jouwe in Instellingen › Versleuteling.",
  "The message doesn't include the certificate that signed it, so the signature can't be checked.":
    "Het bericht bevat het certificaat niet waarmee het ondertekend is, dus de handtekening kan niet worden gecontroleerd.",
  "Signed with a certificate for {signer}, issued by {issuer}.": "Ondertekend met een certificaat voor {signer}, uitgegeven door {issuer}.",
  "The signature is valid, but the certificate for {signer} has expired.":
    "De handtekening klopt, maar het certificaat voor {signer} is verlopen.",
  "The signature is valid, but the certificate for {signer} was issued by {issuer}, which this computer doesn't know as a certificate authority. Ask the sender if in doubt.":
    "De handtekening klopt, maar het certificaat voor {signer} is uitgegeven door {issuer}, dat deze computer niet kent als certificaatuitgever. Vraag het bij twijfel na bij de afzender.",
  // Composer
  "There's no S/MIME certificate for {address}. Import one in Settings › Encryption.":
    "Er is geen S/MIME-certificaat voor {address}. Importeer er een in Instellingen › Versleuteling.",
  "No certificate to encrypt to: {addresses}": "Geen certificaat om voor te versleutelen: {addresses}",
  "Signing and encryption method": "Methode voor ondertekenen en versleutelen",
  "Sign with your S/MIME certificate, so recipients can check it's from you and unchanged":
    "Ondertekenen met je S/MIME-certificaat, zodat ontvangers kunnen nagaan dat het van jou komt en ongewijzigd is",
  "Encrypt for the recipients and you (S/MIME). The draft stays on this device.":
    "Versleutelen voor de ontvangers en jezelf (S/MIME). Het concept blijft op dit apparaat.",
  "No certificate for:": "Geen certificaat voor:",
  "Their certificate arrives with a signed message from them.": "Hun certificaat komt mee met een ondertekend bericht van hen.",
  // Settings › Encryption
  "That file is too large for a certificate.": "Dat bestand is te groot voor een certificaat.",
  "Certificate imported. You can now sign, and read mail encrypted to it.":
    "Certificaat geïmporteerd. Je kunt nu ondertekenen en mail lezen die ervoor versleuteld is.",
  Expired: "Verlopen",
  "Known authority": "Bekende uitgever",
  "Unknown authority": "Onbekende uitgever",
  "S/MIME certificates": "S/MIME-certificaten",
  "S/MIME does the same as OpenPGP with a certificate from a certificate provider, as many companies and governments use. Import the .p12 or .pfx file you got from your provider; its private key stays in your system's keyring on this device.":
    "S/MIME doet hetzelfde als OpenPGP, met een certificaat van een certificaatleverancier, zoals veel bedrijven en overheden gebruiken. Importeer het .p12- of .pfx-bestand dat je van je leverancier kreeg; de privésleutel blijft in de sleutelbos van je systeem op dit apparaat.",
  "Your certificates": "Je certificaten",
  "No certificate yet for this account.": "Nog geen certificaat voor dit account.",
  "Valid until {date}": "Geldig tot {date}",
  "Without this certificate's key, mail encrypted to it can't be read on this device. Keep your .p12 file safe if you might need it.":
    "Zonder de sleutel van dit certificaat kan mail die ervoor versleuteld is niet meer gelezen worden op dit apparaat. Bewaar je .p12-bestand als je het nog nodig kunt hebben.",
  "Import your certificate": "Je certificaat importeren",
  "Certificate file (.p12, .pfx)": "Certificaatbestand (.p12, .pfx)",
  "The file's password": "Het wachtwoord van het bestand",
  "Other people's certificates": "Certificaten van anderen",
  "When someone sends you a signed S/MIME message, their certificate is kept here, so you can encrypt to them.":
    "Als iemand je een ondertekend S/MIME-bericht stuurt, wordt hun certificaat hier bewaard, zodat je voor hen kunt versleutelen.",
  "No certificates yet.": "Nog geen certificaten.",
  "issued by {issuer}": "uitgegeven door {issuer}",
  "Import someone's certificate": "Het certificaat van iemand importeren",
  "Certificate file (.cer, .crt, .pem)": "Certificaatbestand (.cer, .crt, .pem)",
  "Certificate imported.": "Certificaat geïmporteerd.",
  "From their signed mail": "Uit hun ondertekende mail",
  // From Rust (translated whole or per ": " part)
  "wrong password": "verkeerd wachtwoord",
  "not a certificate file": "geen certificaatbestand",
  "this certificate isn't for an email address": "dit certificaat is niet voor een e-mailadres",
  "this certificate isn't meant for email": "dit certificaat is niet bedoeld voor e-mail",
  "no email certificate in this file": "geen e-mailcertificaat in dit bestand",
  "no S/MIME certificate for this address": "geen S/MIME-certificaat voor dit adres",
  "your certificate's key is no longer on this computer": "de sleutel van je certificaat staat niet meer op deze computer",
  "no certificate to encrypt to": "geen certificaat om voor te versleutelen",
  "the message can't be checked offline": "het bericht kan offline niet worden gecontroleerd",
  "the encrypted part is missing": "het versleutelde deel ontbreekt",
};
