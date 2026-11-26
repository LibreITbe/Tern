//! The desktop's accent colour, for the "Automatic" accent (Settings › Appearance).
//! Windows: `HKCU\Software\Microsoft\Windows\DWM\AccentColor` (DWORD, ABGR).
//! KDE: `kdeglobals` `[General] AccentColor=r,g,b` (else the selection colour).
//! GNOME 47+: `org.gnome.desktop.interface accent-color` (a named colour).
//! Nothing found: None (the UI keeps Tern's default accent).

/// `0xAABBGGRR` → `#rrggbb`.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn from_abgr(v: u32) -> String {
    format!(
        "#{:02x}{:02x}{:02x}",
        v & 0xff,
        (v >> 8) & 0xff,
        (v >> 16) & 0xff
    )
}

/// `r,g,b` (KDE) → `#rrggbb`.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn from_rgb_list(s: &str) -> Option<String> {
    let parts: Vec<u8> = s
        .split(',')
        .map(|p| p.trim().parse().ok())
        .collect::<Option<_>>()?;
    match parts.as_slice() {
        [r, g, b] | [r, g, b, _] => Some(format!("#{r:02x}{g:02x}{b:02x}")),
        _ => None,
    }
}

/// GNOME's named accents (libadwaita's values).
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn gnome_named(name: &str) -> Option<&'static str> {
    Some(match name.trim().trim_matches('\'') {
        "blue" => "#3584e4",
        "teal" => "#2190a4",
        "green" => "#3a944a",
        "yellow" => "#c88800",
        "orange" => "#ed5b00",
        "red" => "#e62d42",
        "pink" => "#d56199",
        "purple" => "#9141ac",
        "slate" => "#6f8396",
        _ => return None,
    })
}

/// A value from an ini-style file: `key=` in `[section]`.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn ini_value(text: &str, section: &str, key: &str) -> Option<String> {
    let mut current = "";
    for line in text.lines().map(str::trim) {
        if let Some(name) = line.strip_prefix('[').and_then(|l| l.strip_suffix(']')) {
            current = name;
        } else if current == section
            && let Some((k, v)) = line.split_once('=')
            && k.trim() == key
        {
            return Some(v.trim().to_owned());
        }
    }
    None
}

#[cfg(target_os = "linux")]
pub fn accent() -> Option<String> {
    let desktop = std::env::var("XDG_CURRENT_DESKTOP")
        .unwrap_or_default()
        .to_ascii_uppercase();
    if desktop.contains("KDE") {
        let config = std::env::var_os("XDG_CONFIG_HOME")
            .map(std::path::PathBuf::from)
            .or_else(|| {
                std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config"))
            })?;
        let text = std::fs::read_to_string(config.join("kdeglobals")).ok()?;
        return ini_value(&text, "General", "AccentColor")
            .or_else(|| ini_value(&text, "Colors:Selection", "BackgroundNormal"))
            .and_then(|v| from_rgb_list(&v));
    }
    let out = std::process::Command::new("gsettings")
        .args(["get", "org.gnome.desktop.interface", "accent-color"])
        .output()
        .ok()?;
    out.status
        .success()
        .then(|| gnome_named(&String::from_utf8_lossy(&out.stdout)).map(str::to_owned))
        .flatten()
}

#[cfg(windows)]
pub fn accent() -> Option<String> {
    use std::os::windows::process::CommandExt;
    let out = std::process::Command::new("reg")
        .args([
            "query",
            r"HKCU\Software\Microsoft\Windows\DWM",
            "/v",
            "AccentColor",
        ])
        .creation_flags(0x0800_0000)
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&out.stdout);
    let hex = text.lines().find_map(|l| {
        l.trim()
            .strip_prefix("AccentColor")?
            .trim()
            .strip_prefix("REG_DWORD")?
            .trim()
            .strip_prefix("0x")
            .map(str::to_owned)
    })?;
    u32::from_str_radix(&hex, 16).ok().map(from_abgr)
}

#[cfg(not(any(target_os = "linux", windows)))]
pub fn accent() -> Option<String> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn colour_formats() {
        assert_eq!(from_abgr(0xffd77800), "#0078d7");
        assert_eq!(from_rgb_list("61,174,233").as_deref(), Some("#3daee9"));
        assert_eq!(from_rgb_list("61,174"), None);
        assert_eq!(gnome_named("'purple'\n"), Some("#9141ac"));
        assert_eq!(gnome_named("'beige'"), None);
        let rc = "[Colors:Selection]\nBackgroundNormal=1,2,3\n[General]\nAccentColor=61,174,233\n";
        assert_eq!(
            ini_value(rc, "General", "AccentColor").as_deref(),
            Some("61,174,233")
        );
        assert_eq!(
            ini_value(rc, "Colors:Selection", "BackgroundNormal").as_deref(),
            Some("1,2,3")
        );
    }
}
