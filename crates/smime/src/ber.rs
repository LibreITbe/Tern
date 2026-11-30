//! BER → DER, enough for CMS as mail programs send it: indefinite lengths
//! (Outlook and OpenSSL's streaming output) and constructed strings (an OCTET
//! STRING in pieces). The `der` crate reads DER only.

use crate::{Result, SmimeError};

const MAX_DEPTH: usize = 64;

/// The input in DER form (unchanged when it already is).
pub fn to_der(input: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(input.len());
    // Trailing bytes after the element (e.g. padding) are ignored.
    element(input, &mut out, 0, false)?;
    Ok(out)
}

fn bad(m: &str) -> SmimeError {
    SmimeError::Malformed(format!("BER: {m}"))
}

/// (tag bytes, constructed, header length after the tag) of the element at `input`.
fn tag(input: &[u8]) -> Result<(usize, bool)> {
    let first = *input.first().ok_or_else(|| bad("truncated"))?;
    let constructed = first & 0x20 != 0;
    if first & 0x1f != 0x1f {
        return Ok((1, constructed));
    }
    let mut n = 1;
    loop {
        let b = *input.get(n).ok_or_else(|| bad("truncated tag"))?;
        n += 1;
        if b & 0x80 == 0 {
            return Ok((n, constructed));
        }
        if n > 6 {
            return Err(bad("tag too long"));
        }
    }
}

/// (length or None for indefinite, bytes used).
fn length(input: &[u8]) -> Result<(Option<usize>, usize)> {
    let first = *input.first().ok_or_else(|| bad("truncated length"))?;
    if first < 0x80 {
        return Ok((Some(first as usize), 1));
    }
    if first == 0x80 {
        return Ok((None, 1));
    }
    let n = (first & 0x7f) as usize;
    if n > 4 || input.len() < 1 + n {
        return Err(bad("length"));
    }
    let len = input[1..=n]
        .iter()
        .fold(0usize, |a, b| (a << 8) | *b as usize);
    Ok((Some(len), 1 + n))
}

fn write_length(out: &mut Vec<u8>, len: usize) {
    if len < 0x80 {
        out.push(len as u8);
    } else {
        let bytes: Vec<u8> = len
            .to_be_bytes()
            .into_iter()
            .skip_while(|b| *b == 0)
            .collect();
        out.push(0x80 | bytes.len() as u8);
        out.extend_from_slice(&bytes);
    }
}

/// The children of a constructed element's content: (start, end) of each, and
/// the bytes used (for indefinite lengths, including the end-of-contents).
fn children(
    content: &[u8],
    definite: Option<usize>,
    depth: usize,
) -> Result<(Vec<Vec<u8>>, usize)> {
    let mut items = Vec::new();
    let mut at = 0;
    loop {
        match definite {
            Some(len) if at >= len => return Ok((items, len)),
            None if content.get(at..at + 2) == Some(&[0, 0]) => return Ok((items, at + 2)),
            _ => {}
        }
        if at >= content.len() {
            return Err(bad("truncated contents"));
        }
        let mut child = Vec::new();
        // A [0] right after a SEQUENCE is CMS's encryptedContent: an IMPLICIT
        // OCTET STRING, sent in pieces when streamed (the EXPLICIT [0] of
        // eContent follows an OBJECT IDENTIFIER instead).
        let previous = items.last().and_then(|p: &Vec<u8>| p.first().copied());
        let implicit_octets = previous == Some(0x30) && content.get(at) == Some(&0xa0);
        let used = element(
            &content[at..definite.unwrap_or(content.len())],
            &mut child,
            depth + 1,
            implicit_octets,
        )?;
        items.push(child);
        at += used;
    }
}

/// Converts one element; returns the input bytes it used.
fn element(input: &[u8], out: &mut Vec<u8>, depth: usize, implicit_octets: bool) -> Result<usize> {
    if depth > MAX_DEPTH {
        return Err(bad("nested too deep"));
    }
    let (tag_len, constructed) = tag(input)?;
    let (len, len_len) = length(&input[tag_len..])?;
    let start = tag_len + len_len;
    let tag_bytes = &input[..tag_len];
    if !constructed {
        let len = len.ok_or_else(|| bad("indefinite primitive"))?;
        let end = start
            .checked_add(len)
            .filter(|e| *e <= input.len())
            .ok_or_else(|| bad("truncated"))?;
        out.extend_from_slice(tag_bytes);
        write_length(out, len);
        out.extend_from_slice(&input[start..end]);
        return Ok(end);
    }
    let content = &input[start..];
    if let Some(l) = len
        && l > content.len()
    {
        return Err(bad("truncated"));
    }
    let (items, used) = children(content, len, depth)?;
    // Constructed universal strings (OCTET STRING 0x24, BIT STRING 0x23, …) become primitive.
    let universal_string = tag_len == 1 && matches!(input[0], 0x23 | 0x24 | 0x2c | 0x36 | 0x3a);
    let pieces = implicit_octets && items.iter().all(|i| i.first() == Some(&0x04));
    if universal_string || pieces {
        let mut joined = Vec::new();
        for item in &items {
            // Each piece is a primitive element of the same kind: keep its contents.
            let (t, _) = tag(item)?;
            let (l, ll) = length(&item[t..])?;
            let l = l.ok_or_else(|| bad("indefinite piece"))?;
            joined.extend_from_slice(&item[t + ll..t + ll + l]);
        }
        out.push(input[0] & !0x20);
        write_length(out, joined.len());
        out.extend_from_slice(&joined);
    } else {
        let body: Vec<u8> = items.concat();
        out.extend_from_slice(tag_bytes);
        write_length(out, body.len());
        out.extend_from_slice(&body);
    }
    Ok(start + used)
}

#[cfg(test)]
mod tests {
    use super::to_der;

    #[test]
    fn indefinite_lengths_and_pieces() {
        // SEQUENCE (indefinite) { OCTET STRING constructed (indefinite) { "ab", "c" } }
        let ber = [
            0x30, 0x80, 0x24, 0x80, 0x04, 0x02, b'a', b'b', 0x04, 0x01, b'c', 0, 0, 0, 0,
        ];
        assert_eq!(
            to_der(&ber).unwrap(),
            [0x30, 0x05, 0x04, 0x03, b'a', b'b', b'c']
        );
        // DER stays as it is.
        let der = [0x30, 0x03, 0x02, 0x01, 0x05];
        assert_eq!(to_der(&der).unwrap(), der);
    }

    #[test]
    fn garbage_is_refused() {
        assert!(to_der(&[0x30, 0x80, 0x04]).is_err());
        assert!(to_der(&[0x04, 0x05, 1]).is_err());
    }
}
