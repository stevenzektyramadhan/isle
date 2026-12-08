use std::{
    io::{ErrorKind, Read},
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs},
    path::{Path, PathBuf},
    process::{Command, ExitStatus, Stdio},
    thread,
    time::{Duration, Instant},
};

use url::{Host, Url};

use crate::models::TrackItem;

const METADATA_FORMAT: &str = "%(id)s:::%(title)s:::%(uploader)s:::%(webpage_url)s:::%(duration)s";
const SEARCH_METADATA_FORMAT: &str = "%(id)s:::%(title)s:::%(uploader)s:::%(url)s:::%(duration)s";
const FLAT_PLAYLIST_FORMAT: &str = "%(id)s:::%(title)s:::%(url)s";
const STREAM_FORMAT: &str =
    "ba[ext=m4a][protocol^=http]/ba[ext=mp3][protocol^=http]/ba[acodec^=vorbis][protocol^=http]/ba[protocol^=http]/ba/b[protocol^=http]/b";
const SPOTIFY_OEMBED_URL: &str = "https://open.spotify.com/oembed";
const YOUTUBE_SEARCH_API_URL: &str = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";

static SHARED_HTTP_CLIENT: std::sync::OnceLock<reqwest::blocking::Client> =
    std::sync::OnceLock::new();

fn shared_http_client() -> Result<&'static reqwest::blocking::Client, ExtractorError> {
    if let Some(client) = SHARED_HTTP_CLIENT.get() {
        return Ok(client);
    }
    let client = reqwest::blocking::Client::builder()
        .user_agent("Mozilla/5.0")
        .timeout(Duration::from_secs(5))
        .tcp_keepalive(Duration::from_secs(15))
        .redirect(private_aware_redirect_policy())
        .build()?;
    Ok(SHARED_HTTP_CLIENT.get_or_init(|| client))
}
const YTDLP_TIMEOUT: Duration = Duration::from_secs(30);
const YTDLP_POLL_INTERVAL: Duration = Duration::from_millis(50);
const YTDLP_BASE_ARGS: &[&str] = &[
    "--socket-timeout",
    "10",
    "--retries",
    "1",
    "--extractor-retries",
    "1",
];

#[derive(Debug, thiserror::Error)]
pub enum ExtractorError {
    #[error("yt-dlp was not found in PATH")]
    MissingBinary,
    #[error("input is empty")]
    EmptyInput,
    #[error("private/loopback addresses are not allowed")]
    PrivateNetwork,
    #[error("yt-dlp I/O error: {0}")]
    SubprocessIo(#[from] std::io::Error),
    #[error("yt-dlp failed: {0}")]
    SubprocessFailed(String),
    #[error("yt-dlp timed out after {0:?}")]
    Timeout(Duration),
    #[error("HTTP request failed: {0}")]
    Http(#[from] reqwest::Error),
    #[error("no tracks found")]
    NoResults,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum InputKind {
    SearchQuery(String),
    DirectUrl(String),
    YouTubePlaylist(String),
    SpotifyUrl(String),
}

fn is_private_host(raw: &str) -> bool {
    let normalized = raw.trim().to_ascii_lowercase();
    if !(normalized.starts_with("http://") || normalized.starts_with("https://")) {
        return false;
    }
    let Ok(url) = Url::parse(&normalized) else {
        return true;
    };
    let Some(host) = url.host() else {
        return true;
    };
    match host {
        Host::Domain(domain) => is_private_domain(domain),
        Host::Ipv4(address) => is_private_ipv4(address),
        Host::Ipv6(address) => is_private_ipv6(address),
    }
}

fn is_private_domain(domain: &str) -> bool {
    let domain = domain.trim_end_matches('.');
    domain == "localhost"
        || domain.ends_with(".localhost")
        || domain.ends_with(".local")
        || domain.ends_with(".internal")
}

fn is_private_ipv4(address: Ipv4Addr) -> bool {
    let octets = address.octets();
    address.is_loopback()
        || address.is_private()
        || address.is_link_local()
        || address.is_unspecified()
        || address.is_broadcast()
        || (octets[0] == 100 && (64..=127).contains(&octets[1]))
}

fn is_private_ipv6(address: Ipv6Addr) -> bool {
    if address.is_loopback() || address.is_unspecified() {
        return true;
    }
    if let Some(mapped) = address.to_ipv4_mapped().or_else(|| address.to_ipv4()) {
        return is_private_ipv4(mapped);
    }
    (address.segments()[0] & 0xfe00) == 0xfc00 || (address.segments()[0] & 0xffc0) == 0xfe80
}

fn is_private_ip(address: IpAddr) -> bool {
    match address {
        IpAddr::V4(address) => is_private_ipv4(address),
        IpAddr::V6(address) => is_private_ipv6(address),
    }
}

fn domain_resolves_to_private<F>(domain: &str, port: u16, resolve: F) -> bool
where
    F: Fn(&str, u16) -> Vec<SocketAddr>,
{
    resolve(domain, port)
        .into_iter()
        .any(|address| is_private_ip(address.ip()))
}

fn resolve_socket_addrs(domain: &str, port: u16) -> Vec<SocketAddr> {
    (domain, port)
        .to_socket_addrs()
        .map(|addresses| addresses.collect())
        .unwrap_or_default()
}

fn resolves_to_private_with<F>(raw: &str, resolve: F) -> bool
where
    F: Fn(&str, u16) -> Vec<SocketAddr>,
{
    let normalized = raw.trim().to_ascii_lowercase();
    if !(normalized.starts_with("http://") || normalized.starts_with("https://")) {
        return false;
    }
    let Ok(url) = Url::parse(&normalized) else {
        return false;
    };
    let Some(Host::Domain(domain)) = url.host() else {
        return false;
    };
    let Some(port) = url.port_or_known_default() else {
        return false;
    };
    domain_resolves_to_private(domain, port, resolve)
}

fn resolves_to_private(raw: &str) -> bool {
    resolves_to_private_with(raw, resolve_socket_addrs)
}

/// Literal host check plus a DNS lookup, so a public name that resolves to a
/// private address cannot be used to reach the local network.
pub(crate) fn is_blocked_host(raw: &str) -> bool {
    is_private_host(raw) || resolves_to_private(raw)
}

/// Re-applies the private-host guard to every redirect hop; reqwest otherwise
/// follows up to ten hops without asking us about the destination.
pub(crate) fn private_aware_redirect_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        if attempt.previous().len() >= 10 {
            attempt.error("too many redirects")
        } else if is_blocked_host(attempt.url().as_str()) {
            attempt.error("redirect to a private address")
        } else {
            attempt.follow()
        }
    })
}

pub fn classify_input(raw: &str) -> Result<InputKind, ExtractorError> {
    let input = raw.trim();
    if input.is_empty() {
        return Err(ExtractorError::EmptyInput);
    }
    let value = input.to_owned();
    if input.starts_with("http://")
        || input.starts_with("https://")
        || input.starts_with("spotify:")
    {
        if is_blocked_host(input) {
            return Err(ExtractorError::PrivateNetwork);
        }
        if input.contains("open.spotify.com") || input.starts_with("spotify:") {
            Ok(InputKind::SpotifyUrl(value))
        } else if input.contains("list=") || input.contains("/playlist") {
            Ok(InputKind::YouTubePlaylist(value))
        } else {
            Ok(InputKind::DirectUrl(value))
        }
    } else {
        Ok(InputKind::SearchQuery(value))
    }
}

pub fn is_ytdlp_available() -> bool {
    matches!(
        Command::new(ytdlp_program())
            .arg("--version")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status(),
        Ok(status) if status.success()
    )
}

fn ytdlp_program() -> PathBuf {
    ytdlp_program_for(std::env::current_exe().ok().as_deref(), cfg!(windows))
}

fn ytdlp_program_for(executable_path: Option<&Path>, use_adjacent_windows_binary: bool) -> PathBuf {
    if use_adjacent_windows_binary {
        if let Some(program) = executable_path
            .and_then(Path::parent)
            .map(|directory| directory.join("yt-dlp.exe"))
            .filter(|program| program.is_file())
        {
            return program;
        }
    }
    PathBuf::from("yt-dlp")
}

pub fn resolve_input(raw: &str) -> Result<Vec<TrackItem>, ExtractorError> {
    resolve_input_with_stream(raw).map(|resolved| resolved.tracks)
}

pub fn resolve_input_with_stream(raw: &str) -> Result<ResolvedInput, ExtractorError> {
    match classify_input(raw)? {
        InputKind::SearchQuery(query) => resolve_search_with_stream(&query),
        InputKind::DirectUrl(url) => resolve_direct_with_stream(&url),
        InputKind::YouTubePlaylist(url) => Ok(ResolvedInput {
            tracks: require_tracks(flat_tracks(&run_ytdlp(&playlist_flags(), &url)?))?,
            first_stream: None,
        }),
        InputKind::SpotifyUrl(url) => resolve_spotify(&url),
    }
}

pub const BROWSER_CANDIDATES: &[&str] = &["firefox", "brave", "chrome", "chromium"];

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StreamInfo {
    pub url: String,
    pub user_agent: Option<String>,
    pub browser_used: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct ResolvedInput {
    pub tracks: Vec<TrackItem>,
    pub first_stream: Option<StreamInfo>,
}

#[derive(serde::Deserialize)]
struct YtdlpStreamJson {
    url: Option<String>,
    http_headers: Option<std::collections::HashMap<String, String>>,
}

#[derive(serde::Deserialize)]
struct YtdlpTrackJson {
    id: Option<String>,
    title: Option<String>,
    uploader: Option<String>,
    channel: Option<String>,
    webpage_url: Option<String>,
    duration: Option<f64>,
    url: Option<String>,
    http_headers: Option<std::collections::HashMap<String, String>>,
}

fn parse_track_from_json_record(data: &YtdlpTrackJson) -> Option<TrackItem> {
    let id = data.id.as_deref()?.trim();
    let title = data.title.as_deref()?.trim();
    let webpage_url = data.webpage_url.as_deref()?.trim();
    if id.is_empty()
        || title.is_empty()
        || !(webpage_url.starts_with("http://") || webpage_url.starts_with("https://"))
    {
        return None;
    }
    let clean_field = |raw: Option<&str>| {
        raw.map(str::trim)
            .filter(|value| !value.is_empty() && *value != "NA")
            .map(str::to_owned)
    };
    let artist =
        clean_field(data.uploader.as_deref()).or_else(|| clean_field(data.channel.as_deref()));
    let duration_secs = data
        .duration
        .filter(|secs| secs.is_finite() && *secs >= 0.0)
        .map(|secs| secs.round() as u64);
    Some(TrackItem {
        id: id.to_owned(),
        title: title.to_owned(),
        artist,
        original_url: webpage_url.to_owned(),
        duration_secs,
    })
}

pub fn parse_track_metadata_json(raw: &str) -> Option<TrackItem> {
    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with('{') {
            if let Ok(data) = serde_json::from_str::<YtdlpTrackJson>(trimmed) {
                if let Some(track) = parse_track_from_json_record(&data) {
                    return Some(track);
                }
            }
        }
    }
    None
}

pub fn parse_resolved_track_json(raw: &str) -> Option<(TrackItem, StreamInfo)> {
    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with('{') {
            if let Ok(mut data) = serde_json::from_str::<YtdlpTrackJson>(trimmed) {
                let Some(track) = parse_track_from_json_record(&data) else {
                    continue;
                };
                let Some(url) = data.url.take().filter(|u| !u.trim().is_empty()) else {
                    continue;
                };
                if !is_usable_stream_url(&url) {
                    continue;
                }
                let user_agent = data.http_headers.and_then(|mut headers| {
                    headers
                        .remove("User-Agent")
                        .or_else(|| headers.remove("user-agent"))
                });
                return Some((
                    track,
                    StreamInfo {
                        url,
                        user_agent,
                        browser_used: None,
                    },
                ));
            }
        }
    }
    None
}

pub fn parse_stream_json(raw: &str) -> Option<StreamInfo> {
    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with('{') {
            if let Ok(data) = serde_json::from_str::<YtdlpStreamJson>(trimmed) {
                if let Some(url) = data.url.filter(|u| !u.trim().is_empty()) {
                    let user_agent = data.http_headers.and_then(|mut headers| {
                        headers
                            .remove("User-Agent")
                            .or_else(|| headers.remove("user-agent"))
                    });
                    return Some(StreamInfo {
                        url,
                        user_agent,
                        browser_used: None,
                    });
                }
            }
        }
    }
    raw.lines()
        .map(str::trim)
        .find(|line| line.starts_with("http://") || line.starts_with("https://"))
        .map(|url| StreamInfo {
            url: url.to_owned(),
            user_agent: None,
            browser_used: None,
        })
}

/// Must stay cookie-free: yt-dlp skips the `visionos` client whenever cookies
/// are supplied, then falls back to a WEB_EMBEDDED_PLAYER URL that 403s on Range.
fn primary_stream_flags() -> [&'static str; 6] {
    [
        "-j",
        "-f",
        STREAM_FORMAT,
        "--no-playlist",
        "--extractor-args",
        "youtube:player_client=visionos,default",
    ]
}

/// `c=TVHTML5` URLs answer Range requests with 403.
fn is_usable_stream_url(url: &str) -> bool {
    !url.contains("c=TVHTML5")
}

fn timed_stream_attempt(
    flags: &[&str],
    target: &str,
    stage: &'static str,
) -> Result<String, ExtractorError> {
    let started = Instant::now();
    let result = run_ytdlp(flags, target);
    let outcome = match &result {
        Err(_) => "error",
        Ok(output) => match parse_stream_json(output) {
            None => "no_stream",
            Some(info) if stage != "final_fallback" && !is_usable_stream_url(&info.url) => {
                "unusable_stream"
            }
            Some(_) => "success",
        },
    };
    eprintln!(
        "[isle] extractor stream stage={stage} outcome={outcome} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    result
}

pub fn resolve_stream_info(
    original_url: &str,
    cookies_browser: Option<&str>,
) -> Result<StreamInfo, ExtractorError> {
    let mut last_error = None;

    let flags = primary_stream_flags();
    match timed_stream_attempt(&flags, original_url, "primary") {
        Ok(output) => {
            if let Some(info) = parse_stream_json(&output) {
                if is_usable_stream_url(&info.url) {
                    return Ok(info);
                }
            }
        }
        Err(e) => last_error = Some(e),
    }

    if let Some(browser) = cookies_browser {
        let flags = [
            "-j",
            "-f",
            STREAM_FORMAT,
            "--no-playlist",
            "--cookies-from-browser",
            browser,
        ];
        match timed_stream_attempt(&flags, original_url, "configured_browser") {
            Ok(output) => {
                if let Some(mut info) = parse_stream_json(&output) {
                    if is_usable_stream_url(&info.url) {
                        info.browser_used = Some(browser.to_owned());
                        return Ok(info);
                    }
                }
            }
            Err(e) => last_error = Some(e),
        }
    }

    for &candidate in BROWSER_CANDIDATES {
        if cookies_browser == Some(candidate) {
            continue;
        }
        let flags = [
            "-j",
            "-f",
            STREAM_FORMAT,
            "--no-playlist",
            "--cookies-from-browser",
            candidate,
        ];
        match timed_stream_attempt(&flags, original_url, "browser_candidate") {
            Ok(output) => {
                if let Some(mut info) = parse_stream_json(&output) {
                    if is_usable_stream_url(&info.url) {
                        info.browser_used = Some(candidate.to_owned());
                        return Ok(info);
                    }
                }
            }
            Err(e) => {
                let is_missing_browser = match &e {
                    ExtractorError::SubprocessFailed(msg) => {
                        let lower = msg.to_ascii_lowercase();
                        lower.contains("could not find") && lower.contains("cookies")
                    }
                    _ => false,
                };
                if !is_missing_browser {
                    last_error = Some(e);
                }
            }
        }
    }

    let fallback_flags = [
        "--extractor-args",
        "youtube:player_client=android,web",
        "-j",
        "-f",
        STREAM_FORMAT,
        "--no-playlist",
    ];
    if let Ok(output) = timed_stream_attempt(&fallback_flags, original_url, "final_fallback") {
        if let Some(info) = parse_stream_json(&output) {
            return Ok(info);
        }
    }

    Err(last_error.unwrap_or(ExtractorError::NoResults))
}

pub fn canonical_title(title: &str) -> String {
    let base = title.split(['(', '[']).next().unwrap_or(title);
    base.chars()
        .map(|ch| {
            if ch.is_alphanumeric() {
                ch.to_ascii_lowercase()
            } else {
                ' '
            }
        })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

pub fn fetch_related_tracks(last_track: &TrackItem) -> Result<Vec<TrackItem>, ExtractorError> {
    fetch_related_tracks_with(last_track, run_ytdlp)
}

fn fetch_related_tracks_with(
    last_track: &TrackItem,
    run: impl Fn(&[&str], &str) -> Result<String, ExtractorError>,
) -> Result<Vec<TrackItem>, ExtractorError> {
    let mix = format!(
        "https://www.youtube.com/watch?v={}&list=RD{}",
        last_track.id, last_track.id
    );
    let search = format!(
        "ytsearch50:{} {} audio",
        last_track.title,
        last_track.artist.as_deref().unwrap_or("")
    );
    let youtube = Url::parse(&last_track.original_url)
        .ok()
        .and_then(|url| url.host_str().map(str::to_owned))
        .is_some_and(|host| {
            host == "youtu.be" || host == "youtube.com" || host.ends_with(".youtube.com")
        });
    let raw = if !youtube {
        run(
            &[
                "--flat-playlist",
                "--match-filter",
                "live_status!=is_live",
                "--print",
                SEARCH_METADATA_FORMAT,
            ],
            &search,
        )
    } else {
        run(
            &[
                "--flat-playlist",
                "-I",
                "2:50",
                "--print",
                SEARCH_METADATA_FORMAT,
            ],
            &mix,
        )
        .or_else(|_| {
            run(
                &[
                    "--flat-playlist",
                    "--match-filter",
                    "live_status!=is_live",
                    "--print",
                    SEARCH_METADATA_FORMAT,
                ],
                &search,
            )
        })
    }?;
    let mut seen = vec![canonical_title(&last_track.title)];
    let mut ids = std::collections::HashSet::new();
    let tracks = raw
        .lines()
        .filter_map(parse_metadata_line)
        .filter(|track| {
            let canon = canonical_title(&track.title);
            let fresh = track.id != last_track.id
                && !canon.is_empty()
                && !seen.contains(&canon)
                && ids.insert(track.id.clone());
            if fresh {
                seen.push(canon);
            }
            fresh
        })
        .take(50)
        .collect();
    require_tracks(tracks)
}

fn parse_duration_label(text: &str) -> Option<u64> {
    let mut parts = text.trim().split(':').map(|part| part.parse::<u64>().ok());
    let first = parts.next()??;
    let second = parts.next()??;
    match parts.next() {
        None => Some(first * 60 + second),
        Some(Some(third)) if parts.next().is_none() => Some(first * 3600 + second * 60 + third),
        _ => None,
    }
}

fn extract_yt_text(value: Option<&serde_json::Value>) -> Option<String> {
    let obj = value?.as_object()?;
    if let Some(simple) = obj
        .get("simpleText")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return Some(simple.to_owned());
    }
    let runs = obj.get("runs")?.as_array()?;
    let joined: String = runs
        .iter()
        .filter_map(|item| item.get("text").and_then(|v| v.as_str()))
        .collect();
    let trimmed = joined.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

fn is_live_video_renderer(video: &serde_json::Value) -> bool {
    let Some(badges) = video.get("badges").and_then(|v| v.as_array()) else {
        return false;
    };
    badges.iter().any(|badge| {
        badge
            .pointer("/metadataBadgeRenderer/style")
            .and_then(|v| v.as_str())
            .is_some_and(|style| style.to_ascii_uppercase().contains("LIVE"))
    })
}

pub fn parse_youtube_search_json(raw: &str) -> Option<TrackItem> {
    let root: serde_json::Value = serde_json::from_str(raw).ok()?;
    let sections = root
        .pointer(
            "/contents/twoColumnSearchResultsRenderer/primaryContents/sectionListRenderer/contents",
        )?
        .as_array()?;
    for section in sections {
        let Some(items) = section
            .pointer("/itemSectionRenderer/contents")
            .and_then(|v| v.as_array())
        else {
            continue;
        };
        for item in items {
            let Some(video) = item.get("videoRenderer") else {
                continue;
            };
            if is_live_video_renderer(video) {
                continue;
            }
            let Some(id) = video
                .get("videoId")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
            else {
                continue;
            };
            let Some(title) = extract_yt_text(video.get("title")) else {
                continue;
            };
            let Some(duration_secs) = extract_yt_text(video.get("lengthText"))
                .as_deref()
                .and_then(parse_duration_label)
            else {
                continue;
            };
            let artist = extract_yt_text(video.get("ownerText"))
                .or_else(|| extract_yt_text(video.get("longBylineText")));
            return Some(TrackItem {
                id: id.to_owned(),
                title,
                artist,
                original_url: format!("https://www.youtube.com/watch?v={id}"),
                duration_secs: Some(duration_secs),
            });
        }
    }
    None
}

fn resolve_search_http(query: &str) -> Result<TrackItem, ExtractorError> {
    let started = Instant::now();
    let payload = serde_json::json!({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20241120.01.00",
            }
        },
        "query": query,
        "params": "EgIQAQ=="
    });
    let result = shared_http_client()?
        .post(YOUTUBE_SEARCH_API_URL)
        .header("Content-Type", "application/json")
        .body(payload.to_string())
        .send()
        .and_then(reqwest::blocking::Response::error_for_status)
        .and_then(reqwest::blocking::Response::text)
        .map_err(ExtractorError::Http)
        .and_then(|body| parse_youtube_search_json(&body).ok_or(ExtractorError::NoResults));
    let outcome = match &result {
        Ok(_) => "success",
        Err(ExtractorError::NoResults) => "no_results",
        Err(_) => "error",
    };
    eprintln!(
        "[isle] extractor http_search outcome={outcome} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    result
}

fn resolve_search_with_stream(query: &str) -> Result<ResolvedInput, ExtractorError> {
    if let Ok(track) = resolve_search_http(query) {
        return Ok(ResolvedInput {
            tracks: vec![track],
            first_stream: None,
        });
    }
    Ok(ResolvedInput {
        tracks: resolve_search(query)?,
        first_stream: None,
    })
}

fn resolve_direct_with_stream(url: &str) -> Result<ResolvedInput, ExtractorError> {
    let started = Instant::now();
    let flags = primary_stream_flags();
    let result = run_ytdlp(&flags, url);
    let outcome = match &result {
        Err(_) => "error",
        Ok(output) => {
            if parse_resolved_track_json(output).is_some() {
                "success"
            } else if parse_track_metadata_json(output).is_some() {
                "metadata_only"
            } else {
                "fallback"
            }
        }
    };
    eprintln!(
        "[isle] extractor single_pass_direct outcome={outcome} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    if let Ok(output) = result {
        if let Some((track, stream)) = parse_resolved_track_json(&output) {
            return Ok(ResolvedInput {
                tracks: vec![track],
                first_stream: Some(stream),
            });
        }
        if let Some(track) = parse_track_metadata_json(&output) {
            return Ok(ResolvedInput {
                tracks: vec![track],
                first_stream: None,
            });
        }
    }
    Ok(ResolvedInput {
        tracks: vec![resolve_metadata(url)?],
        first_stream: None,
    })
}

fn resolve_search(query: &str) -> Result<Vec<TrackItem>, ExtractorError> {
    let started = Instant::now();
    let result = run_ytdlp(
        &[
            "--flat-playlist",
            "--match-filter",
            "live_status!=is_live",
            "--print",
            SEARCH_METADATA_FORMAT,
        ],
        &format!("ytsearch3:{query}"),
    )
    .and_then(|output| {
        output
            .lines()
            .find_map(parse_metadata_line)
            .map(|track| vec![track])
            .ok_or(ExtractorError::NoResults)
    });
    let outcome = match &result {
        Ok(_) => "success",
        Err(ExtractorError::NoResults) => "no_results",
        Err(_) => "error",
    };
    eprintln!(
        "[isle] extractor metadata_search outcome={outcome} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    result
}

fn resolve_metadata(target: &str) -> Result<TrackItem, ExtractorError> {
    run_ytdlp(&["--no-playlist", "--print", METADATA_FORMAT], target)?
        .lines()
        .find_map(parse_metadata_line)
        .ok_or(ExtractorError::NoResults)
}

fn resolve_spotify(url: &str) -> Result<ResolvedInput, ExtractorError> {
    let client = shared_http_client()?;
    if let Some((kind, id)) = parse_spotify_resource(url) {
        let embed_url = format!("https://open.spotify.com/embed/{kind}/{id}");
        if let Ok(html) = client
            .get(&embed_url)
            .send()
            .and_then(reqwest::blocking::Response::error_for_status)
            .and_then(reqwest::blocking::Response::text)
        {
            if let Some(tracks) = parse_spotify_embed_tracks(&html) {
                return Ok(ResolvedInput {
                    tracks,
                    first_stream: None,
                });
            }
        }
    }
    let json = client
        .get(SPOTIFY_OEMBED_URL)
        .query(&[("url", url)])
        .send()?
        .error_for_status()?
        .text()?;
    resolve_search_with_stream(&parse_spotify_oembed_title(&json).ok_or(ExtractorError::NoResults)?)
}

pub fn parse_spotify_resource(url: &str) -> Option<(&str, &str)> {
    let clean = url.trim().split(['?', '#']).next()?;
    let rest = clean
        .strip_prefix("spotify:")
        .or_else(|| clean.split("open.spotify.com/").nth(1))?;
    let mut parts = rest
        .split(['/', ':'])
        .filter(|s| !s.is_empty() && *s != "embed" && !s.starts_with("intl-"));
    let (kind, id) = (parts.next()?, parts.next()?);
    matches!(kind, "track" | "playlist" | "album")
        .then_some(())
        .filter(|_| id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .map(|_| (kind, id))
}

pub fn parse_spotify_embed_tracks(html: &str) -> Option<Vec<TrackItem>> {
    let json_str = html
        .split(r#"<script id="__NEXT_DATA__" type="application/json">"#)
        .nth(1)?
        .split("</script>")
        .next()?;
    let value: serde_json::Value = serde_json::from_str(json_str).ok()?;
    let entity = value.pointer("/props/pageProps/state/data/entity")?;
    if let Some(list) = entity.get("trackList").and_then(|v| v.as_array()) {
        let tracks: Vec<TrackItem> = list.iter().filter_map(spotify_track_item).collect();
        (!tracks.is_empty()).then_some(tracks)
    } else {
        spotify_track_item(entity).map(|track| vec![track])
    }
}

fn spotify_track_item(entry: &serde_json::Value) -> Option<TrackItem> {
    let title = entry
        .get("title")
        .or_else(|| entry.get("name"))
        .and_then(|v| v.as_str())?
        .trim();
    if title.is_empty() {
        return None;
    }
    let raw_artist = entry
        .get("subtitle")
        .and_then(|v| v.as_str())
        .or_else(|| entry.pointer("/artists/0/name").and_then(|v| v.as_str()))
        .unwrap_or("");
    let artist_clean = raw_artist.replace('\u{a0}', " ");
    let artist = (!artist_clean.trim().is_empty()).then(|| artist_clean.trim().to_owned());
    let id = entry
        .get("uri")
        .and_then(|v| v.as_str())
        .and_then(|u| u.rsplit(':').next())
        .filter(|s| !s.is_empty())
        .unwrap_or(title)
        .to_owned();
    let original_url = match artist.as_deref() {
        Some(a) => format!("ytsearch1:{title} {a} Official Audio"),
        None => format!("ytsearch1:{title} Official Audio"),
    };
    Some(TrackItem {
        id,
        title: title.to_owned(),
        artist,
        original_url,
        duration_secs: entry
            .get("duration")
            .and_then(|v| v.as_u64())
            .map(|ms| ms / 1000),
    })
}

fn flat_tracks(output: &str) -> Vec<TrackItem> {
    output
        .lines()
        .filter_map(parse_flat_playlist_line)
        .collect()
}

fn playlist_flags() -> [&'static str; 5] {
    [
        "--flat-playlist",
        "--playlist-end",
        "200",
        "--print",
        FLAT_PLAYLIST_FORMAT,
    ]
}

fn require_tracks(tracks: Vec<TrackItem>) -> Result<Vec<TrackItem>, ExtractorError> {
    if tracks.is_empty() {
        Err(ExtractorError::NoResults)
    } else {
        Ok(tracks)
    }
}

struct ProcessOutput {
    status: ExitStatus,
    stdout: Vec<u8>,
    stderr: Vec<u8>,
}

fn drain_pipe<R: Read + Send + 'static>(pipe: Option<R>) -> Option<thread::JoinHandle<Vec<u8>>> {
    pipe.map(|mut pipe| {
        thread::spawn(move || {
            let mut buffer = Vec::new();
            let _ = pipe.read_to_end(&mut buffer);
            buffer
        })
    })
}

fn join_pipe(reader: Option<thread::JoinHandle<Vec<u8>>>) -> Vec<u8> {
    reader
        .and_then(|reader| reader.join().ok())
        .unwrap_or_default()
}

/// Run a command with a hard wall-clock deadline. Output pipes are drained on
/// background threads so a chatty child cannot deadlock on a full pipe buffer.
fn run_command_with_timeout(
    mut command: Command,
    timeout: Duration,
) -> Result<ProcessOutput, ExtractorError> {
    command
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut child = command.spawn()?;
    let stdout_reader = drain_pipe(child.stdout.take());
    let stderr_reader = drain_pipe(child.stderr.take());
    let deadline = Instant::now() + timeout;
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) if Instant::now() >= deadline => {
                let _ = child.kill();
                let _ = child.wait();
                drop(stdout_reader);
                drop(stderr_reader);
                return Err(ExtractorError::Timeout(timeout));
            }
            Ok(None) => thread::sleep(YTDLP_POLL_INTERVAL),
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                drop(stdout_reader);
                drop(stderr_reader);
                return Err(error.into());
            }
        }
    };
    Ok(ProcessOutput {
        status,
        stdout: join_pipe(stdout_reader),
        stderr: join_pipe(stderr_reader),
    })
}

/// Run yt-dlp with hardened defaults. `target` is the positional arg (URL/query)
/// inserted after a `--` delimiter to prevent flag injection.
fn run_ytdlp(flags: &[&str], target: &str) -> Result<String, ExtractorError> {
    let mut command = Command::new(ytdlp_program());
    command
        .args(YTDLP_BASE_ARGS)
        .args(flags)
        .arg("--")
        .arg(target);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    let output = run_command_with_timeout(command, YTDLP_TIMEOUT).map_err(|error| match error {
        ExtractorError::SubprocessIo(io_error) if io_error.kind() == ErrorKind::NotFound => {
            ExtractorError::MissingBinary
        }
        other => other,
    })?;
    if output.status.success() {
        Ok(String::from_utf8_lossy(&output.stdout).into_owned())
    } else {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_owned();
        Err(ExtractorError::SubprocessFailed(if stderr.is_empty() {
            output.status.to_string()
        } else {
            stderr
        }))
    }
}

pub fn parse_metadata_line(line: &str) -> Option<TrackItem> {
    let mut fields = line.trim().split(":::");
    let (id, title, artist, original_url, duration) = (
        fields.next()?.trim(),
        fields.next()?.trim(),
        fields.next()?.trim(),
        fields.next()?.trim(),
        fields.next()?.trim(),
    );
    if fields.next().is_some()
        || id.is_empty()
        || title.is_empty()
        || original_url.is_empty()
        || original_url == "NA"
    {
        return None;
    }
    let duration_secs = duration.parse::<u64>().ok().or_else(|| {
        duration
            .parse::<f64>()
            .ok()
            .filter(|&secs| secs >= 0.0)
            .map(|secs| secs as u64)
    });
    Some(TrackItem {
        id: id.to_owned(),
        title: title.to_owned(),
        artist: (!artist.is_empty() && artist != "NA").then(|| artist.to_owned()),
        original_url: original_url.to_owned(),
        duration_secs,
    })
}

pub fn parse_flat_playlist_line(line: &str) -> Option<TrackItem> {
    let mut fields = line.trim().split(":::");
    let (id, title, original_url) = (
        fields.next()?.trim(),
        fields.next()?.trim(),
        fields.next()?.trim(),
    );
    if fields.next().is_some()
        || id.is_empty()
        || title.is_empty()
        || original_url.is_empty()
        || original_url == "NA"
    {
        return None;
    }
    Some(TrackItem {
        id: id.to_owned(),
        title: title.to_owned(),
        artist: None,
        original_url: original_url.to_owned(),
        duration_secs: None,
    })
}

pub fn parse_spotify_oembed_title(json_str: &str) -> Option<String> {
    let value: serde_json::Value = serde_json::from_str(json_str).ok()?;
    let title = value.get("title")?.as_str()?.trim();
    (!title.is_empty()).then(|| title.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn related_tracks_choose_source_and_keep_distinct_candidates_beyond_four() {
        let spotify = spotify_track_item(&serde_json::json!({"uri":"spotify:track:spotify123", "title":"Anchor", "subtitle":"Artist"})).unwrap();
        let direct = TrackItem {
            id: "youtube1234".into(),
            original_url: "https://www.youtube.com/watch?v=youtube1234".into(),
            ..spotify.clone()
        };
        for (anchor, expected) in [
            (spotify, "ytsearch50:Anchor Artist audio"),
            (
                direct,
                "https://www.youtube.com/watch?v=youtube1234&list=RDyoutube1234",
            ),
        ] {
            let result = fetch_related_tracks_with(&anchor, |_, target| {
                if target != expected {
                    return Err(ExtractorError::NoResults);
                }
                Ok((0..6)
                    .map(|i| {
                        format!(
                            "id{i}:::Song {i}:::Artist:::https://youtube.com/watch?v=id{i}:::100\n"
                        )
                    })
                    .collect())
            })
            .unwrap();
            assert_eq!(
                result
                    .iter()
                    .map(|item| item.id.as_str())
                    .collect::<Vec<_>>(),
                vec!["id0", "id1", "id2", "id3", "id4", "id5"]
            );
        }
    }

    fn unique_temp_dir(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "isle-extractor-{name}-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .expect("system time should be after Unix epoch")
                .as_nanos()
        ))
    }

    #[test]
    fn windows_ytdlp_selector_prefers_an_adjacent_existing_binary() {
        let directory = unique_temp_dir("bundled-ytdlp");
        std::fs::create_dir_all(&directory).expect("test directory should be created");
        let bundled = directory.join("yt-dlp.exe");
        std::fs::write(&bundled, []).expect("bundled binary fixture should be created");

        assert_eq!(
            ytdlp_program_for(Some(&directory.join("isle.exe")), true),
            bundled
        );

        std::fs::remove_dir_all(directory).expect("test directory should be removed");
    }

    #[test]
    fn ytdlp_selector_falls_back_to_path_without_an_adjacent_windows_binary() {
        let directory = unique_temp_dir("missing-ytdlp");
        let executable = directory.join("isle.exe");

        assert_eq!(
            ytdlp_program_for(Some(&executable), true),
            PathBuf::from("yt-dlp")
        );
        assert_eq!(ytdlp_program_for(None, true), PathBuf::from("yt-dlp"));
        assert_eq!(
            ytdlp_program_for(Some(&executable), false),
            PathBuf::from("yt-dlp")
        );
    }

    #[test]
    fn classifies_trimmed_input_and_every_kind() {
        assert!(
            matches!(classify_input(" \tlofi beats\n"), Ok(InputKind::SearchQuery(value)) if value == "lofi beats")
        );
        assert!(matches!(
            classify_input("https://soundcloud.com/a/b"),
            Ok(InputKind::DirectUrl(_))
        ));
        assert!(matches!(
            classify_input("https://youtube.com/playlist?list=abc"),
            Ok(InputKind::YouTubePlaylist(_))
        ));
        assert!(matches!(
            classify_input("https://youtube.com/watch?v=a&list=b"),
            Ok(InputKind::YouTubePlaylist(_))
        ));
        assert!(matches!(
            classify_input("https://open.spotify.com/track/abc"),
            Ok(InputKind::SpotifyUrl(_))
        ));
        assert!(matches!(
            classify_input("spotify:track:abc"),
            Ok(InputKind::SpotifyUrl(_))
        ));
        assert!(matches!(
            classify_input("  \n"),
            Err(ExtractorError::EmptyInput)
        ));
        assert!(matches!(
            classify_input("http://127.0.0.1:8080/stream"),
            Err(ExtractorError::PrivateNetwork)
        ));
        assert!(matches!(
            classify_input("http://127.0.0.1:8080/playlist?list=123"),
            Err(ExtractorError::PrivateNetwork)
        ));
        assert!(matches!(
            classify_input("https://localhost/stream"),
            Err(ExtractorError::PrivateNetwork)
        ));
        assert!(matches!(
            classify_input("http://192.168.1.1/audio"),
            Err(ExtractorError::PrivateNetwork)
        ));
        assert!(matches!(
            classify_input("http://10.0.0.1/audio"),
            Err(ExtractorError::PrivateNetwork)
        ));
    }

    #[test]
    fn ytdlp_base_args_enable_single_retry_and_extractor_retry() {
        // Given/When: the hardened base arguments used for every yt-dlp call.
        // Then: retries stay capped so failures are bounded by the watchdog.
        assert!(YTDLP_BASE_ARGS
            .windows(2)
            .any(|pair| pair[0] == "--retries" && pair[1] == "1"));
        assert!(YTDLP_BASE_ARGS
            .windows(2)
            .any(|pair| pair[0] == "--extractor-retries" && pair[1] == "1"));
    }

    #[cfg(unix)]
    #[test]
    fn watchdog_kills_a_command_that_outlives_the_timeout() {
        // Given: a command that sleeps far longer than the watchdog window.
        let started = Instant::now();
        let mut command = Command::new("sh");
        command.args(["-c", "exec sleep 5"]);

        // When: it is run with a short timeout.
        let result = run_command_with_timeout(command, Duration::from_millis(150));

        // Then: the watchdog kills it promptly and reports a timeout.
        assert!(matches!(result, Err(ExtractorError::Timeout(_))));
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[cfg(unix)]
    #[test]
    fn watchdog_returns_without_waiting_for_a_grandchild_holding_the_pipes() {
        // Given: a shell that leaves a background child holding the inherited pipes.
        let started = Instant::now();
        let mut command = Command::new("sh");
        command.args(["-c", "sleep 5 & wait"]);

        // When: the shell is killed by the watchdog.
        let result = run_command_with_timeout(command, Duration::from_millis(150));

        // Then: the watchdog returns without joining the still-open pipe readers.
        assert!(matches!(result, Err(ExtractorError::Timeout(_))));
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "watchdog waited for the grandchild"
        );
    }

    #[cfg(unix)]
    #[test]
    fn captures_output_larger_than_the_pipe_buffer_without_deadlock() {
        // Given: a command that writes far more than the OS pipe buffer to stdout.
        let script = "i=0; while [ $i -lt 5000 ]; do echo 0123456789012345678901234567890123456789012345678901234567890123; i=$((i+1)); done; echo err >&2";
        let mut command = Command::new("sh");
        command.args(["-c", script]);

        // When: it is run through the watchdog-aware helper.
        let output = run_command_with_timeout(command, Duration::from_secs(10))
            .expect("command should complete");

        // Then: both streams are drained fully instead of blocking the child.
        assert!(output.status.success());
        assert!(output.stdout.len() > 64 * 1024);
        assert_eq!(String::from_utf8_lossy(&output.stderr).trim(), "err");
    }

    #[test]
    fn playlist_resolution_caps_entries_at_200() {
        // Given/When: the flags used for playlist resolution.
        // Then: large playlists are truncated so loading stays bounded.
        let flags = playlist_flags();
        assert!(flags
            .windows(2)
            .any(|pair| pair[0] == "--playlist-end" && pair[1] == "200"));
    }

    #[test]
    fn rejects_private_hosts_after_url_normalization() {
        for input in [
            "http://[::1]/",
            "http://x@127.0.0.1/",
            "http://127.1/",
            "http://2130706433/",
            "http://LOCALHOST/",
            "http://localhost./",
            "http://[::ffff:127.0.0.1]/",
            "http://[fd00::1]/",
            "http://169.254.169.254/",
            "http://[fe80::1]/",
            "http://100.64.0.1/",
            "http://service.local/",
            "http://metadata.google.internal/",
            "http://10.1.2.3/",
            "http://192.168.1.1/",
        ] {
            assert!(
                matches!(classify_input(input), Err(ExtractorError::PrivateNetwork)),
                "{input} should be rejected"
            );
        }
    }

    #[test]
    fn allows_public_hosts_and_non_http_schemes() {
        for input in [
            "https://youtube.com/watch?v=abc",
            "https://soundcloud.com/a/b",
            "https://www.youtube.com/playlist?list=x",
        ] {
            assert!(!is_private_host(input), "{input} should pass");
        }
        assert!(!is_private_host("spotify:track:abc"));
        assert!(!is_private_host("spotify:playlist:abc"));
    }

    #[test]
    fn parses_metadata_with_optional_fields_and_rejects_bad_rows() {
        assert!(
            matches!(parse_metadata_line("id:::Title:::Artist:::https://example.test/v:::203.0").as_ref(), Some(track) if track.id == "id" && track.title == "Title" && track.artist.as_deref() == Some("Artist") && track.duration_secs == Some(203))
        );
        assert!(
            matches!(parse_metadata_line("id:::Title::::::https://example.test/v:::NA").as_ref(), Some(track) if track.artist.is_none() && track.duration_secs.is_none())
        );
        assert!(parse_metadata_line("id:::Title:::Artist:::https://example.test/v").is_none());
        assert!(parse_metadata_line("id:::Title:::Artist:::NA:::203").is_none());
        assert!(parse_metadata_line(":::Title:::Artist:::https://example.test/v:::1").is_none());
    }

    #[test]
    fn parses_flat_playlist_rows_and_rejects_bad_rows() {
        assert!(
            matches!(parse_flat_playlist_line("id:::Title:::https://example.test/v").as_ref(), Some(track) if track.id == "id" && track.original_url == "https://example.test/v" && track.artist.is_none() && track.duration_secs.is_none())
        );
        assert!(parse_flat_playlist_line("id:::Title").is_none());
        assert!(parse_flat_playlist_line("id:::Title:::NA").is_none());
        assert!(parse_flat_playlist_line("id::::::https://example.test/v").is_none());
    }

    #[test]
    fn parses_spotify_oembed_resources_and_embed_payloads() {
        assert_eq!(
            parse_spotify_oembed_title(r#"{"title":"  Playlist Name  "}"#).as_deref(),
            Some("Playlist Name")
        );
        assert_eq!(
            canonical_title("@coldplay - Yellow (Lyrics)"),
            canonical_title("Coldplay - Yellow (Official Video)")
        );
        assert!(parse_spotify_oembed_title(r#"{"title":null}"#).is_none());
        assert!(parse_spotify_oembed_title(r#"{"title":" "}"#).is_none());
        assert!(parse_spotify_oembed_title("not json").is_none());
        assert_eq!(
            parse_spotify_resource(
                "https://open.spotify.com/playlist/0MN6xHeLC01zApGeng8IrZ?si=abc"
            ),
            Some(("playlist", "0MN6xHeLC01zApGeng8IrZ"))
        );
        assert_eq!(
            parse_spotify_resource("https://open.spotify.com/intl-id/track/7tL?si=1"),
            Some(("track", "7tL"))
        );
        assert_eq!(
            parse_spotify_resource("spotify:album:xyz"),
            Some(("album", "xyz"))
        );
        assert_eq!(parse_spotify_resource("spotify:track:../../../etc"), None);
        assert_eq!(parse_spotify_resource("spotify:track:a b"), None);
        let html = r#"<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":{"trackList":[{"uri":"spotify:track:t1","title":"Terpukau","subtitle":"Astrid","duration":257706},{"uri":"spotify:track:t2","title":"Sesi Potret","subtitle":"eńau,\u00a0Ari Lesmana","duration":274000}]}}}}}}</script>"#;
        let tracks = parse_spotify_embed_tracks(html).unwrap();
        assert_eq!(
            (
                tracks.len(),
                tracks[0].id.as_str(),
                tracks[0].title.as_str(),
                tracks[0].artist.as_deref(),
                tracks[0].original_url.as_str(),
                tracks[0].duration_secs,
                tracks[1].artist.as_deref()
            ),
            (
                2,
                "t1",
                "Terpukau",
                Some("Astrid"),
                "ytsearch1:Terpukau Astrid Official Audio",
                Some(257),
                Some("eńau, Ari Lesmana")
            )
        );
    }

    #[test]
    fn primary_stream_attempt_requests_visionos_and_never_sends_cookies() {
        // Given/When: the flags used for the first, cookie-free resolution attempt.
        let flags = primary_stream_flags();

        // Then: the visionos client is requested, matching the pre-regression main path.
        assert!(flags.windows(2).any(|pair| {
            pair[0] == "--extractor-args" && pair[1] == "youtube:player_client=visionos,default"
        }));
        assert!(flags
            .windows(2)
            .any(|pair| pair[0] == "-f" && pair[1] == STREAM_FORMAT));
        assert!(flags.contains(&"-j") && flags.contains(&"--no-playlist"));

        // And: no cookie flag is present, because yt-dlp skips visionos when cookies are supplied.
        assert!(!flags.iter().any(|flag| flag.contains("cookies")));
    }

    #[test]
    fn rejects_only_tvhtml5_stream_urls() {
        // Given: googlevideo URLs from different player clients.
        let tvhtml5 = "https://rr1---sn-x.googlevideo.com/videoplayback?id=a&c=TVHTML5&n=b";
        let visionos = "https://rr1---sn-x.googlevideo.com/videoplayback?id=a&c=VISIONOS&n=b";
        let embedded =
            "https://rr1---sn-x.googlevideo.com/videoplayback?id=a&c=WEB_EMBEDDED_PLAYER&n=b";

        // When/Then: only the TVHTML5 URL is rejected; the rest pass the resolver's filter.
        assert!(!is_usable_stream_url(tvhtml5));
        assert!(is_usable_stream_url(visionos));
        assert!(is_usable_stream_url(embedded));
    }

    #[test]
    fn parses_stream_json_with_user_agent_and_fallback_line() {
        let json = r#"{"url":"https://example.com/audio.webm","http_headers":{"User-Agent":"Custom/1.0"}}"#;
        let info = parse_stream_json(json).expect("should parse json");
        assert_eq!(info.url, "https://example.com/audio.webm");
        assert_eq!(info.user_agent.as_deref(), Some("Custom/1.0"));
        assert_eq!(info.browser_used, None);

        let plain = "https://example.com/plain.m4a\n";
        let info2 = parse_stream_json(plain).expect("should parse plain url");
        assert_eq!(info2.url, "https://example.com/plain.m4a");
        assert_eq!(info2.user_agent, None);
        assert_eq!(info2.browser_used, None);
    }

    #[test]
    fn rejects_domains_that_resolve_to_private_addresses() {
        // Given: resolvers returning each private address shape.
        let loopback = |_: &str, port: u16| vec![SocketAddr::from(([127, 0, 0, 1], port))];
        let private = |_: &str, port: u16| vec![SocketAddr::from(([10, 1, 2, 3], port))];
        let public = |_: &str, port: u16| vec![SocketAddr::from(([93, 184, 216, 34], port))];
        let mixed = |_: &str, port: u16| {
            vec![
                SocketAddr::from(([93, 184, 216, 34], port)),
                SocketAddr::from(([127, 0, 0, 1], port)),
            ]
        };
        let v6_loopback = |_: &str, port: u16| vec![SocketAddr::from((Ipv6Addr::LOCALHOST, port))];

        // Then: any private result blocks the host, public or empty does not.
        assert!(domain_resolves_to_private("rebind.test", 443, loopback));
        assert!(domain_resolves_to_private("rebind.test", 443, private));
        assert!(domain_resolves_to_private("rebind.test", 443, mixed));
        assert!(domain_resolves_to_private("rebind.test", 443, v6_loopback));
        assert!(!domain_resolves_to_private("ok.test", 443, public));
        assert!(!domain_resolves_to_private(
            "unresolvable.test",
            443,
            |_, _| { Vec::new() }
        ));
    }

    #[test]
    fn rejects_names_that_resolve_to_a_private_address() {
        // Given: resolvers that map every name to loopback or to a public address.
        let loopback = |_: &str, port: u16| vec![SocketAddr::from(([127, 0, 0, 1], port))];
        let public = |_: &str, port: u16| vec![SocketAddr::from(([93, 184, 216, 34], port))];

        // Then: a resolving name is blocked, while literal IPs stay with is_private_host.
        assert!(resolves_to_private_with(
            "http://rebind.test:8080/audio",
            loopback
        ));
        assert!(resolves_to_private_with(
            "HTTPS://Rebind.Test/audio",
            loopback
        ));
        assert!(!resolves_to_private_with(
            "http://rebind.test/audio",
            public
        ));
        assert!(!resolves_to_private_with(
            "http://127.0.0.1/audio",
            loopback
        ));
        assert!(!resolves_to_private_with("spotify:track:abc", loopback));
    }

    #[test]
    fn parses_single_pass_track_json_with_stream_and_rejects_tvhtml5() {
        let usable = r#"{"id":"vid123","title":"Yellow","uploader":"Coldplay","webpage_url":"https://www.youtube.com/watch?v=vid123","duration":266.7,"url":"https://rr1.googlevideo.com/videoplayback?c=VISIONOS","http_headers":{"User-Agent":"IsleUA/1.0"}}"#;
        let (track, stream) =
            parse_resolved_track_json(usable).expect("usable single-pass json should parse");
        assert_eq!(track.id, "vid123");
        assert_eq!(track.title, "Yellow");
        assert_eq!(track.artist.as_deref(), Some("Coldplay"));
        assert_eq!(track.original_url, "https://www.youtube.com/watch?v=vid123");
        assert_eq!(track.duration_secs, Some(267));
        assert_eq!(
            stream.url,
            "https://rr1.googlevideo.com/videoplayback?c=VISIONOS"
        );
        assert_eq!(stream.user_agent.as_deref(), Some("IsleUA/1.0"));

        let tvhtml5 = r#"{"id":"vid123","title":"Yellow","channel":"Coldplay","webpage_url":"https://www.youtube.com/watch?v=vid123","duration":266.0,"url":"https://rr1.googlevideo.com/videoplayback?c=TVHTML5"}"#;
        assert!(parse_resolved_track_json(tvhtml5).is_none());
    }

    #[test]
    fn parses_track_metadata_json_even_without_usable_stream() {
        let no_stream = r#"{"id":"vid123","title":"Yellow","uploader":"NA","channel":"Coldplay","webpage_url":"https://www.youtube.com/watch?v=vid123","duration":266.2,"url":"https://rr1.googlevideo.com/videoplayback?c=TVHTML5"}"#;
        let track = parse_track_metadata_json(no_stream).expect("metadata should still parse");
        assert_eq!(track.id, "vid123");
        // Note: uploader is "NA", so parse_track_from_json_record only falls back if uploader is None;
        // verify non-NA uploader fallback with None uploader:
        let no_uploader = r#"{"id":"vid456","title":"Fix You","channel":"Coldplay","webpage_url":"https://www.youtube.com/watch?v=vid456","duration":295.0}"#;
        let track2 = parse_track_metadata_json(no_uploader).expect("channel fallback should work");
        assert_eq!(track2.artist.as_deref(), Some("Coldplay"));
        assert_eq!(track2.duration_secs, Some(295));
        assert_eq!(track.duration_secs, Some(266));
    }

    #[test]
    fn parses_youtube_search_json_skipping_live_streams_and_parsing_durations() {
        let payload = serde_json::json!({
            "contents": {
                "twoColumnSearchResultsRenderer": {
                    "primaryContents": {
                        "sectionListRenderer": {
                            "contents": [{
                                "itemSectionRenderer": {
                                    "contents": [
                                        {
                                            "videoRenderer": {
                                                "videoId": "live1",
                                                "title": { "runs": [{ "text": "Live Radio" }] },
                                                "badges": [{ "metadataBadgeRenderer": { "style": "BADGE_STYLE_TYPE_LIVE_NOW" } }]
                                            }
                                        },
                                        {
                                            "videoRenderer": {
                                                "videoId": "nodur",
                                                "title": { "simpleText": "No Duration" }
                                            }
                                        },
                                        {
                                            "videoRenderer": {
                                                "videoId": "y8Kyi0WNg40",
                                                "title": { "runs": [{ "text": "Yellow" }, { "text": " (Official)" }] },
                                                "ownerText": { "runs": [{ "text": "Coldplay" }] },
                                                "lengthText": { "simpleText": "4:27" }
                                            }
                                        }
                                    ]
                                }
                            }]
                        }
                    }
                }
            }
        })
        .to_string();

        let track = parse_youtube_search_json(&payload).expect("valid video should parse");
        assert_eq!(track.id, "y8Kyi0WNg40");
        assert_eq!(track.title, "Yellow (Official)");
        assert_eq!(track.artist.as_deref(), Some("Coldplay"));
        assert_eq!(
            track.original_url,
            "https://www.youtube.com/watch?v=y8Kyi0WNg40"
        );
        assert_eq!(track.duration_secs, Some(267));
        assert_eq!(parse_duration_label("1:02:03"), Some(3723));
        assert_eq!(parse_duration_label("bad"), None);
    }
}
