//! mbox files, for importing mail from Thunderbird and others and exporting
//! folders. No crate: mbox is a simple format.
//!
//! Reading ([`MboxReader`]) streams: one message at a time, lines capped, so
//! a multi-GB file never sits in memory. A message starts at a line beginning
//! with `From ` that is the first line of the file or follows an empty line,
//! *and* carries a date (`From sender Thu Nov 26 10:00:00 2026`); a body line
//! like "From what I heard…" after a paragraph break therefore doesn't split a
//! message even in files written without escaping. `>From ` lines are
//! unescaped the mboxrd way (one `>` removed from `>…>From `). LF and CRLF
//! files both work; message bytes keep their own line endings.
//!
//! Writing ([`write_message`]) produces mboxrd: a `From ` line with the
//! envelope sender and date (asctime, UTC), every `>*From ` line gets one more
//! `>`, an empty line after each message. Status headers are replaced by
//! fresh ones (see [`MailFlags`]), so re-importing keeps read/flagged state.

use std::io::{self, BufRead, Write};

/// One message read from an mbox file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MboxMessage {
    /// The message (RFC 5322 bytes), unescaped, without the `From ` line.
    pub data: Vec<u8>,
    /// The date on the `From ` line (Unix seconds), if it had one.
    pub from_date: Option<i64>,
    /// Bigger than the reader's limit (or with an absurdly long line): `data`
    /// holds only the start and must not be imported.
    pub too_big: bool,
    /// The message's full size in bytes.
    pub size: u64,
}

/// Longest line kept whole (longer ones mark the message as too big).
const MAX_LINE: usize = 1 << 20;

/// Streams messages out of an mbox file.
pub struct MboxReader<R> {
    inner: R,
    max_size: usize,
    /// The `From ` line of the next message (already read).
    pending: Option<Vec<u8>>,
    started: bool,
    eof: bool,
    line: Vec<u8>,
    consumed: u64,
}

impl<R: BufRead> MboxReader<R> {
    /// `max_size`: messages bigger than this are returned with `too_big`
    /// and only their start (0 = keep nothing, e.g. for counting).
    pub fn new(inner: R, max_size: usize) -> Self {
        Self {
            inner,
            max_size,
            pending: None,
            started: false,
            eof: false,
            line: Vec::new(),
            consumed: 0,
        }
    }

    /// Bytes of the file read so far (for progress).
    pub fn consumed(&self) -> u64 {
        self.consumed
    }

    /// Read one line (with its ending) into `self.line`; false at the end.
    /// Returns (more, truncated).
    fn read_line(&mut self) -> io::Result<(bool, bool)> {
        self.line.clear();
        let mut truncated = false;
        loop {
            let buf = self.inner.fill_buf()?;
            if buf.is_empty() {
                return Ok((!self.line.is_empty() || truncated, truncated));
            }
            let (take, done) = match buf.iter().position(|&b| b == b'\n') {
                Some(i) => (i + 1, true),
                None => (buf.len(), false),
            };
            let room = MAX_LINE.saturating_sub(self.line.len());
            if take > room {
                self.line.extend_from_slice(&buf[..room]);
                truncated = true;
            } else {
                self.line.extend_from_slice(&buf[..take]);
            }
            self.inner.consume(take);
            self.consumed += take as u64;
            if done {
                return Ok((true, truncated));
            }
        }
    }

    /// The next message, or None at the end of the file.
    pub fn next_message(&mut self) -> io::Result<Option<MboxMessage>> {
        if self.eof {
            return Ok(None);
        }
        // Find the first `From ` line (anything before it is ignored).
        while !self.started {
            let (more, _) = self.read_line()?;
            if !more {
                self.eof = true;
                return Ok(None);
            }
            if from_line_date(&self.line).is_some() {
                self.pending = Some(self.line.clone());
                self.started = true;
            }
        }
        let from_date = self.pending.take().and_then(|l| from_line_date(&l));
        let mut msg = MboxMessage {
            data: Vec::new(),
            from_date,
            too_big: false,
            size: 0,
        };
        let mut previous_blank = false;
        // The last line, held back: if a `From ` line follows, it is the
        // separator and doesn't belong to the message.
        let mut held: Option<Vec<u8>> = None;
        loop {
            let (more, truncated) = self.read_line()?;
            if !more {
                self.eof = true;
                break;
            }
            if previous_blank && from_line_date(&self.line).is_some() {
                self.pending = Some(self.line.clone());
                held = None; // the separator
                break;
            }
            if let Some(h) = held.take() {
                push(&mut msg, &h, self.max_size);
            }
            if truncated {
                msg.too_big = true;
            }
            previous_blank = is_blank(&self.line);
            let mut line = std::mem::take(&mut self.line);
            if is_escaped_from(&line) {
                line.remove(0);
            }
            held = Some(line);
        }
        // At the end of the file, a final empty line is the separator too.
        if let Some(h) = held
            && !is_blank(&h)
        {
            push(&mut msg, &h, self.max_size);
        }
        Ok(Some(msg))
    }
}

impl<R: BufRead> Iterator for MboxReader<R> {
    type Item = io::Result<MboxMessage>;
    fn next(&mut self) -> Option<Self::Item> {
        self.next_message().transpose()
    }
}

fn push(msg: &mut MboxMessage, line: &[u8], max: usize) {
    msg.size += line.len() as u64;
    if msg.too_big || msg.data.len() + line.len() > max {
        msg.too_big = true;
        return;
    }
    msg.data.extend_from_slice(line);
}

fn is_blank(line: &[u8]) -> bool {
    matches!(line, b"\n" | b"\r\n")
}

/// `>From `, `>>From `, …
fn is_escaped_from(line: &[u8]) -> bool {
    let n = line.iter().take_while(|&&b| b == b'>').count();
    n > 0 && line[n..].starts_with(b"From ")
}

/// Is this an mbox `From ` line? Its date if so: a line without a date
/// isn't accepted (see the module docs).
pub fn from_line_date(line: &[u8]) -> Option<i64> {
    let rest = line.strip_prefix(b"From ")?;
    let text = String::from_utf8_lossy(rest);
    // Skip the envelope sender (which may be "-" or an address).
    let after_sender = text.trim_start().split_once(char::is_whitespace)?.1;
    parse_mail_date(after_sender)
}

/// Does the file start like an mbox (a `From ` line with a date)?
pub fn looks_like_mbox(start: &[u8]) -> bool {
    let first = start
        .split(|&b| b == b'\n')
        .find(|l| !l.is_empty() && *l != b"\r")
        .unwrap_or_default();
    from_line_date(first).is_some()
}

const MONTHS: [&str; 12] = [
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
];
const DAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];

fn zone_offset(token: &str) -> Option<i64> {
    let t = token.trim_matches(|c| c == '(' || c == ')');
    if let Some(sign) = t
        .strip_prefix('+')
        .map(|r| (1, r))
        .or(t.strip_prefix('-').map(|r| (-1, r)))
        && sign.1.len() == 4
        && sign.1.bytes().all(|b| b.is_ascii_digit())
    {
        let v: i64 = sign.1.parse().ok()?;
        return Some(sign.0 * ((v / 100) * 3600 + (v % 100) * 60));
    }
    let hours = match t.to_ascii_uppercase().as_str() {
        "UT" | "UTC" | "GMT" | "Z" => 0,
        "EST" => -5,
        "EDT" => -4,
        "CST" => -6,
        "CDT" => -5,
        "MST" => -7,
        "MDT" => -6,
        "PST" => -8,
        "PDT" => -7,
        _ => return None,
    };
    Some(hours * 3600)
}

/// A mail date in any of the usual shapes → Unix seconds: RFC 5322
/// (`Thu, 26 Nov 2026 10:00:00 +0100 (CET)`, two-digit years, obsolete zone
/// names) and asctime as on mbox `From ` lines (`Thu Nov 26 10:00:00 2026`,
/// sometimes with a zone). Day, month, year and time are required; without a
/// zone the time is taken as UTC.
pub fn parse_mail_date(s: &str) -> Option<i64> {
    let (mut day, mut month, mut year, mut time, mut zone) = (None, None, None, None, None);
    for raw in s.split(|c: char| c.is_whitespace() || c == ',') {
        let token = raw.trim();
        if token.is_empty() {
            continue;
        }
        if time.is_none() && token.contains(':') {
            let mut parts = token.split(':');
            let h: i64 = parts.next()?.parse().ok()?;
            let m: i64 = parts.next()?.parse().ok()?;
            let sec: i64 = match parts.next() {
                Some(p) => p.parse().ok()?,
                None => 0,
            };
            if h > 23 || m > 59 || sec > 60 {
                return None;
            }
            time = Some(h * 3600 + m * 60 + sec.min(59));
            continue;
        }
        if zone.is_none()
            && (token.starts_with(['+', '-']) || token.chars().all(|c| c.is_ascii_alphabetic()))
            && let Some(z) = zone_offset(token)
        {
            zone = Some(z);
            continue;
        }
        if month.is_none() && token.len() >= 3 && token.is_char_boundary(3) {
            let lower = token[..3].to_ascii_lowercase();
            if let Some(i) = MONTHS.iter().position(|m| *m == lower) {
                month = Some(i as i64 + 1);
                continue;
            }
        }
        if token.bytes().all(|b| b.is_ascii_digit()) {
            let v: i64 = token.parse().ok()?;
            if token.len() == 4 {
                year = Some(v);
            } else if day.is_none() && token.len() <= 2 && (1..=31).contains(&v) {
                day = Some(v);
            } else if year.is_none() && token.len() <= 3 {
                // Obsolete two- and three-digit years (RFC 5322 4.3).
                year = Some(if v < 50 { 2000 + v } else { 1900 + v });
            }
        }
    }
    let (day, month, year, time) = (day?, month?, year?, time?);
    if !(1900..=9999).contains(&year) {
        return None;
    }
    Some(crate::search::days_from_civil(year, month, day) * 86_400 + time - zone.unwrap_or(0))
}

/// Unix seconds → asctime as on `From ` lines: `Thu Nov 26 10:00:00 2026` (UTC).
pub fn asctime(t: i64) -> String {
    let iso = crate::format_utc(t); // 2026-11-26T10:00:00Z
    let (y, m, d) = (&iso[0..4], &iso[5..7], &iso[8..10]);
    let month = MONTHS[m.parse::<usize>().unwrap_or(1) - 1];
    let month = format!("{}{}", month[..1].to_ascii_uppercase(), &month[1..]);
    let weekday = DAYS[t.div_euclid(86_400).rem_euclid(7) as usize];
    let day: u32 = d.parse().unwrap_or(1);
    format!("{weekday} {month} {day:2} {} {y}", &iso[11..19])
}

/// The header section of a message (up to the first empty line).
pub fn header_section(data: &[u8]) -> &[u8] {
    let mut start = 0;
    for line in data.split_inclusive(|&b| b == b'\n') {
        if is_blank(line) {
            return &data[..start];
        }
        start += line.len();
    }
    data
}

/// The first header called `name` (case-insensitive), unfolded and trimmed.
pub fn header(data: &[u8], name: &str) -> Option<String> {
    let mut value: Option<String> = None;
    for line in header_section(data).split_inclusive(|&b| b == b'\n') {
        let text = String::from_utf8_lossy(line);
        let text = text.trim_end_matches(['\r', '\n']);
        if text.starts_with([' ', '\t']) {
            if let Some(v) = value.as_mut() {
                v.push(' ');
                v.push_str(text.trim());
            }
            continue;
        }
        if value.is_some() {
            break;
        }
        if let Some((n, v)) = text.split_once(':')
            && n.trim().eq_ignore_ascii_case(name)
        {
            value = Some(v.trim().to_owned());
        }
    }
    value
}

/// Read / answered / flagged state stored in a message's headers.
///
/// Read from (the first one present wins):
/// - `X-Mozilla-Status` (Thunderbird, hex): 0x0001 read, 0x0002 replied,
///   0x0004 flagged, 0x0008 deleted (expunged, awaiting compaction: such
///   messages are skipped on import), 0x1000 forwarded;
/// - `Status` / `X-Status` (mutt, Apple Mail, Pine…): `R` read (`O` alone =
///   old but unread); `A` answered, `F` flagged, `D` deleted, `T` draft.
///
/// Written on export as `Status`, `X-Status` and `X-Mozilla-Status`.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct MailFlags {
    pub seen: bool,
    pub answered: bool,
    pub flagged: bool,
    pub forwarded: bool,
    pub draft: bool,
    pub deleted: bool,
}

impl MailFlags {
    /// From the message's headers; None when it has no status headers.
    pub fn from_headers(data: &[u8]) -> Option<Self> {
        if let Some(v) = header(data, "X-Mozilla-Status")
            && let Ok(bits) = u32::from_str_radix(v.trim(), 16)
        {
            return Some(Self {
                seen: bits & 0x0001 != 0,
                answered: bits & 0x0002 != 0,
                flagged: bits & 0x0004 != 0,
                deleted: bits & 0x0008 != 0,
                forwarded: bits & 0x1000 != 0,
                draft: false,
            });
        }
        let status = header(data, "Status");
        let x_status = header(data, "X-Status");
        if status.is_none() && x_status.is_none() {
            return None;
        }
        let (s, x) = (status.unwrap_or_default(), x_status.unwrap_or_default());
        Some(Self {
            seen: s.contains('R'),
            answered: x.contains('A'),
            flagged: x.contains('F'),
            deleted: x.contains('D') || s.contains('D'),
            draft: x.contains('T'),
            forwarded: false,
        })
    }

    /// From JMAP keywords.
    pub fn from_keywords<'a>(keywords: impl IntoIterator<Item = &'a str>) -> Self {
        let mut f = Self::default();
        for k in keywords {
            match k.to_ascii_lowercase().as_str() {
                "$seen" => f.seen = true,
                "$answered" => f.answered = true,
                "$flagged" => f.flagged = true,
                "$forwarded" => f.forwarded = true,
                "$draft" => f.draft = true,
                _ => {}
            }
        }
        f
    }

    /// As JMAP keywords.
    pub fn keywords(&self) -> Vec<&'static str> {
        [
            (self.seen, "$seen"),
            (self.answered, "$answered"),
            (self.flagged, "$flagged"),
            (self.forwarded, "$forwarded"),
            (self.draft, "$draft"),
        ]
        .into_iter()
        .filter_map(|(on, k)| on.then_some(k))
        .collect()
    }

    fn mozilla_bits(&self) -> u32 {
        u32::from(self.seen)
            | u32::from(self.answered) << 1
            | u32::from(self.flagged) << 2
            | u32::from(self.forwarded) << 12
    }
}

/// Headers replaced by fresh ones on export.
const STATUS_HEADERS: [&str; 3] = ["status", "x-status", "x-mozilla-status"];

/// Append one message to an mbox (mboxrd). `sender` goes on the `From `
/// line (whitespace removed; "MAILER-DAEMON" when empty), `date` is the
/// received time.
pub fn write_message<W: Write>(
    out: &mut W,
    sender: &str,
    date: i64,
    data: &[u8],
    flags: MailFlags,
) -> io::Result<()> {
    let eol: &[u8] = match data.iter().position(|&b| b == b'\n') {
        Some(i) if i > 0 && data[i - 1] == b'\r' => b"\r\n",
        _ => b"\n",
    };
    let sender: String = sender.chars().filter(|c| !c.is_whitespace()).collect();
    let sender = if sender.is_empty() {
        "MAILER-DAEMON"
    } else {
        &sender
    };
    write!(out, "From {sender} {}", asctime(date))?;
    out.write_all(eol)?;

    write!(out, "Status: {}", if flags.seen { "RO" } else { "O" })?;
    out.write_all(eol)?;
    let x: String = [
        (flags.answered, 'A'),
        (flags.flagged, 'F'),
        (flags.draft, 'T'),
    ]
    .into_iter()
    .filter_map(|(on, c)| on.then_some(c))
    .collect();
    if !x.is_empty() {
        write!(out, "X-Status: {x}")?;
        out.write_all(eol)?;
    }
    write!(out, "X-Mozilla-Status: {:04x}", flags.mozilla_bits())?;
    out.write_all(eol)?;

    let mut in_headers = true;
    let mut skipping = false;
    let mut last_ended = true;
    for line in data.split_inclusive(|&b| b == b'\n') {
        if in_headers {
            if is_blank(line) {
                in_headers = false;
            } else if line.starts_with(b" ") || line.starts_with(b"\t") {
                if skipping {
                    continue;
                }
            } else {
                let name = line
                    .split(|&b| b == b':')
                    .next()
                    .map(|n| String::from_utf8_lossy(n).trim().to_ascii_lowercase())
                    .unwrap_or_default();
                skipping = STATUS_HEADERS.contains(&name.as_str());
                if skipping {
                    continue;
                }
            }
        }
        let n = line.iter().take_while(|&&b| b == b'>').count();
        if line[n..].starts_with(b"From ") {
            out.write_all(b">")?;
        }
        out.write_all(line)?;
        last_ended = line.ends_with(b"\n");
    }
    if !last_ended {
        out.write_all(eol)?;
    }
    out.write_all(eol)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read_all(data: &[u8], max: usize) -> Vec<MboxMessage> {
        MboxReader::new(data, max)
            .collect::<io::Result<Vec<_>>>()
            .unwrap()
    }

    const SAMPLE: &str = "From alice@example.org Thu Nov 26 10:00:00 2026\n\
Subject: one\n\
Status: RO\n\
\n\
Hello\n\
>From the start\n\
>>From deeper\n\
\n\
From what I heard, this is body text.\n\
\n\
From - Fri Nov 27 11:30:05 2026\n\
Subject: two\n\
X-Mozilla-Status: 0005\n\
\n\
Second\n";

    #[test]
    fn splits_messages_and_unescapes() {
        let msgs = read_all(SAMPLE.as_bytes(), 1 << 20);
        assert_eq!(msgs.len(), 2);
        assert_eq!(
            String::from_utf8_lossy(&msgs[0].data),
            "Subject: one\nStatus: RO\n\nHello\nFrom the start\n>From deeper\n\n\
             From what I heard, this is body text.\n"
        );
        assert_eq!(msgs[0].from_date, Some(1_795_687_200));
        assert_eq!(msgs[1].from_date, Some(1_795_687_200 + 86_400 + 5_405));
        assert_eq!(
            String::from_utf8_lossy(&msgs[1].data),
            "Subject: two\nX-Mozilla-Status: 0005\n\nSecond\n"
        );
        assert!(!msgs[0].too_big);
    }

    #[test]
    fn crlf_files_keep_their_line_endings() {
        let crlf = SAMPLE.replace('\n', "\r\n");
        let msgs = read_all(crlf.as_bytes(), 1 << 20);
        assert_eq!(msgs.len(), 2);
        assert!(
            msgs[0]
                .data
                .starts_with(b"Subject: one\r\nStatus: RO\r\n\r\n")
        );
        assert!(msgs[0].data.ends_with(b"body text.\r\n"));
        assert!(msgs[1].data.ends_with(b"Second\r\n"));
    }

    #[test]
    fn flags_from_headers() {
        let msgs = read_all(SAMPLE.as_bytes(), 1 << 20);
        let one = MailFlags::from_headers(&msgs[0].data).unwrap();
        assert!(one.seen && !one.flagged);
        let two = MailFlags::from_headers(&msgs[1].data).unwrap();
        assert!(two.seen && two.flagged && !two.answered);
        assert_eq!(two.keywords(), ["$seen", "$flagged"]);
        assert_eq!(MailFlags::from_headers(b"Subject: x\n\nStatus: RO\n"), None);
        let unread = MailFlags::from_headers(b"Status: O\nX-Status: AF\n\n").unwrap();
        assert!(!unread.seen && unread.answered && unread.flagged);
        let gone = MailFlags::from_headers(b"X-Mozilla-Status: 0009\n\n").unwrap();
        assert!(gone.deleted && gone.seen);
    }

    #[test]
    fn too_big_messages_are_marked() {
        let msgs = read_all(SAMPLE.as_bytes(), 20);
        assert!(msgs.iter().all(|m| m.too_big));
        assert_eq!(msgs.len(), 2, "still split correctly");
        let counted = read_all(SAMPLE.as_bytes(), 0);
        assert_eq!(counted.len(), 2);
    }

    #[test]
    fn not_an_mbox() {
        assert!(read_all(b"Subject: hi\n\nbody\n", 100).is_empty());
        assert!(read_all(b"", 100).is_empty());
        assert!(!looks_like_mbox(b"Subject: hi\n"));
        assert!(looks_like_mbox(b"\nFrom - Thu Nov 26 10:00:00 2026\n"));
        assert!(!looks_like_mbox(b"From me to you\n"));
    }

    #[test]
    fn dates() {
        let t = 1_795_687_200; // 2026-11-26T10:00:00Z, a Thursday
        assert_eq!(asctime(t), "Thu Nov 26 10:00:00 2026");
        assert_eq!(asctime(0), "Thu Jan  1 00:00:00 1970");
        assert_eq!(parse_mail_date("Thu Nov 26 10:00:00 2026"), Some(t));
        assert_eq!(
            parse_mail_date("Thu, 26 Nov 2026 11:00:00 +0100 (CET)"),
            Some(t)
        );
        assert_eq!(parse_mail_date("26 Nov 26 05:00 EST"), Some(t));
        assert_eq!(parse_mail_date("Sat Nov 26 10:00:00 +0000 2026"), Some(t));
        assert_eq!(parse_mail_date("26 Nov 2026"), None, "no time");
        assert_eq!(parse_mail_date("what I heard"), None);
    }

    #[test]
    fn headers_are_unfolded() {
        let m = b"Subject: a long\r\n  subject\r\nFrom: x@y\r\n\r\nSubject: body\r\n";
        assert_eq!(header(m, "subject").as_deref(), Some("a long subject"));
        assert_eq!(header(m, "From").as_deref(), Some("x@y"));
        assert_eq!(header(m, "Date"), None);
    }

    #[test]
    fn write_then_read_round_trips() {
        let messages: [&[u8]; 3] = [
            b"Subject: one\nStatus: O\nX-Mozilla-Status: 0000\n\nFrom here\n>From there\nend",
            b"Subject: two\r\nX-Status:\r\n F\r\n\r\nbody\r\n\r\n",
            b"Subject: three\n\n\nFrom what I heard\n",
        ];
        let flags = [
            MailFlags {
                seen: true,
                flagged: true,
                ..Default::default()
            },
            MailFlags::default(),
            MailFlags {
                answered: true,
                ..Default::default()
            },
        ];
        let mut out = Vec::new();
        for (i, (m, f)) in messages.iter().zip(flags).enumerate() {
            write_message(&mut out, "a b@c", 1_795_687_200 + i as i64, m, f).unwrap();
        }
        let text = String::from_utf8_lossy(&out);
        assert!(text.starts_with("From ab@c Thu Nov 26 10:00:00 2026\nStatus: RO\nX-Status: F\n"));
        assert!(text.contains("\n>From here\n>>From there\nend\n\n"));
        assert!(text.contains("From ab@c Thu Nov 26 10:00:01 2026\r\nStatus: O\r\n"));

        let back = read_all(&out, 1 << 20);
        assert_eq!(back.len(), 3);
        let strip = |m: &[u8]| -> Vec<u8> {
            // The original minus its status headers (replaced on export).
            let mut o = Vec::new();
            write_message(&mut o, "x", 0, m, MailFlags::default()).unwrap();
            read_all(&o, 1 << 20).remove(0).data
        };
        for (i, (got, (m, f))) in back.iter().zip(messages.iter().zip(flags)).enumerate() {
            assert_eq!(got.from_date, Some(1_795_687_200 + i as i64));
            assert_eq!(MailFlags::from_headers(&got.data), Some(f));
            // Same message, apart from the status headers.
            let without = |d: &[u8]| -> Vec<u8> {
                d.split_inclusive(|&b| b == b'\n')
                    .filter(|l| {
                        !(l.starts_with(b"Status:")
                            || l.starts_with(b"X-Status:")
                            || l.starts_with(b"X-Mozilla-Status:"))
                    })
                    .flatten()
                    .copied()
                    .collect()
            };
            assert_eq!(without(&got.data), without(&strip(m)));
        }
        // Bodies survive escaping exactly.
        assert!(back[0].data.ends_with(b"\nFrom here\n>From there\nend\n"));
        assert!(back[1].data.ends_with(b"\r\n\r\nbody\r\n\r\n"));
        assert!(back[2].data.ends_with(b"\n\n\nFrom what I heard\n"));
    }
}
