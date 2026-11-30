//! Smart cards: the schema.org data that airlines, hotels, ticket shops and
//! carriers put in their mail (`<script type="application/ld+json">`), read
//! locally into a few plain fields the reader shows above the message (with
//! "Add to calendar" / "Track parcel"). Nothing is looked up anywhere. Only
//! JSON-LD is read (not microdata). Every value is text for the UI; links are
//! kept only when they are https.

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum CardKind {
    Flight,
    Train,
    Bus,
    Hotel,
    Restaurant,
    Event,
    RentalCar,
    Parcel,
    /// A shop order (`shop.rs`: shops without schema.org data).
    Order,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SmartCard {
    pub kind: Option<CardKind>,
    /// Hotel, restaurant, event or car name; flight/train number.
    pub title: Option<String>,
    /// Airline, railway, carrier, rental company.
    pub provider: Option<String>,
    /// Departure airport/station (flights, trains, buses).
    pub from: Option<String>,
    pub to: Option<String>,
    /// ISO 8601 as the sender wrote it (with or without an offset).
    pub start: Option<String>,
    pub end: Option<String>,
    pub location: Option<String>,
    /// Booking / reservation number.
    pub reference: Option<String>,
    pub party_size: Option<u32>,
    pub tracking_number: Option<String>,
    /// https only.
    pub tracking_url: Option<String>,
    /// "InTransit", "Delivered", "Confirmed", "Cancelled", … (schema.org names, last part).
    pub status: Option<String>,
    /// Orders: how many more items than `title`.
    #[serde(default)]
    pub more_items: u32,
}

const MAX_CARDS: usize = 6;
const MAX_JSON: usize = 256 * 1024;
const MAX_TEXT: usize = 200;

/// The JSON-LD blocks of an HTML document (case-insensitive tag search; no
/// HTML parser needed: their content is never HTML).
fn json_ld_blocks(html: &str) -> Vec<&str> {
    let lower = html.to_ascii_lowercase();
    let mut out = Vec::new();
    let mut from = 0;
    while let Some(p) = lower[from..].find("<script") {
        let tag_start = from + p;
        let Some(tag_end) = lower[tag_start..].find('>').map(|e| tag_start + e) else {
            break;
        };
        let tag = &lower[tag_start..tag_end];
        let Some(close) = lower[tag_end..].find("</script").map(|c| tag_end + c) else {
            break;
        };
        if tag.contains("application/ld+json") && close - tag_end - 1 <= MAX_JSON {
            out.push(&html[tag_end + 1..close]);
        }
        from = close + 8;
    }
    out
}

fn types(v: &Value) -> Vec<&str> {
    match v.get("@type") {
        Some(Value::String(s)) => vec![s.rsplit(['/', ':']).next().unwrap_or(s)],
        Some(Value::Array(a)) => a
            .iter()
            .filter_map(Value::as_str)
            .map(|s| s.rsplit(['/', ':']).next().unwrap_or(s))
            .collect(),
        _ => Vec::new(),
    }
}

fn is(v: &Value, t: &str) -> bool {
    types(v).iter().any(|x| x.eq_ignore_ascii_case(t))
}

fn clean(s: &str) -> Option<String> {
    let s: String = s
        .chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    (!s.is_empty()).then(|| s.chars().take(MAX_TEXT).collect())
}

/// A text value: a string, a number, or an object's `name`.
fn text(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::String(s) => clean(s),
        Value::Number(n) => Some(n.to_string()),
        Value::Object(_) => text(v?.get("name")),
        Value::Array(a) => text(a.first()),
        _ => None,
    }
}

/// An address: a string, or a PostalAddress's parts.
fn address(v: Option<&Value>) -> Option<String> {
    let v = v?;
    if let Some(s) = v.as_str() {
        return clean(s);
    }
    let parts: Vec<String> = [
        "streetAddress",
        "postalCode",
        "addressLocality",
        "addressCountry",
    ]
    .iter()
    .filter_map(|k| text(v.get(*k)))
    .collect();
    clean(&parts.join(", "))
}

/// A place: its name and address ("Hotel X, Main St 1, City").
fn place(v: Option<&Value>) -> Option<String> {
    let v = v?;
    if let Some(s) = v.as_str() {
        return clean(s);
    }
    let name = text(v.get("name"));
    let addr = address(v.get("address"));
    match (name, addr) {
        (Some(n), Some(a)) if !a.contains(&n) => Some(format!("{n}, {a}")),
        (n, a) => a.or(n),
    }
}

/// An airport/station: "Amsterdam (AMS)".
fn stop(v: Option<&Value>) -> Option<String> {
    let v = v?;
    let name = text(v.get("name")).or_else(|| address(v.get("address")));
    let code = text(v.get("iataCode"));
    match (name, code) {
        (Some(n), Some(c)) => Some(format!("{n} ({c})")),
        (n, c) => n.or(c),
    }
}

fn date(v: Option<&Value>) -> Option<String> {
    let s = text(v)?;
    // Only something that starts like a date (YYYY-MM-DD).
    let b = s.as_bytes();
    (b.len() >= 10 && b[4] == b'-' && b[7] == b'-' && b[..4].iter().all(u8::is_ascii_digit))
        .then_some(s)
}

fn https(v: Option<&Value>) -> Option<String> {
    let s = text(v)?;
    let u = url::Url::parse(&s).ok()?;
    (u.scheme() == "https" && u.host_str().is_some()).then(|| u.to_string())
}

fn status(v: Option<&Value>) -> Option<String> {
    let s = text(v)?;
    clean(s.rsplit(['/', ':']).next().unwrap_or(&s))
}

fn reservation(r: &Value) -> Option<SmartCard> {
    let f = r.get("reservationFor").unwrap_or(&Value::Null);
    let mut c = SmartCard {
        reference: text(r.get("reservationNumber")),
        status: status(r.get("reservationStatus")),
        ..Default::default()
    };
    if is(r, "FlightReservation") {
        c.kind = Some(CardKind::Flight);
        let airline = f.get("airline");
        let code = airline.and_then(|a| text(a.get("iataCode")));
        let number = text(f.get("flightNumber"));
        c.title = match (code, number) {
            (Some(a), Some(n)) if !n.starts_with(&a) => Some(format!("{a} {n}")),
            (a, n) => n.or(a),
        };
        c.provider = text(airline);
        c.from = stop(f.get("departureAirport"));
        c.to = stop(f.get("arrivalAirport"));
        c.start = date(f.get("departureTime"));
        c.end = date(f.get("arrivalTime"));
    } else if is(r, "TrainReservation") || is(r, "BusReservation") {
        let train = is(r, "TrainReservation");
        c.kind = Some(if train {
            CardKind::Train
        } else {
            CardKind::Bus
        });
        c.title = text(f.get(if train { "trainNumber" } else { "busNumber" }))
            .or_else(|| text(f.get(if train { "trainName" } else { "busName" })));
        c.provider = text(f.get("provider")).or_else(|| text(r.get("provider")));
        c.from = stop(f.get(if train {
            "departureStation"
        } else {
            "departureBusStop"
        }));
        c.to = stop(f.get(if train {
            "arrivalStation"
        } else {
            "arrivalBusStop"
        }));
        c.start = date(f.get("departureTime"));
        c.end = date(f.get("arrivalTime"));
    } else if is(r, "LodgingReservation") {
        c.kind = Some(CardKind::Hotel);
        c.title = text(f.get("name"));
        c.location = address(f.get("address"));
        c.start = date(r.get("checkinTime")).or_else(|| date(r.get("checkinDate")));
        c.end = date(r.get("checkoutTime")).or_else(|| date(r.get("checkoutDate")));
    } else if is(r, "FoodEstablishmentReservation") {
        c.kind = Some(CardKind::Restaurant);
        c.title = text(f.get("name"));
        c.location = address(f.get("address"));
        c.start = date(r.get("startTime"));
        c.end = date(r.get("endTime"));
        c.party_size = r
            .get("partySize")
            .and_then(Value::as_u64)
            .map(|n| n.min(999) as u32);
    } else if is(r, "EventReservation") {
        c.kind = Some(CardKind::Event);
        c.title = text(f.get("name"));
        c.location = place(f.get("location"));
        c.start = date(f.get("startDate"));
        c.end = date(f.get("endDate"));
    } else if is(r, "RentalCarReservation") {
        c.kind = Some(CardKind::RentalCar);
        c.title = text(f.get("name")).or_else(|| text(f.get("brand")));
        c.provider = text(r.get("provider")).or_else(|| text(f.get("rentalCompany")));
        c.location = place(r.get("pickupLocation"));
        c.start = date(r.get("pickupTime"));
        c.end = date(r.get("dropoffTime"));
    } else {
        return None;
    }
    Some(c)
}

fn parcel(p: &Value) -> SmartCard {
    SmartCard {
        kind: Some(CardKind::Parcel),
        title: text(p.get("itemShipped")),
        provider: text(p.get("carrier")).or_else(|| text(p.get("provider"))),
        start: date(p.get("expectedArrivalFrom")),
        end: date(p.get("expectedArrivalUntil")),
        tracking_number: text(p.get("trackingNumber")),
        tracking_url: https(p.get("trackingUrl")),
        status: status(p.get("deliveryStatus")),
        ..Default::default()
    }
}

fn event(e: &Value) -> SmartCard {
    SmartCard {
        kind: Some(CardKind::Event),
        title: text(e.get("name")),
        location: place(e.get("location")),
        start: date(e.get("startDate")),
        end: date(e.get("endDate")),
        ..Default::default()
    }
}

fn walk(v: &Value, out: &mut Vec<SmartCard>, depth: u8) {
    if depth > 4 || out.len() >= MAX_CARDS {
        return;
    }
    match v {
        Value::Array(a) => a.iter().for_each(|x| walk(x, out, depth + 1)),
        Value::Object(o) => {
            if let Some(g) = o.get("@graph") {
                walk(g, out, depth + 1);
            }
            let card = if types(v).iter().any(|t| t.ends_with("Reservation")) {
                reservation(v)
            } else if is(v, "ParcelDelivery") {
                Some(parcel(v))
            } else if is(v, "Order") {
                // An order carries its delivery (or several).
                if let Some(d) = o.get("orderDelivery") {
                    walk(d, out, depth + 1);
                }
                None
            } else if types(v).iter().any(|t| t.ends_with("Event")) {
                Some(event(v))
            } else {
                None
            };
            // A card needs something to show beyond its kind.
            if let Some(c) = card.filter(|c| {
                c.title.is_some()
                    || c.start.is_some()
                    || c.tracking_url.is_some()
                    || c.tracking_number.is_some()
            }) && !out.contains(&c)
            {
                out.push(c);
            }
        }
        _ => {}
    }
}

/// The smart cards of a message's HTML.
pub fn smart_cards(html: &str) -> Vec<SmartCard> {
    let mut out = Vec::new();
    for block in json_ld_blocks(html) {
        if let Ok(v) = serde_json::from_str::<Value>(block.trim()) {
            walk(&v, &mut out, 0);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flight_reservation() {
        let html = r#"<html><head><SCRIPT type="application/ld+json">
        {"@context":"http://schema.org","@type":"FlightReservation","reservationNumber":"RXJ34P",
         "reservationStatus":"http://schema.org/ReservationConfirmed",
         "reservationFor":{"@type":"Flight","flightNumber":"1234","airline":{"@type":"Airline","name":"KLM","iataCode":"KL"},
           "departureAirport":{"@type":"Airport","name":"Amsterdam Schiphol","iataCode":"AMS"},"departureTime":"2027-03-04T08:10:00+01:00",
           "arrivalAirport":{"@type":"Airport","name":"Barcelona","iataCode":"BCN"},"arrivalTime":"2027-03-04T10:25:00+01:00"}}
        </script></head><body>Your trip</body></html>"#;
        let cards = smart_cards(html);
        assert_eq!(
            cards,
            vec![SmartCard {
                kind: Some(CardKind::Flight),
                title: Some("KL 1234".into()),
                provider: Some("KLM".into()),
                from: Some("Amsterdam Schiphol (AMS)".into()),
                to: Some("Barcelona (BCN)".into()),
                start: Some("2027-03-04T08:10:00+01:00".into()),
                end: Some("2027-03-04T10:25:00+01:00".into()),
                reference: Some("RXJ34P".into()),
                status: Some("ReservationConfirmed".into()),
                ..Default::default()
            }]
        );
    }

    #[test]
    fn parcels_hotels_and_graphs() {
        let html = r#"<script type="application/ld+json">{"@context":"https://schema.org","@graph":[
          {"@type":"Order","orderNumber":"9","orderDelivery":{"@type":"ParcelDelivery","trackingNumber":"3SABC123",
            "trackingUrl":"https://track.example/3SABC123","carrier":{"name":"PostNL"},"deliveryStatus":"http://schema.org/OrderInTransit",
            "expectedArrivalUntil":"2027-01-10"}},
          {"@type":"LodgingReservation","reservationNumber":"55","checkinTime":"2027-05-01T15:00:00","checkoutTime":"2027-05-03T11:00:00",
            "reservationFor":{"@type":"LodgingBusiness","name":"Hotel De Kas","address":{"streetAddress":"Kamerlingh Onneslaan 3","addressLocality":"Amsterdam"}}}
        ]}</script>
        <script type="application/ld+json">{"@type":"ParcelDelivery","trackingUrl":"javascript:alert(1)","trackingNumber":"X"}</script>
        <script>var notJson = 1;</script>"#;
        let cards = smart_cards(html);
        assert_eq!(cards.len(), 3);
        assert_eq!(cards[0].kind, Some(CardKind::Parcel));
        assert_eq!(
            cards[0].tracking_url.as_deref(),
            Some("https://track.example/3SABC123")
        );
        assert_eq!(cards[0].provider.as_deref(), Some("PostNL"));
        assert_eq!(cards[0].status.as_deref(), Some("OrderInTransit"));
        assert_eq!(cards[1].kind, Some(CardKind::Hotel));
        assert_eq!(
            cards[1].location.as_deref(),
            Some("Kamerlingh Onneslaan 3, Amsterdam")
        );
        assert_eq!(cards[1].start.as_deref(), Some("2027-05-01T15:00:00"));
        // A non-https link is dropped.
        assert_eq!(cards[2].tracking_url, None);
    }

    #[test]
    fn broken_or_missing_data_gives_nothing() {
        assert!(smart_cards("<p>no data</p>").is_empty());
        assert!(smart_cards(r#"<script type="application/ld+json">{not json</script>"#).is_empty());
        assert!(
            smart_cards(
                r#"<script type="application/ld+json">{"@type":"Person","name":"x"}</script>"#
            )
            .is_empty()
        );
        assert!(
            smart_cards(r#"<script type="application/ld+json">{"@type":"Event"}</script>"#)
                .is_empty()
        );
    }
}
