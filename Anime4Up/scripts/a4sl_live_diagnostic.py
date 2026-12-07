#!/usr/bin/env python3
"""Probe all A4SL controls and VNX playback for one live Anime4Up episode.

This mirrors the plugin's three-at-a-time A4SL POST batch, then probes VNX HTML/HLS
without logging opaque media IDs, cookie values, signed URLs, or response bodies.
"""

from __future__ import annotations

import collections
import concurrent.futures
import gzip
import http.cookiejar
import json
import os
import re
import time
import zlib
from dataclasses import dataclass, field
from typing import Iterable
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, Request, build_opener

from a4sl_live_smoke import (
    DEFAULT_EPISODE_URL,
    EpisodeControls,
    TRUSTED_HOSTS,
    USER_AGENT as DESKTOP_UA,
    a4sl_endpoint,
    has_verified_site_signature,
    trusted_url,
)

ANDROID_UA = (
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
)
MAX_PAGE_BYTES = 2 * 1024 * 1024
MAX_RESPONSE_BYTES = 256 * 1024
MAX_WORKERS = 3
KNOWN_VNX_CDN_HOSTS = {
    "cdn1.friwduh.shop",
    "cdn2.fbpue2d.shop",
    "cdn3.eyshq.com",
    "cdn4.eyshq.com",
    "cdn1.k1c6x8p.shop",
    "cdn2.k1c6x8p.shop",
}
LEGACY_VNX_PLAYER_HOST = "4x.c1oiijc.shop"
LEGACY_VNX_PLAYER_ORIGIN = "https://4j.qmeh2db.shop"


class ScopedRedirectHandler(HTTPRedirectHandler):
    """Follow redirects only to approved Anime4Up hosts for site/page requests."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urlsplit(newurl)
        try:
            port = parsed.port
        except ValueError:
            return None
        if (
            parsed.scheme != "https"
            or (parsed.hostname or "").lower() not in TRUSTED_HOSTS
            or parsed.username is not None
            or parsed.password is not None
            or port not in {None, 443}
        ):
            return None
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def decode_body(raw: bytes, encoding: str = "") -> bytes:
    normalized = encoding.lower().strip()
    if normalized == "gzip":
        return gzip.decompress(raw)
    if normalized == "deflate":
        try:
            return zlib.decompress(raw)
        except zlib.error:
            return zlib.decompress(raw, -zlib.MAX_WBITS)
    return raw


def _headers(headers) -> dict[str, str]:
    return {str(k).lower(): str(v) for k, v in headers.items()}


def _safe_mime(value: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9.+/-]", "", value.split(";", 1)[0])[:80]
    return cleaned or "unknown"


def _read_result(response, limit: int = MAX_RESPONSE_BYTES):
    headers = _headers(response.headers)
    raw = response.read(limit + 1)
    truncated = len(raw) > limit
    if truncated:
        raw = raw[:limit]
    if not truncated:
        try:
            raw = decode_body(raw, headers.get("content-encoding", ""))
        except (OSError, EOFError, zlib.error):
            return headers, b"", True, "decode-error"
    return headers, raw, truncated, "ok"


def normalize_play_url(raw_play: str, page_url: str) -> str | None:
    value = raw_play.strip().replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    if not value or any(ch.isspace() or ord(ch) < 32 for ch in value):
        return None
    if value.startswith("//"):
        value = "https:" + value
    elif not value.lower().startswith(("http://", "https://")):
        first = value.split("/", 1)[0]
        if "." in first and re.fullmatch(r"(?i)[a-z0-9.-]+(?::\d+)?", first):
            value = "https://" + value
        else:
            value = urljoin(page_url, value)
    parsed = urlsplit(value)
    try:
        port = parsed.port
    except ValueError:
        return None
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or port not in {None, 80 if parsed.scheme == "http" else 443}
    ):
        return None
    return value


def target_kind(url: str) -> tuple[str, str]:
    parsed = urlsplit(url)
    host = (parsed.hostname or "unknown-host").lower()
    match = re.search(r"/Anime4up-S(\d+)(?:/|$)", parsed.path, re.IGNORECASE)
    if match:
        return host, f"VNX-S{match.group(1)}"
    if "megamax" in host or "share4max" in host:
        return host, "MegaMax"
    if "uqload" in host:
        return host, "Uqload"
    if "playmogo" in host or "dsvplay" in host:
        return host, "Dood-family"
    if host in KNOWN_VNX_CDN_HOSTS:
        return host, "VNX-CDN"
    return host, "provider"


def safe_origin(url: str) -> str | None:
    parsed = urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return None
    if parsed.scheme != "https" or not parsed.hostname or port not in {None, 443}:
        return None
    return f"https://{parsed.hostname.lower()}"


def _request_headers(referer: str | None, *, fetch_dest: str, fetch_mode: str, fetch_site: str) -> dict[str, str]:
    headers = {
        "User-Agent": ANDROID_UA,
        "Accept-Language": "ar,en-US;q=0.9,en;q=0.8",
        "Sec-Ch-Ua": '"Chromium";v="137", "Google Chrome";v="137", "Not-A.Brand";v="24"',
        "Sec-Ch-Ua-Mobile": "?1",
        "Sec-Ch-Ua-Platform": '"Android"',
        "Sec-Fetch-Dest": fetch_dest,
        "Sec-Fetch-Mode": fetch_mode,
        "Sec-Fetch-Site": fetch_site,
        "Upgrade-Insecure-Requests": "1",
        "Accept-Encoding": "gzip",
    }
    if referer:
        headers["Referer"] = referer
    return headers


def fetch_episode(opener, page_url: str):
    if not trusted_url(page_url):
        raise RuntimeError("episode URL host is not an approved Anime4Up origin")
    origin = safe_origin(page_url)
    if not origin:
        raise RuntimeError("episode URL has no secure HTTPS origin")
    req = Request(
        page_url,
        headers={
            **_request_headers(f"{origin}/", fetch_dest="document", fetch_mode="navigate", fetch_site="same-origin"),
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        },
    )
    with opener.open(req, timeout=30) as response:
        status = response.status
        final_url = response.geturl()
        response_headers, raw, truncated, decode_state = _read_result(response, MAX_PAGE_BYTES)
    if status < 200 or status >= 300:
        raise RuntimeError(f"episode page returned HTTP {status}")
    if truncated:
        raise RuntimeError("episode HTML exceeded diagnostic size limit")
    if decode_state != "ok":
        raise RuntimeError("episode HTML response could not be decoded")
    html = raw.decode("utf-8", errors="replace")
    if not trusted_url(final_url):
        if not has_verified_site_signature(html):
            raise RuntimeError("episode page redirected to an unverified origin")
        host = (urlsplit(final_url).hostname or "").lower()
        if not re.fullmatch(r"(?i)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", host):
            raise RuntimeError("episode page redirected to an invalid hostname")
        TRUSTED_HOSTS.add(host)
    if not has_verified_site_signature(html):
        raise RuntimeError("episode response did not contain recognizable Anime4Up HTML")

    controls = EpisodeControls()
    controls.feed(html)
    if not controls.episode_id:
        match = re.search(
            r"""(?i)(?:\bepisodeId\b|[\"']episodeId[\"'])\s*[:=]\s*[\"']?(\d{1,12})""",
            html,
        )
        if match and int(match.group(1)) > 0:
            controls.episode_id = match.group(1)
    if not controls.episode_id:
        raise RuntimeError("episode page did not expose its A4SL episode ID")
    if not controls.watch_ids or not controls.download_ids:
        raise RuntimeError("episode page did not expose both watch and download controls")
    return final_url, controls, response_headers


@dataclass
class ProbeResult:
    kind: str
    index: int
    status: int
    content_type: str
    outcome: str
    target_host: str = ""
    target_type: str = ""
    play_url: str | None = field(default=None, repr=False)


def _body_flags(raw: bytes) -> str:
    low = raw[:8192].lower()
    if any(marker in low for marker in (b"just a moment", b"attention required", b"cf-browser-verification", b"_cf_chl_opt")):
        return "cloudflare-challenge"
    return ""


def _classify_target(url: str, kind: str, index: int, status: int, content_type: str, outcome: str):
    host, category = target_kind(url)
    return ProbeResult(kind, index, status, content_type, outcome, host, category, url)


def probe_a4sl(opener, episode_url: str, episode_id: str, kind: str, index: int, media_id: str) -> ProbeResult:
    endpoint = a4sl_endpoint(episode_url)
    origin = safe_origin(episode_url)
    if not origin:
        return ProbeResult(kind, index, 0, "", "invalid-episode-origin")
    body = urlencode({"ep": episode_id, "kind": kind, "id": media_id}).encode("utf-8")
    headers = {
        **_request_headers(episode_url, fetch_dest="empty", fetch_mode="cors", fetch_site="same-origin"),
        "Accept": "application/json",
        "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
        "Origin": origin,
        "X-Requested-With": "XMLHttpRequest",
        "Cache-Control": "no-store",
    }
    req = Request(endpoint, data=body, headers=headers, method="POST")
    try:
        with opener.open(req, timeout=25) as response:
            status = response.status
            final_url = response.geturl()
            response_headers, raw, truncated, decode_state = _read_result(response)
    except HTTPError as error:
        status = error.code
        final_url = error.geturl()
        response_headers = _headers(error.headers or {})
        try:
            raw = error.read(MAX_RESPONSE_BYTES)
        except OSError:
            raw = b""
        location = response_headers.get("location", "")
        if location:
            target_url = normalize_play_url(location, final_url or endpoint)
            if target_url:
                return _classify_target(
                    target_url, kind, index, status, _safe_mime(response_headers.get("content-type", "")), "redirect"
                )
        challenge = _body_flags(raw)
        return ProbeResult(
            kind,
            index,
            status,
            _safe_mime(response_headers.get("content-type", "")),
            challenge or f"http-{status}",
        )
    except (URLError, TimeoutError, OSError) as error:
        reason = getattr(error, "reason", None)
        error_name = type(reason).__name__ if reason is not None else type(error).__name__
        return ProbeResult(kind, index, 0, "", f"transport-{error_name}")

    content_type = _safe_mime(response_headers.get("content-type", ""))
    if decode_state != "ok":
        return ProbeResult(kind, index, status, content_type, decode_state)
    if status < 200 or status >= 300:
        challenge = _body_flags(raw)
        return ProbeResult(kind, index, status, content_type, challenge or f"http-{status}")
    if truncated:
        return ProbeResult(kind, index, status, content_type, "response-too-large")

    try:
        payload = json.loads(raw.decode("utf-8", errors="replace"))
    except (json.JSONDecodeError, UnicodeDecodeError):
        final_host = (urlsplit(final_url).hostname or "").lower()
        if final_host and final_host != (urlsplit(episode_url).hostname or "").lower():
            return _classify_target(final_url, kind, index, status, content_type, "redirect-response")
        challenge = _body_flags(raw)
        return ProbeResult(kind, index, status, content_type, challenge or "non-json-response")

    if not isinstance(payload, dict):
        return ProbeResult(kind, index, status, content_type, "json-not-object")
    raw_play = payload.get("play")
    if not isinstance(raw_play, str) or not raw_play.strip():
        return ProbeResult(kind, index, status, content_type, "json-no-play")
    normalized = normalize_play_url(raw_play, episode_url)
    if normalized is None:
        return ProbeResult(kind, index, status, content_type, "invalid-play-url")
    return _classify_target(normalized, kind, index, status, content_type, "play")


def _status_summary(results: Iterable[ProbeResult]) -> str:
    values = list(results)
    counts = collections.Counter((item.status, item.outcome) for item in values)
    targets = collections.Counter(
        f"{item.target_host}/{item.target_type}"
        for item in values
        if item.play_url and item.outcome in {"play", "redirect", "redirect-response"}
    )
    count_text = ", ".join(
        f"HTTP {status} {outcome}: {count}"
        for (status, outcome), count in sorted(counts.items(), key=lambda pair: (pair[0][0], pair[0][1]))
    ) or "no responses"
    target_text = ", ".join(f"{name}: {count}" for name, count in sorted(targets.items())) or "none"
    kind = values[0].kind if values else "unknown"
    return f"A4SL {kind}: controls={len(values)}; {count_text}; targets={target_text}"


def _safe_path_label(url: str) -> str:
    path = urlsplit(url).path
    match = re.search(r"/Anime4up-S(\d+)(?:/|$)", path, re.IGNORECASE)
    return f"Anime4up-S{match.group(1)}" if match else "VNX-path"


def canonical_vnx_url(url: str) -> str | None:
    parsed = urlsplit(url)
    if not re.search(r"/Anime4up-S\d+(?:/|$)", parsed.path, re.IGNORECASE):
        return None
    if (parsed.hostname or "").lower() == LEGACY_VNX_PLAYER_HOST:
        legacy_origin = urlsplit(LEGACY_VNX_PLAYER_ORIGIN)
        url = urlunsplit((legacy_origin.scheme, legacy_origin.netloc, parsed.path, parsed.query, ""))
        parsed = urlsplit(url)
    if not trusted_url(f"{parsed.scheme}://{parsed.netloc}"):
        return None
    return url


def _is_cloudflare_challenge(status: int, body: bytes) -> bool:
    low = body[:8192].lower()
    markers = any(marker in low for marker in (b"just a moment", b"attention required", b"cf-browser-verification", b"_cf_chl_opt"))
    return markers or (status in {403, 429, 503} and len(body) < 1500)


def _vnx_html_rejection(status: int, html: str) -> str | None:
    if _is_cloudflare_challenge(status, html.encode("utf-8", errors="replace")):
        return "cloudflare-challenge"
    if status < 200 or status >= 400:
        return f"http-{status}"
    if len(html) <= 500:
        return "response-too-short"
    if "هذا الدومين غير مصرح" in html or "domain restricted" in html.lower():
        return "domain-restricted"
    if not any(marker in html for marker in ("streamUrl", "VnxPlayer", ".m3u8")):
        return "player-markers-missing"
    return None


def extract_vnx_media_candidates(html: str, base_url: str) -> tuple[list[str], bool]:
    combined = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    stream_assignment = re.compile(r"(?:let|var|const)\s+streamUrl\s*=\s*[\"']([^\"']+)[\"']")
    raw_candidates = [match.group(1) for match in stream_assignment.finditer(combined)]
    raw_candidates.extend(
        re.findall(r"https?://cdn\d*\.[A-Za-z0-9.-]+/\?token=[A-Za-z0-9_-]+", combined)
    )
    raw_candidates.extend(
        re.findall(r"[\"'](https?://[^\"'\s]+\.m3u8[^\"'\s]*)[\"']", combined, re.IGNORECASE)
    )
    raw_candidates.extend(
        re.findall(r"[\"'](https?://[^\"'\s]+\.mp4[^\"'\s]*)[\"']", combined, re.IGNORECASE)
    )
    candidates = []
    for raw in raw_candidates:
        normalized = normalize_play_url(raw, base_url)
        if normalized and normalized not in candidates:
            candidates.append(normalized)
    return candidates, bool(stream_assignment.search(combined))


def probe_vnx_page(opener, episode_url: str, player_url: str) -> tuple[str, list[str], bool]:
    parsed = urlsplit(player_url)
    if not trusted_url(f"{parsed.scheme}://{parsed.netloc}"):
        return "VNX URL origin is not trusted", [], False
    origin = safe_origin(player_url)
    if not origin:
        return "VNX URL has no secure origin", [], False
    clean_path = parsed.path or "/"
    query = urlencode({"vnx_no_cache": str(time.time_ns())})
    target = urlunsplit((parsed.scheme, parsed.netloc, clean_path, query, ""))
    episode_origin = safe_origin(episode_url)
    fetch_site = "same-origin" if origin == episode_origin else "cross-site"
    headers = {
        **_request_headers(episode_url, fetch_dest="iframe", fetch_mode="navigate", fetch_site=fetch_site),
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    }
    try:
        with opener.open(Request(target, headers=headers), timeout=25) as response:
            status = response.status
            final_url = response.geturl()
            response_headers, raw, truncated, decode_state = _read_result(response, MAX_PAGE_BYTES)
    except HTTPError as error:
        return f"VNX {_safe_path_label(player_url)}: HTTP {error.code}; HTML unavailable", [], False
    except (URLError, TimeoutError, OSError) as error:
        reason = getattr(error, "reason", None)
        name = type(reason).__name__ if reason is not None else type(error).__name__
        return f"VNX {_safe_path_label(player_url)}: transport {name}; HTML unavailable", [], False

    content_type = _safe_mime(response_headers.get("content-type", "unknown"))
    if decode_state != "ok":
        return f"VNX {_safe_path_label(player_url)}: HTTP {status}; {decode_state}; mime={content_type}", [], False
    if truncated:
        return f"VNX {_safe_path_label(player_url)}: HTTP {status}; HTML exceeds size limit; mime={content_type}", [], False

    html = raw.decode("utf-8", errors="replace")
    rejection = _vnx_html_rejection(status, html)
    candidates, has_stream_assignment = extract_vnx_media_candidates(html, final_url)
    hls_candidates = [
        candidate
        for candidate in candidates
        if (urlsplit(candidate).hostname or "").lower() in KNOWN_VNX_CDN_HOSTS
        or ".m3u8" in urlsplit(candidate).path.lower()
    ]
    has_vnx_marker = any(marker in html for marker in ("streamUrl", "VnxPlayer", ".m3u8"))
    result = (
        f"VNX {_safe_path_label(player_url)}: HTTP {status}; final_host={urlsplit(final_url).hostname}; "
        f"bytes={len(raw)}; mime={content_type}; markers={'yes' if has_vnx_marker else 'no'}; "
        f"streamUrl={'yes' if has_stream_assignment else 'no'}; media_candidates={len(candidates)}; "
        f"hls_candidates={len(hls_candidates)}; app_validator={'pass' if rejection is None else rejection}"
    )
    if rejection is not None:
        return result, [], False
    return result, hls_candidates, True

def probe_playlist(opener, site_origin: str, stream_url: str) -> tuple[str, bool | None]:
    parsed = urlsplit(stream_url)
    host = (parsed.hostname or "").lower()
    if host not in KNOWN_VNX_CDN_HOSTS:
        return f"VNX HLS probe skipped: unrecognized CDN host={host or 'unknown'}", None
    headers = {
        "User-Agent": DESKTOP_UA,
        "Accept": "application/vnd.apple.mpegurl, application/x-mpegURL, */*",
        "Referer": site_origin.rstrip("/") + "/",
        "Origin": site_origin,
        "Accept-Encoding": "gzip",
    }
    try:
        response = opener.open(Request(stream_url, headers=headers), timeout=25)
    except HTTPError as error:
        return f"VNX HLS: HTTP {error.code}; host={host}; m3u8=no", False
    except (URLError, TimeoutError, OSError) as error:
        reason = getattr(error, "reason", None)
        name = type(reason).__name__ if reason is not None else type(error).__name__
        return f"VNX HLS: transport {name}; host={host}; m3u8=unknown", False

    with response:
        status = response.status
        content_type = _safe_mime(response.headers.get("Content-Type", "unknown"))
        raw = response.read(64 * 1024 + 1)
        truncated = len(raw) > 64 * 1024
        if not truncated:
            try:
                raw = decode_body(raw, response.headers.get("Content-Encoding", ""))
            except (EOFError, OSError, zlib.error):
                return f"VNX HLS: response-decode-error; host={host}; m3u8=unknown", False

    is_playlist = raw.lstrip().startswith(b"#EXTM3U")
    accepted = 200 <= status < 300 and is_playlist
    return (
        f"VNX HLS: HTTP {status}; host={host}; mime={content_type}; "
        f"bytes={len(raw)}; m3u8={'yes' if is_playlist else 'no'}; truncated={'yes' if truncated else 'no'}",
        accepted,
    )

def emit(message: str) -> None:
    print(message)
    safe = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::notice title=Anime4Up live diagnostic::{safe}")
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        escaped = message.replace("`", "\\`")
        with open(summary_path, "a", encoding="utf-8") as summary:
            summary.write(f"- `{escaped}`\n")


def run_diagnostic(page_url: str) -> int:
    if not trusted_url(page_url):
        raise RuntimeError("episode URL host is not an approved Anime4Up origin")
    jar = http.cookiejar.CookieJar()
    opener = build_opener(HTTPCookieProcessor(jar), ScopedRedirectHandler())
    page_url, controls, _ = fetch_episode(opener, page_url)
    host = (urlsplit(page_url).hostname or "unknown-host").lower()
    cookie_count = sum(
        1
        for cookie in jar
        if host == cookie.domain.lstrip(".").lower()
        or host.endswith("." + cookie.domain.lstrip(".").lower())
    )
    emit(
        f"Episode page: HTTP 200; host={host}; watch_controls={len(controls.watch_ids)}; "
        f"download_controls={len(controls.download_ids)}; session_cookie_count={cookie_count}"
    )

    work = [("watch", index, media_id) for index, media_id in enumerate(controls.watch_ids, 1)]
    work += [("download", index, media_id) for index, media_id in enumerate(controls.download_ids, 1)]
    work = work[:64]  # Match the plugin's cap on A4SL submissions per episode page.
    results: list[ProbeResult] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futures = [
            pool.submit(probe_a4sl, opener, page_url, controls.episode_id or "", kind, index, media_id)
            for kind, index, media_id in work
        ]
        for future in concurrent.futures.as_completed(futures):
            results.append(future.result())
    results.sort(key=lambda item: (item.kind, item.index))

    watch_results = [item for item in results if item.kind == "watch"]
    download_results = [item for item in results if item.kind == "download"]
    emit(_status_summary(watch_results))
    emit(_status_summary(download_results))
    for item in results:
        if item.outcome not in {"play", "redirect", "redirect-response"}:
            emit(
                f"A4SL detail: kind={item.kind}; control={item.index}; status={item.status}; "
                f"mime={item.content_type or 'unknown'}; result={item.outcome}"
            )

    watch_resolved = any(item.play_url for item in watch_results)
    download_resolved = any(item.play_url for item in download_results)
    if not watch_resolved:
        emit("A4SL diagnostic failure: no watch control produced a usable HTTP(S) target")
    if not download_resolved:
        emit("A4SL diagnostic failure: no download control produced a usable HTTP(S) target")

    vnx_targets: dict[tuple[str, str], str] = {}
    for item in results:
        if not item.play_url:
            continue
        canonical = canonical_vnx_url(item.play_url)
        if canonical is None:
            continue
        parsed = urlsplit(canonical)
        key = ((parsed.hostname or "").lower(), parsed.path)
        vnx_targets.setdefault(key, canonical)

    vnx_pages_passed = 0
    playlist_failures = 0
    episode_origin = safe_origin(page_url) or ""
    for player_url in vnx_targets.values():
        page_summary, stream_urls, app_validator_passed = probe_vnx_page(opener, page_url, player_url)
        emit(page_summary)
        vnx_pages_passed += int(app_validator_passed)
        playlist_results = []
        for stream_url in stream_urls[:4]:
            playlist_summary, playlist_passed = probe_playlist(
                opener, safe_origin(player_url) or episode_origin, stream_url
            )
            emit(playlist_summary)
            if playlist_passed is not None:
                playlist_results.append(playlist_passed)
        if playlist_results and not any(playlist_results):
            playlist_failures += 1
    if vnx_targets and vnx_pages_passed == 0:
        emit("VNX diagnostic failure: every A4SL VNX player page failed the app's HTML validator")

    if not watch_resolved or not download_resolved:
        return 1
    if vnx_targets and vnx_pages_passed == 0:
        return 1
    if playlist_failures:
        emit(f"VNX diagnostic failure: {playlist_failures} VNX player page(s) had no usable known CDN playlist")
        return 1
    return 0


def main() -> int:
    episode_url = os.environ.get("ANIME4UP_EPISODE_URL", "").strip() or DEFAULT_EPISODE_URL
    try:
        return run_diagnostic(episode_url)
    except (HTTPError, URLError, TimeoutError, RuntimeError, OSError) as error:
        if isinstance(error, HTTPError):
            detail = f"HTTP {error.code}"
        elif isinstance(error, URLError):
            reason = getattr(error, "reason", None)
            detail = f"transport {type(reason).__name__ if reason is not None else 'URLError'}"
        else:
            detail = type(error).__name__
        emit(f"Live diagnostic could not inspect episode: {detail}")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
