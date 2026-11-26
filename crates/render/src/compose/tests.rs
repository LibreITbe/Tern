use super::*;

const PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

fn png_url() -> String {
    format!("data:image/png;base64,{PNG_B64}")
}

#[test]
fn composer_keeps_formatting_tables_and_fonts() {
    let html = r##"<p><b>bold</b> <i>it</i> <u>u</u> <s>s</s></p>
        <ul><li>one</li></ul><ol start="3"><li>three</li></ol>
        <blockquote>q</blockquote><h2>Title</h2>
        <table border="1"><tbody><tr><td colspan="2">cell</td></tr></tbody></table>
        <font face="Georgia" color="#c00">red</font>
        <span style="color: red; font-family: Georgia; font-size: 18px">styled</span>
        <a href="https://example.com">link</a>"##;
    let out = sanitize_compose(html);
    for kept in [
        "<b>bold</b>",
        "<i>it</i>",
        "<u>u</u>",
        "<s>s</s>",
        "<ul>",
        "<ol start=\"3\">",
        "<blockquote>",
        "<h2>",
        "<table border=\"1\">",
        "<td colspan=\"2\">",
        "<font face=\"Georgia\" color=\"#c00\">",
        "color:red",
        "font-family:Georgia",
        "font-size:18px",
        "href=\"https://example.com\"",
    ] {
        assert!(out.contains(kept), "missing {kept:?} in {out}");
    }
}

#[test]
fn composer_strips_active_and_remote_content() {
    let html = r#"<script>alert(1)</script><img src="x" onerror="alert(1)">
        <img src="https://tracker.example/p.gif"><a href="javascript:alert(1)">j</a>
        <iframe src="https://e.example"></iframe><form><input></form>
        <span style="position:fixed;top:0;background:url(https://t.example/x)">s</span>
        <style>body{}</style><img src="data:image/svg+xml;base64,PHN2Zz4=">"#;
    let out = sanitize_compose(html);
    for gone in [
        "<script",
        "onerror",
        "tracker.example",
        "javascript:",
        "<iframe",
        "<form",
        "<input",
        "position",
        "url(",
        "<style",
        "svg",
    ] {
        assert!(
            !out.to_lowercase().contains(gone),
            "found {gone:?} in {out}"
        );
    }
}

#[test]
fn composer_keeps_data_and_cid_images_only() {
    let out = sanitize_compose(&format!(
        r#"<img src="{}" alt="a"><img src="cid:logo@x"><img src="http://x/y.png">"#,
        png_url()
    ));
    assert!(out.contains(&png_url()));
    assert!(out.contains("src=\"cid:logo@x\""));
    assert_eq!(out.matches("src=").count(), 2, "{out}");
}

#[test]
fn pasted_html_keeps_structure_but_not_baked_in_styles() {
    // What WebKitGTK hands us for foreign clipboard HTML in the dark theme.
    let pasted = r#"<p style="color:rgb(255, 255, 255);font-size:medium">Pasted <i>italic</i> <b>bold</b></p>
        <ul><li style="color:#fff">x</li></ul><font color="white" face="Arial">f</font>
        <a style="color:rgb(255,255,255)" href="https://e.example">l</a><table><tr><td style="color:#fff">c</td></tr></table>"#;
    let out = sanitize_paste(pasted);
    assert!(!out.contains("style=") && !out.contains("color"), "{out}");
    for kept in [
        "<i>italic</i>",
        "<b>bold</b>",
        "<li>x</li>",
        "<font>f</font>",
        "href=\"https://e.example\"",
        "<td>c</td>",
    ] {
        assert!(out.contains(kept), "missing {kept:?} in {out}");
    }
}

#[test]
fn images_without_an_accepted_source_are_removed_entirely() {
    let out = sanitize_compose(
        r#"<p>a<img src="https://t.example/x" style="color:red" alt="x">b<img alt="y" src="cid:k@x"></p>"#,
    );
    assert_eq!(out, r#"<p>ab<img alt="y" src="cid:k@x"></p>"#);
}

#[test]
fn oversized_or_broken_data_images_are_dropped() {
    let huge = base64::engine::general_purpose::STANDARD.encode(vec![0u8; MAX_INLINE_IMAGE + 1]);
    let out = sanitize_compose(&format!(
        r#"<img src="data:image/png;base64,{huge}"><img src="data:image/png;base64,!!!">"#
    ));
    assert!(!out.contains("src="), "{}", &out[..out.len().min(200)]);
}

#[test]
fn inline_images_become_cid_parts_once_each() {
    let html = format!(
        r#"<p>a<img src="{0}">b<img src="{0}"><img src="cid:keep@x"></p>"#,
        png_url()
    );
    let (out, parts) = extract_inline_images(&html, "d42");
    assert_eq!(parts.len(), 1, "identical images share a part");
    assert_eq!(parts[0].cid, "img1.d42@tern");
    assert_eq!(parts[0].mime_type, "image/png");
    assert!(parts[0].data.starts_with(b"\x89PNG"));
    assert_eq!(out.matches("src=\"cid:img1.d42@tern\"").count(), 2, "{out}");
    assert!(out.contains("src=\"cid:keep@x\""));
    assert!(!out.contains("data:"));
}

#[test]
fn quotes_drop_original_cid_images_and_escape_text() {
    let q = quote_body(&[
        BodyChunk::Html("<p>Hi <img src=\"cid:sig@x\"><script>x()</script></p>".into()),
        BodyChunk::Text("a < b\nhttps://e.example".into()),
    ]);
    assert!(q.contains("<p>Hi </p>"), "{q}");
    assert!(!q.contains("cid:") && !q.contains("script"), "{q}");
    assert!(q.contains("a &lt; b"), "{q}");
    assert!(q.contains("white-space: pre-wrap"), "{q}");
}

#[test]
fn plain_text_alternative_keeps_structure() {
    let html = r#"<h2>Plan</h2><p>Hello   <b>Alice</b>,<br>see <a href="https://e.example/doc">the doc</a>.</p>
        <ul><li>one</li><li>two</li></ul><ol start="5"><li>five</li><li>six</li></ol>
        <blockquote><p>quoted</p><p>more</p></blockquote>
        <table><tr><td>a</td><td>b</td></tr></table>
        <p><a href="https://same.example">https://same.example</a> <a href="mailto:x@y.org">mail me</a></p>
        <pre>  keep   spacing</pre>"#;
    let text = html_to_text(html);
    let expected = "Plan\n\nHello Alice,\nsee the doc <https://e.example/doc>.\n\n- one\n- two\n\n5. five\n6. six\n\n> quoted\n>\n> more\n\na b\n\nhttps://same.example mail me\n\n  keep   spacing";
    assert_eq!(text, expected, "\n---\n{text}\n---");
}

#[test]
fn only_the_signature_marker_class_survives() {
    let out = sanitize_compose(
        r#"<div class="tern-signature evil">sig</div><p class="tern-signature">x</p>"#,
    );
    assert_eq!(out, r#"<div class="tern-signature">sig</div><p>x</p>"#);
}

#[test]
fn an_imported_html_document_keeps_only_its_body() {
    let file = r#"<!DOCTYPE html><html><head><meta charset="utf-8"><title>My signature</title>
<style>p { color: red }</style><script>alert(1)</script></head>
<body><p style="color: #333">Jane Doe</p><img src="https://track.example/logo.png"><a href="javascript:x()">x</a></body></html>"#;
    assert_eq!(
        sanitize_compose(file).trim(),
        r#"<p style="color:#333">Jane Doe</p><a rel="noopener noreferrer">x</a>"#
    );
}
