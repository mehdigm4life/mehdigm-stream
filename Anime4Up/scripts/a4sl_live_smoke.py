#!/usr/bin/env python3
"""Resolve one live Anime4Up watch and download control through the A4SL endpoint.

This intentionally prints only the resolved provider host/path, never opaque media IDs,
response bodies, or signed URL query strings.
"""

from __future__ import annotations

import http.cookiejar
import json
import os
import re
import sys
from html.parser import HTMLParser
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPCookieProcessor, Request, build_opener

DEFAULT_EPISODE_URL = (
    "https://4k.qqv2tio.shop/episode/"
    "%d8%a7%d9%86%d9%85%d9%8a-black-clover-2nd-season-%d8%a7%d9%84%d8%ad%d9%84%d9%82%d8%a9-10-"
    "%d9%85%d8%aa%d8%b1%d8%ac%d9%85%d8%a9/"
)
TRUSTED_HOSTS = {
    "4k.qqv2tio.shop",
    "animee4up.com",
    "anime4up.com",
    "4j.qmeh2db.shop",
    "w1.anime4up.rest",
    "ww.anime4up.rest",
    "www.anime4up.rest",
    "anime4up.rest",
}
UNSUPPORTED_MEDIA_HOSTS = (
    "vikingfile.",
    "vik1ngfile.",
    "vik1ngf1le.",
    "file-upload.com",
    "file-upload.org",
    "nitroflare.",
    "rapidgator.",
    "fileserve.com",
    "clicknupload.",
)
MEDIA_ID_RE = re.compile(r"^[a-f0-9]{64}$", re.IGNORECASE)
USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
)


class EpisodeControls(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.episode_id: str | None = None
        self.watch_ids: list[str] = []
        self.download_ids: list[str] = []

    def handle_starttag(self, tag: str, attributes: list[tuple[str, str | None]]) -> None:
        attrs = dict(attributes)
        if attrs.get("id") == "ep-comments":
            candidate = attrs.get("data-ep") or ""
            if candidate.isdigit() and 0 < len(candidate) <= 12:
                self.episode_id = candidate

        watch_id = attrs.get("data-watch") or ""
        if tag == "li" and MEDIA_ID_RE.fullmatch(watch_id):
            self._add_unique(self.watch_ids, watch_id)

        download_id = attrs.get("data-a4sl-download") or ""
        if MEDIA_ID_RE.fullmatch(download_id):
            self._add_unique(self.download_ids, download_id)

    @staticmethod
    def _add_unique(values: list[str], value: str) -> None:
        if value not in values:
            values.append(value)


def trusted_url(url: str) -> bool:
    parsed = urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return False
    return (
        parsed.scheme == "https"
        and parsed.hostname is not None
        and parsed.hostname.lower() in TRUSTED_HOSTS
        and parsed.username is None
        and parsed.password is None
        and port in {None, 443}
    )


def has_verified_site_signature(html: str) -> bool:
    if len(html) < 800:
        return False
    lowered = html.lower()
    if "<title>just a moment" in lowered or "<title>attention required" in lowered:
        return False
    return any(
        marker in lowered
        for marker in ("anime4up", "anime-card-container", "anime-details", "episode-servers")
    ) or "الحلقة" in html


def is_secure_hostname(url: str) -> bool:
    parsed = urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return False
    host = parsed.hostname or ""
    return (
        parsed.scheme == "https"
        and bool(re.fullmatch(r"(?i)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", host))
        and parsed.username is None
        and parsed.password is None
        and port in {None, 443}
    )


def a4sl_endpoint(page_url: str) -> str:
    parsed = urlsplit(page_url)
    query_parts = [
        part
        for part in parsed.query.split("&")
        if part and part.split("=", 1)[0].lower() != "a4sl_media"
    ]
    query = "&".join(query_parts + ["a4sl_media=1"])
    return urlunsplit((parsed.scheme, parsed.netloc, parsed.path, query, ""))


def normalize_play_target(raw_play: str, page_url: str) -> tuple[str, str] | None:
    raw = raw_play.strip().replace("\\/", "/").replace("&amp;", "&")
    if not raw or any(character.isspace() or ord(character) < 32 for character in raw):
        return None
    if raw.lower().startswith(("javascript:", "data:", "file:")):
        return None

    if raw.startswith("//"):
        scheme = urlsplit(page_url).scheme or "https"
        target = f"{scheme}:{raw}"
    elif raw.lower().startswith(("http://", "https://")):
        target = raw
    else:
        first_segment = raw.split("/", 1)[0]
        if "." in first_segment and re.fullmatch(r"(?i)[a-z0-9.-]+(?::\d+)?", first_segment):
            target = "https://" + raw
        else:
            target = urljoin(page_url, raw)

    parsed = urlsplit(target)
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
    ):
        return None
    return parsed.hostname.lower(), parsed.path or "/"


def is_unsupported_media_host(host: str) -> bool:
    normalized = host.lower()
    return any(fragment in normalized for fragment in UNSUPPORTED_MEDIA_HOSTS)


def fetch_episode(opener, page_url: str) -> tuple[str, EpisodeControls]:
    if not trusted_url(page_url):
        raise RuntimeError("episode URL host is not an approved Anime4Up origin")
    request = Request(
        page_url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "ar,en-US;q=0.9,en;q=0.8",
        },
    )
    with opener.open(request, timeout=30) as response:
        final_url = response.geturl()
        html = response.read().decode("utf-8", errors="replace")
    if not has_verified_site_signature(html):
        raise RuntimeError("episode response did not contain recognizable Anime4Up HTML")
    if not trusted_url(final_url):
        if not is_secure_hostname(final_url):
            raise RuntimeError("episode page redirected to an invalid or insecure origin")
        # A previously unknown domain is accepted only as the final URL of a request to an
        # approved Anime4Up origin when its HTTPS response has recognizable site markup.
        TRUSTED_HOSTS.add((urlsplit(final_url).hostname or "").lower())

    controls = EpisodeControls()
    controls.feed(html)
    if not controls.episode_id:
        match = re.search(
            r"""(?i)(?:\bepisodeId\b|["']episodeId["'])\s*[:=]\s*["']?(\d{1,12})""",
            html,
        )
        if match and int(match.group(1)) > 0:
            controls.episode_id = match.group(1)
    if not controls.episode_id:
        raise RuntimeError("live episode page did not expose its A4SL episode ID")
    if not controls.watch_ids:
        raise RuntimeError("live episode page did not expose any hashed watch controls")
    if not controls.download_ids:
        raise RuntimeError("live episode page did not expose any hashed download controls")
    return final_url, controls


def resolve_one(opener, page_url: str, episode_id: str, kind: str, media_ids: list[str]) -> tuple[str, str]:
    endpoint = a4sl_endpoint(page_url)
    origin_parts = urlsplit(page_url)
    origin = f"{origin_parts.scheme}://{origin_parts.netloc}"
    attempts: list[str] = []

    for index, media_id in enumerate(media_ids[:12], start=1):
        body = urlencode({"ep": episode_id, "kind": kind, "id": media_id}).encode("utf-8")
        request = Request(
            endpoint,
            data=body,
            headers={
                "User-Agent": USER_AGENT,
                "Accept": "application/json",
                "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin": origin,
                "X-Requested-With": "XMLHttpRequest",
                "Referer": page_url,
                "Sec-Fetch-Dest": "empty",
                "Sec-Fetch-Mode": "cors",
                "Sec-Fetch-Site": "same-origin",
                "Cache-Control": "no-store",
            },
            method="POST",
        )
        try:
            with opener.open(request, timeout=30) as response:
                status = response.status
                content_type = response.headers.get_content_type()
                final_response_url = response.geturl()
                response_host = urlsplit(final_response_url).hostname or "unknown-host"
                response_text = response.read().decode("utf-8", errors="replace")
        except HTTPError as error:
            attempts.append(f"#{index}: HTTP {error.code}")
            continue
        except (URLError, TimeoutError) as error:
            attempts.append(f"#{index}: {type(error).__name__}")
            continue

        try:
            payload = json.loads(response_text)
        except json.JSONDecodeError:
            sample = response_text[:3000].lower()
            if "just a moment" in sample or "_cf_chl_opt" in sample or "cf-browser-verification" in sample:
                attempts.append(f"#{index}: Cloudflare challenge (HTTP {status}, {response_host})")
                continue
            if not trusted_url(final_response_url):
                redirected_target = normalize_play_target(final_response_url, page_url)
                if redirected_target:
                    host, _ = redirected_target
                    if is_unsupported_media_host(host):
                        attempts.append(f"#{index}: redirect to unsupported provider {host}")
                        continue
                    return redirected_target
            if "<html" in sample or "<!doctype html" in sample:
                kind_hint = "HTML response"
            else:
                kind_hint = "plain-text response"
            attempts.append(f"#{index}: non-JSON {kind_hint} (HTTP {status}, {content_type}, host={response_host})")
            continue

        raw_play = payload.get("play") if isinstance(payload, dict) else None
        if not isinstance(raw_play, str) or not raw_play.strip():
            attempts.append(f"#{index}: response had no play URL")
            continue
        normalized_target = normalize_play_target(raw_play, page_url)
        if normalized_target is None:
            attempts.append(f"#{index}: play field was not an HTTP(S) URL")
            continue
        host, _ = normalized_target
        if is_unsupported_media_host(host):
            attempts.append(f"#{index}: play URL points to unsupported provider {host}")
            continue
        return normalized_target

    summary = "; ".join(attempts[-12:]) if attempts else "page exposed no media IDs"
    raise RuntimeError(f"live A4SL {kind} resolution failed ({summary})")


def main() -> int:
    page_url = os.environ.get("ANIME4UP_EPISODE_URL", "").strip() or DEFAULT_EPISODE_URL
    opener = build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
    try:
        final_url, controls = fetch_episode(opener, page_url)
        watch_host, watch_path = resolve_one(
            opener, final_url, controls.episode_id or "", "watch", controls.watch_ids
        )
        download_host, download_path = resolve_one(
            opener, final_url, controls.episode_id or "", "download", controls.download_ids
        )
    except (HTTPError, URLError, TimeoutError, RuntimeError) as error:
        print(f"::error title=Anime4Up live A4SL smoke test::{error}", file=sys.stderr)
        return 1

    print(f"A4SL watch resolved: host={watch_host} path={watch_path}")
    print(f"A4SL download resolved: host={download_host} path={download_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
