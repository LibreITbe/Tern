use super::*;

fn html(s: &str) -> Rendered {
    render(
        &[BodyChunk::Html(s.into())],
        &HashMap::new(),
        &HashMap::new(),
    )
}

/// The sanitized body, without our wrapper (which contains its own <style>/<meta>).
fn body(r: &Rendered) -> &str {
    let start = r.document.find("<body>").unwrap() + "<body>".len();
    let end = r.document.rfind("</body>").unwrap();
    &r.document[start..end]
}

fn png() -> InlineImage {
    InlineImage {
        mime_type: "image/png".into(),
        data: vec![0x89, b'P', b'N', b'G'],
    }
}

// --- scripts and active content -------------------------------------------

#[test]
fn removes_scripts_handlers_and_active_elements() {
    let r = html(concat!(
        "<script>alert(1)</script>",
        "<img src=x onerror=alert(1)>",
        "<body onload=alert(1)><p onclick=\"x()\">hi</p>",
        "<iframe src=\"https://evil.example\"></iframe>",
        "<object data=\"x.swf\"></object><embed src=\"x\">",
        "<form action=\"https://evil.example\"><input name=p></form>",
        "<meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\">",
        "<svg><script>alert(1)</script></svg>",
        "<math><mtext><style><img src=x onerror=alert(1)></style></mtext></math>",
    ));
    let b = body(&r).to_ascii_lowercase();
    for bad in [
        "<script",
        "onerror",
        "onload",
        "onclick",
        "<iframe",
        "<object",
        "<embed",
        "<form",
        "<input",
        "<meta",
        "alert(1)<",
        "evil.example",
    ] {
        assert!(!b.contains(bad), "found {bad:?} in {b}");
    }
    assert!(b.contains("<p>hi</p>"));
}

#[test]
fn javascript_and_data_links_are_removed() {
    let r = html(concat!(
        "<a href=\"javascript:alert(1)\">a</a>",
        "<a href=\"JaVaScRiPt:alert(1)\">b</a>",
        "<a href=\"data:text/html,<script>alert(1)</script>\">c</a>",
        "<a href=\"/relative\">d</a>",
        "<a href=\"vbscript:x\">e</a>",
    ));
    let b = body(&r);
    assert!(!b.contains("href"), "{b}");
}

#[test]
fn safe_links_open_in_new_window_without_referrer() {
    let r =
        html("<a href=\"https://example.com/x?a=1&amp;b=2\">x</a> <a href=\"mailto:a@b.c\">m</a>");
    let b = body(&r);
    assert!(
        b.contains("href=\"https://example.com/x?a=1&amp;b=2\""),
        "{b}"
    );
    assert!(b.contains("href=\"mailto:a@b.c\""), "{b}");
    assert_eq!(b.matches("target=\"_blank\"").count(), 2, "{b}");
    assert_eq!(b.matches("rel=\"noopener noreferrer\"").count(), 2, "{b}");
}

// --- remote content -----------------------------------------------------------

#[test]
fn remote_images_are_removed_and_counted() {
    let r = html(concat!(
        "<img src=\"https://tracker.example/pixel.gif\" width=1 height=1>",
        "<img src=\"http://example.com/logo.png\" alt=\"logo\">",
        "<img src=\"//example.com/protocol-relative.png\">",
    ));
    let b = body(&r);
    assert!(!b.contains("example.com"), "{b}");
    assert!(!b.contains("src="), "{b}");
    assert_eq!(r.remote_blocked, 2);
}

#[test]
fn css_urls_in_style_attributes_are_stripped() {
    let r = html(concat!(
        "<div style=\"color:red; background:url(https://tracker.example/a.png); margin:0\">x</div>",
        "<span style=\"background-image:u\\72l(https://t.example/b)\">y</span>",
    ));
    let b = body(&r);
    assert!(!b.contains("url("), "{b}");
    assert!(!b.contains("tracker.example"), "{b}");
    assert!(!b.contains("t.example"), "{b}");
    assert!(b.contains("color:red"), "{b}");
    assert!(b.contains("margin:0"), "{b}");
    assert_eq!(r.remote_blocked, 2);
}

#[test]
fn background_and_srcset_attributes_are_dropped() {
    let r = html(concat!(
        "<table background=\"https://t.example/bg.png\"><tr><td>x</td></tr></table>",
        "<img srcset=\"https://t.example/a.png 2x\" alt=a>",
    ));
    assert!(!body(&r).contains("t.example"), "{}", body(&r));
}

#[test]
fn style_blocks_are_kept_for_layout() {
    // Newsletters rely on <style>; CSP blocks any url() inside it.
    let r = html("<style>.x{color:red}</style><p class=\"x\">hi</p>");
    let b = body(&r);
    assert!(b.contains("<style>.x{color:red}</style>"), "{b}");
    assert!(b.contains("class=\"x\""), "{b}");
}

// --- inline images ---------------------------------------------------------

#[test]
fn cid_images_become_data_uris() {
    let chunks = [BodyChunk::Html(
        "<img src=\"cid:logo@example\"><img src=\"cid:%3Cmissing%3E\">".into(),
    )];
    assert_eq!(
        referenced_cids(&chunks),
        HashSet::from(["logo@example".to_string(), "<missing>".to_string()])
    );

    let images = HashMap::from([("logo@example".to_string(), png())]);
    let r = render(&chunks, &images, &HashMap::new());
    let b = body(&r);
    assert!(b.contains("src=\"data:image/png;base64,iVBORw==\""), "{b}");
    assert_eq!(
        b.matches("<img").count(),
        2,
        "missing cid keeps the img, without src: {b}"
    );
    assert_eq!(b.matches("src=").count(), 1, "{b}");
    assert_eq!(r.used_cids, HashSet::from(["logo@example".to_string()]));
    assert_eq!(r.remote_blocked, 0);
}

#[test]
fn svg_images_are_never_embedded() {
    let images = HashMap::from([(
        "x".to_string(),
        InlineImage {
            mime_type: "image/svg+xml".into(),
            data: b"<svg onload=alert(1)>".to_vec(),
        },
    )]);
    let r = render(
        &[BodyChunk::Html("<img src=\"cid:x\">".into())],
        &images,
        &HashMap::new(),
    );
    assert!(!body(&r).contains("data:"), "{}", body(&r));

    let r = html("<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">");
    assert!(!body(&r).contains("data:"), "{}", body(&r));
}

#[test]
fn inline_data_raster_images_are_kept() {
    let r = html("<img src=\"data:image/png;base64,iVBORw==\">");
    assert!(body(&r).contains("src=\"data:image/png;base64,iVBORw==\""));
}

#[test]
fn body_sequence_images_are_embedded() {
    let images = HashMap::from([("part-3".to_string(), png())]);
    let r = render(
        &[
            BodyChunk::Text("see photo".into()),
            BodyChunk::Image {
                cid_key: "part-3".into(),
            },
        ],
        &images,
        &HashMap::new(),
    );
    assert!(body(&r).contains("<img alt=\"\" src=\"data:image/png;base64,"));
}

// --- plain text ---------------------------------------------------------------

#[test]
fn plain_text_is_escaped_and_linkified() {
    let out =
        text_to_html("Hi <b>&\n> quoted\nSee https://example.com/a?b=1&c=2. Or (http://x.org/p).");
    assert!(out.contains("Hi &lt;b&gt;&amp;\n&gt; quoted"), "{out}");
    assert!(
        out.contains("<a href=\"https://example.com/a?b=1&amp;c=2\" target=\"_blank\" rel=\"noopener noreferrer\">https://example.com/a?b=1&amp;c=2</a>."),
        "{out}"
    );
    assert!(out.contains("(<a href=\"http://x.org/p\""), "{out}");
    assert!(out.contains("</a>)."), "{out}");
}

#[test]
fn plain_text_cannot_inject_markup_through_urls() {
    let out = text_to_html("https://x.org/\"><script>alert(1)</script>");
    assert!(!out.contains("<script"), "{out}");
    assert!(!out.contains("\"><"), "{out}");
}

#[test]
fn bare_scheme_is_not_a_link() {
    assert_eq!(text_to_html("http:// nothing"), "http:// nothing");
}

// --- document --------------------------------------------------------------

#[test]
fn document_carries_strict_csp_and_base_target() {
    let r = html("<p>x</p>");
    assert!(r.document.starts_with("<!DOCTYPE html>"));
    assert!(r.document.contains(&format!(
        "<meta http-equiv=\"Content-Security-Policy\" content=\"{MAIL_CSP}\">"
    )));
    assert!(r.document.contains("<base target=\"_blank\">"));
}

#[test]
fn mail_cannot_close_our_wrapper_early() {
    let r = html("</div></body></html><script>alert(1)</script><meta http-equiv=refresh>");
    assert!(!r.document.contains("<script"));
    assert_eq!(
        r.document.matches("<meta").count(),
        2,
        "only our two meta tags"
    );
}

// --- allowed remote content -------------------------------------------------

#[test]
fn remote_image_urls_are_listed_deduplicated_and_capped() {
    let mut html = String::from(
        "<img src=\"https://a.example/1.png\"><img src=\"https://a.example/1.png\">\
         <img src=\"cid:x\"><img src=\"data:image/png;base64,AA==\"><img src=\"http://b.example/2.gif\">",
    );
    let urls = referenced_remote_images(&[BodyChunk::Html(html.clone())]);
    assert_eq!(urls, ["https://a.example/1.png", "http://b.example/2.gif"]);

    for i in 0..100 {
        html.push_str(&format!("<img src=\"https://c.example/{i}.png\">"));
    }
    assert_eq!(
        referenced_remote_images(&[BodyChunk::Html(html)]).len(),
        MAX_REMOTE_IMAGES
    );
}

#[test]
fn fetched_remote_images_are_embedded_others_stay_blocked() {
    let remote = HashMap::from([
        ("https://a.example/1.png".to_string(), png()),
        (
            "https://a.example/evil.svg".to_string(),
            InlineImage {
                mime_type: "image/svg+xml".into(),
                data: b"<svg/>".to_vec(),
            },
        ),
    ]);
    let r = render(
        &[BodyChunk::Html(
            "<img src=\"https://a.example/1.png\"><img src=\"https://a.example/evil.svg\"><img src=\"https://t.example/p.gif\">".into(),
        )],
        &HashMap::new(),
        &remote,
    );
    let b = body(&r);
    assert_eq!(b.matches("src=\"data:image/png;base64,").count(), 1, "{b}");
    assert!(!b.contains("example"), "{b}");
    assert_eq!(r.remote_blocked, 2, "svg and unfetched image stay blocked");
}

#[test]
fn knows_whether_a_message_brings_its_own_colours() {
    assert!(!html("<p>Hi <b>there</b></p><blockquote>quoted</blockquote>").own_colors);
    assert!(html(r##"<p style="color:#333">grey</p>"##).own_colors);
    assert!(html(r##"<table bgcolor="#000"><tr><td>x</td></tr></table>"##).own_colors);
    assert!(html(r#"<font color="red">x</font>"#).own_colors);
    assert!(html("<style>.x{background:#fff}</style><p class=x>x</p>").own_colors);
    assert!(!html("<style>p{margin:0}</style><p>The background story</p>").own_colors);
    let plain = render(
        &[BodyChunk::Text("hello".into())],
        &HashMap::new(),
        &HashMap::new(),
    );
    assert!(!plain.own_colors);
}
