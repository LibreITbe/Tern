use serde_json::json;

use super::*;

/// Unfold (RFC 6350 §3.2) for checking.
fn unfold(s: &str) -> String {
    s.replace("\r\n ", "")
}

#[test]
fn text_is_escaped() {
    assert_eq!(escape_text("a,b;c\\d\ne"), r"a\,b\;c\\d\ne");
    assert_eq!(escape_text("x\r\ny\rz"), "x\\ny\\nz");
    assert_eq!(param_value("plain"), "plain");
    assert_eq!(param_value("a:b"), "\"a:b\"");
    assert_eq!(param_value("say \"hi\"^\nok"), "say ^'hi^'^^^nok");
}

#[test]
fn long_lines_fold_at_75_octets_without_splitting_characters() {
    let line = format!("NOTE:{}", "é".repeat(100));
    let folded = fold_line(&line);
    assert!(folded.ends_with("\r\n"));
    for l in folded.trim_end_matches("\r\n").split("\r\n") {
        assert!(l.len() <= 75, "{} octets: {l}", l.len());
    }
    assert_eq!(unfold(&folded), format!("{line}\r\n"));
    // Short lines stay as they are.
    assert_eq!(fold_line("FN:Ann"), "FN:Ann\r\n");
    // Exactly 75 octets: no fold.
    let exact = "X".repeat(75);
    assert_eq!(fold_line(&exact), format!("{exact}\r\n"));
    let longer = "X".repeat(76);
    assert_eq!(fold_line(&longer), format!("{}\r\n X\r\n", "X".repeat(75)));
}

#[test]
fn a_full_card_becomes_vcard_4() {
    let card = json!({
        "@type": "Card", "version": "1.0", "kind": "individual", "id": "x",
        "uid": "urn:uuid:1",
        "name": {"full": "Dr. Carol Jones", "components": [
            {"kind": "title", "value": "Dr."}, {"kind": "given", "value": "Carol"},
            {"kind": "given2", "value": "Ann"}, {"kind": "surname", "value": "Jones; Smith"}]},
        "nicknames": {"k": {"name": "CJ"}},
        "emails": {
            "e1": {"address": "carol@example.com", "contexts": {"work": true}},
            "e2": {"address": "carol@home.example", "contexts": {"private": true}, "pref": 1}},
        "phones": {"p1": {"number": "+31 6 1234", "features": {"mobile": true}}},
        "organizations": {"o": {"name": "Example, BV", "units": [{"name": "R&D"}]}},
        "titles": {"t": {"name": "Boss", "kind": "title"}, "r": {"name": "Lead", "kind": "role"}},
        "addresses": {"a": {"contexts": {"private": true}, "components": [
            {"kind": "name", "value": "Main St"}, {"kind": "number", "value": "5"},
            {"kind": "locality", "value": "Town"}, {"kind": "postcode", "value": "1234"},
            {"kind": "country", "value": "NL"}]}},
        "anniversaries": {"b": {"kind": "birth", "date": {"@type": "PartialDate", "year": 1980, "month": 2, "day": 3}},
                          "w": {"kind": "wedding", "date": {"@type": "PartialDate", "month": 6, "day": 1}}},
        "links": {"l": {"uri": "https://example.com/"}},
        "keywords": {"friends": true, "a,b": true},
        "notes": {"n": {"note": "Line one\nLine two"}},
        "media": {"m": {"kind": "photo", "blobId": "B1", "mediaType": "image/png"},
                  "logo": {"kind": "logo", "uri": "https://example.com/l.png"}},
    });
    let out = cards_to_vcard(&[(card, Some("data:image/png;base64,AAAA".into()))]);
    let text = unfold(&out);
    let lines: Vec<&str> = text.split("\r\n").collect();
    assert_eq!(lines[0], "BEGIN:VCARD");
    assert_eq!(lines[1], "VERSION:4.0");
    for expected in [
        "UID:urn:uuid:1",
        "FN:Dr. Carol Jones",
        r"N:Jones\; Smith;Carol;Ann;Dr.;",
        "NICKNAME:CJ",
        "EMAIL;TYPE=home;PREF=1:carol@home.example",
        "EMAIL;TYPE=work:carol@example.com",
        "TEL;TYPE=cell:+31 6 1234",
        "ORG:Example\\, BV;R&D",
        "TITLE:Boss",
        "ROLE:Lead",
        "ADR;TYPE=home:;;Main St 5;Town;;1234;NL",
        "BDAY:19800203",
        "ANNIVERSARY:--0601",
        "URL:https://example.com/",
        "CATEGORIES:a\\,b,friends",
        "NOTE:Line one\\nLine two",
        "PHOTO:data:image/png;base64,AAAA",
        "LOGO:https://example.com/l.png",
        "END:VCARD",
    ] {
        assert!(lines.contains(&expected), "missing {expected:?} in\n{text}");
    }
    // Preferred address first.
    let home = lines.iter().position(|l| l.contains("carol@home")).unwrap();
    let work = lines
        .iter()
        .position(|l| l.contains("carol@example"))
        .unwrap();
    assert!(home < work);
    assert!(
        !lines.iter().any(|l| l.starts_with("KIND")),
        "individual is the default"
    );
    assert!(out.ends_with("END:VCARD\r\n"));
}

#[test]
fn groups_list_their_members() {
    let group = json!({"kind": "group", "uid": "urn:uuid:g", "name": {"full": "Team"},
        "members": {"urn:uuid:b": true, "urn:uuid:a": true, "urn:uuid:gone": false}});
    let text = unfold(&cards_to_vcard(&[(group, None)]));
    assert!(text.contains("KIND:group\r\n"));
    assert!(text.contains("FN:Team\r\n"));
    assert!(text.contains("MEMBER:urn:uuid:a\r\nMEMBER:urn:uuid:b\r\n"));
    assert!(!text.contains("gone"));
}

#[test]
fn photos_without_a_download_are_left_out_and_names_fall_back() {
    let card = json!({"emails": {"e": {"address": "x@y.z"}},
        "media": {"m": {"kind": "photo", "blobId": "B"}}});
    let text = cards_to_vcard(&[(card, None)]);
    assert!(text.contains("FN:x@y.z\r\n"));
    assert!(!text.contains("PHOTO"));
    let two = cards_to_vcard(&[
        (json!({"name": {"full": "A"}}), None),
        (json!({"name": {"full": "B"}}), None),
    ]);
    assert_eq!(two.matches("BEGIN:VCARD").count(), 2);
}
