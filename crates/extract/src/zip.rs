//! A minimal zip reader for Office / OpenDocument files: the central directory,
//! stored and deflated entries. No zip64, no encryption (such files give None).
//! Sizes are capped (zip bombs): an entry at most 64 MB unpacked, all entries
//! read from one file together at most 128 MB.

use std::io::Read;

const MAX_ENTRY: u64 = 64 * 1024 * 1024;
const MAX_TOTAL: u64 = 128 * 1024 * 1024;

pub struct Entry {
    pub name: String,
    method: u16,
    compressed: u64,
    size: u64,
    offset: u64,
}

fn u16_at(b: &[u8], i: usize) -> Option<u16> {
    Some(u16::from_le_bytes(b.get(i..i + 2)?.try_into().ok()?))
}

fn u32_at(b: &[u8], i: usize) -> Option<u32> {
    Some(u32::from_le_bytes(b.get(i..i + 4)?.try_into().ok()?))
}

pub struct Zip<'a> {
    bytes: &'a [u8],
    pub entries: Vec<Entry>,
    read: std::cell::Cell<u64>,
}

impl<'a> Zip<'a> {
    pub fn open(bytes: &'a [u8]) -> Option<Self> {
        // End of central directory: in the last 64 KB + 22 bytes.
        let from = bytes.len().saturating_sub(65_557);
        let eocd = (from..bytes.len().saturating_sub(21))
            .rev()
            .find(|&i| u32_at(bytes, i) == Some(0x0605_4b50))?;
        let count = u16_at(bytes, eocd + 10)? as usize;
        let mut at = u32_at(bytes, eocd + 16)? as usize;
        let mut entries = Vec::with_capacity(count.min(4096));
        for _ in 0..count.min(4096) {
            if u32_at(bytes, at)? != 0x0201_4b50 {
                return None;
            }
            let name_len = u16_at(bytes, at + 28)? as usize;
            let extra_len = u16_at(bytes, at + 30)? as usize;
            let comment_len = u16_at(bytes, at + 32)? as usize;
            let name =
                String::from_utf8_lossy(bytes.get(at + 46..at + 46 + name_len)?).into_owned();
            entries.push(Entry {
                name,
                method: u16_at(bytes, at + 10)?,
                compressed: u32_at(bytes, at + 20)? as u64,
                size: u32_at(bytes, at + 24)? as u64,
                offset: u32_at(bytes, at + 42)? as u64,
            });
            at += 46 + name_len + extra_len + comment_len;
        }
        Some(Self {
            bytes,
            entries,
            read: std::cell::Cell::new(0),
        })
    }

    /// The unpacked bytes of the entry called `name`.
    pub fn read(&self, name: &str) -> Option<Vec<u8>> {
        let e = self.entries.iter().find(|e| e.name == name)?;
        self.read_entry(e)
    }

    pub fn read_entry(&self, e: &Entry) -> Option<Vec<u8>> {
        if e.size > MAX_ENTRY || self.read.get() + e.size > MAX_TOTAL {
            return None;
        }
        let at = e.offset as usize;
        if u32_at(self.bytes, at)? != 0x0403_4b50 {
            return None;
        }
        let start =
            at + 30 + u16_at(self.bytes, at + 26)? as usize + u16_at(self.bytes, at + 28)? as usize;
        let data = self
            .bytes
            .get(start..start.checked_add(e.compressed as usize)?)?;
        let out = match e.method {
            0 => data.to_vec(),
            8 => {
                let mut out = Vec::with_capacity(e.size.min(MAX_ENTRY) as usize);
                // Never trust the declared size: stop one byte past it.
                flate2::read::DeflateDecoder::new(data)
                    .take(e.size + 1)
                    .read_to_end(&mut out)
                    .ok()?;
                if out.len() as u64 > e.size {
                    return None;
                }
                out
            }
            _ => return None,
        };
        self.read.set(self.read.get() + out.len() as u64);
        Some(out)
    }
}

#[cfg(test)]
pub mod tests {
    use std::io::Write;

    /// A zip with deflated entries (for tests).
    pub fn make(files: &[(&str, &str)]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut central = Vec::new();
        for (name, content) in files {
            let mut enc =
                flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::default());
            enc.write_all(content.as_bytes()).unwrap();
            let data = enc.finish().unwrap();
            let offset = out.len() as u32;
            let local = |v: &mut Vec<u8>, sig: u32| {
                v.extend(sig.to_le_bytes());
            };
            local(&mut out, 0x0403_4b50);
            out.extend([20, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
            out.extend((data.len() as u32).to_le_bytes());
            out.extend((content.len() as u32).to_le_bytes());
            out.extend((name.len() as u16).to_le_bytes());
            out.extend(0u16.to_le_bytes());
            out.extend(name.as_bytes());
            out.extend(&data);
            local(&mut central, 0x0201_4b50);
            central.extend([20, 0, 20, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
            central.extend((data.len() as u32).to_le_bytes());
            central.extend((content.len() as u32).to_le_bytes());
            central.extend((name.len() as u16).to_le_bytes());
            central.extend([0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
            central.extend(offset.to_le_bytes());
            central.extend(name.as_bytes());
        }
        let cd_at = out.len() as u32;
        out.extend(&central);
        out.extend(0x0605_4b50u32.to_le_bytes());
        out.extend([0, 0, 0, 0]);
        out.extend((files.len() as u16).to_le_bytes());
        out.extend((files.len() as u16).to_le_bytes());
        out.extend((central.len() as u32).to_le_bytes());
        out.extend(cd_at.to_le_bytes());
        out.extend([0, 0]);
        out
    }

    #[test]
    fn reads_back() {
        let z = make(&[("a.xml", "<a>hello</a>"), ("b.txt", "world")]);
        let zip = super::Zip::open(&z).unwrap();
        assert_eq!(zip.entries.len(), 2);
        assert_eq!(zip.read("b.txt").unwrap(), b"world");
        assert_eq!(zip.read("a.xml").unwrap(), b"<a>hello</a>");
        assert!(zip.read("c").is_none());
    }

    #[test]
    fn lies_about_size_are_refused() {
        let mut z = make(&[("a.txt", "a much longer text than declared")]);
        // Patch the central directory's unpacked size down to 3.
        let cd = z
            .windows(4)
            .position(|w| w == 0x0201_4b50u32.to_le_bytes())
            .unwrap();
        z[cd + 24..cd + 28].copy_from_slice(&3u32.to_le_bytes());
        let zip = super::Zip::open(&z).unwrap();
        assert!(zip.read("a.txt").is_none());
    }
}
