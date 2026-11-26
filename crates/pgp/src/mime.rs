//! MIME for PGP messages: building the RFC 5322 message Tern sends itself
//! (the server can't build a PGP/MIME message from a body structure, RFC
//! 3156), and a small reader for what comes out of a decrypted message or a
//! multipart/signed one (headers, multiparts, transfer encodings, charsets).
//!
//! Everything built is 7-bit with CRLF line ends, as RFC 3156 requires for
//! signed content: text is quoted-printable (lines starting with "From " or
//! "-" encoded too), everything else base64.

use base64::Engine as _;
use tern_core::Address;

const B64: base64::engine::GeneralPurpose = base64::engine::general_purpose::STANDARD;

/// A part of the outgoing content: an inline image (with Content-ID) or an attachment.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Leaf {
    pub mime_type: String,
    pub name: Option<String>,
    /// Content-ID without `<>`.
    pub cid: Option<String>,
    pub data: Vec<u8>,
}

/// What goes into the message headers.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Envelope {
    pub from: Option<Address>,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub subject: String,
    /// Without `<>`.
    pub message_id: String,
    pub in_reply_to: Vec<String>,
    pub references: Vec<String>,
    /// Unix seconds.
    pub date: i64,
    /// More headers, values already folded/encoded as needed (e.g. Autocrypt,
    /// Disposition-Notification-To).
    pub extra: Vec<(String, String)>,
}

fn boundary() -> String {
    format!(
        "=_tern_{:016x}{:016x}",
        rand::random::<u64>(),
        rand::random::<u64>()
    )
}

// --- encoding -------------------------------------------------------------

/// Normalise line ends to CRLF.
pub fn crlf(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len() + data.len() / 32);
    let mut prev = 0u8;
    for &b in data {
        if b == b'\n' && prev != b'\r' {
            out.push(b'\r');
        }
        out.push(b);
        prev = b;
    }
    out
}

/// Quoted-printable (RFC 2045 §6.7) of text, hard line breaks as CRLF.
pub fn quoted_printable(text: &str) -> String {
    let text = text.replace("\r\n", "\n").replace('\r', "\n");
    let mut out = String::with_capacity(text.len() + text.len() / 8);
    for (n, line) in text.split('\n').enumerate() {
        if n > 0 {
            out.push_str("\r\n");
        }
        let bytes = line.as_bytes();
        let mut col = 0;
        for (i, &b) in bytes.iter().enumerate() {
            let last = i + 1 == bytes.len();
            let at_start = col == 0;
            let encode = !(b == b' ' || b == b'\t' || (33..=126).contains(&b))
                || b == b'='
                || ((b == b' ' || b == b'\t') && last)
                // Keep signed text safe from "From " mangling and dash-escaping.
                || (at_start && b == b'-')
                || (at_start && b == b'F' && bytes[i..].starts_with(b"From "))
                || (at_start && b == b'.');
            let piece = if encode {
                format!("={b:02X}")
            } else {
                (b as char).to_string()
            };
            // Soft line break: keep lines at most 76 characters (incl. "=").
            if col + piece.len() > 75 {
                out.push_str("=\r\n");
                col = 0;
                if !encode && (b == b'-' || b == b'.' || bytes[i..].starts_with(b"From ")) {
                    let p = format!("={b:02X}");
                    col += p.len();
                    out.push_str(&p);
                    continue;
                }
            }
            col += piece.len();
            out.push_str(&piece);
        }
    }
    out
}

/// Base64 in lines of 76.
pub fn base64_lines(data: &[u8]) -> String {
    let enc = B64.encode(data);
    let mut out = String::with_capacity(enc.len() + enc.len() / 38);
    for (i, chunk) in enc.as_bytes().chunks(76).enumerate() {
        if i > 0 {
            out.push_str("\r\n");
        }
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
    }
    out
}

/// An RFC 2047 encoded word for non-ASCII header text; ASCII stays as is.
pub fn encode_word(text: &str) -> String {
    if text.is_ascii() && !text.contains("=?") && !text.contains(['\r', '\n']) {
        return text.to_owned();
    }
    // Encoded words are at most 75 characters: split the text (on char
    // boundaries) into chunks of at most 45 bytes.
    let mut words = Vec::new();
    let mut chunk = String::new();
    for c in text.chars().filter(|c| !matches!(c, '\r' | '\n')) {
        if chunk.len() + c.len_utf8() > 45 {
            words.push(format!("=?utf-8?B?{}?=", B64.encode(&chunk)));
            chunk.clear();
        }
        chunk.push(c);
    }
    if !chunk.is_empty() {
        words.push(format!("=?utf-8?B?{}?=", B64.encode(&chunk)));
    }
    words.join("\r\n ")
}

fn quote_param(value: &str) -> String {
    if value.is_ascii() {
        format!(
            "\"{}\"",
            value
                .replace(['\r', '\n'], "")
                .replace('\\', "\\\\")
                .replace('"', "\\\"")
        )
    } else {
        format!("\"{}\"", encode_word(value))
    }
}

/// `"Name" <addr>` (name encoded when needed).
pub fn format_address(a: &Address) -> String {
    let email = a.email.replace(['\r', '\n', '<', '>', ',', ' '], "");
    match a.name.as_deref().map(str::trim).filter(|n| !n.is_empty()) {
        Some(name) if name.is_ascii() => format!("{} <{email}>", quote_param(name)),
        Some(name) => format!("{} <{email}>", encode_word(name)),
        None => format!("<{email}>"),
    }
}

/// An address list, folded so lines stay short.
fn address_list(list: &[Address]) -> String {
    list.iter()
        .map(format_address)
        .collect::<Vec<_>>()
        .join(",\r\n ")
}

fn ids(list: &[String]) -> String {
    list.iter()
        .map(|i| format!("<{}>", i.trim_matches(['<', '>']).replace(['\r', '\n'], "")))
        .collect::<Vec<_>>()
        .join("\r\n ")
}

/// RFC 5322 date (UTC) for unix seconds.
pub fn rfc2822_date(secs: i64) -> String {
    let days = secs.div_euclid(86_400);
    let rem = secs.rem_euclid(86_400);
    let (h, m, s) = (rem / 3600, (rem % 3600) / 60, rem % 60);
    // Civil from days (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + i64::from(month <= 2);
    const DAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
    const MONTHS: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    format!(
        "{}, {d} {} {year} {h:02}:{m:02}:{s:02} +0000",
        DAYS[days.rem_euclid(7) as usize],
        MONTHS[(month - 1) as usize]
    )
}

fn text_part(mime: &str, text: &str) -> Vec<u8> {
    format!(
        "Content-Type: {mime}; charset=\"utf-8\"\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n{}\r\n",
        quoted_printable(text)
    )
    .into_bytes()
}

fn leaf_part(leaf: &Leaf, inline: bool) -> Vec<u8> {
    let mime = leaf.mime_type.replace(['\r', '\n', ';', '"'], "");
    let mut h = match &leaf.name {
        Some(n) => format!("Content-Type: {mime}; name={}\r\n", quote_param(n)),
        None => format!("Content-Type: {mime}\r\n"),
    };
    h.push_str("Content-Transfer-Encoding: base64\r\n");
    if let Some(cid) = &leaf.cid {
        h.push_str(&format!(
            "Content-ID: <{}>\r\n",
            cid.replace(['\r', '\n', '<', '>'], "")
        ));
    }
    let disposition = if inline { "inline" } else { "attachment" };
    match &leaf.name {
        Some(n) => h.push_str(&format!(
            "Content-Disposition: {disposition}; filename={}\r\n",
            quote_param(n)
        )),
        None => h.push_str(&format!("Content-Disposition: {disposition}\r\n")),
    }
    let mut out = h.into_bytes();
    out.extend_from_slice(b"\r\n");
    out.extend_from_slice(base64_lines(&leaf.data).as_bytes());
    out.extend_from_slice(b"\r\n");
    out
}

/// A multipart entity of `parts` (each a complete entity). `extra` goes
/// after the Content-Type parameters (e.g. `; protected-headers="v1"`).
fn multipart(subtype: &str, extra: &str, parts: &[Vec<u8>]) -> Vec<u8> {
    let b = boundary();
    let mut out =
        format!("Content-Type: multipart/{subtype}; boundary=\"{b}\"{extra}\r\n\r\n").into_bytes();
    for p in parts {
        out.extend_from_slice(format!("--{b}\r\n").as_bytes());
        out.extend_from_slice(p);
        out.extend_from_slice(b"\r\n");
    }
    out.extend_from_slice(format!("--{b}--\r\n").as_bytes());
    out
}

/// Headers repeated inside an encrypted part (header protection, "protected
/// headers v1"), so the recipient sees what the sender wrote.
fn protected_headers(env: &Envelope) -> String {
    let mut h = format!("Subject: {}\r\n", encode_word(&env.subject));
    if let Some(from) = &env.from {
        h.push_str(&format!("From: {}\r\n", format_address(from)));
    }
    if !env.to.is_empty() {
        h.push_str(&format!("To: {}\r\n", address_list(&env.to)));
    }
    if !env.cc.is_empty() {
        h.push_str(&format!("Cc: {}\r\n", address_list(&env.cc)));
    }
    h
}

/// The message content as one MIME entity: alternative[text, html], inside
/// related[…, inline images] if there are any, inside mixed[…, attachments]
/// if there are any. With `protect`, the envelope's headers are repeated in
/// it (for encrypted mail).
pub fn content_entity(
    text: &str,
    html: &str,
    inline: &[Leaf],
    attachments: &[Leaf],
    protect: Option<&Envelope>,
) -> Vec<u8> {
    let mut entity = multipart(
        "alternative",
        "",
        &[text_part("text/plain", text), text_part("text/html", html)],
    );
    if !inline.is_empty() {
        let mut parts = vec![entity];
        parts.extend(inline.iter().map(|l| leaf_part(l, true)));
        entity = multipart("related", "", &parts);
    }
    if !attachments.is_empty() {
        let mut parts = vec![entity];
        parts.extend(attachments.iter().map(|l| leaf_part(l, false)));
        entity = multipart("mixed", "", &parts);
    }
    match protect {
        Some(env) => {
            // Rebuild the top entity's header with the protected headers and
            // the `protected-headers` parameter.
            let split = find_header_end(&entity).unwrap_or((0, 0));
            let head = String::from_utf8_lossy(&entity[..split.0])
                .trim_end()
                .to_owned();
            let mut out = format!(
                "{}; protected-headers=\"v1\"\r\n{}\r\n",
                head,
                protected_headers(env)
            )
            .into_bytes();
            out.extend_from_slice(&entity[split.1..]);
            out
        }
        None => entity,
    }
}

/// multipart/signed (RFC 3156 §5) around `entity`, with the detached
/// signature `signature` (armored) made over exactly `entity`.
pub fn signed_entity(entity: &[u8], signature: &str) -> Vec<u8> {
    let b = boundary();
    let mut out = format!(
        "Content-Type: multipart/signed; micalg=pgp-sha256;\r\n protocol=\"application/pgp-signature\"; boundary=\"{b}\"\r\n\r\n\
         This is an OpenPGP/MIME signed message (RFC 4880 and 3156)\r\n--{b}\r\n"
    )
    .into_bytes();
    out.extend_from_slice(entity);
    out.extend_from_slice(
        format!(
            "\r\n--{b}\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n\
             Content-Description: OpenPGP digital signature\r\n\
             Content-Disposition: attachment; filename=\"signature.asc\"\r\n\r\n"
        )
        .as_bytes(),
    );
    out.extend_from_slice(&crlf(signature.trim_end().as_bytes()));
    out.extend_from_slice(format!("\r\n--{b}--\r\n").as_bytes());
    out
}

/// multipart/encrypted (RFC 3156 §4) holding the armored OpenPGP message.
pub fn encrypted_entity(armored: &str) -> Vec<u8> {
    let b = boundary();
    let mut out = format!(
        "Content-Type: multipart/encrypted;\r\n protocol=\"application/pgp-encrypted\"; boundary=\"{b}\"\r\n\r\n\
         This is an OpenPGP/MIME encrypted message (RFC 4880 and 3156)\r\n\
         --{b}\r\nContent-Type: application/pgp-encrypted\r\n\
         Content-Description: PGP/MIME version identification\r\n\r\nVersion: 1\r\n\r\n\
         --{b}\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\
         Content-Description: OpenPGP encrypted message\r\n\
         Content-Disposition: inline; filename=\"encrypted.asc\"\r\n\r\n"
    )
    .into_bytes();
    out.extend_from_slice(&crlf(armored.trim_end().as_bytes()));
    out.extend_from_slice(format!("\r\n--{b}--\r\n").as_bytes());
    out
}

/// The whole RFC 5322 message: envelope headers, then `entity` (which
/// starts with its own Content-Type header).
pub fn message(env: &Envelope, entity: &[u8]) -> Vec<u8> {
    let mut h = String::new();
    if let Some(from) = &env.from {
        h.push_str(&format!("From: {}\r\n", format_address(from)));
    }
    if !env.to.is_empty() {
        h.push_str(&format!("To: {}\r\n", address_list(&env.to)));
    }
    if !env.cc.is_empty() {
        h.push_str(&format!("Cc: {}\r\n", address_list(&env.cc)));
    }
    h.push_str(&format!("Subject: {}\r\n", encode_word(&env.subject)));
    h.push_str(&format!("Date: {}\r\n", rfc2822_date(env.date)));
    h.push_str(&format!(
        "Message-ID: {}\r\n",
        ids(std::slice::from_ref(&env.message_id))
    ));
    if !env.in_reply_to.is_empty() {
        h.push_str(&format!("In-Reply-To: {}\r\n", ids(&env.in_reply_to)));
    }
    if !env.references.is_empty() {
        h.push_str(&format!("References: {}\r\n", ids(&env.references)));
    }
    for (name, value) in &env.extra {
        h.push_str(&format!("{name}: {value}\r\n"));
    }
    h.push_str("MIME-Version: 1.0\r\n");
    let mut out = h.into_bytes();
    out.extend_from_slice(entity);
    out
}

// --- reading --------------------------------------------------------------

/// (end of the header block, start of the body), or None without a blank line.
fn find_header_end(raw: &[u8]) -> Option<(usize, usize)> {
    if raw.starts_with(b"\r\n") {
        return Some((0, 2));
    }
    if raw.starts_with(b"\n") {
        return Some((0, 1));
    }
    let mut i = 0;
    while i < raw.len() {
        if raw[i] == b'\n' {
            if raw[i + 1..].starts_with(b"\r\n") {
                return Some((i + 1, i + 3));
            }
            if raw[i + 1..].starts_with(b"\n") {
                return Some((i + 1, i + 2));
            }
        }
        i += 1;
    }
    None
}

/// A parsed MIME entity, borrowing the raw bytes.
#[derive(Debug, Clone)]
pub struct Entity<'a> {
    /// The whole entity (headers and body) exactly as it came.
    pub raw: &'a [u8],
    pub headers: Vec<(String, String)>,
    pub body: &'a [u8],
}

/// A Content-Type (or Content-Disposition) value: lower-cased value and parameters.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct HeaderValue {
    pub value: String,
    pub params: Vec<(String, String)>,
}

impl HeaderValue {
    pub fn param(&self, name: &str) -> Option<&str> {
        self.params
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    /// Parse `value; a=b; c="d e"; name*=utf-8''%C3%A9` (RFC 2045, 2231).
    pub fn parse(raw: &str) -> Self {
        let mut parts = split_params(raw);
        let value = parts
            .first()
            .map(|v| v.trim().to_lowercase())
            .unwrap_or_default();
        if !parts.is_empty() {
            parts.remove(0);
        }
        let mut params: Vec<(String, String)> = Vec::new();
        // RFC 2231 continuations: name*0*, name*1*, … joined in order.
        let mut continued: Vec<(String, u32, bool, String)> = Vec::new();
        for p in parts {
            let Some((k, v)) = p.split_once('=') else {
                continue;
            };
            let k = k.trim().to_lowercase();
            let v = unquote(v.trim());
            if let Some((base, rest)) = k.split_once('*') {
                let extended = rest.ends_with('*') || rest.is_empty();
                let index = rest.trim_end_matches('*').parse::<u32>().unwrap_or(0);
                continued.push((base.to_owned(), index, extended, v));
            } else {
                params.push((k, v));
            }
        }
        continued.sort_by(|a, b| (&a.0, a.1).cmp(&(&b.0, b.1)));
        let mut i = 0;
        while i < continued.len() {
            let name = continued[i].0.clone();
            let mut bytes = Vec::new();
            let mut charset = String::from("utf-8");
            while i < continued.len() && continued[i].0 == name {
                let (_, index, extended, v) = &continued[i];
                let mut v = v.as_str();
                if *extended && *index == 0 {
                    // charset'language'value
                    let mut it = v.splitn(3, '\'');
                    if let (Some(cs), Some(_), Some(rest)) = (it.next(), it.next(), it.next()) {
                        charset = cs.to_lowercase();
                        v = rest;
                    }
                }
                if *extended {
                    bytes.extend(percent_decode(v));
                } else {
                    bytes.extend_from_slice(v.as_bytes());
                }
                i += 1;
            }
            params.retain(|(k, _)| *k != name);
            params.push((name, decode_charset(&bytes, &charset)));
        }
        Self { value, params }
    }
}

fn percent_decode(s: &str) -> Vec<u8> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%'
            && i + 2 < b.len()
            && let Ok(v) =
                u8::from_str_radix(std::str::from_utf8(&b[i + 1..i + 3]).unwrap_or(""), 16)
        {
            out.push(v);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    out
}

fn unquote(v: &str) -> String {
    if v.len() >= 2 && v.starts_with('"') && v.ends_with('"') {
        let inner = &v[1..v.len() - 1];
        let mut out = String::with_capacity(inner.len());
        let mut escaped = false;
        for c in inner.chars() {
            if escaped {
                out.push(c);
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else {
                out.push(c);
            }
        }
        decode_words(&out)
    } else {
        decode_words(v)
    }
}

/// Split on `;` outside quotes.
fn split_params(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let (mut quoted, mut escaped) = (false, false);
    for c in s.chars() {
        if escaped {
            cur.push(c);
            escaped = false;
            continue;
        }
        match c {
            '\\' if quoted => {
                cur.push(c);
                escaped = true;
            }
            '"' => {
                quoted = !quoted;
                cur.push(c);
            }
            ';' if !quoted => out.push(std::mem::take(&mut cur)),
            _ => cur.push(c),
        }
    }
    out.push(cur);
    out
}

/// Decode a body in a charset Tern knows (UTF-8, ASCII, Latin-1 and
/// Windows-1252); anything else is read as UTF-8 with replacements.
pub fn decode_charset(bytes: &[u8], charset: &str) -> String {
    match charset.trim().to_lowercase().as_str() {
        "iso-8859-1" | "latin1" | "iso_8859-1" | "l1" => bytes.iter().map(|&b| b as char).collect(),
        "windows-1252" | "cp1252" => bytes.iter().map(|&b| cp1252(b)).collect(),
        _ => String::from_utf8_lossy(bytes).into_owned(),
    }
}

fn cp1252(b: u8) -> char {
    const HIGH: [char; 32] = [
        '€', '\u{81}', '‚', 'ƒ', '„', '…', '†', '‡', 'ˆ', '‰', 'Š', '‹', 'Œ', '\u{8d}', 'Ž',
        '\u{8f}', '\u{90}', '‘', '’', '“', '”', '•', '–', '—', '˜', '™', 'š', '›', 'œ', '\u{9d}',
        'ž', 'Ÿ',
    ];
    if (0x80..0xa0).contains(&b) {
        HIGH[(b - 0x80) as usize]
    } else {
        b as char
    }
}

/// Decode RFC 2047 encoded words (`=?utf-8?B?…?=`, `=?iso-8859-1?Q?…?=`).
pub fn decode_words(s: &str) -> String {
    if !s.contains("=?") {
        return s.to_owned();
    }
    let mut out = String::new();
    let mut rest = s;
    let mut last_was_word = false;
    while let Some(start) = rest.find("=?") {
        let (before, from) = rest.split_at(start);
        let decoded = parse_word(from);
        match decoded {
            Some((text, used)) => {
                // Whitespace between two encoded words is dropped.
                if !(last_was_word && before.trim().is_empty()) {
                    out.push_str(before);
                }
                out.push_str(&text);
                rest = &from[used..];
                last_was_word = true;
            }
            None => {
                out.push_str(before);
                out.push_str("=?");
                rest = &from[2..];
                last_was_word = false;
            }
        }
    }
    out.push_str(rest);
    out
}

/// One encoded word at the start of `s`: (text, bytes used).
fn parse_word(s: &str) -> Option<(String, usize)> {
    let inner = s.strip_prefix("=?")?;
    let (charset, rest) = inner.split_once('?')?;
    let (enc, rest) = rest.split_once('?')?;
    let end = rest.find("?=")?;
    let text = &rest[..end];
    let used = 2 + charset.len() + 1 + enc.len() + 1 + end + 2;
    let charset = charset.split('*').next().unwrap_or(charset);
    let bytes = match enc.to_ascii_uppercase().as_str() {
        "B" => B64.decode(text.trim()).ok()?,
        "Q" => {
            let mut out = Vec::new();
            let b = text.as_bytes();
            let mut i = 0;
            while i < b.len() {
                match b[i] {
                    b'_' => out.push(b' '),
                    b'=' => {
                        let hex = std::str::from_utf8(b.get(i + 1..i + 3)?).ok()?;
                        out.push(u8::from_str_radix(hex, 16).ok()?);
                        i += 2;
                    }
                    c => out.push(c),
                }
                i += 1;
            }
            out
        }
        _ => return None,
    };
    Some((decode_charset(&bytes, charset), used))
}

/// Undo quoted-printable (RFC 2045 §6.7).
pub fn decode_quoted_printable(body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len());
    let mut i = 0;
    while i < body.len() {
        let b = body[i];
        if b == b'=' {
            // Soft line break: "=" + optional whitespace + line end.
            let mut j = i + 1;
            while j < body.len() && (body[j] == b' ' || body[j] == b'\t') {
                j += 1;
            }
            if body[j..].starts_with(b"\r\n") {
                i = j + 2;
                continue;
            }
            if body[j..].starts_with(b"\n") {
                i = j + 1;
                continue;
            }
            if let Some(hex) = body.get(i + 1..i + 3)
                && let Ok(v) = u8::from_str_radix(std::str::from_utf8(hex).unwrap_or("zz"), 16)
            {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b);
        i += 1;
    }
    out
}

impl<'a> Entity<'a> {
    pub fn parse(raw: &'a [u8]) -> Self {
        let (head, body) = match find_header_end(raw) {
            Some((h, b)) => (&raw[..h], &raw[b..]),
            // No blank line: all headers if it looks like headers, else all body.
            None if raw.iter().take(200).any(|&c| c == b':') => (raw, &raw[raw.len()..]),
            None => (&raw[..0], raw),
        };
        let mut headers: Vec<(String, String)> = Vec::new();
        for line in String::from_utf8_lossy(head).split('\n') {
            let line = line.trim_end_matches('\r');
            if line.starts_with([' ', '\t']) {
                if let Some(last) = headers.last_mut() {
                    last.1.push(' ');
                    last.1.push_str(line.trim());
                }
            } else if let Some((k, v)) = line.split_once(':') {
                headers.push((k.trim().to_owned(), v.trim().to_owned()));
            }
        }
        Self { raw, headers, body }
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    pub fn content_type(&self) -> HeaderValue {
        self.header("Content-Type")
            .map(HeaderValue::parse)
            .unwrap_or_else(|| HeaderValue {
                value: "text/plain".into(),
                params: vec![("charset".into(), "us-ascii".into())],
            })
    }

    pub fn disposition(&self) -> Option<HeaderValue> {
        self.header("Content-Disposition").map(HeaderValue::parse)
    }

    /// The file name (disposition `filename`, else type `name`).
    pub fn file_name(&self) -> Option<String> {
        self.disposition()
            .and_then(|d| d.param("filename").map(str::to_owned))
            .or_else(|| self.content_type().param("name").map(str::to_owned))
            .filter(|n| !n.trim().is_empty())
    }

    /// The parts of a multipart entity (empty for anything else).
    pub fn children(&self) -> Vec<Entity<'a>> {
        let ct = self.content_type();
        if !ct.value.starts_with("multipart/") {
            return Vec::new();
        }
        let Some(b) = ct.param("boundary").filter(|b| !b.is_empty()) else {
            return Vec::new();
        };
        let delim = format!("--{b}");
        let body = self.body;
        let mut parts = Vec::new();
        // Positions of delimiter lines: (line start, start of the next line, closing?).
        let mut lines = Vec::new();
        let mut pos = 0;
        while pos <= body.len() {
            let end = body[pos..]
                .iter()
                .position(|&c| c == b'\n')
                .map_or(body.len(), |e| pos + e);
            let line = &body[pos..end];
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            if let Some(rest) = line.strip_prefix(delim.as_bytes()) {
                let rest_trim = trim_ascii_end(rest);
                if rest_trim.is_empty() {
                    lines.push((pos, (end + 1).min(body.len()), false));
                } else if rest_trim == b"--" {
                    lines.push((pos, (end + 1).min(body.len()), true));
                }
            }
            if end >= body.len() {
                break;
            }
            pos = end + 1;
        }
        for w in lines.windows(2) {
            let (_, start, closing) = w[0];
            if closing {
                break;
            }
            let (next, _, _) = w[1];
            // The line break before a delimiter belongs to the delimiter.
            let mut end = next;
            if end > start && body[end - 1] == b'\n' {
                end -= 1;
                if end > start && body[end - 1] == b'\r' {
                    end -= 1;
                }
            }
            parts.push(Entity::parse(&body[start..end.max(start)]));
        }
        parts
    }

    /// The body with its transfer encoding undone.
    pub fn decoded(&self) -> Vec<u8> {
        match self
            .header("Content-Transfer-Encoding")
            .map(|e| e.trim().to_lowercase())
            .as_deref()
        {
            Some("base64") => {
                let clean: Vec<u8> = self
                    .body
                    .iter()
                    .copied()
                    .filter(|c| !c.is_ascii_whitespace())
                    .collect();
                let clean = trim_padding(&clean);
                base64::engine::general_purpose::STANDARD_NO_PAD
                    .decode(clean)
                    .unwrap_or_default()
            }
            Some("quoted-printable") => decode_quoted_printable(self.body),
            _ => self.body.to_vec(),
        }
    }

    /// The decoded body as text in its charset.
    pub fn text(&self) -> String {
        let charset = self
            .content_type()
            .param("charset")
            .unwrap_or("utf-8")
            .to_owned();
        decode_charset(&self.decoded(), &charset)
    }
}

fn trim_padding(b: &[u8]) -> &[u8] {
    let mut end = b.len();
    while end > 0 && b[end - 1] == b'=' {
        end -= 1;
    }
    &b[..end]
}

fn trim_ascii_end(b: &[u8]) -> &[u8] {
    let mut end = b.len();
    while end > 0 && b[end - 1].is_ascii_whitespace() {
        end -= 1;
    }
    &b[..end]
}

/// One displayable piece of a decrypted message, in order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Piece {
    Html(String),
    Text(String),
    /// An image shown in the body: index into [`Content::parts`].
    Image(usize),
}

/// A message's content, read for the reader.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Content {
    pub body: Vec<Piece>,
    /// Every non-body part (inline images with their cid, attachments).
    pub parts: Vec<Leaf>,
    /// The protected Subject inside an encrypted message, if it has one.
    pub subject: Option<String>,
    /// A multipart/signed found inside: (signed bytes, signature).
    pub signed: Option<(Vec<u8>, Vec<u8>)>,
    /// An encrypted part nested inside (e.g. a forwarded encrypted message).
    pub nested_encrypted: Option<Vec<u8>>,
}

/// The detached-signature pieces of a multipart/signed entity: (exact
/// signed bytes in canonical CRLF form, signature bytes).
pub fn signed_parts(entity: &Entity<'_>) -> Option<(Vec<u8>, Vec<u8>)> {
    let ct = entity.content_type();
    if ct.value != "multipart/signed" {
        return None;
    }
    let children = entity.children();
    let [signed, sig, ..] = children.as_slice() else {
        return None;
    };
    if !sig.content_type().value.contains("pgp-signature") {
        return None;
    }
    Some((crlf(signed.raw), sig.decoded()))
}

/// The armored (or binary) OpenPGP message of a multipart/encrypted entity.
pub fn encrypted_payload(entity: &Entity<'_>) -> Option<Vec<u8>> {
    let ct = entity.content_type();
    if ct.value != "multipart/encrypted" || !ct.param("protocol").is_some_and(|p| p.contains("pgp"))
    {
        return None;
    }
    let children = entity.children();
    children
        .iter()
        .find(|c| c.content_type().value == "application/octet-stream")
        .map(Entity::decoded)
}

/// Read decrypted (or signed) content into body pieces and parts.
pub fn read_content(raw: &[u8]) -> Content {
    let top = Entity::parse(raw);
    let mut content = Content::default();
    if top.content_type().param("protected-headers").is_some() || top.header("Subject").is_some() {
        content.subject = top.header("Subject").map(decode_words);
    }
    walk(&top, &mut content, 0);
    content
}

fn is_attachment(e: &Entity<'_>) -> bool {
    e.disposition().is_some_and(|d| d.value == "attachment")
}

fn walk(e: &Entity<'_>, out: &mut Content, depth: usize) {
    if depth > 20 {
        return;
    }
    let ct = e.content_type();
    match ct.value.as_str() {
        "multipart/alternative" => {
            let children = e.children();
            let pick = children
                .iter()
                .rev()
                .find(|c| {
                    let v = c.content_type().value;
                    v == "text/html" || v == "multipart/related" || v == "multipart/mixed"
                })
                .or_else(|| {
                    children
                        .iter()
                        .rev()
                        .find(|c| c.content_type().value == "text/plain")
                })
                .or(children.first());
            if let Some(c) = pick {
                walk(c, out, depth + 1);
            }
        }
        "multipart/related" => {
            let children = e.children();
            if let Some((root, rest)) = children.split_first() {
                walk(root, out, depth + 1);
                for c in rest {
                    out.parts.push(leaf_of(c));
                }
            }
        }
        "multipart/signed" => {
            if out.signed.is_none() {
                out.signed = signed_parts(e);
            }
            if let Some(first) = e.children().first() {
                walk(first, out, depth + 1);
            }
        }
        "multipart/encrypted" => {
            if out.nested_encrypted.is_none() {
                out.nested_encrypted = encrypted_payload(e);
            }
        }
        v if v.starts_with("multipart/") => {
            for c in e.children() {
                walk(&c, out, depth + 1);
            }
        }
        // Legacy display of protected headers (Thunderbird): the subject is read from
        // the headers themselves.
        "text/rfc822-headers" => {}
        "text/html" if !is_attachment(e) => out.body.push(Piece::Html(e.text())),
        "text/plain" if !is_attachment(e) => out.body.push(Piece::Text(e.text())),
        v if v.starts_with("image/") && !is_attachment(e) && e.header("Content-ID").is_none() => {
            out.parts.push(leaf_of(e));
            out.body.push(Piece::Image(out.parts.len() - 1));
        }
        _ => out.parts.push(leaf_of(e)),
    }
}

fn leaf_of(e: &Entity<'_>) -> Leaf {
    Leaf {
        mime_type: e.content_type().value,
        name: e.file_name(),
        cid: e
            .header("Content-ID")
            .map(|c| {
                c.trim()
                    .trim_start_matches('<')
                    .trim_end_matches('>')
                    .to_owned()
            })
            .filter(|c| !c.is_empty()),
        data: e.decoded(),
    }
}
