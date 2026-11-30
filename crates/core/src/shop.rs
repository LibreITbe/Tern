//! Order cards for shops that put no schema.org data in their mail (Amazon's
//! European shops, verified with an amazon.com.be order confirmation). Read
//! from the message's own text and links, only for mail from the shop's own
//! domain; links are kept only when they point to that shop (https). Delivery
//! dates are left as the shop wrote them (`ShopOrder::delivery`): the app reads
//! them with the calendar's date finder.

use crate::cards::{CardKind, SmartCard};

/// One order found in a shop's mail.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ShopOrder {
    pub card: SmartCard,
    /// The delivery line as written ("Wordt bezorgd tussen 17 december en 22 december").
    pub delivery: Option<String>,
}

const MAX_ORDERS: usize = 6;
const MAX_TITLE: usize = 90;

/// `amazon.<tld>`, `amazon.co.<cc>` / `amazon.com.<cc>` (and their subdomains):
/// the shop's site domain for links, e.g. "amazon.com.be".
fn amazon_domain(address: &str) -> Option<String> {
    let domain = address.rsplit_once('@')?.1.trim().to_ascii_lowercase();
    let labels: Vec<&str> = domain.split('.').collect();
    let at = labels.iter().rposition(|l| *l == "amazon")?;
    let rest = &labels[at + 1..];
    let ok = match rest {
        [tld] => tld.len() >= 2 && tld.chars().all(|c| c.is_ascii_alphabetic()),
        [sld, cc] => {
            matches!(*sld, "co" | "com")
                && cc.len() == 2
                && cc.chars().all(|c| c.is_ascii_alphabetic())
        }
        _ => false,
    };
    ok.then(|| labels[at..].join("."))
}

/// Amazon order numbers: 3-7-7 digits ("403-0049404-9427520").
fn order_numbers(text: &str) -> Vec<(usize, String)> {
    let b = text.as_bytes();
    let mut out: Vec<(usize, String)> = Vec::new();
    let digits = |from: usize, n: usize| -> bool {
        from + n <= b.len() && b[from..from + n].iter().all(u8::is_ascii_digit)
    };
    let mut i = 0;
    while i + 19 <= b.len() {
        let starts = i == 0 || !b[i - 1].is_ascii_alphanumeric();
        let ends = i + 19 == b.len() || !b[i + 19].is_ascii_alphanumeric();
        if starts
            && ends
            && digits(i, 3)
            && b[i + 3] == b'-'
            && digits(i + 4, 7)
            && b[i + 11] == b'-'
            && digits(i + 12, 7)
        {
            let n = text[i..i + 19].to_owned();
            if !out.iter().any(|(_, m)| *m == n) {
                out.push((i, n));
            }
            i += 19;
        } else {
            i += 1;
        }
    }
    out
}

/// The status from the subject's first word ("Besteld: …", "Shipped: …").
fn subject_status(subject: &str) -> Option<&'static str> {
    let head = subject.split([':', '|']).next()?.trim().to_lowercase();
    let has = |words: &[&str]| words.iter().any(|w| head.starts_with(w));
    if has(&["geannuleerd", "cancel", "storniert", "annul"]) {
        Some("Cancelled")
    } else if has(&["bezorgd", "delivered", "zugestellt", "livré", "geleverd"]) {
        Some("Delivered")
    } else if has(&[
        "onderweg voor bezorging",
        "wordt vandaag bezorgd",
        "out for delivery",
        "arriving today",
        "wird heute zugestellt",
        "en cours de livraison",
    ]) {
        Some("OutForDelivery")
    } else if has(&["verzonden", "shipped", "versandt", "verschickt", "expédié"]) {
        Some("InTransit")
    } else if has(&["besteld", "ordered", "bestellt", "commandé", "your amazon"]) {
        Some("Ordered")
    } else {
        None
    }
}

/// Lines that say when the order arrives.
fn is_delivery_line(line: &str) -> bool {
    let l = line.to_lowercase();
    [
        "bezorgd",
        "geleverd",
        "levering",
        "arriving",
        "arrives",
        "delivery",
        "delivered",
        "zustellung",
        "zugestellt",
        "lieferung",
        "livraison",
        "livré",
    ]
    .iter()
    .any(|w| l.contains(w))
        && l.chars().count() <= 120
}

fn is_quantity_line(line: &str) -> bool {
    let l = line.trim().to_lowercase();
    [
        "aantal:",
        "quantity:",
        "qty:",
        "menge:",
        "anzahl:",
        "quantité",
    ]
    .iter()
    .any(|w| l.starts_with(w))
}

fn item_name(line: &str) -> Option<String> {
    // Links written out after their text ("Name <https://…>") are left out.
    let mut line = line.to_owned();
    while let Some(start) = line.find("<http") {
        let end = line[start..]
            .find('>')
            .map_or(line.len(), |e| start + e + 1);
        line.replace_range(start..end, " ");
    }
    let name = line
        .trim()
        .trim_start_matches(['*', '-', '•', '·'])
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if name.chars().count() < 3 || name.starts_with("http") {
        return None;
    }
    if name.chars().count() <= MAX_TITLE {
        return Some(name);
    }
    // Shorten at a word, at a natural break when there is one.
    let cut: String = name.chars().take(MAX_TITLE).collect();
    let cut = cut
        .find([',', '|'])
        .filter(|p| *p >= 20)
        .map(|p| cut[..p].to_owned())
        .unwrap_or_else(|| {
            cut.rsplit_once(' ')
                .map_or(cut.clone(), |(a, _)| a.to_owned())
        });
    Some(format!("{}…", cut.trim_end()))
}

/// The https links of an HTML document whose host is `www.<domain>` or `<domain>`.
fn shop_links(html: &str, domain: &str) -> Vec<String> {
    let lower = html.to_ascii_lowercase();
    let mut out = Vec::new();
    let mut from = 0;
    while let Some(p) = lower[from..].find("href=") {
        let start = from + p + 5;
        let quote = html.as_bytes().get(start).copied();
        let (s, end) = match quote {
            Some(q @ (b'"' | b'\'')) => {
                let e = html[start + 1..].find(q as char).map(|e| start + 1 + e);
                (start + 1, e)
            }
            _ => (start, html[start..].find([' ', '>']).map(|e| start + e)),
        };
        let Some(end) = end else { break };
        from = end;
        let href = html[s..end].replace("&amp;", "&");
        if let Ok(u) = url::Url::parse(href.trim())
            && u.scheme() == "https"
            && u.host_str().is_some_and(|h| {
                let h = h.to_ascii_lowercase();
                h == domain || h == format!("www.{domain}")
            })
        {
            out.push(u.to_string());
        }
    }
    out
}

/// The link for one order: package tracking first, else the order's page.
fn order_link(links: &[String], number: &str) -> Option<String> {
    let about = |l: &&String| l.contains(number);
    links
        .iter()
        .filter(about)
        .find(|l| l.contains("ship-track") || l.contains("progress-tracker"))
        .or_else(|| {
            links
                .iter()
                .filter(about)
                .find(|l| l.contains("order-details"))
        })
        .or_else(|| links.iter().find(about))
        .cloned()
}

/// Order cards of an Amazon mail (`from` = the sender's address; `text` = the
/// message as plain text; `html` = its HTML for the links, may be empty).
pub fn shop_orders(from: &str, subject: &str, text: &str, html: &str) -> Vec<ShopOrder> {
    let Some(domain) = amazon_domain(from) else {
        return Vec::new();
    };
    let numbers = order_numbers(text);
    let links = shop_links(html, &domain);
    let status = subject_status(subject).map(str::to_owned);
    let mut out = Vec::new();
    for (k, (at, number)) in numbers.iter().enumerate() {
        let previous_end = if k == 0 { 0 } else { numbers[k - 1].0 + 19 };
        let next = numbers.get(k + 1).map_or(text.len(), |n| n.0);
        // The delivery line comes before the number, the items after it.
        let delivery = text[previous_end..*at]
            .lines()
            .rev()
            .find(|l| is_delivery_line(l))
            .map(|l| l.split_whitespace().collect::<Vec<_>>().join(" "));
        let after: Vec<&str> = text[at + 19..next].lines().collect();
        let mut items = Vec::new();
        for (i, line) in after.iter().enumerate() {
            if is_quantity_line(line)
                && let Some(name) = after[..i]
                    .iter()
                    .rev()
                    .map(|l| l.trim())
                    .find(|l| !l.is_empty())
                    .and_then(item_name)
            {
                items.push(name);
            }
        }
        let card = SmartCard {
            kind: Some(CardKind::Order),
            title: items.first().cloned(),
            more_items: items.len().saturating_sub(1) as u32,
            provider: Some("Amazon".to_owned()),
            reference: Some(number.clone()),
            tracking_url: order_link(&links, number),
            status: status.clone(),
            ..Default::default()
        };
        out.push(ShopOrder { card, delivery });
        if out.len() >= MAX_ORDERS {
            break;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEXT: &str = "Bestellingen\n\nBedankt voor je bestelling.\nBesteld\n\nVerzonden\n\n\
Onderweg voor bezorging\n\nBezorgd\n\n\n\nWordt bezorgd tussen 17 december en 22 december\n\n\n\n\
Matija - Kruibeke, OV\n\nBestelnummer\n403-0049404-9427520\n\n\n\nBestelling bekijken of bewerken\n\n\
* Kpop Illit Fotokaarten, 55 stuks, Lomo kaarten collectie voor producten | Wenskaart voor fans met ansichtkaartendoos\n\
  Aantal: 1\n  13.99 EUR\n\n\nTotaal\n13.99 EUR\n\n\n\nWordt bezorgd op vrijdag\n\n\n\n\
Matija - Kruibeke, OV\n\nBestelnummer\n403-3194124-2511548\n\n\n\nBestelling bekijken of bewerken\n\n\
* SGILE Ordner met 9 vakken met ritssluiting, 540 kaarten, roze\n  Aantal: 1\n  32.99 EUR\n\n\
* Jesebang Draadloze Oordopjes, 2024 Draadloze Bluetooth Oordopjes 5.3 met HD Microfoon\n  Aantal: 1\n  59.99 EUR\n\n\
Totaal\n92.98 EUR\n\nAmazon.com.be is de handelsnaam van Amazon EU Sarl";

    const HTML: &str = r#"<a href="https://www.amazon.com.be/your-orders/order-details?orderID=403-0049404-9427520&amp;ref_=p_btn_fed_veo">Bestelling bekijken</a>
<a href="https://www.amazon.com.be/your-orders/order-details?orderID=403-3194124-2511548&amp;ref_=x">b</a>
<a href="https://evil.example/order-details?orderID=403-3194124-2511548">c</a>"#;

    #[test]
    fn amazon_order_confirmation_with_two_orders() {
        let o = shop_orders(
            "auto-confirm@amazon.com.be",
            "Besteld: ‘Jesebang Draadloze...‘ en 2 meer items",
            TEXT,
            HTML,
        );
        assert_eq!(o.len(), 2);
        assert_eq!(o[0].card.kind, Some(CardKind::Order));
        assert_eq!(o[0].card.reference.as_deref(), Some("403-0049404-9427520"));
        assert_eq!(
            o[0].delivery.as_deref(),
            Some("Wordt bezorgd tussen 17 december en 22 december")
        );
        assert_eq!(o[0].card.title.as_deref(), Some("Kpop Illit Fotokaarten…"));
        assert_eq!(o[0].card.more_items, 0);
        assert_eq!(
            o[0].card.tracking_url.as_deref(),
            Some(
                "https://www.amazon.com.be/your-orders/order-details?orderID=403-0049404-9427520&ref_=p_btn_fed_veo"
            )
        );
        assert_eq!(o[0].card.status.as_deref(), Some("Ordered"));
        assert_eq!(o[1].delivery.as_deref(), Some("Wordt bezorgd op vrijdag"));
        assert_eq!(
            o[1].card.title.as_deref(),
            Some("SGILE Ordner met 9 vakken met ritssluiting, 540 kaarten, roze")
        );
        assert_eq!(o[1].card.more_items, 1);
        assert!(
            o[1].card
                .tracking_url
                .as_deref()
                .unwrap()
                .starts_with("https://www.amazon.com.be/")
        );
    }

    #[test]
    fn only_amazon_senders() {
        assert!(shop_orders("x@example.com", "Besteld: x", TEXT, HTML).is_empty());
        assert!(shop_orders("x@amazon.evil.com", "Besteld: x", TEXT, HTML).is_empty());
        assert!(shop_orders("x@notamazon.com", "Besteld: x", TEXT, HTML).is_empty());
        assert_eq!(amazon_domain("a@amazon.de").as_deref(), Some("amazon.de"));
        assert_eq!(
            amazon_domain("a@amazon.co.uk").as_deref(),
            Some("amazon.co.uk")
        );
        assert_eq!(
            amazon_domain("ship-confirm@marketplace.amazon.nl").as_deref(),
            Some("amazon.nl")
        );
    }

    #[test]
    fn statuses_from_the_subject() {
        assert_eq!(subject_status("Verzonden: ‘X’"), Some("InTransit"));
        assert_eq!(subject_status("Bezorgd: ‘X’"), Some("Delivered"));
        assert_eq!(subject_status("Shipped: \"X\""), Some("InTransit"));
        assert_eq!(
            subject_status("Onderweg voor bezorging: X"),
            Some("OutForDelivery")
        );
        assert_eq!(subject_status("Hello"), None);
    }

    #[test]
    fn item_names_without_links() {
        assert_eq!(
            item_name("* Oordopjes <https://www.amazon.com.be/dp/X>").as_deref(),
            Some("Oordopjes")
        );
        assert_eq!(item_name("<https://www.amazon.com.be/dp/X>"), None);
    }

    #[test]
    fn order_numbers_need_their_shape() {
        assert_eq!(order_numbers("x 123-1234567-1234567 y").len(), 1);
        assert!(order_numbers("1123-1234567-1234567").is_empty());
        assert!(order_numbers("123-1234567-12345678").is_empty());
    }
}
