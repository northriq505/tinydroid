//! A notification of the live app, on its way to the Windows desktop (Tahap 2).
//! Notes.java sends `note <pkg> <label> <title> <text>`, each field base64, so
//! any words survive the trip. Nothing here leaves the computer.

fn value(c: u8) -> Option<u32> {
    match c {
        b'A'..=b'Z' => Some((c - b'A') as u32),
        b'a'..=b'z' => Some((c - b'a' + 26) as u32),
        b'0'..=b'9' => Some((c - b'0' + 52) as u32),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

/// Plain base64, padding or none. None if it is not base64 at all.
pub fn un64(s: &str) -> Option<String> {
    let b: Vec<u8> = s.bytes().filter(|c| *c != b'=').collect();
    if b.len() % 4 == 1 { return None; }
    let mut out = Vec::new();
    for chunk in b.chunks(4) {
        let mut n: u32 = 0;
        for (i, c) in chunk.iter().enumerate() { n |= value(*c)? << (18 - 6 * i); }
        out.push((n >> 16) as u8);
        if chunk.len() > 2 { out.push((n >> 8) as u8); }
        if chunk.len() > 3 { out.push(n as u8); }
    }
    String::from_utf8(out).ok()
}

/// `note ...` into (package, label, title, text). A field that does not decode
/// is empty rather than fatal: a balloon with less in it beats none.
pub fn parse(s: &str) -> Option<(String, String, String, String)> {
    let rest = s.strip_prefix("note ")?;
    let mut f = rest.split(' ');
    let pkg = un64(f.next()?)?;
    let label = f.next().and_then(un64).unwrap_or_default();
    let title = f.next().and_then(un64).unwrap_or_default();
    let text = f.next().and_then(un64).unwrap_or_default();
    if label.is_empty() && title.is_empty() && text.is_empty() { return None; }
    Some((pkg, label, title, text))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn words_survive() {
        // "com.whatsapp", "WhatsApp", "Ariq", "halo: 100% ✓" in base64
        let s = "note Y29tLndoYXRzYXBw V2hhdHNBcHA= QXJpcQ== aGFsbzogMTAwJSDinJM=";
        assert_eq!(parse(s), Some(("com.whatsapp".into(), "WhatsApp".into(), "Ariq".into(), "halo: 100% ✓".into())));
    }
    #[test]
    fn empty_fields_and_junk() {
        assert_eq!(un64(""), Some(String::new()));
        assert_eq!(un64("!!"), None);
        assert_eq!(parse("note YQ== "), None);
        assert_eq!(parse("toast 2000 hi"), None);
    }
}
