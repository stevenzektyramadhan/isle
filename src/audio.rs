#[cfg(not(windows))]
use crate::media_keys::MediaKeyManager;
use crate::{
    extractor::{
        canonical_title, fetch_related_tracks, is_blocked_host, is_ytdlp_available,
        private_aware_redirect_policy, resolve_input_with_stream, resolve_stream_info,
        ExtractorError, ResolvedInput, StreamInfo,
    },
    models::{AppConfig, AudioCommand, PlayerState, TrackItem},
};
use rodio::{Decoder, OutputStream, OutputStreamBuilder, Sink, Source};
use std::{
    collections::{HashSet, VecDeque},
    io::{self, Read, Seek, SeekFrom},
    sync::{
        mpsc::{self, Receiver, Sender},
        Arc, Condvar, Mutex, OnceLock,
    },
    time::{Duration, Instant},
};

pub type RepaintWake = Arc<OnceLock<Box<dyn Fn() + Send + Sync>>>;

#[derive(Clone, Debug, PartialEq)]
pub enum WorkerEvent {
    FullState(PlayerState),
    Elapsed(u64),
    DetectedBrowser(String),
}

type SubmitResult = (u64, Result<ResolvedInput, ExtractorError>);
type RadioResult = (u64, Result<Vec<TrackItem>, ExtractorError>);

const STREAM_CHUNK_BYTES: u64 = 512 * 1024;
const READ_BUFFER_SIZE: usize = 64 * 1024;
const PREFIX_CACHE_CAP: usize = 256 * 1024;
const READ_AHEAD_BYTES: usize = 1024 * 1024;
const SMALL_FORWARD_SKIP_MAX: u64 = 64 * 1024;

const MAX_AUTOMATIC_FAILURES: u8 = 3;
const MAX_HISTORY: usize = 200;
// reqwest 0.12 blocking has no read_timeout; ClientBuilder::timeout is applied
// per blocking operation, including every `Response::read`, so it bounds a
// stalled range request/reconnect without capping the whole stream.
const STREAM_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const STREAM_IO_TIMEOUT: Duration = Duration::from_secs(10);
const PREPARED_MAX_AGE: Duration = Duration::from_secs(15 * 60);

fn clamped_seek_position(position: Duration, duration_secs: Option<u64>) -> Duration {
    duration_secs.map_or(position, |secs| position.min(Duration::from_secs(secs)))
}

fn seek_error() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "invalid stream seek")
}
fn non_seekable_error() -> io::Error {
    io::Error::new(
        io::ErrorKind::Unsupported,
        "HTTP stream does not support random access",
    )
}
fn invalid_range_error() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "invalid HTTP byte range response",
    )
}
fn checked_relative_position(base: u64, offset: i64) -> io::Result<u64> {
    if offset.is_negative() {
        base.checked_sub(offset.unsigned_abs())
            .ok_or_else(seek_error)
    } else {
        base.checked_add(offset.unsigned_abs())
            .ok_or_else(seek_error)
    }
}

pub fn apply_volume(state: &mut PlayerState, volume: f32) {
    state.volume = volume.clamp(0.0, 1.5);
}
fn push_history(state: &mut PlayerState, track: TrackItem) {
    state.history.push(track);
    let excess = state.history.len().saturating_sub(MAX_HISTORY);
    state.history.drain(..excess);
}
pub fn advance_queue(state: &mut PlayerState) -> Option<TrackItem> {
    if let Some(track) = state.current_track.take() {
        push_history(state, track);
    }
    let track = state.queue.pop_front()?;
    state.current_track = Some(track.clone());
    Some(track)
}
pub fn pop_previous(state: &mut PlayerState) -> Option<TrackItem> {
    let track = state.history.pop()?;
    if let Some(current) = state.current_track.take() {
        state.queue.push_front(current);
    }
    state.current_track = Some(track.clone());
    Some(track)
}

struct AudioBackend {
    stream: OutputStream,
    client: reqwest::blocking::Client,
}

#[derive(Debug, thiserror::Error)]
enum StartError {
    #[error("no audio output device is available")]
    NoAudioDevice,
    #[error("stream resolution failed")]
    Resolve(#[from] ExtractorError),
    #[error("stream HTTP connection failed")]
    HttpConnect,
    #[error("stream decoding failed")]
    Decode,
}

type PreparedDecoder = Box<dyn Source + Send>;

struct PreparedTrack {
    decoder: PreparedDecoder,
    detected_browser: Option<String>,
}

struct QueuedPreparation {
    generation: u64,
    track: TrackItem,
    started: Instant,
    result: PreparationState,
}

enum PreparationState {
    Pending,
    Ready(PreparedTrack),
    Failed,
    Expired,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ActivationOrigin {
    Automatic { radio_mix_loaded: bool },
    Manual,
}

struct ActivationRequest {
    generation: u64,
    origin: ActivationOrigin,
    track: TrackItem,
    client: Option<reqwest::blocking::Client>,
    cookies_browser: Option<String>,
    prepared: Option<PreparedTrack>,
    pre_resolved: Option<StreamInfo>,
}

enum ActivationResult {
    Ready {
        generation: u64,
        origin: ActivationOrigin,
        decoder: PreparedDecoder,
        detected_browser: Option<String>,
    },
    Failed {
        generation: u64,
        origin: ActivationOrigin,
        error: StartError,
    },
}

fn build_http_client(
    connect_timeout: Duration,
    io_timeout: Duration,
) -> Option<reqwest::blocking::Client> {
    reqwest::blocking::Client::builder()
        .user_agent("Mozilla/5.0")
        .connect_timeout(connect_timeout)
        .tcp_keepalive(Duration::from_secs(15))
        .timeout(io_timeout)
        .redirect(private_aware_redirect_policy())
        .build()
        .ok()
}

impl AudioBackend {
    fn new() -> Option<Self> {
        let client = build_http_client(STREAM_CONNECT_TIMEOUT, STREAM_IO_TIMEOUT)?;
        Some(Self {
            stream: OutputStreamBuilder::open_default_stream().ok()?,
            client,
        })
    }
}

#[derive(Debug, thiserror::Error)]
enum HttpRangeOpenError {
    #[error(transparent)]
    Request(#[from] reqwest::Error),
    #[error("invalid HTTP byte range response")]
    InvalidRange,
    #[error("stream host resolves to a private address")]
    PrivateHost,
}

impl HttpRangeOpenError {
    fn without_url(self) -> Self {
        match self {
            Self::Request(error) => Self::Request(error.without_url()),
            Self::InvalidRange => Self::InvalidRange,
            Self::PrivateHost => Self::PrivateHost,
        }
    }
}

fn open_stream_reader(
    client: &reqwest::blocking::Client,
    info: StreamInfo,
) -> Result<HttpRangeReader, HttpRangeOpenError> {
    if is_blocked_host(&info.url) {
        return Err(HttpRangeOpenError::PrivateHost);
    }
    HttpRangeReader::open_chunked(client, info.url, info.user_agent, STREAM_CHUNK_BYTES)
}

#[derive(Clone, Copy)]
enum StreamCapability {
    Seekable { total_len: u64 },
    Streaming,
}

#[derive(Clone, Copy)]
struct ContentRange {
    end: u64,
    total_len: u64,
}

struct HttpRangeReader {
    client: reqwest::blocking::Client,
    url: String,
    user_agent: Option<String>,
    response: reqwest::blocking::Response,
    pos: u64,
    capability: StreamCapability,
    response_end: Option<u64>,
    chunk_size: Option<u64>,
}

impl HttpRangeReader {
    fn open(
        client: &reqwest::blocking::Client,
        url: String,
        user_agent: Option<String>,
    ) -> Result<Self, HttpRangeOpenError> {
        let response = request_range(client, &url, user_agent.as_deref(), 0, None)?;
        match response.status() {
            reqwest::StatusCode::PARTIAL_CONTENT => {
                let range = content_range(&response, 0, None);
                // A declared range that does not describe this body is unusable, but a
                // server that simply omits the header still yields a playable stream.
                if range.is_none() && declared_content_range(&response).is_some() {
                    return Err(HttpRangeOpenError::InvalidRange);
                }
                Ok(Self {
                    client: client.clone(),
                    url,
                    user_agent,
                    response,
                    pos: 0,
                    capability: range.map_or(StreamCapability::Streaming, |range| {
                        StreamCapability::Seekable {
                            total_len: range.total_len,
                        }
                    }),
                    response_end: range.map(|range| range.end),
                    chunk_size: None,
                })
            }
            reqwest::StatusCode::OK => Ok(Self {
                client: client.clone(),
                url,
                user_agent,
                response,
                pos: 0,
                capability: StreamCapability::Streaming,
                response_end: None,
                chunk_size: None,
            }),
            _ => Err(HttpRangeOpenError::InvalidRange),
        }
    }

    fn open_chunked(
        client: &reqwest::blocking::Client,
        url: String,
        user_agent: Option<String>,
        chunk_size: u64,
    ) -> Result<Self, HttpRangeOpenError> {
        let initial_end = chunk_size.saturating_sub(1);
        if let Ok(response) =
            request_range(client, &url, user_agent.as_deref(), 0, Some(initial_end))
        {
            match response.status() {
                reqwest::StatusCode::PARTIAL_CONTENT => {
                    if let Some(range) = content_range(&response, 0, None) {
                        return Ok(Self {
                            client: client.clone(),
                            url,
                            user_agent,
                            response,
                            pos: 0,
                            capability: StreamCapability::Seekable {
                                total_len: range.total_len,
                            },
                            response_end: Some(range.end),
                            chunk_size: Some(chunk_size),
                        });
                    }
                }
                reqwest::StatusCode::OK => {
                    return Ok(Self {
                        client: client.clone(),
                        url,
                        user_agent,
                        response,
                        pos: 0,
                        capability: StreamCapability::Streaming,
                        response_end: None,
                        chunk_size: None,
                    });
                }
                _ => {}
            }
        }
        Self::open(client, url, user_agent)
    }

    fn total_len(&self) -> Option<u64> {
        match self.capability {
            StreamCapability::Seekable { total_len } => Some(total_len),
            StreamCapability::Streaming => None,
        }
    }

    fn can_continue(&self) -> bool {
        self.total_len()
            .is_some_and(|total_len| self.pos < total_len)
    }

    fn response_read_len(&self, buffer_len: usize) -> io::Result<usize> {
        let Some(response_end) = self.response_end else {
            return Ok(buffer_len);
        };
        let remaining = response_end
            .checked_sub(self.pos)
            .and_then(|bytes| bytes.checked_add(1))
            .ok_or_else(invalid_range_error)?;
        let buffer_len = u64::try_from(buffer_len).map_err(|_| invalid_range_error())?;
        usize::try_from(remaining.min(buffer_len)).map_err(|_| invalid_range_error())
    }

    fn replace_response_at(&mut self, start: u64) -> io::Result<()> {
        let total_len = self.total_len().ok_or_else(non_seekable_error)?;
        let end = self.chunk_size.map(|chunk| {
            start
                .saturating_add(chunk)
                .saturating_sub(1)
                .min(total_len.saturating_sub(1))
        });
        let response = request_range(
            &self.client,
            &self.url,
            self.user_agent.as_deref(),
            start,
            end,
        )
        .map_err(|error| io::Error::other(error.without_url()))?;
        let range =
            content_range(&response, start, Some(total_len)).ok_or_else(invalid_range_error)?;
        self.response = response;
        self.pos = start;
        self.response_end = Some(range.end);
        Ok(())
    }

    fn advance_position(&mut self, count: usize) -> io::Result<()> {
        let count = u64::try_from(count).map_err(|_| invalid_range_error())?;
        self.pos = self
            .pos
            .checked_add(count)
            .ok_or_else(invalid_range_error)?;
        if self
            .total_len()
            .is_some_and(|total_len| self.pos > total_len)
        {
            return Err(invalid_range_error());
        }
        Ok(())
    }

    fn read_response(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let read_len = self.response_read_len(buffer.len())?;
        self.response.read(&mut buffer[..read_len])
    }

    fn seek_to(&mut self, target: u64) -> io::Result<u64> {
        let total_len = self.total_len().ok_or_else(non_seekable_error)?;
        if target == self.pos {
            return Ok(self.pos);
        }
        if target > total_len {
            return Err(seek_error());
        }
        if target == total_len {
            self.pos = target;
            return Ok(target);
        }
        self.replace_response_at(target)?;
        Ok(self.pos)
    }
}

impl Read for HttpRangeReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty()
            || self
                .total_len()
                .is_some_and(|total_len| self.pos >= total_len)
        {
            return Ok(0);
        }
        if self
            .response_end
            .is_some_and(|response_end| self.pos > response_end)
        {
            self.replace_response_at(self.pos)?;
        }
        let count = match self.read_response(buf) {
            Ok(count) => count,
            Err(_) if self.can_continue() => {
                self.replace_response_at(self.pos)?;
                self.read_response(buf)?
            }
            Err(error) => return Err(error),
        };
        if count == 0 && self.can_continue() {
            self.replace_response_at(self.pos)?;
            let count = self.read_response(buf)?;
            if count == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "HTTP range response ended before its declared length",
                ));
            }
            self.advance_position(count)?;
            return Ok(count);
        }
        self.advance_position(count)?;
        Ok(count)
    }
}

impl Seek for HttpRangeReader {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        match style {
            SeekFrom::Start(offset) => self.seek_to(offset),
            SeekFrom::Current(offset) => self.seek_to(checked_relative_position(self.pos, offset)?),
            SeekFrom::End(offset) => {
                let total_len = self.total_len().ok_or_else(non_seekable_error)?;
                self.seek_to(checked_relative_position(total_len, offset)?)
            }
        }
    }
}

fn request_range(
    client: &reqwest::blocking::Client,
    url: &str,
    user_agent: Option<&str>,
    start: u64,
    end: Option<u64>,
) -> Result<reqwest::blocking::Response, reqwest::Error> {
    let range_header = match end {
        Some(end) if end >= start => format!("bytes={start}-{end}"),
        _ => format!("bytes={start}-"),
    };
    let mut request = client.get(url).header("Range", range_header);
    if let Some(user_agent) = user_agent {
        request = request.header("User-Agent", user_agent);
    }
    request
        .send()
        .and_then(reqwest::blocking::Response::error_for_status)
}

fn content_range(
    response: &reqwest::blocking::Response,
    requested_start: u64,
    expected_total_len: Option<u64>,
) -> Option<ContentRange> {
    let (start, end, total_len) = declared_content_range(response)?;
    if start != requested_start || start > end || end >= total_len {
        return None;
    }
    if expected_total_len.is_some_and(|expected| expected != total_len) {
        return None;
    }
    Some(ContentRange { end, total_len })
}

fn declared_content_range(response: &reqwest::blocking::Response) -> Option<(u64, u64, u64)> {
    if response.status() != reqwest::StatusCode::PARTIAL_CONTENT {
        return None;
    }
    let value = response
        .headers()
        .get(reqwest::header::CONTENT_RANGE)?
        .to_str()
        .ok()?;
    let (range, total_len) = value.strip_prefix("bytes ")?.split_once('/')?;
    let (start, end) = range.split_once('-')?;
    Some((
        start.parse().ok()?,
        end.parse().ok()?,
        total_len.parse().ok()?,
    ))
}

struct ReadAheadState {
    prefix_cache: Vec<u8>,
    chunks: VecDeque<(u64, Vec<u8>)>,
    buffered_bytes: usize,
    fetch_pos: u64,
    generation: u64,
    active_generation: u64,
    seek_request: Option<(u64, u64)>,
    eof_at: Option<u64>,
    last_error: Option<String>,
    closed: bool,
}

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn wait_unpoisoned<'a, T>(
    cvar: &Condvar,
    guard: std::sync::MutexGuard<'a, T>,
) -> std::sync::MutexGuard<'a, T> {
    cvar.wait(guard)
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

struct ReadAheadReader {
    pos: u64,
    total_len: Option<u64>,
    shared: Arc<(Mutex<ReadAheadState>, Condvar)>,
}

impl ReadAheadReader {
    fn new<R: Read + Seek + Send + 'static>(mut inner: R, total_len: Option<u64>) -> Self {
        let shared = Arc::new((
            Mutex::new(ReadAheadState {
                prefix_cache: Vec::new(),
                chunks: VecDeque::new(),
                buffered_bytes: 0,
                fetch_pos: 0,
                generation: 0,
                active_generation: 0,
                seek_request: None,
                eof_at: None,
                last_error: None,
                closed: false,
            }),
            Condvar::new(),
        ));
        let worker_shared = shared.clone();
        std::thread::spawn(move || {
            let (mutex, cvar) = &*worker_shared;
            loop {
                let (cur_gen, cur_pos, seek_target) = {
                    let mut state = lock_unpoisoned(mutex);
                    loop {
                        if state.closed {
                            return;
                        }
                        if let Some((gen_id, target)) = state.seek_request.take() {
                            state.chunks.clear();
                            state.buffered_bytes = 0;
                            state.eof_at = None;
                            state.last_error = None;
                            break (gen_id, target, true);
                        }
                        if total_len.is_some_and(|len| state.fetch_pos >= len)
                            && state.eof_at.is_none()
                        {
                            state.eof_at = Some(state.fetch_pos);
                            cvar.notify_all();
                        }
                        let should_pause = state.buffered_bytes >= READ_AHEAD_BYTES
                            || state.eof_at.is_some()
                            || state.last_error.is_some()
                            || state.active_generation != state.generation;
                        if should_pause {
                            state = wait_unpoisoned(cvar, state);
                            continue;
                        }
                        break (state.active_generation, state.fetch_pos, false);
                    }
                };
                if seek_target {
                    let seek_res = inner.seek(SeekFrom::Start(cur_pos));
                    let mut state = lock_unpoisoned(mutex);
                    if state.closed {
                        return;
                    }
                    if state.generation == cur_gen && state.seek_request.is_none() {
                        state.active_generation = cur_gen;
                        match seek_res {
                            Ok(landed) => state.fetch_pos = landed,
                            Err(err) => state.last_error = Some(err.to_string()),
                        }
                        cvar.notify_all();
                    }
                    continue;
                }
                let mut chunk = vec![0_u8; READ_BUFFER_SIZE];
                let read_res = inner.read(&mut chunk);
                let mut state = lock_unpoisoned(mutex);
                if state.closed {
                    return;
                }
                if state.seek_request.is_some() || state.generation != cur_gen {
                    continue;
                }
                match read_res {
                    Ok(0) => {
                        state.eof_at = Some(cur_pos);
                        cvar.notify_all();
                    }
                    Ok(count) => {
                        chunk.truncate(count);
                        if cur_pos == state.prefix_cache.len() as u64
                            && state.prefix_cache.len() < PREFIX_CACHE_CAP
                        {
                            let take = count.min(PREFIX_CACHE_CAP - state.prefix_cache.len());
                            state.prefix_cache.extend_from_slice(&chunk[..take]);
                        }
                        state.buffered_bytes += count;
                        state.chunks.push_back((cur_pos, chunk));
                        state.fetch_pos = cur_pos + count as u64;
                        cvar.notify_all();
                    }
                    Err(err) => {
                        state.last_error = Some(err.to_string());
                        cvar.notify_all();
                    }
                }
            }
        });
        Self {
            pos: 0,
            total_len,
            shared,
        }
    }
}

impl Drop for ReadAheadReader {
    fn drop(&mut self) {
        let (mutex, cvar) = &*self.shared;
        let mut state = lock_unpoisoned(mutex);
        state.closed = true;
        cvar.notify_all();
    }
}

impl Read for ReadAheadReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() || self.total_len.is_some_and(|len| self.pos >= len) {
            return Ok(0);
        }
        let (mutex, cvar) = &*self.shared;
        let mut state = lock_unpoisoned(mutex);
        loop {
            if self.pos < state.prefix_cache.len() as u64 {
                let idx = self.pos as usize;
                let copied = buf.len().min(state.prefix_cache.len() - idx);
                buf[..copied].copy_from_slice(&state.prefix_cache[idx..idx + copied]);
                self.pos += copied as u64;
                return Ok(copied);
            }
            let mut popped = false;
            while let Some((chunk_start, chunk)) = state.chunks.front() {
                if chunk_start + chunk.len() as u64 <= self.pos {
                    state.buffered_bytes = state.buffered_bytes.saturating_sub(chunk.len());
                    state.chunks.pop_front();
                    popped = true;
                } else {
                    break;
                }
            }
            if popped {
                cvar.notify_all();
            }
            if let Some((chunk_start, chunk)) = state.chunks.front() {
                let chunk_start = *chunk_start;
                let chunk_len = chunk.len();
                if self.pos >= chunk_start && self.pos < chunk_start + chunk_len as u64 {
                    let idx = (self.pos - chunk_start) as usize;
                    let copied = buf.len().min(chunk_len - idx);
                    buf[..copied].copy_from_slice(&chunk[idx..idx + copied]);
                    self.pos += copied as u64;
                    if self.pos == chunk_start + chunk_len as u64 {
                        state.buffered_bytes = state.buffered_bytes.saturating_sub(chunk_len);
                        state.chunks.pop_front();
                    }
                    if state.buffered_bytes < READ_AHEAD_BYTES {
                        cvar.notify_all();
                    }
                    return Ok(copied);
                }
            }
            if state.seek_request.is_some() || state.active_generation != state.generation {
                state = wait_unpoisoned(cvar, state);
                continue;
            }
            if state.eof_at.is_some_and(|eof| self.pos >= eof) {
                return Ok(0);
            }
            if let Some(msg) = state.last_error.take() {
                return Err(io::Error::other(msg));
            }
            if self.pos >= state.fetch_pos && self.pos - state.fetch_pos <= SMALL_FORWARD_SKIP_MAX {
                cvar.notify_all();
                state = wait_unpoisoned(cvar, state);
                continue;
            }
            if self.total_len.is_none() {
                return Err(non_seekable_error());
            }
            state.generation = state.generation.wrapping_add(1);
            state.chunks.clear();
            state.buffered_bytes = 0;
            state.eof_at = None;
            state.last_error = None;
            state.seek_request = Some((state.generation, self.pos));
            cvar.notify_all();
            state = wait_unpoisoned(cvar, state);
        }
    }
}

impl Seek for ReadAheadReader {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        let total_len = self.total_len.ok_or_else(non_seekable_error)?;
        let target = match style {
            SeekFrom::Start(offset) => offset,
            SeekFrom::Current(offset) => checked_relative_position(self.pos, offset)?,
            SeekFrom::End(offset) => checked_relative_position(total_len, offset)?,
        };
        if target > total_len {
            return Err(seek_error());
        }
        self.pos = target;
        Ok(target)
    }
}

fn decode_stream(reader: HttpRangeReader) -> Option<Decoder<ReadAheadReader>> {
    let total_len = reader.total_len();
    let buffered = ReadAheadReader::new(reader, total_len);
    let decoder = Decoder::builder().with_data(buffered).with_hint("m4a");
    match total_len {
        Some(total_len) => decoder
            .with_byte_len(total_len)
            .with_seekable(true)
            .build()
            .ok(),
        None => decoder.with_seekable(false).build().ok(),
    }
}

fn prepare_track(
    track: &TrackItem,
    client: Option<&reqwest::blocking::Client>,
    cookies_browser: Option<&str>,
    pre_resolved: Option<StreamInfo>,
) -> Result<PreparedTrack, StartError> {
    let client = match client {
        Some(client) => client,
        None => {
            eprintln!("[isle] Audio output device is unavailable");
            return Err(StartError::NoAudioDevice);
        }
    };
    let mut detected_browser = None;
    let mut reader = None;
    let mut open_ms = 0_u128;
    if let Some(info) = pre_resolved {
        detected_browser = info.browser_used.clone();
        let started = Instant::now();
        match open_stream_reader(client, info) {
            Ok(opened) => {
                open_ms = started.elapsed().as_millis();
                reader = Some(opened);
            }
            Err(err) => {
                eprintln!(
                    "[isle] Pre-resolved HTTP Range connection failed: {}",
                    err.without_url()
                );
            }
        }
    }
    if reader.is_none() {
        let mut resolved = resolve_stream_info(&track.original_url, cookies_browser);
        if resolved.is_err() && !track.original_url.starts_with("ytsearch") {
            eprintln!("[isle] Stream resolution failed; trying search fallback");
            let fallback = format!("ytsearch1:{} Official Audio", track.title);
            resolved = resolve_stream_info(&fallback, cookies_browser);
        }
        let stream_info = match resolved {
            Ok(info) => info,
            Err(err) => {
                eprintln!(
                    "[isle] Stream resolution failed: {}",
                    resolve_diagnostic(&err)
                );
                return Err(StartError::Resolve(err));
            }
        };
        detected_browser = stream_info.browser_used.clone();
        let started = Instant::now();
        reader = match open_stream_reader(client, stream_info) {
            Ok(reader) => {
                open_ms = started.elapsed().as_millis();
                Some(reader)
            }
            Err(err) => {
                eprintln!(
                    "[isle] Stream HTTP Range connection failed: {}",
                    err.without_url()
                );
                None
            }
        };
    }
    if reader.is_none() && !track.original_url.starts_with("ytsearch") {
        eprintln!("[isle] Initial HTTP range stream failed; trying search fallback");
        let fallback = format!("ytsearch1:{} Official Audio", track.title);
        match resolve_stream_info(&fallback, cookies_browser) {
            Ok(info) => {
                detected_browser = info.browser_used.clone();
                let started = Instant::now();
                reader = match open_stream_reader(client, info) {
                    Ok(reader) => {
                        open_ms = started.elapsed().as_millis();
                        Some(reader)
                    }
                    Err(err) => {
                        eprintln!(
                            "[isle] Search fallback HTTP connection failed: {}",
                            err.without_url()
                        );
                        None
                    }
                };
            }
            Err(err) => eprintln!(
                "[isle] Search fallback resolution failed: {}",
                resolve_diagnostic(&err)
            ),
        }
    }
    let reader = reader.ok_or(StartError::HttpConnect)?;
    let decode_started = Instant::now();
    let decoder = match decode_stream(reader) {
        Some(decoder) => decoder,
        None => {
            eprintln!("[isle] Stream decoder rejected the response format");
            return Err(StartError::Decode);
        }
    };
    eprintln!(
        "[isle] audio open_decode open_ms={} decode_ms={}",
        open_ms,
        decode_started.elapsed().as_millis()
    );
    Ok(PreparedTrack {
        decoder: Box::new(decoder),
        detected_browser,
    })
}

fn prepare_activation(request: ActivationRequest) -> ActivationResult {
    let ActivationRequest {
        generation,
        origin,
        track,
        client,
        cookies_browser,
        prepared,
        pre_resolved,
    } = request;
    match prepared.map_or_else(
        || {
            prepare_track(
                &track,
                client.as_ref(),
                cookies_browser.as_deref(),
                pre_resolved,
            )
        },
        Ok,
    ) {
        Ok(PreparedTrack {
            decoder,
            detected_browser,
        }) => ActivationResult::Ready {
            generation,
            origin,
            decoder,
            detected_browser,
        },
        Err(error) => ActivationResult::Failed {
            generation,
            origin,
            error,
        },
    }
}

struct Worker {
    state: PlayerState,
    autoplay_anchor: Option<TrackItem>,
    autoplay_played_ids: HashSet<String>,
    autoplay_played_titles: HashSet<String>,
    autoplay_fetched: bool,
    sink: Option<Sink>,
    backend: Option<AudioBackend>,
    state_tx: Sender<WorkerEvent>,
    repaint_wake: RepaintWake,
    consecutive_errors: u8,
    cookies_browser: Option<String>,
    activation_generation: u64,
    activation_tx: Sender<ActivationResult>,
    activation_rx: Receiver<ActivationResult>,
    play_when_ready: bool,
    activation_pending: bool,
    submit_generation: u64,
    submit_pending: bool,
    submit_tx: Sender<SubmitResult>,
    submit_rx: Receiver<SubmitResult>,
    radio_generation: u64,
    radio_pending: bool,
    radio_bg_attempted: bool,
    pending_radio_advance: Option<ActivationOrigin>,
    radio_job: Option<std::thread::JoinHandle<()>>,
    radio_tx: Sender<RadioResult>,
    radio_rx: Receiver<RadioResult>,
    preparation_generation: u64,
    preparation: Option<QueuedPreparation>,
    preparation_job: Option<std::thread::JoinHandle<()>>,
    preparation_tx: Sender<(u64, Result<PreparedTrack, StartError>)>,
    preparation_rx: Receiver<(u64, Result<PreparedTrack, StartError>)>,
}

fn submit_error_message(error: &ExtractorError) -> &'static str {
    match error {
        ExtractorError::Timeout(_) => "yt-dlp timed out",
        ExtractorError::MissingBinary => "yt-dlp not found",
        ExtractorError::PrivateNetwork => "Local/private addresses are blocked",
        ExtractorError::NoResults => "No results found",
        _ => "Could not load input",
    }
}

fn resolve_diagnostic(error: &ExtractorError) -> &'static str {
    match error {
        ExtractorError::MissingBinary => "yt-dlp is unavailable",
        ExtractorError::EmptyInput => "input is empty",
        ExtractorError::PrivateNetwork => "input is blocked",
        ExtractorError::SubprocessIo(_) => "yt-dlp I/O failed",
        ExtractorError::SubprocessFailed(_) => "yt-dlp exited unsuccessfully",
        ExtractorError::Timeout(_) => "yt-dlp timed out",
        ExtractorError::Http(_) => "resolver HTTP request failed",
        ExtractorError::NoResults => "no stream result",
    }
}

fn start_error_message(error: &StartError) -> &'static str {
    match error {
        StartError::NoAudioDevice => "No audio device",
        StartError::Resolve(ExtractorError::MissingBinary) => "yt-dlp not found",
        StartError::Resolve(ExtractorError::Timeout(_)) => "Resolve timed out",
        StartError::Resolve(_) | StartError::HttpConnect => "Stream HTTP error",
        StartError::Decode => "Unsupported audio format",
    }
}

impl Worker {
    fn wake_ui(&self) {
        if let Some(wake) = self.repaint_wake.get() {
            wake();
        }
    }

    fn send_event(&self, event: WorkerEvent) -> bool {
        let sent = self.state_tx.send(event).is_ok();
        if sent {
            self.wake_ui();
        }
        sent
    }

    fn invalidate_preparation(&mut self) {
        self.preparation_generation = self.preparation_generation.wrapping_add(1);
        self.preparation = None;
    }

    fn prepare_next(&mut self) {
        let allow_prefetch = self.state.elapsed_secs >= 2
            || self
                .state
                .current_track
                .as_ref()
                .and_then(|t| t.duration_secs)
                .is_some_and(|d| d <= 5);
        if !self.state.is_playing || self.backend.is_none() || !allow_prefetch {
            return;
        }
        let Some(track) = self.state.queue.front().cloned() else {
            return;
        };
        let Some(generation) = self.schedule_preparation(&track) else {
            return;
        };
        let client = self.backend.as_ref().map(|backend| backend.client.clone());
        let cookies = self.cookies_browser.clone();
        let tx = self.preparation_tx.clone();
        self.preparation_job = Some(std::thread::spawn(move || {
            let result = prepare_track(&track, client.as_ref(), cookies.as_deref(), None);
            let _ = tx.send((generation, result));
        }));
    }

    fn schedule_preparation(&mut self, track: &TrackItem) -> Option<u64> {
        self.process_preparation_results();
        if self.preparation.as_ref().is_some_and(|p| p.track != *track) {
            self.invalidate_preparation();
        }
        // Invalidation discards eligibility, never ownership of a running job.
        if self.preparation_job.is_some() || self.preparation.is_some() {
            return None;
        }
        self.preparation_generation = self.preparation_generation.wrapping_add(1);
        let generation = self.preparation_generation;
        self.preparation = Some(QueuedPreparation {
            generation,
            track: track.clone(),
            started: Instant::now(),
            result: PreparationState::Pending,
        });
        Some(generation)
    }

    fn process_preparation_results(&mut self) {
        // Never join a live thread, including during stop or invalidation.
        if self
            .preparation_job
            .as_ref()
            .is_some_and(|job| job.is_finished())
        {
            if let Some(job) = self.preparation_job.take() {
                if job.join().is_err() {
                    if let Some(preparation) = self.preparation.as_mut() {
                        preparation.result = PreparationState::Failed;
                    }
                }
            }
        }
        while let Ok((generation, result)) = self.preparation_rx.try_recv() {
            if let Some(preparation) = self.preparation.as_mut() {
                if preparation.generation == generation {
                    preparation.result = match result {
                        Ok(prepared) => PreparationState::Ready(prepared),
                        Err(_) => PreparationState::Failed,
                    };
                }
            }
        }
        if let Some(preparation) = self.preparation.as_mut() {
            if preparation.started.elapsed() >= PREPARED_MAX_AGE {
                // Keep the attempt recorded: expiry must not launch refresh loops.
                preparation.result = PreparationState::Expired;
            }
        }
    }

    fn clear_queue(&mut self) {
        self.state.queue.clear();
        self.invalidate_preparation();
    }

    fn invalidate_activation(&mut self) {
        self.activation_generation = self.activation_generation.wrapping_add(1);
        self.activation_pending = false;
    }

    fn schedule_activation(
        &mut self,
        track: TrackItem,
        origin: ActivationOrigin,
    ) -> ActivationRequest {
        self.autoplay_played_ids.insert(track.id.clone());
        self.autoplay_played_titles
            .insert(canonical_title(&track.title));
        self.pending_radio_advance = None;
        self.invalidate_preparation();
        self.invalidate_activation();
        if let Some(sink) = self.sink.take() {
            sink.stop();
        }
        self.state.current_track = Some(track.clone());
        self.state.is_playing = false;
        self.state.elapsed_secs = 0;
        self.state.status_message = Some("Loading stream…".to_owned());
        self.play_when_ready = true;
        self.activation_pending = true;
        let _ = self.send_event(WorkerEvent::FullState(self.state.clone()));
        ActivationRequest {
            generation: self.activation_generation,
            origin,
            track,
            client: self.backend.as_ref().map(|backend| backend.client.clone()),
            cookies_browser: self.cookies_browser.clone(),
            prepared: None,
            pre_resolved: None,
        }
    }

    fn activate(&mut self, track: TrackItem, origin: ActivationOrigin) {
        let request = self.schedule_activation(track, origin);
        self.spawn_activation(request);
    }

    fn spawn_activation(&self, request: ActivationRequest) {
        let activation_tx = self.activation_tx.clone();
        std::thread::spawn(move || {
            let _ = activation_tx.send(prepare_activation(request));
        });
    }

    fn process_activation_results(&mut self) -> bool {
        let mut changed = false;
        while let Ok(result) = self.activation_rx.try_recv() {
            changed = true;
            if let Some(request) = self.handle_activation_result(result) {
                self.spawn_activation(request);
            }
        }
        changed
    }

    fn commit_detected_browser(&mut self, detected_browser: Option<String>) {
        if self.cookies_browser.is_none() {
            if let Some(browser) = detected_browser {
                eprintln!("[isle] Auto-detected usable browser cookie source");
                self.cookies_browser = Some(browser.clone());
                let _ = self.send_event(WorkerEvent::DetectedBrowser(browser));
            }
        }
    }

    fn handle_activation_result(&mut self, result: ActivationResult) -> Option<ActivationRequest> {
        match result {
            ActivationResult::Ready {
                generation,
                origin,
                decoder,
                detected_browser,
            } => {
                if generation != self.activation_generation || !self.activation_pending {
                    return None;
                }
                let _ = origin;
                let backend = self.backend.as_ref()?;
                let sink = Sink::connect_new(backend.stream.mixer());
                sink.set_volume(self.state.volume);
                if !self.play_when_ready {
                    sink.pause();
                }
                sink.append(decoder);
                self.activation_pending = false;
                self.sink = Some(sink);
                self.commit_detected_browser(detected_browser);
                self.state.is_playing = self.play_when_ready;
                self.consecutive_errors = 0;
                self.state.status_message = None;
                None
            }
            ActivationResult::Failed {
                generation,
                origin,
                error,
            } => {
                if generation != self.activation_generation || !self.activation_pending {
                    return None;
                }
                self.activation_pending = false;
                self.sink = None;
                self.state.is_playing = false;
                self.consecutive_errors = self.consecutive_errors.saturating_add(1);
                self.state.status_message = Some(start_error_message(&error).to_owned());
                match origin {
                    ActivationOrigin::Automatic { radio_mix_loaded } => {
                        let was_paused = !self.play_when_ready;
                        let next =
                            self.schedule_advance(ActivationOrigin::Automatic { radio_mix_loaded });
                        if next.is_some() && was_paused {
                            self.play_when_ready = false;
                        }
                        next
                    }
                    ActivationOrigin::Manual => None,
                }
            }
        }
    }

    fn invalidate_submit(&mut self) {
        self.submit_generation = self.submit_generation.wrapping_add(1);
        self.submit_pending = false;
    }

    fn schedule_submit(&mut self, input: &str) -> Option<(u64, String)> {
        self.invalidate_preparation();
        self.invalidate_activation();
        self.invalidate_submit();
        self.consecutive_errors = 0;
        if input.trim().is_empty() {
            self.accept_input(Err(ExtractorError::EmptyInput));
            return None;
        }
        self.submit_generation = self.submit_generation.wrapping_add(1);
        self.submit_pending = true;
        self.state.status_message = Some(format!("Searching {input}…"));
        let _ = self.send_event(WorkerEvent::FullState(self.state.clone()));
        Some((self.submit_generation, input.to_owned()))
    }

    fn submit(&mut self, input: &str) {
        if let Some((generation, owned)) = self.schedule_submit(input) {
            let submit_tx = self.submit_tx.clone();
            std::thread::spawn(move || {
                let result = resolve_input_with_stream(&owned);
                let _ = submit_tx.send((generation, result));
            });
        }
    }

    fn process_submit_results(&mut self) -> bool {
        let mut changed = false;
        while let Ok((generation, result)) = self.submit_rx.try_recv() {
            if generation == self.submit_generation && self.submit_pending {
                self.submit_pending = false;
                self.accept_resolved_input(result);
                changed = true;
            }
        }
        changed
    }

    fn invalidate_radio_lookup(&mut self) {
        self.radio_generation = self.radio_generation.wrapping_add(1);
        self.radio_pending = false;
        self.pending_radio_advance = None;
    }

    fn reap_radio_job(&mut self) {
        if self.radio_job.as_ref().is_some_and(|job| job.is_finished()) {
            if let Some(job) = self.radio_job.take() {
                if job.join().is_err() {
                    self.radio_pending = false;
                }
            }
        }
    }

    fn schedule_radio_lookup(&mut self) -> Option<(u64, TrackItem)> {
        self.reap_radio_job();
        if !self.state.is_playing
            || !self.state.autoplay_enabled
            || self.autoplay_fetched
            || self.radio_bg_attempted
            || self.radio_pending
            || self.radio_job.is_some()
            || self.state.queue.len() > 1
        {
            return None;
        }
        let anchor = self.autoplay_anchor.clone()?;
        self.radio_bg_attempted = true;
        self.radio_pending = true;
        self.radio_generation = self.radio_generation.wrapping_add(1);
        Some((self.radio_generation, anchor))
    }

    fn prepare_radio_mix(&mut self) {
        let Some((generation, anchor)) = self.schedule_radio_lookup() else {
            return;
        };
        let radio_tx = self.radio_tx.clone();
        self.radio_job = Some(std::thread::spawn(move || {
            let result = fetch_related_tracks(&anchor);
            let _ = radio_tx.send((generation, result));
        }));
    }

    fn process_radio_results(&mut self) -> bool {
        self.reap_radio_job();
        let mut changed = false;
        while let Ok((generation, result)) = self.radio_rx.try_recv() {
            if generation != self.radio_generation || !self.radio_pending {
                continue;
            }
            self.radio_pending = false;
            let pending_advance = self.pending_radio_advance.take();
            changed = true;
            match result {
                Ok(related) => {
                    self.autoplay_fetched = true;
                    let queued_ids: HashSet<String> = self
                        .state
                        .queue
                        .iter()
                        .map(|track| track.id.clone())
                        .collect();
                    let fresh = related.into_iter().filter(|track| {
                        !self.autoplay_played_ids.contains(&track.id)
                            && !self
                                .autoplay_played_titles
                                .contains(&canonical_title(&track.title))
                            && !queued_ids.contains(&track.id)
                    });
                    self.state.queue.extend(fresh);
                    if let Some(origin) = pending_advance {
                        self.advance(origin);
                    }
                }
                Err(ExtractorError::NoResults) => {
                    self.autoplay_fetched = true;
                    if pending_advance.is_some() {
                        self.sink = None;
                        self.state.is_playing = false;
                        self.state.elapsed_secs = 0;
                        self.play_when_ready = false;
                        self.state.status_message = Some("Autoplay exhausted".to_owned());
                    }
                }
                Err(error) => {
                    eprintln!(
                        "[isle] Background autoplay lookup failed: {}",
                        resolve_diagnostic(&error)
                    );
                    if pending_advance.is_some() {
                        self.state.status_message =
                            Some(format!("Autoplay: {}", submit_error_message(&error)));
                        self.sink = None;
                        self.state.is_playing = false;
                        self.state.elapsed_secs = 0;
                        self.play_when_ready = false;
                    }
                }
            }
        }
        changed
    }

    fn start_autoplay_session(&mut self, track: &TrackItem) {
        self.invalidate_radio_lookup();
        self.autoplay_anchor = Some(track.clone());
        self.autoplay_played_ids.clear();
        self.autoplay_played_titles.clear();
        self.autoplay_fetched = false;
        self.radio_bg_attempted = false;
    }

    fn accept_resolved_input(&mut self, result: Result<ResolvedInput, ExtractorError>) {
        match result {
            Ok(resolved) => {
                let mut tracks = resolved.tracks.into_iter();
                if let Some(track) = tracks.next() {
                    self.start_autoplay_session(&track);
                    if let Some(prev) = self.state.current_track.take() {
                        push_history(&mut self.state, prev);
                    }
                    self.state.queue.clear();
                    self.state.queue.extend(tracks);
                    let mut request = self.schedule_activation(track, ActivationOrigin::Manual);
                    request.pre_resolved = resolved.first_stream;
                    self.spawn_activation(request);
                }
            }
            Err(error) => self.state.status_message = Some(submit_error_message(&error).to_owned()),
        }
    }

    fn accept_input(&mut self, result: Result<Vec<TrackItem>, ExtractorError>) {
        self.accept_resolved_input(result.map(|tracks| ResolvedInput {
            tracks,
            first_stream: None,
        }));
    }

    fn advance(&mut self, origin: ActivationOrigin) {
        if let Some(request) = self.schedule_advance(origin) {
            self.spawn_activation(request);
        }
    }

    fn schedule_advance(&mut self, origin: ActivationOrigin) -> Option<ActivationRequest> {
        self.schedule_advance_with(origin, fetch_related_tracks)
    }

    fn schedule_advance_with(
        &mut self,
        origin: ActivationOrigin,
        fetch: impl FnOnce(&TrackItem) -> Result<Vec<TrackItem>, ExtractorError>,
    ) -> Option<ActivationRequest> {
        self.process_preparation_results();
        self.process_radio_results();
        let (automatic, radio_mix_loaded) = match origin {
            ActivationOrigin::Automatic { radio_mix_loaded } => (true, radio_mix_loaded),
            ActivationOrigin::Manual => {
                self.invalidate_submit();
                self.consecutive_errors = 0;
                (false, false)
            }
        };

        if automatic && self.consecutive_errors >= MAX_AUTOMATIC_FAILURES {
            self.sink = None;
            self.state.is_playing = false;
            self.state.elapsed_secs = 0;
            self.play_when_ready = false;
            self.state.status_message = Some("Playback stopped: repeated errors".to_owned());
            return None;
        }

        if automatic
            && self.preparation.as_ref().is_some_and(|preparation| {
                self.state.queue.front() == Some(&preparation.track)
                    && (matches!(preparation.result, PreparationState::Pending)
                        || self.preparation_job.is_some())
            })
        {
            // The worker keeps servicing commands while the existing job completes.
            return None;
        }

        if let Some(track) = advance_queue(&mut self.state) {
            let prepared = self.preparation.take().and_then(|preparation| {
                if preparation.track != track || preparation.started.elapsed() >= PREPARED_MAX_AGE {
                    return None;
                }
                match preparation.result {
                    PreparationState::Ready(prepared) => Some(prepared),
                    PreparationState::Pending
                    | PreparationState::Failed
                    | PreparationState::Expired => None,
                }
            });
            let mut request = self.schedule_activation(track, origin);
            request.prepared = prepared;
            return Some(request);
        }

        if !radio_mix_loaded && self.state.autoplay_enabled && !self.autoplay_fetched {
            if let Some(last) = self.autoplay_anchor.clone() {
                if self.radio_pending {
                    self.state.status_message = Some("Loading radio mix…".to_owned());
                    self.pending_radio_advance = Some(origin);
                    return None;
                }
                self.state.status_message = Some("Loading radio mix…".to_owned());
                let _ = self.send_event(WorkerEvent::FullState(self.state.clone()));
                match fetch(&last) {
                    Ok(related) => {
                        self.autoplay_fetched = true;
                        let fresh = related.into_iter().filter(|track| {
                            !self.autoplay_played_ids.contains(&track.id)
                                && !self
                                    .autoplay_played_titles
                                    .contains(&canonical_title(&track.title))
                        });
                        self.state.queue.extend(fresh);
                        if let Some(track) = advance_queue(&mut self.state) {
                            let origin = match origin {
                                ActivationOrigin::Automatic { .. } => ActivationOrigin::Automatic {
                                    radio_mix_loaded: true,
                                },
                                ActivationOrigin::Manual => ActivationOrigin::Manual,
                            };
                            return Some(self.schedule_activation(track, origin));
                        }
                    }
                    Err(ExtractorError::NoResults) => self.autoplay_fetched = true,
                    Err(error) => {
                        eprintln!(
                            "[isle] Autoplay lookup failed: {}",
                            resolve_diagnostic(&error)
                        );
                        self.state.status_message =
                            Some(format!("Autoplay: {}", submit_error_message(&error)));
                        self.sink = None;
                        self.state.is_playing = false;
                        self.state.elapsed_secs = 0;
                        self.play_when_ready = false;
                        return None;
                    }
                }
            }
        }

        self.sink = None;
        self.state.is_playing = false;
        self.state.elapsed_secs = 0;
        self.play_when_ready = false;
        if self.state.autoplay_enabled && (self.autoplay_anchor.is_some() || radio_mix_loaded) {
            self.state.status_message = Some("Autoplay exhausted".to_owned());
        }
        if matches!(origin, ActivationOrigin::Manual) {
            self.invalidate_activation();
        }
        None
    }

    fn previous(&mut self) {
        if let Some(request) = self.schedule_previous() {
            self.spawn_activation(request);
        }
    }

    fn schedule_previous(&mut self) -> Option<ActivationRequest> {
        self.consecutive_errors = 0;
        self.pending_radio_advance = None;
        self.invalidate_submit();
        self.invalidate_preparation();
        self.invalidate_activation();
        pop_previous(&mut self.state)
            .map(|track| self.schedule_activation(track, ActivationOrigin::Manual))
    }

    fn toggle(&mut self) {
        if let Some(sink) = self.sink.as_ref() {
            self.play_when_ready = !self.state.is_playing;
            if self.play_when_ready {
                sink.play();
            } else {
                sink.pause();
            }
            self.state.is_playing = self.play_when_ready;
        } else if self.activation_pending {
            self.play_when_ready = !self.play_when_ready;
        } else if let Some(track) = self.state.current_track.clone() {
            self.activate(track, ActivationOrigin::Manual);
        } else {
            self.advance(ActivationOrigin::Manual);
        }
    }

    fn set_volume(&mut self, volume: f32) {
        apply_volume(&mut self.state, volume);
        if let Some(sink) = self.sink.as_ref() {
            sink.set_volume(self.state.volume);
        }
    }

    fn stop(&mut self) {
        self.invalidate_submit();
        self.invalidate_radio_lookup();
        self.invalidate_preparation();
        self.invalidate_activation();
        if let Some(sink) = self.sink.take() {
            sink.stop();
        }
        self.state.current_track = None;
        self.state.is_playing = false;
        self.state.elapsed_secs = 0;
        self.state.status_message = None;
        self.play_when_ready = false;
    }
}

pub fn spawn_audio_worker(
    initial_config: AppConfig,
    repaint_wake: RepaintWake,
) -> (Sender<AudioCommand>, Receiver<WorkerEvent>) {
    let (cmd_tx, cmd_rx) = mpsc::channel();
    let (state_tx, state_rx) = mpsc::channel();
    #[cfg(not(windows))]
    let media_tx = cmd_tx.clone();
    std::thread::spawn(move || {
        let mut state = PlayerState::default();
        apply_volume(&mut state, initial_config.volume);
        state.autoplay_enabled = initial_config.autoplay_enabled;
        state.ytdlp_available = is_ytdlp_available();
        let cookies_browser = initial_config.cookies_browser.clone();
        let (activation_tx, activation_rx) = mpsc::channel();
        let (submit_tx, submit_rx) = mpsc::channel();
        let (radio_tx, radio_rx) = mpsc::channel();
        let (preparation_tx, preparation_rx) = mpsc::channel();
        let mut worker = Worker {
            state,
            autoplay_anchor: None,
            autoplay_played_ids: HashSet::new(),
            autoplay_played_titles: HashSet::new(),
            autoplay_fetched: false,
            sink: None,
            backend: AudioBackend::new(),
            state_tx: state_tx.clone(),
            repaint_wake,
            consecutive_errors: 0,
            cookies_browser,
            activation_generation: 0,
            activation_tx,
            activation_rx,
            play_when_ready: false,
            activation_pending: false,
            submit_generation: 0,
            submit_pending: false,
            submit_tx,
            submit_rx,
            radio_generation: 0,
            radio_pending: false,
            radio_bg_attempted: false,
            pending_radio_advance: None,
            radio_job: None,
            radio_tx,
            radio_rx,
            preparation_generation: 0,
            preparation: None,
            preparation_job: None,
            preparation_tx,
            preparation_rx,
        };
        if !worker.send_event(WorkerEvent::FullState(worker.state.clone())) {
            return;
        }
        #[cfg(not(windows))]
        let mut media_keys = MediaKeyManager::new(media_tx);
        #[cfg(not(windows))]
        media_keys.sync_state(&worker.state);
        let mut last_published_elapsed = worker.state.elapsed_secs;
        #[cfg(not(windows))]
        let mut last_media_track = worker.state.current_track.clone();
        #[cfg(not(windows))]
        let mut last_media_playing = worker.state.is_playing;
        let mut running = true;
        while running {
            let is_idle = !worker.state.is_playing
                && !worker.activation_pending
                && !worker.submit_pending
                && !worker.radio_pending
                && worker.preparation_job.is_none()
                && worker.radio_job.is_none();
            let recv_result = if is_idle {
                cmd_rx
                    .recv()
                    .map_err(|_| mpsc::RecvTimeoutError::Disconnected)
            } else {
                cmd_rx.recv_timeout(Duration::from_millis(200))
            };
            let mut state_changed = false;
            match recv_result {
                Ok(AudioCommand::SubmitInput(input)) => {
                    worker.submit(&input);
                    state_changed = true;
                }
                Ok(AudioCommand::PlayTrack(track)) => {
                    worker.invalidate_submit();
                    worker.start_autoplay_session(&track);
                    worker.activate(track, ActivationOrigin::Manual);
                    state_changed = true;
                }
                Ok(AudioCommand::TogglePlayPause) => {
                    worker.toggle();
                    state_changed = true;
                }
                Ok(AudioCommand::Stop) => {
                    worker.stop();
                    state_changed = true;
                }
                Ok(AudioCommand::NextTrack) => {
                    worker.advance(ActivationOrigin::Manual);
                    state_changed = true;
                }
                Ok(AudioCommand::PreviousTrack) => {
                    worker.previous();
                    state_changed = true;
                }
                Ok(AudioCommand::SetVolume(volume)) => {
                    worker.set_volume(volume);
                    state_changed = true;
                }
                Ok(AudioCommand::SetAutoplay(enabled)) => {
                    worker.state.autoplay_enabled = enabled;
                    state_changed = true;
                }
                Ok(AudioCommand::Seek(pos)) => {
                    let pos = clamped_seek_position(
                        pos,
                        worker
                            .state
                            .current_track
                            .as_ref()
                            .and_then(|track| track.duration_secs),
                    );
                    if let Some(sink) = worker.sink.as_ref() {
                        if sink.try_seek(pos).is_ok() {
                            worker.state.elapsed_secs = pos.as_secs();
                        }
                    }
                    state_changed = true;
                }
                Ok(AudioCommand::Enqueue(track)) => {
                    worker.state.queue.push_back(track);
                    state_changed = true;
                }
                Ok(AudioCommand::EnqueueBatch(tracks)) => {
                    worker.state.queue.extend(tracks);
                    state_changed = true;
                }
                Ok(AudioCommand::ClearQueue) => {
                    worker.clear_queue();
                    state_changed = true;
                }
                Ok(AudioCommand::ToggleWindowVisibility) => {}
                Ok(AudioCommand::Shutdown) | Err(mpsc::RecvTimeoutError::Disconnected) => {
                    worker.stop();
                    running = false;
                    state_changed = true;
                }
                Err(mpsc::RecvTimeoutError::Timeout) => {}
            }
            state_changed |= worker.process_submit_results();
            state_changed |= worker.process_activation_results();
            state_changed |= worker.process_radio_results();
            worker.process_preparation_results();
            if worker.state.is_playing {
                if let Some(sink) = worker.sink.as_ref() {
                    worker.state.elapsed_secs = sink.get_pos().as_secs();
                }
            }
            let completed = worker.state.is_playing
                && worker.pending_radio_advance.is_none()
                && worker.sink.as_ref().is_some_and(Sink::empty);
            if completed {
                worker.advance(ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                });
                state_changed = true;
            }
            worker.prepare_radio_mix();
            worker.prepare_next();
            if state_changed {
                #[cfg(not(windows))]
                if last_media_track != worker.state.current_track
                    || last_media_playing != worker.state.is_playing
                {
                    media_keys.sync_state(&worker.state);
                    last_media_track = worker.state.current_track.clone();
                    last_media_playing = worker.state.is_playing;
                }
                if !worker.send_event(WorkerEvent::FullState(worker.state.clone())) {
                    break;
                }
                last_published_elapsed = worker.state.elapsed_secs;
            } else if worker.state.elapsed_secs != last_published_elapsed {
                if !worker.send_event(WorkerEvent::Elapsed(worker.state.elapsed_secs)) {
                    break;
                }
                last_published_elapsed = worker.state.elapsed_secs;
            }
        }
    });
    (cmd_tx, state_rx)
}

#[cfg(any(windows, test))]
pub(crate) fn media_state_changed(previous: &PlayerState, current: &PlayerState) -> bool {
    previous.current_track != current.current_track || previous.is_playing != current.is_playing
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::Write,
        net::{TcpListener, TcpStream},
        thread,
        time::Instant,
    };

    #[derive(Clone, Copy)]
    struct TestResponse {
        status: &'static str,
        content_range: Option<&'static str>,
        body: &'static [u8],
    }

    struct TestServer {
        url: String,
        requests: thread::JoinHandle<Vec<Option<String>>>,
    }

    impl TestServer {
        fn finish(self) -> Vec<Option<String>> {
            self.requests.join().unwrap()
        }
    }

    fn serve_http(responses: Vec<TestResponse>) -> TestServer {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let requests = thread::spawn(move || {
            let mut ranges = Vec::new();
            for response in responses {
                let deadline = Instant::now() + Duration::from_secs(1);
                let (mut stream, _) = loop {
                    match listener.accept() {
                        Ok(connection) => break connection,
                        Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                            assert!(
                                Instant::now() < deadline,
                                "timed out waiting for test request"
                            );
                            thread::yield_now();
                        }
                        Err(error) => panic!("test server accept failed: {error}"),
                    }
                };
                // Windows and macOS inherit the listener's non-blocking mode on
                // accepted sockets, unlike Linux, so restore blocking reads.
                stream.set_nonblocking(false).unwrap();
                stream
                    .set_read_timeout(Some(Duration::from_secs(1)))
                    .unwrap();
                stream
                    .set_write_timeout(Some(Duration::from_secs(1)))
                    .unwrap();
                ranges.push(read_range_header(&mut stream));
                let mut headers = format!(
                    "HTTP/1.1 {}\r\nConnection: close\r\nContent-Length: {}\r\n",
                    response.status,
                    response.body.len()
                );
                if let Some(content_range) = response.content_range {
                    headers.push_str(&format!("Content-Range: {content_range}\r\n"));
                }
                headers.push_str("\r\n");
                stream.write_all(headers.as_bytes()).unwrap();
                stream.write_all(response.body).unwrap();
            }
            ranges
        });
        TestServer { url, requests }
    }

    fn read_range_header(stream: &mut TcpStream) -> Option<String> {
        let mut request = Vec::new();
        loop {
            let mut bytes = [0_u8; 1024];
            let count = stream.read(&mut bytes).unwrap();
            assert_ne!(count, 0);
            request.extend_from_slice(&bytes[..count]);
            assert!(request.len() <= 16 * 1024);
            if request.windows(4).any(|window| window == b"\r\n\r\n") {
                break;
            }
        }
        let request = String::from_utf8(request).unwrap();
        request.lines().find_map(|line| {
            let (name, value) = line.split_once(':')?;
            name.eq_ignore_ascii_case("range")
                .then(|| value.trim().to_owned())
        })
    }

    fn test_client() -> reqwest::blocking::Client {
        reqwest::blocking::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(1))
            .build()
            .unwrap()
    }

    fn stalled_server() -> (String, thread::JoinHandle<()>) {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let handle = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(1)))
                .unwrap();
            let _ = read_range_header(&mut stream);
            thread::sleep(Duration::from_millis(600));
        });
        (url, handle)
    }

    fn track(track_id: &str) -> TrackItem {
        TrackItem {
            id: track_id.to_owned(),
            title: track_id.to_owned(),
            artist: None,
            original_url: format!("https://example.test/{track_id}"),
            duration_secs: None,
        }
    }

    fn worker_with_tracks(consecutive_errors: u8, track_ids: &[&str]) -> Worker {
        let (state_tx, _state_rx) = mpsc::channel();
        let (activation_tx, activation_rx) = mpsc::channel();
        let (submit_tx, submit_rx) = mpsc::channel();
        let (radio_tx, radio_rx) = mpsc::channel();
        let (preparation_tx, preparation_rx) = mpsc::channel();
        let mut state = PlayerState::default();
        state
            .queue
            .extend(track_ids.iter().map(|track_id| track(track_id)));
        Worker {
            state,
            autoplay_anchor: None,
            autoplay_played_ids: HashSet::new(),
            autoplay_played_titles: HashSet::new(),
            autoplay_fetched: false,
            sink: None,
            backend: None,
            state_tx,
            repaint_wake: Arc::new(OnceLock::new()),
            consecutive_errors,
            cookies_browser: None,
            activation_generation: 0,
            activation_tx,
            activation_rx,
            play_when_ready: false,
            activation_pending: false,
            submit_generation: 0,
            submit_pending: false,
            submit_tx,
            submit_rx,
            radio_generation: 0,
            radio_pending: false,
            radio_bg_attempted: false,
            pending_radio_advance: None,
            radio_job: None,
            radio_tx,
            radio_rx,
            preparation_generation: 0,
            preparation: None,
            preparation_job: None,
            preparation_tx,
            preparation_rx,
        }
    }

    fn worker_with_queue(consecutive_errors: u8) -> Worker {
        worker_with_tracks(consecutive_errors, &["next"])
    }

    #[test]
    fn autoplay_reports_exhaustion_after_a_loaded_mix_is_consumed() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.autoplay_enabled = true;
        worker.state.current_track = Some(track("last"));

        assert!(worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: true,
            })
            .is_none());
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Autoplay exhausted")
        );
    }

    #[test]
    fn autoplay_keeps_anchor_and_filters_session_tracks_beyond_history_limit() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));
        for index in 0..205 {
            let item = track(&format!("played-{index}"));
            worker.autoplay_played_ids.insert(item.id.clone());
            worker
                .autoplay_played_titles
                .insert(canonical_title(&item.title));
            push_history(&mut worker.state, item);
        }
        worker.state.current_track = Some(track("last"));
        let request = worker
            .schedule_advance_with(ActivationOrigin::Manual, |anchor| {
                assert_eq!(anchor.id, "anchor");
                Ok(vec![
                    track("played-0"),
                    track("played-1"),
                    track("played-2"),
                    track("played-3"),
                    track("played-4"),
                    track("fresh"),
                ])
            })
            .unwrap();
        assert_eq!(request.track.id, "fresh");
        assert!(worker
            .schedule_advance_with(ActivationOrigin::Manual, |_| panic!(
                "pool must not be fetched twice"
            ))
            .is_none());
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Autoplay exhausted")
        );
    }

    #[test]
    fn autoplay_reports_lookup_failure() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));
        assert!(worker
            .schedule_advance_with(ActivationOrigin::Manual, |_| Err(
                ExtractorError::MissingBinary
            ))
            .is_none());
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Autoplay: yt-dlp not found")
        );
        assert!(!worker.state.is_playing);
        assert!(!worker.play_when_ready);
        let retry = worker
            .schedule_advance_with(ActivationOrigin::Manual, |anchor| {
                assert_eq!(anchor.id, "anchor");
                Ok(vec![track("retry-result")])
            })
            .unwrap();
        assert_eq!(retry.track.id, "retry-result");
    }

    #[test]
    fn autoplay_no_results_is_exhausted_without_refetching() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));
        assert!(worker
            .schedule_advance_with(ActivationOrigin::Manual, |_| Err(ExtractorError::NoResults))
            .is_none());
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Autoplay exhausted")
        );
        assert!(worker
            .schedule_advance_with(ActivationOrigin::Manual, |_| panic!(
                "exhausted mix refetched"
            ))
            .is_none());
    }

    #[test]
    fn successful_input_replaces_anchor_but_failed_input_preserves_it() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.autoplay_anchor = Some(track("old"));
        worker.autoplay_fetched = true;
        worker.accept_input(Err(ExtractorError::NoResults));
        assert_eq!(worker.autoplay_anchor.as_ref().unwrap().id, "old");
        worker.accept_input(Ok(vec![track("new"), track("queued")]));
        assert_eq!(worker.autoplay_anchor.as_ref().unwrap().id, "new");
        assert!(!worker.autoplay_fetched);
        assert_eq!(worker.state.queue.front().unwrap().id, "queued");
    }

    #[test]
    fn direct_track_starts_new_session_and_queue_advancement_keeps_its_anchor() {
        let mut worker = worker_with_tracks(0, &["queued"]);
        worker.state.autoplay_enabled = true;
        worker.start_autoplay_session(&track("old"));
        worker.autoplay_fetched = true;
        worker.start_autoplay_session(&track("direct"));
        worker.schedule_activation(track("direct"), ActivationOrigin::Manual);
        worker.schedule_advance_with(ActivationOrigin::Manual, |_| panic!("queue is not empty"));
        let request = worker
            .schedule_advance_with(ActivationOrigin::Manual, |anchor| {
                assert_eq!(anchor.id, "direct");
                Ok(vec![track("direct"), track("queued"), track("fresh")])
            })
            .unwrap();
        assert_eq!(request.track.id, "fresh");
    }

    fn failed_activation(generation: u64, origin: ActivationOrigin) -> ActivationResult {
        ActivationResult::Failed {
            generation,
            origin,
            error: StartError::NoAudioDevice,
        }
    }

    fn ready_activation(generation: u64, browser: Option<&str>) -> ActivationResult {
        ActivationResult::Ready {
            generation,
            origin: ActivationOrigin::Manual,
            decoder: Box::new(rodio::source::Zero::new(1, 44_100)),
            detected_browser: browser.map(str::to_owned),
        }
    }

    fn queued_preparation(worker: &mut Worker, id: &str, age: Duration) -> u64 {
        worker.preparation_generation = worker.preparation_generation.wrapping_add(1);
        let generation = worker.preparation_generation;
        worker.preparation = Some(QueuedPreparation {
            generation,
            track: track(id),
            started: Instant::now() - age,
            result: PreparationState::Pending,
        });
        generation
    }

    fn prepared_track() -> PreparedTrack {
        PreparedTrack {
            decoder: Box::new(rodio::source::Zero::new(1, 44_100)),
            detected_browser: Some("firefox".to_owned()),
        }
    }

    #[test]
    fn invalidation_keeps_speculation_bounded_until_job_exits() {
        let mut worker = worker_with_queue(0);
        let generation = worker.schedule_preparation(&track("next")).unwrap();
        let (release_tx, release_rx) = mpsc::channel();
        let (finished_tx, finished_rx) = mpsc::channel();
        let tx = worker.preparation_tx.clone();
        worker.preparation_job = Some(thread::spawn(move || {
            release_rx.recv_timeout(Duration::from_secs(2)).unwrap();
            tx.send((generation, Ok(prepared_track()))).unwrap();
            finished_tx.send(()).unwrap();
        }));

        for _ in 0..100 {
            worker.invalidate_preparation();
            assert!(worker.schedule_preparation(&track("replacement")).is_none());
            worker.set_volume(0.5);
        }
        worker.stop();
        assert!(worker.schedule_preparation(&track("replacement")).is_none());
        release_tx.send(()).unwrap();
        finished_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        while worker.preparation_job.is_some() {
            assert!(Instant::now() < deadline, "finished job was not reaped");
            worker.process_preparation_results();
            thread::yield_now();
        }
        assert!(
            worker.preparation.is_none(),
            "stale result must be discarded"
        );
        assert!(worker.schedule_preparation(&track("replacement")).is_some());
    }

    #[test]
    fn panicked_preparation_is_failed_without_retries() {
        let mut worker = worker_with_queue(0);
        worker.schedule_preparation(&track("next")).unwrap();
        worker.preparation_job = Some(thread::spawn(|| panic!("preparation failed")));
        let deadline = Instant::now() + Duration::from_secs(2);
        while worker.preparation_job.is_some() {
            assert!(Instant::now() < deadline, "panicked job was not reaped");
            worker.process_preparation_results();
            thread::yield_now();
        }

        assert!(matches!(
            worker.preparation.as_ref().unwrap().result,
            PreparationState::Failed
        ));
        assert!(worker.schedule_preparation(&track("next")).is_none());
        assert!(worker
            .schedule_advance(ActivationOrigin::Manual)
            .unwrap()
            .prepared
            .is_none());
    }

    #[test]
    fn failed_and_expired_attempts_do_not_retry_on_worker_ticks() {
        for succeeds in [true, false] {
            let mut worker = worker_with_queue(0);
            let generation = worker.schedule_preparation(&track("next")).unwrap();
            worker
                .preparation_tx
                .send((
                    generation,
                    if succeeds {
                        Ok(prepared_track())
                    } else {
                        Err(StartError::Decode)
                    },
                ))
                .unwrap();
            worker.process_preparation_results();
            if !succeeds {
                assert!(matches!(
                    worker.preparation.as_ref().unwrap().result,
                    PreparationState::Failed
                ));
            }
            worker.preparation.as_mut().unwrap().started = Instant::now() - PREPARED_MAX_AGE;

            for _ in 0..100 {
                assert!(worker.schedule_preparation(&track("next")).is_none());
            }
            let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
            assert!(request.prepared.is_none());
        }
    }

    #[test]
    fn manual_next_does_not_wait_for_pending_preparation() {
        let mut worker = worker_with_queue(0);
        let generation = queued_preparation(&mut worker, "next", Duration::ZERO);

        let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();

        assert!(request.prepared.is_none());
        assert_eq!(request.track, track("next"));
        worker
            .preparation_tx
            .send((generation, Ok(prepared_track())))
            .unwrap();
        worker.process_preparation_results();
        assert!(worker.preparation.is_none());
        assert!(worker.activation_pending);
    }

    #[test]
    fn automatic_advance_uses_pending_job_when_it_completes() {
        let mut worker = worker_with_queue(0);
        let generation = queued_preparation(&mut worker, "next", Duration::ZERO);
        let origin = ActivationOrigin::Automatic {
            radio_mix_loaded: false,
        };
        assert!(worker.schedule_advance(origin).is_none());
        worker
            .preparation_tx
            .send((generation, Ok(prepared_track())))
            .unwrap();

        let request = worker.schedule_advance(origin).unwrap();

        assert!(matches!(
            prepare_activation(request),
            ActivationResult::Ready { .. }
        ));
    }

    #[test]
    fn automatic_advance_leaves_pending_preparation_in_flight() {
        let mut worker = worker_with_queue(0);
        queued_preparation(&mut worker, "next", Duration::ZERO);

        let request = worker.schedule_advance(ActivationOrigin::Automatic {
            radio_mix_loaded: false,
        });

        assert!(
            request.is_none(),
            "automatic advance must not duplicate preparation"
        );
        assert_eq!(worker.state.queue.front(), Some(&track("next")));
        assert!(worker.preparation.is_some());
    }

    #[test]
    fn next_uses_fresh_preparation_without_resolving_again() {
        let mut worker = worker_with_queue(0);
        let generation = queued_preparation(&mut worker, "next", Duration::ZERO);
        worker
            .preparation_tx
            .send((generation, Ok(prepared_track())))
            .unwrap();
        worker.process_preparation_results();
        let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
        assert!(
            matches!(prepare_activation(request), ActivationResult::Ready { detected_browser: Some(browser), .. } if browser == "firefox")
        );
    }

    #[test]
    fn next_consumes_completed_preparation_before_worker_poll() {
        let mut worker = worker_with_queue(0);
        let generation = queued_preparation(&mut worker, "next", Duration::ZERO);
        worker
            .preparation_tx
            .send((generation, Ok(prepared_track())))
            .unwrap();

        let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();

        assert!(matches!(
            prepare_activation(request),
            ActivationResult::Ready { .. }
        ));
    }

    #[test]
    fn expired_or_failed_preparation_falls_back_to_activation() {
        for (age, succeeds) in [
            (PREPARED_MAX_AGE + Duration::from_secs(1), true),
            (Duration::ZERO, false),
        ] {
            let mut worker = worker_with_queue(0);
            let generation = queued_preparation(&mut worker, "next", age);
            let result = if succeeds {
                Ok(prepared_track())
            } else {
                Err(StartError::Decode)
            };
            worker.preparation_tx.send((generation, result)).unwrap();
            worker.process_preparation_results();
            let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
            assert!(matches!(
                prepare_activation(request),
                ActivationResult::Failed {
                    error: StartError::NoAudioDevice,
                    ..
                }
            ));
        }
    }

    #[test]
    fn invalidated_late_results_cannot_replace_new_preparation() {
        let mut worker = worker_with_queue(0);
        let old = queued_preparation(&mut worker, "next", Duration::ZERO);
        worker.invalidate_preparation();
        let current = queued_preparation(&mut worker, "next", Duration::ZERO);
        worker
            .preparation_tx
            .send((old, Ok(prepared_track())))
            .unwrap();
        worker.process_preparation_results();
        let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
        assert_ne!(old, current);
        assert!(matches!(
            prepare_activation(request),
            ActivationResult::Failed {
                error: StartError::NoAudioDevice,
                ..
            }
        ));
    }

    #[test]
    fn previous_search_and_stop_invalidate_preparation() {
        for action in 0..4 {
            let mut worker = worker_with_queue(0);
            let generation = queued_preparation(&mut worker, "next", Duration::ZERO);
            match action {
                0 => {
                    worker.schedule_previous();
                }
                1 => worker.submit(""),
                2 => worker.stop(),
                3 => {
                    worker.clear_queue();
                    worker.state.queue.push_back(track("next"));
                }
                _ => unreachable!(),
            }
            worker
                .preparation_tx
                .send((generation, Ok(prepared_track())))
                .unwrap();
            worker.process_preparation_results();
            let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
            assert!(matches!(
                prepare_activation(request),
                ActivationResult::Failed {
                    error: StartError::NoAudioDevice,
                    ..
                }
            ));
        }
    }

    #[test]
    fn stream_io_timeouts_are_short() {
        assert!(STREAM_CONNECT_TIMEOUT <= Duration::from_secs(10));
        assert!(STREAM_IO_TIMEOUT <= Duration::from_secs(10));
    }

    #[test]
    fn blocking_timeout_aborts_a_stalled_range_request() {
        let (url, _server) = stalled_server();
        let client = reqwest::blocking::Client::builder()
            .no_proxy()
            .connect_timeout(Duration::from_millis(500))
            .timeout(Duration::from_millis(100))
            .build()
            .unwrap();
        let started = Instant::now();
        let result = client
            .get(url)
            .header(reqwest::header::RANGE, "bytes=0-")
            .send();
        let elapsed = started.elapsed();

        assert!(result.is_err());
        assert!(elapsed >= Duration::from_millis(80));
        assert!(elapsed < Duration::from_secs(2));
    }

    #[test]
    fn stop_clears_the_loading_status_message() {
        let mut worker = worker_with_queue(0);
        worker.state.status_message = Some("Loading stream…".to_owned());

        worker.stop();

        assert_eq!(worker.state.status_message, None);
        assert_eq!(worker.state.current_track, None);
        assert!(!worker.state.is_playing);
    }

    #[test]
    fn media_state_sync_only_detects_track_or_playback_changes() {
        let mut playing = PlayerState {
            current_track: Some(track("playing")),
            is_playing: true,
            ..PlayerState::default()
        };
        let previous = playing.clone();

        playing.elapsed_secs = 1;
        assert!(!media_state_changed(&previous, &playing));

        playing.status_message = Some("Buffering".to_owned());
        assert!(!media_state_changed(&previous, &playing));

        let mut paused = playing.clone();
        paused.is_playing = false;
        assert!(media_state_changed(&playing, &paused));

        let mut next_track = paused.clone();
        next_track.current_track = Some(track("next"));
        assert!(media_state_changed(&paused, &next_track));

        let mut stopped = playing.clone();
        stopped.current_track = None;
        stopped.is_playing = false;
        stopped.elapsed_secs = 0;
        assert!(media_state_changed(&playing, &stopped));
    }

    #[test]
    fn clamped_seek_position_stays_within_known_duration() {
        assert_eq!(
            clamped_seek_position(Duration::from_secs(200), Some(180)),
            Duration::from_secs(180)
        );
        assert_eq!(
            clamped_seek_position(Duration::from_secs(90), Some(180)),
            Duration::from_secs(90)
        );
        assert_eq!(
            clamped_seek_position(Duration::from_secs(200), None),
            Duration::from_secs(200)
        );
        assert_eq!(
            clamped_seek_position(Duration::from_secs(200), Some(0)),
            Duration::ZERO
        );
    }

    #[test]
    fn submit_error_messages_are_specific_and_safe() {
        let timeout = ExtractorError::Timeout(Duration::from_secs(30));
        assert_eq!(submit_error_message(&timeout), "yt-dlp timed out");
        assert_eq!(
            submit_error_message(&ExtractorError::MissingBinary),
            "yt-dlp not found"
        );
        assert_eq!(
            submit_error_message(&ExtractorError::PrivateNetwork),
            "Local/private addresses are blocked"
        );
        assert_eq!(
            submit_error_message(&ExtractorError::NoResults),
            "No results found"
        );
        assert_eq!(
            submit_error_message(&ExtractorError::EmptyInput),
            "Could not load input"
        );
        assert_eq!(
            submit_error_message(&ExtractorError::SubprocessFailed(
                "raw yt-dlp output".to_owned()
            )),
            "Could not load input"
        );
    }

    #[test]
    fn repeated_error_guard_blocks_only_automatic_advance() {
        let mut worker = worker_with_queue(3);
        assert!(worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            })
            .is_none());
        assert_eq!(worker.state.queue.len(), 1);
        assert_eq!(worker.state.current_track, None);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Playback stopped: repeated errors")
        );
    }

    #[test]
    fn prepare_track_without_client_returns_no_audio_device() {
        assert!(matches!(
            prepare_track(&track("current"), None, None, None),
            Err(StartError::NoAudioDevice)
        ));
    }

    #[test]
    fn accepted_manual_failure_reports_no_audio_device_status() {
        let mut worker = worker_with_queue(0);
        let request = worker.schedule_activation(track("current"), ActivationOrigin::Manual);

        assert!(worker
            .handle_activation_result(failed_activation(
                request.generation,
                ActivationOrigin::Manual,
            ))
            .is_none());

        assert!(!worker.state.is_playing);
        assert_eq!(worker.consecutive_errors, 1);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("No audio device")
        );
    }

    #[test]
    fn startup_error_messages_are_short_and_specific() {
        let errors = [
            (StartError::NoAudioDevice, "No audio device"),
            (
                StartError::Resolve(ExtractorError::MissingBinary),
                "yt-dlp not found",
            ),
            (
                StartError::Resolve(ExtractorError::Timeout(Duration::from_secs(30))),
                "Resolve timed out",
            ),
            (
                StartError::Resolve(ExtractorError::SubprocessFailed(
                    "raw yt-dlp stderr".to_owned(),
                )),
                "Stream HTTP error",
            ),
            (StartError::HttpConnect, "Stream HTTP error"),
            (StartError::Decode, "Unsupported audio format"),
        ];

        for (error, message) in errors {
            assert_eq!(start_error_message(&error), message);
            assert!(message.len() <= 32);
        }
    }

    #[test]
    fn automatic_advance_skips_three_failures_and_leaves_the_fourth_queued() {
        let mut worker = worker_with_tracks(0, &["one", "two", "three", "four"]);
        let first = worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            })
            .unwrap();
        let second = worker
            .handle_activation_result(failed_activation(
                first.generation,
                ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                },
            ))
            .unwrap();
        let third = worker
            .handle_activation_result(failed_activation(
                second.generation,
                ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                },
            ))
            .unwrap();
        assert!(worker
            .handle_activation_result(failed_activation(
                third.generation,
                ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                },
            ))
            .is_none());

        assert_eq!(worker.consecutive_errors, 3);
        assert_eq!(
            worker.state.queue.front().map(|track| track.id.as_str()),
            Some("four")
        );
        assert_eq!(worker.state.queue.len(), 1);
        assert_eq!(
            worker
                .state
                .current_track
                .as_ref()
                .map(|track| track.id.as_str()),
            Some("three")
        );
        assert!(!worker.state.is_playing);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Playback stopped: repeated errors")
        );
    }

    #[test]
    fn manual_next_resets_the_error_guard_and_advances() {
        let mut worker = worker_with_queue(3);
        let request = worker.schedule_advance(ActivationOrigin::Manual).unwrap();
        assert_eq!(request.origin, ActivationOrigin::Manual);
        assert_eq!(worker.consecutive_errors, 0);
        assert!(worker.state.queue.is_empty());
        assert_eq!(
            worker
                .state
                .current_track
                .as_ref()
                .map(|track| track.id.as_str()),
            Some("next")
        );
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Loading stream…")
        );
    }

    #[test]
    fn manual_previous_resets_the_error_guard() {
        let mut worker = worker_with_queue(3);
        worker.state.current_track = Some(track("current"));
        worker.state.history.push(track("previous"));
        let request = worker.schedule_previous().unwrap();
        assert_eq!(request.origin, ActivationOrigin::Manual);
        assert_eq!(worker.consecutive_errors, 0);
        assert_eq!(
            worker
                .state
                .current_track
                .as_ref()
                .map(|track| track.id.as_str()),
            Some("previous")
        );
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Loading stream…")
        );
    }

    #[test]
    fn stale_failed_activation_does_not_advance_or_change_state() {
        let mut worker = worker_with_tracks(1, &["queued"]);
        let stale = worker.schedule_activation(
            track("stale"),
            ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            },
        );
        let current = worker.schedule_activation(track("current"), ActivationOrigin::Manual);

        assert!(worker
            .handle_activation_result(failed_activation(
                stale.generation,
                ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                },
            ))
            .is_none());

        assert_eq!(worker.activation_generation, current.generation);
        assert_eq!(worker.consecutive_errors, 1);
        assert_eq!(
            worker
                .state
                .current_track
                .as_ref()
                .map(|track| track.id.as_str()),
            Some("current")
        );
        assert_eq!(
            worker.state.queue.front().map(|track| track.id.as_str()),
            Some("queued")
        );
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Loading stream…")
        );
        assert!(worker.activation_pending);
    }

    #[test]
    fn stale_ready_activation_does_not_install_or_cache_browser() {
        let mut worker = worker_with_queue(2);
        let stale = worker.schedule_activation(track("stale"), ActivationOrigin::Manual);
        let current = worker.schedule_activation(track("current"), ActivationOrigin::Manual);

        assert!(worker
            .handle_activation_result(ready_activation(stale.generation, Some("firefox")))
            .is_none());

        assert_eq!(worker.activation_generation, current.generation);
        assert_eq!(worker.cookies_browser, None);
        assert_eq!(worker.consecutive_errors, 2);
        assert!(worker.sink.is_none());
        assert_eq!(
            worker
                .state
                .current_track
                .as_ref()
                .map(|track| track.id.as_str()),
            Some("current")
        );
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Loading stream…")
        );
        assert!(worker.activation_pending);
    }

    #[test]
    fn toggle_while_loading_changes_playback_intent_without_new_generation() {
        let mut worker = worker_with_queue(0);
        let request = worker.schedule_activation(track("current"), ActivationOrigin::Manual);

        worker.toggle();

        assert_eq!(worker.activation_generation, request.generation);
        assert!(worker.activation_pending);
        assert!(!worker.play_when_ready);
        assert!(!worker.state.is_playing);
    }

    #[test]
    fn volume_change_while_loading_keeps_the_activation_current() {
        let mut worker = worker_with_queue(0);
        let request = worker.schedule_activation(track("current"), ActivationOrigin::Manual);

        worker.set_volume(1.25);

        assert_eq!(worker.activation_generation, request.generation);
        assert!(worker.activation_pending);
        assert!((worker.state.volume - 1.25).abs() < f32::EPSILON);
    }

    #[test]
    fn automatic_failure_preserves_paused_loading_intent() {
        let mut worker = worker_with_tracks(0, &["one", "two"]);
        let first = worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            })
            .unwrap();
        worker.toggle();

        let second = worker
            .handle_activation_result(failed_activation(
                first.generation,
                ActivationOrigin::Automatic {
                    radio_mix_loaded: false,
                },
            ))
            .unwrap();

        assert!(matches!(
            second.origin,
            ActivationOrigin::Automatic {
                radio_mix_loaded: false
            }
        ));
        assert!(worker.activation_pending);
        assert!(!worker.play_when_ready);
    }

    #[test]
    fn submit_resets_the_error_guard_and_reports_a_safe_status() {
        let mut worker = worker_with_queue(3);
        worker.submit("");

        assert_eq!(worker.consecutive_errors, 0);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Could not load input")
        );
        assert_eq!(
            worker.state.queue.front().map(|track| track.id.as_str()),
            Some("next")
        );
    }

    #[test]
    fn http_range_reader_seeks_with_validated_ranges() {
        // Given: a server that honors the initial and subsequent byte ranges.
        let server = serve_http(vec![
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 0-1/6"),
                body: b"ab",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 2-5/6"),
                body: b"cdef",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 4-5/6"),
                body: b"ef",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 5-5/6"),
                body: b"f",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 4-5/6"),
                body: b"ef",
            },
        ]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();

        // When: the reader uses current, absolute, and end-relative seeking.
        let mut prefix = [0_u8; 2];
        reader.read_exact(&mut prefix).unwrap();
        assert_eq!(reader.stream_position().unwrap(), 2);
        let mut continued = [0_u8; 1];
        reader.read_exact(&mut continued).unwrap();
        assert_eq!(reader.seek(SeekFrom::Start(4)).unwrap(), 4);
        assert_eq!(reader.seek(SeekFrom::Current(1)).unwrap(), 5);
        assert_eq!(reader.seek(SeekFrom::End(-2)).unwrap(), 4);
        assert_eq!(reader.seek(SeekFrom::Start(4)).unwrap(), 4);
        let mut suffix = [0_u8; 1];
        reader.read_exact(&mut suffix).unwrap();

        // Then: only actual repositioning reconnects and each response begins at its request.
        assert_eq!(&prefix, b"ab");
        assert_eq!(&continued, b"c");
        assert_eq!(&suffix, b"e");
        assert_eq!(
            reader.seek(SeekFrom::Current(-7)).unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert_eq!(
            reader.seek(SeekFrom::End(1)).unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        drop(reader);
        assert_eq!(
            server.finish(),
            vec![
                Some("bytes=0-".to_owned()),
                Some("bytes=2-".to_owned()),
                Some("bytes=4-".to_owned()),
                Some("bytes=5-".to_owned()),
                Some("bytes=4-".to_owned()),
            ]
        );
    }

    #[test]
    fn http_range_reader_does_not_reconnect_for_zero_offset_seek() {
        // Given: one complete range response and no server capacity for a second request.
        let server = serve_http(vec![TestResponse {
            status: "206 Partial Content",
            content_range: Some("bytes 0-5/6"),
            body: b"abcdef",
        }]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();
        let mut first = [0_u8; 1];
        reader.read_exact(&mut first).unwrap();

        // When: the logical position is queried and reselected without an offset.
        assert_eq!(reader.stream_position().unwrap(), 1);
        assert_eq!(reader.seek(SeekFrom::Start(1)).unwrap(), 1);
        drop(reader);

        // Then: the original response remains active and no second connection is attempted.
        assert_eq!(&first, b"a");
        assert_eq!(server.finish(), vec![Some("bytes=0-".to_owned())]);
    }

    #[test]
    fn http_range_reader_rejects_ignored_reseek_without_moving_position() {
        // Given: a seekable initial response followed by a server that ignores a reseek.
        let server = serve_http(vec![
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 0-5/6"),
                body: b"abcdef",
            },
            TestResponse {
                status: "200 OK",
                content_range: None,
                body: b"abcdef",
            },
        ]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();
        let mut first = [0_u8; 1];
        reader.read_exact(&mut first).unwrap();

        // When: a nonzero reseek receives an ignored Range request.
        let error = reader.seek(SeekFrom::Start(3)).unwrap_err();
        let mut next = [0_u8; 1];
        reader.read_exact(&mut next).unwrap();
        drop(reader);

        // Then: the failed seek reports invalid data and leaves the active stream position intact.
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
        assert_eq!(&first, b"a");
        assert_eq!(&next, b"b");
        assert_eq!(
            server.finish(),
            vec![Some("bytes=0-".to_owned()), Some("bytes=3-".to_owned())]
        );
    }

    #[test]
    fn http_range_reader_streams_when_initial_range_is_unparseable() {
        // Given: a server that claims partial content without a parseable total length.
        let server = serve_http(vec![TestResponse {
            status: "206 Partial Content",
            content_range: Some("bytes 0-5/*"),
            body: b"abcdef",
        }]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();

        // When: the stream is consumed and a seek is attempted.
        let mut body = Vec::new();
        reader.read_to_end(&mut body).unwrap();
        let seek_error = reader.seek(SeekFrom::Start(1)).unwrap_err();
        drop(reader);

        // Then: playback still works forward while random access is refused.
        assert_eq!(&body, b"abcdef");
        assert_eq!(seek_error.kind(), io::ErrorKind::Unsupported);
        assert_eq!(server.finish(), vec![Some("bytes=0-".to_owned())]);
    }

    #[test]
    fn http_range_reader_rejects_mismatched_reseek_range() {
        // Given: a valid initial range and a later response beginning at the wrong byte.
        let server = serve_http(vec![
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 0-5/6"),
                body: b"abcdef",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 2-5/6"),
                body: b"cdef",
            },
        ]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();
        let mut first = [0_u8; 1];
        reader.read_exact(&mut first).unwrap();

        // When: the server returns a mismatched Content-Range for a requested byte.
        let error = reader.seek(SeekFrom::Start(3)).unwrap_err();
        let mut next = [0_u8; 1];
        reader.read_exact(&mut next).unwrap();
        drop(reader);

        // Then: the reader preserves its original response and position.
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
        assert_eq!(&first, b"a");
        assert_eq!(&next, b"b");
        assert_eq!(
            server.finish(),
            vec![Some("bytes=0-".to_owned()), Some("bytes=3-".to_owned())]
        );
    }

    #[test]
    fn http_range_reader_rejects_changed_total_length() {
        // Given: an initial range with a known total and a reseek response claiming another one.
        let server = serve_http(vec![
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 0-5/6"),
                body: b"abcdef",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 3-6/7"),
                body: b"defg",
            },
        ]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();
        let mut first = [0_u8; 1];
        reader.read_exact(&mut first).unwrap();

        // When: the server changes its declared total length on a reseek.
        let error = reader.seek(SeekFrom::Start(3)).unwrap_err();
        let mut next = [0_u8; 1];
        reader.read_exact(&mut next).unwrap();
        drop(reader);

        // Then: the changed total is rejected without advancing the original response.
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
        assert_eq!(&first, b"a");
        assert_eq!(&next, b"b");
        assert_eq!(
            server.finish(),
            vec![Some("bytes=0-".to_owned()), Some("bytes=3-".to_owned())]
        );
    }

    #[test]
    fn http_ok_stream_remains_non_seekable() {
        // Given: a server that streams an OK response instead of partial content.
        let server = serve_http(vec![TestResponse {
            status: "200 OK",
            content_range: None,
            body: b"abcdef",
        }]);
        let client = test_client();
        let mut reader = HttpRangeReader::open(&client, server.url.clone(), None).unwrap();

        // When: random access is requested.
        let no_op_error = reader.seek(SeekFrom::Start(0)).unwrap_err();
        let error = reader.seek(SeekFrom::Start(1)).unwrap_err();
        let mut bytes = [0_u8; 2];
        reader.read_exact(&mut bytes).unwrap();
        drop(reader);

        // Then: seeking is rejected but sequential playback continues from byte zero.
        assert_eq!(no_op_error.kind(), io::ErrorKind::Unsupported);
        assert_eq!(error.kind(), io::ErrorKind::Unsupported);
        assert_eq!(&bytes, b"ab");
        assert_eq!(server.finish(), vec![Some("bytes=0-".to_owned())]);
    }

    #[test]
    fn history_is_capped_at_the_maximum() {
        let mut state = PlayerState::default();
        for index in 0..MAX_HISTORY + 5 {
            push_history(&mut state, track(&format!("track-{index}")));
        }
        assert_eq!(state.history.len(), MAX_HISTORY);
        assert_eq!(
            state.history.first().map(|track| track.id.as_str()),
            Some("track-5")
        );
    }

    #[test]
    fn queue_history_and_volume_transitions_preserve_order() {
        let mut state = PlayerState {
            current_track: Some(track("current")),
            ..PlayerState::default()
        };
        state.queue.push_back(track("next"));
        assert_eq!(advance_queue(&mut state).unwrap().id, "next");
        assert_eq!(
            state.history.last().map(|track| track.id.as_str()),
            Some("current")
        );
        assert_eq!(pop_previous(&mut state).unwrap().id, "current");
        assert_eq!(
            state.queue.front().map(|track| track.id.as_str()),
            Some("next")
        );
        apply_volume(&mut state, 9.0);
        assert!((state.volume - 1.5).abs() < f32::EPSILON);
        apply_volume(&mut state, -1.0);
        assert!(state.volume.abs() < f32::EPSILON);
    }

    #[test]
    fn refuses_a_redirect_to_a_private_address() {
        // Given: a reachable loopback target that the redirect would lead to.
        let target = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        target.set_nonblocking(true).unwrap();
        let target_url = format!("http://{}", target.local_addr().unwrap());
        let target_hits = thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_millis(500);
            loop {
                match target.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        let response =
                            "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
                        let _ = stream.write_all(response.as_bytes());
                        return true;
                    }
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                        if Instant::now() >= deadline {
                            return false;
                        }
                        thread::yield_now();
                    }
                    Err(error) => panic!("target accept failed: {error}"),
                }
            }
        });

        // And: a server that redirects to that target.
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let redirect = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(1)))
                .unwrap();
            let _ = read_range_header(&mut stream);
            let response = format!(
                "HTTP/1.1 302 Found\r\nLocation: {target_url}/\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            );
            let _ = stream.write_all(response.as_bytes());
        });
        let client = reqwest::blocking::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(1))
            .redirect(private_aware_redirect_policy())
            .build()
            .unwrap();

        // When: the client follows that redirect.
        let result = client.get(format!("{url}/start")).send();

        // Then: the hop is refused and the private target is never contacted.
        assert!(
            result.is_err(),
            "a redirect to a private address must be refused"
        );
        redirect.join().unwrap();
        assert!(
            !target_hits.join().unwrap(),
            "the private target must not be reached"
        );
    }

    #[test]
    fn non_empty_submit_is_scheduled_asynchronously_and_stale_results_are_ignored() {
        let mut worker = worker_with_queue(0);
        let (first_gen, query) = worker.schedule_submit("first song").unwrap();
        assert_eq!(query, "first song");
        assert!(worker.submit_pending);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Searching first song…")
        );

        let (second_gen, _) = worker.schedule_submit("second song").unwrap();
        assert_ne!(first_gen, second_gen);

        worker
            .submit_tx
            .send((
                first_gen,
                Ok(ResolvedInput {
                    tracks: vec![track("stale-track")],
                    first_stream: None,
                }),
            ))
            .unwrap();
        assert!(!worker.process_submit_results());
        assert!(worker.submit_pending);
        assert_eq!(worker.state.current_track, None);

        worker
            .submit_tx
            .send((
                second_gen,
                Ok(ResolvedInput {
                    tracks: vec![track("fresh-track")],
                    first_stream: None,
                }),
            ))
            .unwrap();
        assert!(worker.process_submit_results());
        assert!(!worker.submit_pending);
        assert_eq!(
            worker.state.current_track.as_ref().map(|t| t.id.as_str()),
            Some("fresh-track")
        );
    }

    #[test]
    fn background_radio_lookup_populates_queue_and_triggers_pending_advance() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.is_playing = true;
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));
        worker.autoplay_played_ids.insert("anchor".to_owned());

        let (gen_id, anchor) = worker.schedule_radio_lookup().unwrap();
        assert_eq!(anchor.id, "anchor");
        assert!(worker.radio_pending);
        assert!(worker.schedule_radio_lookup().is_none());

        assert!(worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            })
            .is_none());
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Loading radio mix…")
        );
        assert!(worker.pending_radio_advance.is_some());

        worker
            .radio_tx
            .send((
                gen_id,
                Ok(vec![track("anchor"), track("radio-1"), track("radio-2")]),
            ))
            .unwrap();
        assert!(worker.process_radio_results());
        assert!(worker.autoplay_fetched);
        assert!(!worker.radio_pending);
        assert_eq!(
            worker.state.current_track.as_ref().map(|t| t.id.as_str()),
            Some("radio-1")
        );
        assert_eq!(
            worker.state.queue.front().map(|t| t.id.as_str()),
            Some("radio-2")
        );
    }

    #[test]
    fn background_radio_lookup_is_skipped_when_queue_has_multiple_tracks_and_does_not_retry_on_failure(
    ) {
        let mut worker = worker_with_tracks(0, &["one", "two"]);
        worker.state.is_playing = true;
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));
        assert!(worker.schedule_radio_lookup().is_none());

        worker.state.queue.pop_back();
        let (gen_id, _) = worker.schedule_radio_lookup().unwrap();
        worker
            .radio_tx
            .send((
                gen_id,
                Err(ExtractorError::SubprocessFailed("net".to_owned())),
            ))
            .unwrap();
        assert!(worker.process_radio_results());
        assert!(!worker.radio_pending);
        assert!(worker.radio_bg_attempted);
        assert!(worker.schedule_radio_lookup().is_none());
    }

    #[test]
    fn detected_browser_emits_worker_event_once() {
        let (state_tx, state_rx) = mpsc::channel();
        let (activation_tx, activation_rx) = mpsc::channel();
        let (submit_tx, submit_rx) = mpsc::channel();
        let (radio_tx, radio_rx) = mpsc::channel();
        let (preparation_tx, preparation_rx) = mpsc::channel();
        let mut worker = Worker {
            state: PlayerState::default(),
            autoplay_anchor: None,
            autoplay_played_ids: HashSet::new(),
            autoplay_played_titles: HashSet::new(),
            autoplay_fetched: false,
            sink: None,
            backend: None,
            state_tx,
            repaint_wake: Arc::new(OnceLock::new()),
            consecutive_errors: 0,
            cookies_browser: None,
            activation_generation: 0,
            activation_tx,
            activation_rx,
            play_when_ready: false,
            activation_pending: false,
            submit_generation: 0,
            submit_pending: false,
            submit_tx,
            submit_rx,
            radio_generation: 0,
            radio_pending: false,
            radio_bg_attempted: false,
            pending_radio_advance: None,
            radio_job: None,
            radio_tx,
            radio_rx,
            preparation_generation: 0,
            preparation: None,
            preparation_job: None,
            preparation_tx,
            preparation_rx,
        };
        worker.commit_detected_browser(Some("firefox".to_owned()));
        worker.commit_detected_browser(Some("chrome".to_owned()));
        assert_eq!(worker.cookies_browser.as_deref(), Some("firefox"));
        let events: Vec<_> = state_rx.try_iter().collect();
        assert_eq!(
            events,
            vec![WorkerEvent::DetectedBrowser("firefox".to_owned())]
        );
    }

    #[test]
    fn send_event_invokes_repaint_wake_callback() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let mut worker = worker_with_queue(0);
        let (state_tx, state_rx) = mpsc::channel();
        worker.state_tx = state_tx;
        let wakes = Arc::new(AtomicUsize::new(0));
        let wakes_cb = wakes.clone();
        let _ = worker.repaint_wake.set(Box::new(move || {
            wakes_cb.fetch_add(1, Ordering::Relaxed);
        }));

        assert!(worker.send_event(WorkerEvent::FullState(worker.state.clone())));
        assert!(worker.send_event(WorkerEvent::Elapsed(1)));
        assert_eq!(wakes.load(Ordering::Relaxed), 2);
        assert_eq!(state_rx.try_iter().count(), 2);
    }

    #[test]
    fn background_radio_no_results_stops_playback_when_advance_is_pending() {
        let mut worker = worker_with_tracks(0, &[]);
        worker.state.is_playing = true;
        worker.state.elapsed_secs = 42;
        worker.play_when_ready = true;
        worker.state.autoplay_enabled = true;
        worker.autoplay_anchor = Some(track("anchor"));

        let (gen_id, _) = worker.schedule_radio_lookup().unwrap();
        assert!(worker
            .schedule_advance(ActivationOrigin::Automatic {
                radio_mix_loaded: false,
            })
            .is_none());
        assert!(worker.pending_radio_advance.is_some());

        worker
            .radio_tx
            .send((gen_id, Err(ExtractorError::NoResults)))
            .unwrap();
        assert!(worker.process_radio_results());
        assert!(worker.autoplay_fetched);
        assert!(!worker.state.is_playing);
        assert_eq!(worker.state.elapsed_secs, 0);
        assert!(!worker.play_when_ready);
        assert_eq!(
            worker.state.status_message.as_deref(),
            Some("Autoplay exhausted")
        );
    }

    struct CountingSeekReader {
        data: Vec<u8>,
        pos: u64,
        seeks: Arc<std::sync::atomic::AtomicUsize>,
        reads: Arc<std::sync::atomic::AtomicUsize>,
    }

    impl CountingSeekReader {
        fn new(
            data: Vec<u8>,
        ) -> (
            Self,
            Arc<std::sync::atomic::AtomicUsize>,
            Arc<std::sync::atomic::AtomicUsize>,
        ) {
            let seeks = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let reads = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            (
                Self {
                    data,
                    pos: 0,
                    seeks: seeks.clone(),
                    reads: reads.clone(),
                },
                seeks,
                reads,
            )
        }
    }

    impl Read for CountingSeekReader {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            self.reads
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let idx = self.pos as usize;
            if idx >= self.data.len() {
                return Ok(0);
            }
            let count = buf.len().min(self.data.len() - idx);
            buf[..count].copy_from_slice(&self.data[idx..idx + count]);
            self.pos += count as u64;
            Ok(count)
        }
    }

    impl Seek for CountingSeekReader {
        fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
            self.seeks
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let target = match style {
                SeekFrom::Start(offset) => offset,
                SeekFrom::Current(offset) => checked_relative_position(self.pos, offset)?,
                SeekFrom::End(offset) => checked_relative_position(self.data.len() as u64, offset)?,
            };
            self.pos = target;
            Ok(target)
        }
    }

    #[test]
    fn read_ahead_reader_serves_prefix_and_buffered_seeks_without_reseeking_inner() {
        let bytes: Vec<u8> = (0..(512 * 1024)).map(|i| (i % 251) as u8).collect();
        let (inner, seeks, reads) = CountingSeekReader::new(bytes.clone());
        let mut reader = ReadAheadReader::new(inner, Some(bytes.len() as u64));

        let mut buf = [0_u8; 16];
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, &bytes[..16]);

        reader.seek(SeekFrom::Start(32 * 1024)).unwrap();
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, &bytes[32 * 1024..32 * 1024 + 16]);

        reader.seek(SeekFrom::Start(0)).unwrap();
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, &bytes[..16]);

        assert_eq!(seeks.load(std::sync::atomic::Ordering::Relaxed), 0);
        assert!(reads.load(std::sync::atomic::Ordering::Relaxed) >= 1);
    }

    #[test]
    fn read_ahead_reader_delegates_far_seek_beyond_read_ahead() {
        let bytes: Vec<u8> = (0..(4 * 1024 * 1024)).map(|i| (i % 241) as u8).collect();
        let (inner, seeks, _) = CountingSeekReader::new(bytes.clone());
        let mut reader = ReadAheadReader::new(inner, Some(bytes.len() as u64));

        let mut buf = [0_u8; 8];
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, &bytes[..8]);

        // Jump to 3 MiB (well past 1 MiB read-ahead + 64 KiB small-skip threshold):
        reader.seek(SeekFrom::Start(3 * 1024 * 1024)).unwrap();
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, &bytes[3 * 1024 * 1024..3 * 1024 * 1024 + 8]);
        assert!(seeks.load(std::sync::atomic::Ordering::Relaxed) >= 1);
    }

    #[test]
    fn read_ahead_reader_rejects_seek_when_stream_is_non_seekable() {
        let (inner, _, _) = CountingSeekReader::new(b"abcdef".to_vec());
        let mut reader = ReadAheadReader::new(inner, None);
        let err = reader.seek(SeekFrom::Start(1)).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::Unsupported);
    }

    #[test]
    fn http_range_reader_chunked_requests_bounded_ranges_and_continues() {
        let server = serve_http(vec![
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 0-2/6"),
                body: b"abc",
            },
            TestResponse {
                status: "206 Partial Content",
                content_range: Some("bytes 3-5/6"),
                body: b"def",
            },
        ]);
        let client = test_client();
        let mut reader =
            HttpRangeReader::open_chunked(&client, server.url.clone(), None, 3).unwrap();
        let mut out = Vec::new();
        reader.read_to_end(&mut out).unwrap();
        drop(reader);
        assert_eq!(&out, b"abcdef");
        assert_eq!(
            server.finish(),
            vec![Some("bytes=0-2".to_owned()), Some("bytes=3-5".to_owned()),]
        );
    }

    #[test]
    fn accept_resolved_input_forwards_pre_resolved_stream_to_activation() {
        let mut worker = worker_with_queue(0);
        worker.accept_resolved_input(Ok(ResolvedInput {
            tracks: vec![track("vid1")],
            first_stream: Some(StreamInfo {
                url: "https://rr1.googlevideo.com/videoplayback?c=VISIONOS".to_owned(),
                user_agent: Some("TestUA".to_owned()),
                browser_used: None,
            }),
        }));
        assert!(worker.activation_pending);
        assert_eq!(
            worker.state.current_track.as_ref().map(|t| t.id.as_str()),
            Some("vid1")
        );
    }
}
