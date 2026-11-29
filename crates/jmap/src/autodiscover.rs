//! Finding the JMAP server from an email address, so signing in needs only the
//! address and a password.
//!
//! Stalwart (v1.2, verified) answers Thunderbird autoconfig
//! (`/mail/config-v1.1.xml`, also under `/.well-known/autoconfig/`) and Outlook
//! autodiscover (`POST /autodiscover/autodiscover.xml`) with IMAP/POP/SMTP and DAV
//! entries but no JMAP one; their host name is still the server. Its
//! `/.well-known/jmap` redirects (307) to `/jmap/session`, which answers without
//! credentials with the capabilities: that is how a candidate is recognised, so
//! nothing secret is sent while searching.
//!
//! It also serves PACC (draft-ietf-mailmaint-pacc,
//! `https://ua-auto-config.<domain>/.well-known/user-agent-configuration.json`),
//! the only format that names JMAP: `protocols.jmap.url` (the session URL, with
//! its port) and `authentication` (`password`, `oauth-public`). Its SHA-256 digest
//! in the `_ua-auto-config` TXT record isn't checked (no DNS lookups); the JMAP
//! check below still applies.
//!
//! Candidates, in order: PACC's JMAP server, the domain itself, the hosts named by autoconfig, then by
//! autodiscover, then `mail.<domain>` and `jmap.<domain>`. Only https, only the
//! user's own domain and the hosts it names (no outside database, no public DNS
//! service), no redirects to other hosts. The DNS SRV record `_jmap._tcp` is not
//! used: it would need a DNS library (that doesn't find the resolver on Android)
//! or a public resolver that learns the domain.

use std::time::Duration;

use futures_util::future::join_all;
use reqwest::{StatusCode, Url};
use serde::Serialize;
use tern_core::ServerUrl;

/// Per request; requests of one step run at the same time.
const TIMEOUT: Duration = Duration::from_secs(8);
/// Configuration documents are small; anything bigger isn't one.
const MAX_BODY: usize = 64 * 1024;
/// Host names taken from one document.
const MAX_HOSTS: usize = 4;

/// How the server was found (the login screen can say so).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Via {
    Pacc,
    Domain,
    Autoconfig,
    Autodiscover,
    Guess,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Discovered {
    pub server: ServerUrl,
    pub via: Via,
    /// What the domain's PACC document says about signing in (None: no document).
    pub sign_in: Option<SignIn>,
}

/// Sign-in methods a PACC document offers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SignIn {
    pub password: bool,
    pub oauth: bool,
}

/// The useful part of a PACC document (draft-ietf-mailmaint-pacc,
/// `/.well-known/user-agent-configuration.json`): the JMAP session URL's
/// host[:port] and the sign-in methods.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Pacc {
    jmap: Option<String>,
    sign_in: SignIn,
}

fn parse_pacc(doc: &str) -> Option<Pacc> {
    let v: serde_json::Value = serde_json::from_str(doc).ok()?;
    let jmap = v
        .pointer("/protocols/jmap/url")
        .and_then(|u| u.as_str())
        .and_then(|u| Url::parse(u).ok())
        .filter(|u| u.scheme() == "https" && u.username().is_empty() && u.password().is_none())
        .and_then(|u| {
            let host = public_host(u.host_str()?)?;
            Some(match u.port() {
                Some(port) => format!("{host}:{port}"),
                None => host,
            })
        });
    let auth = v.get("authentication")?;
    let sign_in = SignIn {
        password: auth
            .get("password")
            .and_then(|p| p.as_bool())
            .unwrap_or(false),
        oauth: auth.get("oauth-public").is_some_and(|o| o.is_object()),
    };
    Some(Pacc { jmap, sign_in })
}

/// The mail domain of an address ("Alice@Example.COM " → "example.com"), if it
/// is a plausible public host name.
pub fn email_domain(email: &str) -> Option<String> {
    let (local, domain) = email.trim().rsplit_once('@')?;
    if local.is_empty() {
        return None;
    }
    public_host(domain)
}

/// A host name worth asking: parses as a domain (IDN → punycode), has a dot,
/// isn't an IP address or a local-only name.
fn public_host(host: &str) -> Option<String> {
    let host = host.trim().trim_end_matches('.');
    if host.is_empty() || host.contains(['/', ':', '@', '?', '#', '\\', ' ']) {
        return None;
    }
    let url = Url::parse(&format!("https://{host}/")).ok()?;
    // `domain()` is None for IP addresses.
    let d = url.domain()?.to_ascii_lowercase();
    let local = d.ends_with(".localhost") || d.ends_with(".local") || d.ends_with(".internal");
    (d.contains('.') && !local).then_some(d)
}

/// Find the JMAP server for `email`; None when nothing answered as one.
pub async fn discover(email: &str) -> Option<Discovered> {
    let domain = email_domain(email)?;
    Finder::new(|host: &str| format!("https://{host}"))?
        .run(email.trim(), &domain)
        .await
}

/// The search, with the scheme/host → base URL step replaceable (tests point
/// every host at local mock servers).
struct Finder<F> {
    http: reqwest::Client,
    base: F,
}

impl<F: Fn(&str) -> String> Finder<F> {
    fn new(base: F) -> Option<Self> {
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(TIMEOUT)
            .build()
            .ok()?;
        Some(Self { http, base })
    }

    async fn run(&self, email: &str, domain: &str) -> Option<Discovered> {
        // Step 1: PACC, the domain itself, and the other configuration documents.
        let ac_query = format!("emailaddress={}", urlencoding(email));
        let autoconfig = format!(
            "{}/mail/config-v1.1.xml?{ac_query}",
            (self.base)(&format!("autoconfig.{domain}"))
        );
        let well_known = format!(
            "{}/.well-known/autoconfig/mail/config-v1.1.xml?{ac_query}",
            (self.base)(domain)
        );
        let pacc_url = format!(
            "{}/.well-known/user-agent-configuration.json",
            (self.base)(&format!("ua-auto-config.{domain}"))
        );
        let (pacc, direct, ac1, ac2, ad) = futures_util::join!(
            self.get_text(&pacc_url),
            self.is_jmap(domain),
            self.get_text(&autoconfig),
            self.get_text(&well_known),
            self.autodiscover(domain, email),
        );
        let pacc = pacc.as_deref().and_then(parse_pacc);
        let sign_in = pacc.as_ref().map(|p| p.sign_in);
        // PACC names the JMAP server itself (with its port); still checked, as the
        // document's DNS digest can't be (no DNS lookups here).
        if let Some(authority) = pacc.as_ref().and_then(|p| p.jmap.clone())
            && self.is_jmap(&authority).await
        {
            return self.found(&authority, Via::Pacc, sign_in);
        }
        if direct {
            return self.found(domain, Via::Domain, sign_in);
        }

        // Step 2: every host they name, then the usual names, checked at once.
        let mut candidates: Vec<(String, Via)> = Vec::new();
        let mut add = |host: String, via: Via| {
            if host != domain && !candidates.iter().any(|(h, _)| *h == host) {
                candidates.push((host, via));
            }
        };
        for doc in [ac1, ac2].into_iter().flatten() {
            for host in autoconfig_hosts(&doc, domain) {
                add(host, Via::Autoconfig);
            }
        }
        for host in ad.map(|doc| autodiscover_hosts(&doc)).unwrap_or_default() {
            add(host, Via::Autodiscover);
        }
        add(format!("mail.{domain}"), Via::Guess);
        add(format!("jmap.{domain}"), Via::Guess);

        let answers = join_all(candidates.iter().map(|(host, _)| self.is_jmap(host))).await;
        let (host, via) = candidates
            .into_iter()
            .zip(answers)
            .find_map(|(candidate, ok)| ok.then_some(candidate))?;
        self.found(&host, via, sign_in)
    }

    fn found(&self, host: &str, via: Via, sign_in: Option<SignIn>) -> Option<Discovered> {
        let server = ServerUrl::parse(&(self.base)(host)).ok()?;
        Some(Discovered {
            server,
            via,
            sign_in,
        })
    }

    /// `/.well-known/jmap` (at most two redirects on the same host) ends in a
    /// session document with the core capability, or asks for credentials.
    async fn is_jmap(&self, host: &str) -> bool {
        let Ok(mut url) = Url::parse(&format!("{}/.well-known/jmap", (self.base)(host))) else {
            return false;
        };
        for _ in 0..3 {
            let Ok(response) = self.http.get(url.clone()).send().await else {
                return false;
            };
            let status = response.status();
            if status.is_redirection() {
                match same_host_location(&url, &response) {
                    Some(next) => {
                        url = next;
                        continue;
                    }
                    None => return false,
                }
            }
            if status == StatusCode::UNAUTHORIZED {
                return true;
            }
            if !status.is_success() {
                return false;
            }
            let Some(body) = read_capped(response).await else {
                return false;
            };
            return serde_json::from_slice::<serde_json::Value>(&body).is_ok_and(|v| {
                v.get("capabilities")
                    .and_then(|c| c.get("urn:ietf:params:jmap:core"))
                    .is_some()
            });
        }
        false
    }

    /// GET a small text document (same-host redirects followed, at most two).
    async fn get_text(&self, url: &str) -> Option<String> {
        let mut url = Url::parse(url).ok()?;
        for _ in 0..3 {
            let response = self.http.get(url.clone()).send().await.ok()?;
            if response.status().is_redirection() {
                url = same_host_location(&url, &response)?;
                continue;
            }
            if !response.status().is_success() {
                return None;
            }
            return String::from_utf8(read_capped(response).await?).ok();
        }
        None
    }

    async fn autodiscover(&self, domain: &str, email: &str) -> Option<String> {
        let url = format!(
            "{}/autodiscover/autodiscover.xml",
            (self.base)(&format!("autodiscover.{domain}"))
        );
        let body = format!(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
             <Autodiscover xmlns=\"http://schemas.microsoft.com/exchange/autodiscover/outlook/requestschema/2006\">\
             <Request><EMailAddress>{}</EMailAddress>\
             <AcceptableResponseSchema>http://schemas.microsoft.com/exchange/autodiscover/outlook/responseschema/2006a</AcceptableResponseSchema>\
             </Request></Autodiscover>",
            xml_escape(email)
        );
        let response = self
            .http
            .post(url)
            .header("content-type", "text/xml; charset=utf-8")
            .body(body)
            .send()
            .await
            .ok()?;
        if !response.status().is_success() {
            return None;
        }
        String::from_utf8(read_capped(response).await?).ok()
    }
}

/// A redirect target on the same scheme, host and port.
fn same_host_location(from: &Url, response: &reqwest::Response) -> Option<Url> {
    let location = response.headers().get("location")?.to_str().ok()?;
    let next = from.join(location).ok()?;
    (next.scheme() == from.scheme()
        && next.host_str() == from.host_str()
        && next.port_or_known_default() == from.port_or_known_default())
    .then_some(next)
}

async fn read_capped(mut response: reqwest::Response) -> Option<Vec<u8>> {
    if response
        .content_length()
        .is_some_and(|n| n > MAX_BODY as u64)
    {
        return None;
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_BODY {
            return None;
        }
    }
    Some(body)
}

/// Host names in a Thunderbird autoconfig document: the IMAP server's first,
/// then the others. `%EMAILDOMAIN%` is the user's domain (allowed by the format).
fn autoconfig_hosts(doc: &str, domain: &str) -> Vec<String> {
    let mut imap = Vec::new();
    let mut other = Vec::new();
    let mut rest = doc;
    while let Some(start) = rest.find("<hostname>") {
        let before = &rest[..start];
        let after = &rest[start + "<hostname>".len()..];
        let Some(end) = after.find("</hostname>") else {
            break;
        };
        let raw = after[..end].trim().replace("%EMAILDOMAIN%", domain);
        // The nearest opening server element before this host name.
        let element = before
            .rfind("<incomingServer")
            .max(before.rfind("<outgoingServer"))
            .map(|i| &before[i..])
            .unwrap_or("");
        let is_imap = element.starts_with("<incomingServer")
            && element
                .split('>')
                .next()
                .is_some_and(|tag| tag.contains("\"imap\""));
        if let Some(host) = public_host(&xml_unescape(&raw)) {
            if is_imap {
                imap.push(host)
            } else {
                other.push(host)
            }
        }
        rest = &after[end..];
    }
    let mut hosts: Vec<String> = Vec::new();
    for host in imap.into_iter().chain(other) {
        if !hosts.contains(&host) && hosts.len() < MAX_HOSTS {
            hosts.push(host);
        }
    }
    hosts
}

/// Host names in an Outlook autodiscover answer (`<Server>` of each protocol).
fn autodiscover_hosts(doc: &str) -> Vec<String> {
    let mut hosts: Vec<String> = Vec::new();
    let mut rest = doc;
    while let Some(start) = rest.find("<Server>") {
        let after = &rest[start + "<Server>".len()..];
        let Some(end) = after.find("</Server>") else {
            break;
        };
        if let Some(host) = public_host(&xml_unescape(after[..end].trim()))
            && !hosts.contains(&host)
            && hosts.len() < MAX_HOSTS
        {
            hosts.push(host);
        }
        rest = &after[end..];
    }
    hosts
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

fn xml_unescape(s: &str) -> String {
    s.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}

/// Percent-encoding for a query value (RFC 3986 unreserved kept).
fn urlencoding(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    use super::*;

    const STALWART_AUTOCONFIG: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<clientConfig version="1.1">
	<emailProvider id="example.com">
		<incomingServer type="pop3">
			<hostname>pop.example.com</hostname>
		</incomingServer>
		<incomingServer type="imap">
			<hostname>mx.example.com</hostname>
			<port>993</port>
		</incomingServer>
		<outgoingServer type="smtp">
			<hostname>mx.example.com</hostname>
		</outgoingServer>
	</emailProvider>
	<calendar type="caldav"><serverURL>https://mx.example.com/dav/cal</serverURL></calendar>
</clientConfig>"#;

    #[test]
    fn domains_from_addresses() {
        assert_eq!(
            email_domain(" Alice@Example.COM ").as_deref(),
            Some("example.com")
        );
        assert_eq!(
            email_domain("a@b@mail.example.org").as_deref(),
            Some("mail.example.org")
        );
        assert_eq!(
            email_domain("bücher@bücher.example").as_deref(),
            Some("xn--bcher-kva.example")
        );
        for bad in [
            "alice",
            "@example.com",
            "a@localhost",
            "a@host",
            "a@127.0.0.1",
            "a@[::1]",
            "a@x.local",
            "a@ex ample.com",
            "a@example.com/x",
        ] {
            assert_eq!(email_domain(bad), None, "{bad}");
        }
    }

    #[test]
    fn autoconfig_prefers_the_imap_host() {
        assert_eq!(
            autoconfig_hosts(STALWART_AUTOCONFIG, "example.com"),
            ["mx.example.com", "pop.example.com"]
        );
        let placeholder = "<incomingServer type=\"imap\"><hostname>mail.%EMAILDOMAIN%</hostname></incomingServer>";
        assert_eq!(
            autoconfig_hosts(placeholder, "example.org"),
            ["mail.example.org"]
        );
        // Stalwart in a container names its own (single-label) host: not usable.
        let container =
            "<incomingServer type=\"imap\"><hostname>324c8c23c4f1</hostname></incomingServer>";
        assert!(autoconfig_hosts(container, "example.org").is_empty());
    }

    #[test]
    fn autodiscover_servers() {
        let doc = "<Protocol><Type>IMAP</Type><Server>mx.example.com</Server></Protocol>\
                   <Protocol><Type>SMTP</Type><Server>mx.example.com</Server></Protocol>\
                   <Protocol><Type>POP3</Type><Server>10.0.0.1</Server></Protocol>";
        assert_eq!(autodiscover_hosts(doc), ["mx.example.com"]);
    }

    #[test]
    fn pacc_documents() {
        // As Stalwart v1.2 serves it (mail.libreit.be, 2026-11-29).
        let doc = r#"{"protocols":{"jmap":{"url":"https://mail.example.com/jmap/session"},
            "imap":{"host":"mail.example.com"}},
            "authentication":{"oauth-public":{"issuer":"https://mail.example.com"},"password":true},
            "info":{"provider":{"name":"Stalwart"}}}"#;
        assert_eq!(
            parse_pacc(doc),
            Some(Pacc {
                jmap: Some("mail.example.com".into()),
                sign_in: SignIn {
                    password: true,
                    oauth: true
                }
            })
        );
        let port = r#"{"protocols":{"jmap":{"url":"https://jmap.example.com:8443/jmap/session"}},
            "authentication":{"oauth-public":{"issuer":"https://jmap.example.com:8443"}}}"#;
        assert_eq!(
            parse_pacc(port),
            Some(Pacc {
                jmap: Some("jmap.example.com:8443".into()),
                sign_in: SignIn {
                    password: false,
                    oauth: true
                }
            })
        );
        // Plain http, an IP or a container's own name: no server, methods still read.
        for url in [
            "http://mail.example.com/jmap/session",
            "https://10.0.0.1/jmap/session",
            "https://324c8c23c4f1/jmap/session",
        ] {
            let doc = format!(
                r#"{{"protocols":{{"jmap":{{"url":"{url}"}}}},"authentication":{{"password":true}}}}"#
            );
            assert_eq!(parse_pacc(&doc).unwrap().jmap, None, "{url}");
        }
        assert_eq!(parse_pacc("<html>"), None);
    }

    #[test]
    fn query_values_are_encoded() {
        assert_eq!(urlencoding("a+b@x.org"), "a%2Bb%40x.org");
    }

    /// Mock servers standing in for named hosts; unknown hosts point at a closed port.
    async fn hosts(names: &[&str]) -> (HashMap<String, MockServer>, impl Fn(&str) -> String) {
        let mut servers = HashMap::new();
        let mut urls = HashMap::new();
        for name in names {
            let server = MockServer::start().await;
            urls.insert(name.to_string(), server.uri());
            servers.insert(name.to_string(), server);
        }
        let base = move |host: &str| {
            urls.get(host)
                .cloned()
                .unwrap_or_else(|| "http://127.0.0.1:9".to_owned())
        };
        (servers, base)
    }

    async fn stalwart_jmap(server: &MockServer) {
        Mock::given(method("GET"))
            .and(path("/.well-known/jmap"))
            .respond_with(ResponseTemplate::new(307).insert_header("location", "/jmap/session"))
            .mount(server)
            .await;
        Mock::given(method("GET"))
            .and(path("/jmap/session"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "capabilities": {"urn:ietf:params:jmap:core": {}, "urn:ietf:params:jmap:mail": {}},
                "accounts": {}, "username": "", "apiUrl": "https://mx.example.com/jmap/"
            })))
            .mount(server)
            .await;
    }

    #[tokio::test]
    async fn finds_the_server_through_autoconfig() {
        let (servers, base) = hosts(&[
            "autoconfig.example.com",
            "mx.example.com",
            "mail.example.com",
        ])
        .await;
        Mock::given(method("GET"))
            .and(path("/mail/config-v1.1.xml"))
            .respond_with(ResponseTemplate::new(200).set_body_string(STALWART_AUTOCONFIG))
            .mount(&servers["autoconfig.example.com"])
            .await;
        stalwart_jmap(&servers["mx.example.com"]).await;
        // A guess that also works comes later in the order.
        stalwart_jmap(&servers["mail.example.com"]).await;
        let mx = base("mx.example.com");
        let found = Finder::new(base)
            .unwrap()
            .run("alice@example.com", "example.com")
            .await
            .unwrap();
        assert_eq!(found.via, Via::Autoconfig);
        assert_eq!(found.server.as_str(), mx);
        // The address went along as Thunderbird sends it.
        let asked = &servers["autoconfig.example.com"]
            .received_requests()
            .await
            .unwrap()[0];
        assert_eq!(asked.url.query(), Some("emailaddress=alice%40example.com"));
    }

    #[tokio::test]
    async fn pacc_comes_first_and_keeps_the_port() {
        let (servers, base) = hosts(&[
            "ua-auto-config.example.com",
            "jmap.example.com:8443",
            "mail.example.com",
        ])
        .await;
        Mock::given(method("GET"))
            .and(path("/.well-known/user-agent-configuration.json"))
            .respond_with(ResponseTemplate::new(200).set_body_string(
                r#"{"protocols":{"jmap":{"url":"https://jmap.example.com:8443/jmap/session"}},
                   "authentication":{"oauth-public":{"issuer":"https://jmap.example.com:8443"}}}"#,
            ))
            .mount(&servers["ua-auto-config.example.com"])
            .await;
        stalwart_jmap(&servers["jmap.example.com:8443"]).await;
        stalwart_jmap(&servers["mail.example.com"]).await;
        let jmap = base("jmap.example.com:8443");
        let found = Finder::new(base)
            .unwrap()
            .run("a@example.com", "example.com")
            .await
            .unwrap();
        assert_eq!(found.via, Via::Pacc);
        assert_eq!(found.server.as_str(), jmap);
        assert_eq!(
            found.sign_in,
            Some(SignIn {
                password: false,
                oauth: true
            })
        );
    }

    #[tokio::test]
    async fn the_domain_itself_comes_first() {
        let (servers, base) = hosts(&["example.com", "mail.example.com"]).await;
        Mock::given(method("GET"))
            .and(path("/.well-known/jmap"))
            .respond_with(ResponseTemplate::new(401))
            .mount(&servers["example.com"])
            .await;
        stalwart_jmap(&servers["mail.example.com"]).await;
        let found = Finder::new(base)
            .unwrap()
            .run("a@example.com", "example.com")
            .await
            .unwrap();
        assert_eq!(found.via, Via::Domain);
    }

    #[tokio::test]
    async fn autodiscover_and_guesses() {
        let (servers, base) = hosts(&[
            "autodiscover.example.com",
            "mx.example.com",
            "jmap.example.com",
        ])
        .await;
        Mock::given(method("POST"))
            .and(path("/autodiscover/autodiscover.xml"))
            .respond_with(ResponseTemplate::new(200).set_body_string(
                "<Autodiscover><Response><Account><Protocol><Server>mx.example.com</Server></Protocol></Account></Response></Autodiscover>",
            ))
            .mount(&servers["autodiscover.example.com"])
            .await;
        stalwart_jmap(&servers["mx.example.com"]).await;
        let found = Finder::new(&base)
            .unwrap()
            .run("a@example.com", "example.com")
            .await
            .unwrap();
        assert_eq!(found.via, Via::Autodiscover);

        // Without configuration documents: the jmap.<domain> guess.
        let (servers, base) = hosts(&["jmap.example.com"]).await;
        stalwart_jmap(&servers["jmap.example.com"]).await;
        let found = Finder::new(base)
            .unwrap()
            .run("a@example.com", "example.com")
            .await
            .unwrap();
        assert_eq!(found.via, Via::Guess);
    }

    #[tokio::test]
    async fn web_servers_that_are_not_jmap_are_skipped() {
        let (servers, base) =
            hosts(&["example.com", "mail.example.com", "elsewhere.example.net"]).await;
        // A website: 200 HTML, and a redirect to another host.
        Mock::given(method("GET"))
            .respond_with(ResponseTemplate::new(200).set_body_string("<html>hello</html>"))
            .mount(&servers["example.com"])
            .await;
        let other = base("elsewhere.example.net");
        Mock::given(method("GET"))
            .respond_with(
                ResponseTemplate::new(302)
                    .insert_header("location", format!("{other}/.well-known/jmap")),
            )
            .mount(&servers["mail.example.com"])
            .await;
        stalwart_jmap(&servers["elsewhere.example.net"]).await;
        assert_eq!(
            Finder::new(base)
                .unwrap()
                .run("a@example.com", "example.com")
                .await,
            None
        );
    }
}
