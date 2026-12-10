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
    // The pixel is a tracker (named, never loaded), the logo an ordinary remote image.
    assert_eq!(r.remote_blocked, 1);
    assert_eq!(r.trackers, ["tracker.example"]);
}

#[test]
fn links_lose_tracking_parameters() {
    let r = html(
        "<a href=\"https://shop.example/sale?utm_source=mail&amp;id=7&amp;fbclid=x\">Sale</a>",
    );
    let b = body(&r);
    assert!(b.contains("https://shop.example/sale?id=7"), "{b}");
    assert!(!b.contains("utm_") && !b.contains("fbclid"), "{b}");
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

// --- phishing hints -----------------------------------------------------------

fn warnings(body: &str) -> (u32, String) {
    let r = html(body);
    (r.link_warnings, r.document)
}

#[test]
fn link_text_naming_another_site_is_marked() {
    for body in [
        r#"<a href="https://evil.example/login">paypal.com/login</a>"#,
        r#"<a href="https://evil.example/">https://bank.example</a>"#,
        r#"<a href="http://evil.example">www.bank.example</a>"#,
        // Userinfo trick: the real host is after the @.
        r#"<a href="https://bank.example@evil.example/">https://bank.example/</a>"#,
        // Same text, other country's registry.
        r#"<a href="https://shop.example.co.uk/">example.com</a>"#,
        r#"<a href="https://evil.example/"><b>bank.</b><i>example</i></a>"#,
    ] {
        let (n, doc) = warnings(body);
        assert_eq!(n, 1, "{body}");
        assert!(doc.contains("tern-link-warning"), "{doc}");
        assert!(
            doc.contains("evil.example</span>") || doc.contains("shop.example.co.uk</span>"),
            "{doc}"
        );
    }
}

#[test]
fn honest_links_are_not_marked() {
    for body in [
        // Same site, subdomains, tracking redirects on the same domain.
        r#"<a href="https://www.bank.example/login">bank.example</a>"#,
        r#"<a href="https://login.bank.example/">https://www.bank.example/account</a>"#,
        r#"<a href="https://click.news.bank.example/t?u=https%3A%2F%2Fother.example">bank.example/offers</a>"#,
        r#"<a href="https://mail.example.co.uk/">www.example.co.uk</a>"#,
        // Ordinary words and file names are not addresses.
        r#"<a href="https://evil.example/">Click here</a>"#,
        r#"<a href="https://files.example/x">report.pdf</a>"#,
        r#"<a href="https://evil.example/">e.g.</a>"#,
        r#"<a href="https://evil.example/">version 1.5</a>"#,
        // Addresses.
        r#"<a href="mailto:help@bank.example">help@bank.example</a>"#,
        r#"<a href="mailto:x@evil.example">bank.example</a>"#,
        r#"<a href="https://evil.example/">support@bank.example</a>"#,
        r#"<a href="https://bank.example/"><img src="cid:x" alt="paypal.com"></a>"#,
    ] {
        let (n, doc) = warnings(body);
        assert_eq!(n, 0, "{body}: {doc}");
    }
    let plain = render(
        &[BodyChunk::Text("See https://bank.example/x".into())],
        &HashMap::new(),
        &HashMap::new(),
    );
    assert_eq!(plain.link_warnings, 0);
}

#[test]
fn ip_and_lookalike_hosts_are_marked() {
    for (body, shown) in [
        (
            r#"<a href="http://192.168.10.5/login">Sign in</a>"#,
            "192.168.10.5",
        ),
        (
            r#"<a href="http://[2001:db8::1]/">here</a>"#,
            "[2001:db8::1]",
        ),
        (
            r#"<a href="https://xn--pypal-4ve.com/">paypal</a>"#,
            "xn--pypal-4ve.com",
        ),
        (
            r#"<a href="https://p&#1072;ypal.com/">PayPal</a>"#,
            "p\u{430}ypal.com",
        ),
    ] {
        let (n, doc) = warnings(body);
        assert_eq!(n, 1, "{body}");
        assert!(doc.contains(&format!("{shown}</span>")), "{doc}");
    }
    // Plain-text links too.
    let plain = render(
        &[BodyChunk::Text("Log in at http://10.0.0.1/bank now".into())],
        &HashMap::new(),
        &HashMap::new(),
    );
    assert_eq!(plain.link_warnings, 1);
}

#[test]
fn link_markers_cannot_be_forged_into_markup() {
    // The host comes from an attribute: it is escaped in the marker.
    // (ammonia already drops such hrefs; the marker escapes regardless.)
    let (doc, n) = crate::links::mark_links(
        r#"<a href="https://a&quot;&gt;&lt;b&gt;x.example/">bank.example</a>"#,
    );
    assert_eq!(n, 1);
    assert!(!doc.contains("<b>x"), "{doc}");
    // Style blocks aren't scanned as markup.
    let (n, _) = warnings(r#"<style>a[title="<a href='http://1.2.3.4/'>"]{}</style><p>hi</p>"#);
    assert_eq!(n, 0);
}

#[test]
fn registrable_domains() {
    use crate::links::registrable_domain as r;
    assert_eq!(r("mail.google.com"), "google.com");
    assert_eq!(r("a.b.example.co.uk"), "example.co.uk");
    assert_eq!(r("example.com.au"), "example.com.au");
    assert_eq!(r("localhost"), "localhost");
}

#[test]
fn risky_attachment_names() {
    use crate::{RiskyAttachment::*, risky_attachment as risky};
    for name in [
        "setup.exe",
        "Setup.EXE",
        "x.msi",
        "run.bat",
        "a.cmd",
        "s.scr",
        "a.js",
        "a.jse",
        "a.vbs",
        "a.vbe",
        "a.wsf",
        "a.ps1",
        "a.jar",
        "a.hta",
        "a.lnk",
        "disk.iso",
        "disk.img",
        "budget.xlsm",
        "letter.docm",
        "deck.pptm",
        "tool.com",
    ] {
        assert_eq!(
            risky(Some(name), "application/octet-stream"),
            Some(RunsCode),
            "{name}"
        );
    }
    assert_eq!(
        risky(Some("invoice.pdf.exe"), "application/pdf"),
        Some(Disguised)
    );
    assert_eq!(risky(Some("photo.jpg .scr"), "image/jpeg"), Some(Disguised));
    // Right-to-left override: shows as "invoiceexe.pdf".
    assert_eq!(
        risky(Some("invoice\u{202e}fdp.exe"), "application/pdf"),
        Some(RunsCode)
    );
    assert_eq!(
        risky(Some("run.exe. "), ""),
        Some(RunsCode),
        "trailing dots and spaces"
    );
    assert_eq!(
        risky(
            Some("data"),
            "application/vnd.ms-excel.sheet.macroEnabled.12"
        ),
        Some(RunsCode)
    );
    assert_eq!(
        risky(None, "application/x-msdownload; name=x"),
        Some(RunsCode)
    );
    for name in [
        "invoice.pdf",
        "photo.jpg",
        "report.docx",
        "archive.zip",
        "exe",
        "notes.txt",
        "my.exe.pdf",
    ] {
        assert_eq!(risky(Some(name), "application/pdf"), None, "{name}");
    }
}

#[test]
fn cid_check_survives_multibyte_characters() {
    // A multi-byte character right at byte 4 of an image source must not panic. (ammonia drops
    // such sources before the filter sees them today; the byte comparison keeps it that way
    // if the order ever changes.)
    for src in ["ciaé.png", "cidé", "ciéx", "€€€€"] {
        let html = format!("<img src=\"{src}\">");
        let _ = render(
            &[BodyChunk::Html(html)],
            &Default::default(),
            &Default::default(),
        );
    }
}

#[test]
fn the_title_tag_is_not_shown() {
    // Newsletters carry their subject in <title>: its text showed above the body.
    let r = html(
        "<html><head><title>Big news this week</title><style>p{color:red}</style></head>\
         <body><p>Hello</p></body></html>",
    );
    let b = body(&r);
    assert!(!b.contains("Big news"), "{b}");
    assert!(b.contains("<p>Hello</p>"), "{b}");
    assert!(b.contains("p{color:red}"), "{b}");
}

fn folded(chunk: BodyChunk) -> Rendered {
    render_folding(&[chunk], &HashMap::new(), &HashMap::new(), true)
}

const LONG: &str = "This is the earlier message with enough words in it to be worth folding away, \
    because it goes on for quite a while about the plans for next week and the budget.";

#[test]
fn gmail_quote_folds_and_keeps_the_attribution() {
    let mail = format!(
        "<div dir=\"ltr\">Sounds good, see you then.</div><br><div class=\"gmail_quote\">\
         <div class=\"gmail_attr\">On Mon, Bob wrote:<br></div>\
         <blockquote class=\"gmail_quote\">{LONG}</blockquote></div>"
    );
    let r = folded(BodyChunk::Html(mail));
    assert!(r.folded_quote);
    let b = body(&r);
    let fold = b.find("<details class=\"tern-quote\">").unwrap();
    assert!(b.find("On Mon, Bob wrote:").unwrap() < fold);
    assert!(b.find("earlier message").unwrap() > fold);
    assert!(b.find("Sounds good").unwrap() < fold);
}

#[test]
fn interleaved_and_bottom_replies_stay_open() {
    let mail = format!(
        "<p>On Mon, Bob wrote:</p><blockquote>{LONG}</blockquote>\
         <p>My answer to that is written below the quote, as some people prefer to do.</p>"
    );
    assert!(!folded(BodyChunk::Html(mail)).folded_quote);
}

#[test]
fn short_quotes_and_bare_quotes_stay_open() {
    let short = "<p>Yes.</p><blockquote>Can you come?</blockquote>".to_owned();
    assert!(!folded(BodyChunk::Html(short)).folded_quote);
    // Nothing of its own before the quote.
    let bare = format!("<blockquote>{LONG}</blockquote>");
    assert!(!folded(BodyChunk::Html(bare)).folded_quote);
}

#[test]
fn outlook_header_folds_everything_after_it() {
    let mail = format!(
        "<div class=\"WordSection1\"><p class=\"MsoNormal\">Thanks, done.</p>\
         <div style=\"border:none;border-top:solid #E1E1E1 1.0pt\"><p class=\"MsoNormal\">\
         <b>Van:</b> Bob<br><b>Verzonden:</b> maandag<br><b>Aan:</b> Alice<br>\
         <b>Onderwerp:</b> Plannen</p></div><p class=\"MsoNormal\">{LONG}</p></div>"
    );
    let r = folded(BodyChunk::Html(mail));
    assert!(r.folded_quote);
    let b = body(&r);
    let fold = b.find("<details").unwrap();
    assert!(b.find("Thanks, done.").unwrap() < fold);
    assert!(b.find("Verzonden:").unwrap() > fold);
    assert!(b.find("earlier message").unwrap() > fold);
    // The fold closes inside WordSection1, so the markup stays nested.
    assert!(b.find("</details></div>").is_some());
}

#[test]
fn a_from_line_without_a_header_block_is_text() {
    let mail = format!("<p>Thanks!</p><p>From: the team at the office</p><p>{LONG}</p>");
    assert!(!folded(BodyChunk::Html(mail)).folded_quote);
}

#[test]
fn plain_text_quote_folds() {
    let text =
        format!("Fine by me.\n\nOn Mon, Bob wrote:\n> {LONG}\n>\n> Second line\n> Third\n\n");
    let r = folded(BodyChunk::Text(text));
    assert!(r.folded_quote);
    let b = body(&r);
    assert!(b.find("Bob wrote:").unwrap() < b.find("<details").unwrap());
    assert!(b.contains("&gt; Second line"));
    // Without folding, nothing changes.
    let plain = render(
        &[BodyChunk::Text("a\n> b\n> c\n> d".into())],
        &HashMap::new(),
        &HashMap::new(),
    );
    assert!(!plain.document.contains("<details"));
}

#[test]
fn print_opens_folded_quotes() {
    let mail = format!("<p>Ok.</p><blockquote>{LONG}</blockquote>");
    let r = folded(BodyChunk::Html(mail));
    let doc = print_document(
        &PrintLabels {
            from: "From".into(),
            to: "To".into(),
            cc: "Cc".into(),
            date: "Date".into(),
        },
        &[PrintMessage {
            subject: "S".into(),
            from: "a".into(),
            to: String::new(),
            cc: String::new(),
            date: String::new(),
            document: r.document,
        }],
    );
    assert!(doc.contains("<details class=\"tern-quote\" open>"));
}
