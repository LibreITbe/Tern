//! Fetching remote images for messages the user allowed. Done in Rust so the
//! webview's CSP never has to allow the network: images are inlined as `data:`.

use std::collections::HashMap;
use std::time::Duration;

use futures_util::{StreamExt, stream};
use tern_render::InlineImage;

const MAX_IMAGE: usize = 5 * 1024 * 1024;
const MAX_TOTAL: usize = 20 * 1024 * 1024;
const PARALLEL: usize = 6;

fn client() -> Option<reqwest::Client> {
    // No cookie store, no Referer (reqwest sends neither by default), short timeouts.
    reqwest::Client::builder()
        .timeout(Duration::from_secs(15))
        .connect_timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::limited(5))
        .build()
        .ok()
}

/// Sniff the real type from magic bytes; never trust the server's header alone.
pub fn sniff_image(data: &[u8]) -> Option<&'static str> {
    match data {
        [0x89, b'P', b'N', b'G', ..] => Some("image/png"),
        [0xFF, 0xD8, 0xFF, ..] => Some("image/jpeg"),
        [b'G', b'I', b'F', b'8', ..] => Some("image/gif"),
        [
            b'R',
            b'I',
            b'F',
            b'F',
            _,
            _,
            _,
            _,
            b'W',
            b'E',
            b'B',
            b'P',
            ..,
        ] => Some("image/webp"),
        [b'B', b'M', ..] => Some("image/bmp"),
        _ => None,
    }
}

async fn fetch_one(client: &reqwest::Client, url: &str) -> Option<InlineImage> {
    let parsed = reqwest::Url::parse(url).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    let mut resp = client
        .get(parsed)
        .send()
        .await
        .ok()?
        .error_for_status()
        .ok()?;
    if resp
        .content_length()
        .is_some_and(|l| l as usize > MAX_IMAGE)
    {
        return None;
    }
    let mut data = Vec::new();
    while let Some(chunk) = resp.chunk().await.ok()? {
        if data.len() + chunk.len() > MAX_IMAGE {
            return None;
        }
        data.extend_from_slice(&chunk);
    }
    let mime_type = sniff_image(&data)?.to_owned();
    Some(InlineImage { mime_type, data })
}

/// One image (e.g. a signature's logo) as a `data:` URL for the editor's preview,
/// with the same checks as message images. Kept in memory for the session.
pub async fn preview(url: &str) -> Option<String> {
    use std::sync::{Mutex, OnceLock};
    static CACHE: OnceLock<Mutex<HashMap<String, String>>> = OnceLock::new();
    let cache = CACHE.get_or_init(Default::default);
    if let Some(hit) = cache.lock().ok()?.get(url) {
        return Some(hit.clone());
    }
    if !url
        .get(..8)
        .is_some_and(|p| p.eq_ignore_ascii_case("https://"))
    {
        return None;
    }
    let img = fetch_one(&client()?, url).await?;
    let data_url = tern_render::data_url(&img.mime_type, &img.data);
    let mut map = cache.lock().ok()?;
    if map.len() > 50 {
        map.clear();
    }
    map.insert(url.to_owned(), data_url.clone());
    Some(data_url)
}

/// Fetch the given URLs (already deduplicated and capped by the renderer).
/// Failures are skipped: those images simply stay blocked.
pub async fn fetch_images(urls: Vec<String>) -> HashMap<String, InlineImage> {
    let Some(client) = client() else {
        return HashMap::new();
    };
    let results: Vec<(String, Option<InlineImage>)> = stream::iter(urls)
        .map(|url| {
            let client = client.clone();
            async move {
                let img = fetch_one(&client, &url).await;
                (url, img)
            }
        })
        .buffer_unordered(PARALLEL)
        .collect()
        .await;

    let mut total = 0;
    let mut out = HashMap::new();
    for (url, img) in results {
        if let Some(img) = img
            && total + img.data.len() <= MAX_TOTAL
        {
            total += img.data.len();
            out.insert(url, img);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sniffs_raster_formats_only() {
        assert_eq!(sniff_image(b"\x89PNG\r\n\x1a\n"), Some("image/png"));
        assert_eq!(sniff_image(b"\xFF\xD8\xFF\xE0"), Some("image/jpeg"));
        assert_eq!(sniff_image(b"GIF89a"), Some("image/gif"));
        assert_eq!(sniff_image(b"RIFF\0\0\0\0WEBPVP8 "), Some("image/webp"));
        assert_eq!(sniff_image(b"<svg xmlns="), None);
        assert_eq!(sniff_image(b"<html>"), None);
        assert_eq!(sniff_image(b""), None);
    }
}
