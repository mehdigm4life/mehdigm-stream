#!/usr/bin/env python3
"""Live-check the requested episode's MegaMax mirrors and their playable media URLs.

The report contains provider names and non-sensitive media host/path only; it never prints
opaque MegaMax IDs, public Mega keys, signed query strings, or response bodies.
"""

from __future__ import annotations

import html
import http.cookiejar
import json
import os
import re
import sys
from dataclasses import dataclass
from html.parser import HTMLParser
from urllib.error import HTTPError, URLError
from urllib.parse import quote, unquote, urlencode, urljoin, urlsplit
from urllib.request import HTTPCookieProcessor, Request, build_opener

from a4sl_live_smoke import (
    DEFAULT_EPISODE_URL,
    USER_AGENT,
    a4sl_endpoint,
    fetch_episode,
)

MEGAMAX_HOSTS = {"megamax.me", "www.megamax.me", "share4max.com", "www.share4max.com"}
MEGAMAX_ORIGINS = ("https://megamax.me", "https://share4max.com")
PROVIDER_HOSTS = {
    "earnvids": ("morencius.", "earnvids", "movearnpre.", "dintezuvio.", "dingtezuni.", "minochinos."),
    "lulustream": ("lulustream", "luluvdo", "luluvido", "luluvids", "lulust."),
    "mixdrop": ("mixdrop.", "mxdrop.", "m1xdrop."),
}
REQUIRED_PROVIDERS = ("earnvids", "lulustream", "mixdrop")
SMOKE_DIAGNOSTICS: list[str] = []
EXPIRED_PROVIDERS: set[str] = set()
MEDIA_CODE_RE = re.compile(r"/(?:v|d|e|embed|file|f)/([A-Za-z0-9]+)", re.IGNORECASE)
MEGAMAX_ID_RE = re.compile(r"/(?:iframe|d|download|e|f|mirror)/([A-Za-z0-9_-]+)", re.IGNORECASE)
PACKER_CALL_RE = re.compile(r"}\s*\(\s*(['\"])")


@dataclass(frozen=True)
class InertiaSession:
    url: str
    origin: str
    page: dict
    component: str
    version: str
    cookie_header: str
    xsrf_token: str


@dataclass(frozen=True)
class Mirror:
    driver: str
    url: str
    quality: str


class InertiaPageParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._reading_script = False
        self._script_parts: list[str] = []
        self.inline_page: str | None = None

    def handle_starttag(self, tag: str, attributes: list[tuple[str, str | None]]) -> None:
        attrs = dict(attributes)
        if tag == "script" and attrs.get("data-page") == "app":
            self._reading_script = True
            self._script_parts = []
        elif attrs.get("id") == "app" and attrs.get("data-page"):
            self.inline_page = attrs["data-page"]

    def handle_data(self, data: str) -> None:
        if self._reading_script:
            self._script_parts.append(data)

    def handle_endtag(self, tag: str) -> None:
        if tag == "script" and self._reading_script:
            self.inline_page = "".join(self._script_parts)
            self._reading_script = False


def safe_origin(url: str, allowed_hosts: set[str]) -> str | None:
    parsed = urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return None
    if (
        parsed.scheme not in {"http", "https"}
        or parsed.hostname is None
        or parsed.hostname.lower() not in allowed_hosts
        or parsed.username is not None
        or parsed.password is not None
        or port not in {None, 80 if parsed.scheme == "http" else 443}
    ):
        return None
    return f"{parsed.scheme}://{parsed.hostname.lower()}"


def normalize_http_url(raw: str, referer: str) -> str | None:
    value = raw.strip().replace("\\/", "/").replace("&amp;", "&")
    if not value or any(character.isspace() or ord(character) < 32 for character in value):
        return None
    if value.startswith("//"):
        value = f"https:{value}"
    elif not value.lower().startswith(("http://", "https://")):
        value = urljoin(referer, value)
    parsed = urlsplit(value)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password:
        return None
    return value


def read_response(opener, request: Request, timeout: int = 30) -> tuple[int, str, str]:
    try:
        with opener.open(request, timeout=timeout) as response:
            body = response.read(4 * 1024 * 1024).decode("utf-8", errors="replace")
            return response.status, response.geturl(), body
    except HTTPError as error:
        body = error.read(1024 * 1024).decode("utf-8", errors="replace")
        return error.code, error.geturl(), body
    except (URLError, TimeoutError):
        return 0, request.full_url, ""


def post_a4sl_play(opener, episode_url: str, episode_id: str, media_id: str) -> str | None:
    endpoint = a4sl_endpoint(episode_url)
    parsed = urlsplit(episode_url)
    origin = f"{parsed.scheme}://{parsed.netloc}"
    request = Request(
        endpoint,
        data=urlencode({"ep": episode_id, "kind": "watch", "id": media_id}).encode("utf-8"),
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "application/json",
            "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
            "Origin": origin,
            "X-Requested-With": "XMLHttpRequest",
            "Referer": episode_url,
            "Sec-Fetch-Dest": "empty",
            "Sec-Fetch-Mode": "cors",
            "Sec-Fetch-Site": "same-origin",
            "Cache-Control": "no-store",
        },
        method="POST",
    )
    status, final_url, text = read_response(opener, request)
    if status < 200 or status >= 300:
        return None
    if safe_origin(final_url, {urlsplit(episode_url).hostname or ""}) is None:
        return None
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return None
    raw_play = payload.get("play") if isinstance(payload, dict) else None
    if not isinstance(raw_play, str):
        return None
    return normalize_http_url(raw_play, episode_url)


def find_megamax_url(opener, episode_url: str, episode_id: str, media_ids: list[str]) -> str:
    for media_id in media_ids[:12]:
        candidate = post_a4sl_play(opener, episode_url, episode_id, media_id)
        if not candidate:
            continue
        if safe_origin(candidate, MEGAMAX_HOSTS) and MEGAMAX_ID_RE.search(urlsplit(candidate).path):
            return candidate
    raise RuntimeError("A4SL watch controls did not resolve to a MegaMax mirror URL")


def cookie_values(jar: http.cookiejar.CookieJar, host: str) -> dict[str, str]:
    values: dict[str, str] = {}
    normalized_host = host.lower()
    for cookie in jar:
        domain = cookie.domain.lstrip(".").lower()
        if normalized_host == domain or normalized_host.endswith("." + domain):
            values[cookie.name] = cookie.value
    return values


def parse_inertia_page(document: str) -> dict | None:
    parser = InertiaPageParser()
    parser.feed(document)
    raw = parser.inline_page
    if not raw:
        return None
    try:
        value = json.loads(html.unescape(raw))
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def open_inertia_session(opener, jar: http.cookiejar.CookieJar, url: str, referer: str) -> InertiaSession | None:
    origin = safe_origin(url, MEGAMAX_HOSTS)
    if not origin:
        return None
    request = Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer": referer,
        },
    )
    status, final_url, document = read_response(opener, request)
    final_origin = safe_origin(final_url, MEGAMAX_HOSTS)
    if status < 200 or status >= 300 or not final_origin:
        return None
    page = parse_inertia_page(document)
    if page is None:
        return None
    cookies = cookie_values(jar, urlsplit(final_url).hostname or "")
    xsrf = unquote(cookies.get("XSRF-TOKEN", ""))
    return InertiaSession(
        url=final_url,
        origin=final_origin,
        page=page,
        component=str(page.get("component") or ""),
        version=str(page.get("version") or ""),
        cookie_header="; ".join(f"{name}={value}" for name, value in cookies.items()),
        xsrf_token=xsrf,
    )


def inertia_headers(session: InertiaSession, component: str, partial_data: str, post: bool = False) -> dict[str, str]:
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "text/html, application/xhtml+xml",
        "Content-Type": "application/json",
        "Referer": session.url,
        "X-Requested-With": "XMLHttpRequest",
        "X-Inertia": "true",
        "X-Inertia-Partial-Component": component,
        "X-Inertia-Partial-Data": partial_data,
    }
    if session.version:
        headers["X-Inertia-Version"] = session.version
    if session.cookie_header:
        headers["Cookie"] = session.cookie_header
    if session.xsrf_token:
        headers["X-XSRF-TOKEN"] = session.xsrf_token
    if post:
        headers["Origin"] = session.origin
    return headers


def inertia_partial(opener, session: InertiaSession, component: str, partial_data: str) -> dict | None:
    request = Request(session.url, headers=inertia_headers(session, component, partial_data))
    status, final_url, text = read_response(opener, request)
    if status < 200 or status >= 300 or safe_origin(final_url, MEGAMAX_HOSTS) is None:
        return None
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return None
    return payload if isinstance(payload, dict) else None


def stream_tiers(streams: object) -> list[dict]:
    if not isinstance(streams, dict):
        return []
    data = streams.get("data")
    if isinstance(data, list):
        return [item for item in data if isinstance(item, dict)]
    if isinstance(data, dict) and isinstance(data.get("arr"), list):
        return [item for item in data["arr"] if isinstance(item, dict)]
    return []


def collect_mirrors(mirrors: object, quality: str, output: list[Mirror]) -> None:
    if not isinstance(mirrors, list):
        return
    for item in mirrors:
        if not isinstance(item, dict):
            continue
        driver = str(item.get("driver") or "").strip().lower()
        raw_url = str(item.get("link") or "").strip()
        if raw_url.startswith("//"):
            raw_url = "https:" + raw_url
        candidate = normalize_http_url(raw_url, "https://megamax.me/")
        if candidate:
            output.append(Mirror(driver=driver, url=candidate, quality=quality))


def discover_iframe_mirrors(opener, jar: http.cookiejar.CookieJar, mega_url: str, hash_id: str) -> list[Mirror]:
    preferred_origin = safe_origin(mega_url, MEGAMAX_HOSTS) or MEGAMAX_ORIGINS[0]
    origins = list(dict.fromkeys((preferred_origin, *MEGAMAX_ORIGINS)))
    referer = mega_url
    for base in origins:
        session = open_inertia_session(opener, jar, f"{base}/iframe/{hash_id}", referer)
        if not session:
            continue
        component = session.component or "files/mirror/video"
        payload = inertia_partial(opener, session, component, "streams")
        props = payload.get("props") if isinstance(payload, dict) else None
        if not isinstance(props, dict):
            props = session.page.get("props") if isinstance(session.page.get("props"), dict) else {}
        tiers = stream_tiers(props.get("streams"))
        mirrors: list[Mirror] = []
        for tier in tiers:
            label = str(tier.get("label") or "")
            collect_mirrors(tier.get("mirrors"), label, mirrors)
        if mirrors:
            return mirrors
    return []


def discover_download_mirrors(opener, jar: http.cookiejar.CookieJar, mega_url: str, hash_id: str) -> list[Mirror]:
    preferred_origin = safe_origin(mega_url, MEGAMAX_HOSTS) or MEGAMAX_ORIGINS[0]
    origins = list(dict.fromkeys((MEGAMAX_ORIGINS[0], MEGAMAX_ORIGINS[1], preferred_origin)))
    referer = mega_url
    for base in origins:
        session = open_inertia_session(opener, jar, f"{base}/download/{hash_id}", referer)
        if not session:
            continue
        props = session.page.get("props")
        attachments = props.get("attachments") if isinstance(props, dict) else None
        if not isinstance(attachments, list) or not attachments:
            continue
        component = session.component or "files/mirror/download"
        headers = inertia_headers(session, component, "download", post=True)
        tasks: list[Mirror] = []
        for attachment in attachments:
            if not isinstance(attachment, dict):
                continue
            attach_id = str(attachment.get("hashId") or "").strip()
            if not attach_id:
                continue
            quality = str(attachment.get("label") or attachment.get("name") or attachment.get("resolution") or "")
            request = Request(
                session.url,
                data=json.dumps({"attach": attach_id}).encode("utf-8"),
                headers=headers,
                method="POST",
            )
            status, final_url, text = read_response(opener, request)
            if status < 200 or status >= 300 or safe_origin(final_url, MEGAMAX_HOSTS) is None:
                continue
            try:
                payload = json.loads(text)
            except json.JSONDecodeError:
                continue
            response_props = payload.get("props") if isinstance(payload, dict) else None
            download = response_props.get("download") if isinstance(response_props, dict) else None
            data = download.get("data") if isinstance(download, dict) else None
            collect_mirrors(data.get("mirrors") if isinstance(data, dict) else None, quality, tasks)
        if tasks:
            return tasks
    return []


def provider_for(mirror: Mirror) -> str | None:
    host = (urlsplit(mirror.url).hostname or "").lower()
    hint = mirror.driver.lower()
    for provider, fragments in PROVIDER_HOSTS.items():
        if any(fragment in host for fragment in fragments) or provider in hint:
            return provider
    return None


def js_string(source: str, position: int) -> tuple[str, int] | None:
    if position >= len(source) or source[position] not in {"'", '"'}:
        return None
    quote_char = source[position]
    position += 1
    output: list[str] = []
    while position < len(source):
        char = source[position]
        position += 1
        if char == quote_char:
            return "".join(output), position
        if char != "\\" or position >= len(source):
            output.append(char)
            continue
        escape = source[position]
        position += 1
        if escape in {"n", "r", "t", "b", "f", "v", "0"}:
            output.append({"n": "\n", "r": "\r", "t": "\t", "b": "\b", "f": "\f", "v": "\v", "0": "\0"}[escape])
        elif escape == "x" and position + 2 <= len(source):
            try:
                output.append(chr(int(source[position : position + 2], 16)))
                position += 2
            except ValueError:
                output.append("x")
        elif escape == "u" and position + 4 <= len(source):
            try:
                output.append(chr(int(source[position : position + 4], 16)))
                position += 4
            except ValueError:
                output.append("u")
        else:
            output.append(escape)
    return None


def unpack_packer(source: str) -> str | None:
    call = PACKER_CALL_RE.search(source)
    if not call:
        return None
    position = call.end() - 1
    parsed = js_string(source, position)
    if parsed is None:
        return None
    payload, position = parsed

    def next_integer(index: int) -> tuple[int, int] | None:
        while index < len(source) and source[index].isspace():
            index += 1
        if index >= len(source) or source[index] != ",":
            return None
        index += 1
        while index < len(source) and source[index].isspace():
            index += 1
        start = index
        while index < len(source) and source[index].isdigit():
            index += 1
        if start == index:
            return None
        return int(source[start:index]), index

    radix_result = next_integer(position)
    if radix_result is None:
        return None
    radix, position = radix_result
    count_result = next_integer(position)
    if count_result is None:
        return None
    count, position = count_result
    if radix < 2 or radix > 62 or count < 0 or count > 10_000:
        return None
    while position < len(source) and source[position].isspace():
        position += 1
    if position >= len(source) or source[position] != ",":
        return None
    position += 1
    while position < len(source) and source[position].isspace():
        position += 1
    symbol_result = js_string(source, position)
    if symbol_result is None:
        return None
    symbol_table, _ = symbol_result
    words = symbol_table.split("|")
    digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    def encode(number: int) -> str:
        if number == 0:
            return "0"
        result = ""
        while number:
            result = digits[number % radix] + result
            number //= radix
        return result

    for index in range(min(count, len(words)) - 1, -1, -1):
        token = encode(index)
        replacement = words[index] or token
        payload = re.sub(r"\b" + re.escape(token) + r"\b", lambda _: replacement, payload)
    return payload


def unpack_all(source: str) -> str:
    combined = source
    for _ in range(2):
        decoded = unpack_packer(combined)
        if not decoded or decoded == combined:
            break
        combined += "\n" + decoded
    return combined.replace("\\/", "/").replace("\\u0026", "&")


def provider_code(url: str, fallback_prefixes: tuple[str, ...]) -> tuple[str, str] | None:
    parsed = urlsplit(url)
    origin = f"{parsed.scheme}://{parsed.netloc}"
    match = MEDIA_CODE_RE.search(parsed.path)
    if match:
        return origin, match.group(1)
    last = parsed.path.rstrip("/").rsplit("/", 1)[-1]
    for prefix in fallback_prefixes:
        last = last.removeprefix(prefix)
    last = last.removesuffix(".html")
    return (origin, last) if last and re.fullmatch(r"[A-Za-z0-9]+", last) else None


def stream_url(raw: str, origin: str) -> str | None:
    clean = raw.strip().replace("\\/", "/").replace("&amp;", "&")
    if clean.startswith("//"):
        return "https:" + clean
    if clean.startswith(("http://", "https://")):
        return clean
    if clean.startswith("/"):
        return origin + clean
    return None


def source_is_expired(text: str) -> bool:
    normalized = re.sub(r"\\s+", " ", html.unescape(text)).lower()
    return "file is no longer available" in normalized or "expired or has been deleted" in normalized


def extract_earnvids(opener, mirror: Mirror, megamax_url: str) -> tuple[str, str] | None:
    parsed = urlsplit(mirror.url)
    origin = f"{parsed.scheme}://{parsed.netloc}"
    code_info = provider_code(mirror.url, ("embed-",))
    if not code_info:
        SMOKE_DIAGNOSTICS.append("EarnVids mirror URL had no supported media code")
        return None
    _, code = code_info
    for prefix in ("v", "embed"):
        embed_url = f"{origin}/{prefix}/{quote(code)}"
        request = Request(embed_url, headers={"User-Agent": USER_AGENT, "Referer": megamax_url})
        status, final_url, text = read_response(opener, request)
        if status <= 0:
            SMOKE_DIAGNOSTICS.append(f"EarnVids /{prefix} host was unreachable")
            continue
        if status >= 400:
            SMOKE_DIAGNOSTICS.append(f"EarnVids /{prefix} request returned HTTP {status}")
            continue
        if source_is_expired(text):
            EXPIRED_PROVIDERS.add("earnvids")
            SMOKE_DIAGNOSTICS.append("EarnVids mirror content is expired or deleted")
            continue
        combined = unpack_all(unpack_all(text))
        final_origin = f"{urlsplit(final_url).scheme}://{urlsplit(final_url).netloc}"
        found: list[str] = []
        for key in ("hls4", "hls2", "hls3", "hls"):
            for match in re.finditer(r"[\"']" + key + r"[\"']\s*:\s*[\"']([^\"']+)[\"']", combined):
                candidate = stream_url(match.group(1), final_origin)
                if candidate:
                    found.append(candidate)
        if not found:
            for match in re.finditer(r"file\s*:\s*[\"'](https?://[^\"']+\.m3u8[^\"']*)[\"']", combined):
                found.append(match.group(1))
        if not found:
            title_match = re.search(r"<title[^>]*>(.*?)</title>", text, re.IGNORECASE | re.DOTALL)
            title = re.sub(r"[^A-Za-z0-9 -]", "", html.unescape(title_match.group(1))).strip()[:60] if title_match else "none"
            plain = re.sub(r"<[^>]+>", " ", text)
            plain = re.sub(r"\s+", " ", html.unescape(plain)).strip()
            excerpt = re.sub(r"[^A-Za-z0-9 .:-]", "", plain)
            excerpt = re.sub(r"\b[A-Za-z0-9_-]{8,}\b", "<token>", excerpt)[:80] or "none"
            final_host = urlsplit(final_url).hostname or "unknown-host"
            markers = (
                f"http={status}, m3u8={'.m3u8' in combined}, hls4={'hls4' in combined}, "
                f"packed={'eval(function' in text}, bytes={len(text)}, title={title}, text={excerpt}"
            )
            SMOKE_DIAGNOSTICS.append(
                f"EarnVids /{prefix} page at {final_host} exposed no recognized HLS URL ({markers})"
            )
        for candidate in dict.fromkeys(found):
            if probe_media(opener, candidate, final_url):
                return candidate, final_url
            SMOKE_DIAGNOSTICS.append(f"EarnVids /{prefix} HLS URL failed playlist preflight")
    return None


def extract_lulustream(opener, mirror: Mirror, megamax_url: str) -> tuple[str, str] | None:
    code_info = provider_code(mirror.url, ("embed-",))
    if not code_info:
        SMOKE_DIAGNOSTICS.append("LuluStream mirror URL had no supported media code")
        return None
    _, code = code_info
    for host in ("luluvido.com", "luluvids.com", "luluvdo.com", "lulustream.com", "lulust.com"):
        embed_url = f"https://{host}/e/{quote(code)}"
        request = Request(embed_url, headers={"User-Agent": USER_AGENT, "Referer": megamax_url})
        status, final_url, text = read_response(opener, request)
        if status <= 0:
            SMOKE_DIAGNOSTICS.append(f"LuluStream {host} host was unreachable")
            continue
        if status >= 400:
            SMOKE_DIAGNOSTICS.append(f"LuluStream {host} request returned HTTP {status}")
            continue
        if source_is_expired(text):
            EXPIRED_PROVIDERS.add("lulustream")
            SMOKE_DIAGNOSTICS.append("LuluStream mirror content is expired or deleted")
            continue
        combined = unpack_all(text)
        found = False
        for match in re.finditer(r"[\"'](https?://[^\"']+(?:\.m3u8|/master\.txt)[^\"']*)[\"']", combined):
            found = True
            if probe_media(opener, match.group(1), final_url):
                return match.group(1), final_url
        if not found:
            SMOKE_DIAGNOSTICS.append(f"LuluStream {host} page exposed no HLS URL")
        else:
            SMOKE_DIAGNOSTICS.append(f"LuluStream {host} HLS URL failed playlist preflight")
    return None


def extract_mixdrop(opener, mirror: Mirror, megamax_url: str) -> tuple[str, str] | None:
    code_info = provider_code(mirror.url, ("embed-",))
    if not code_info:
        SMOKE_DIAGNOSTICS.append("Mixdrop mirror URL had no supported media code")
        return None
    origin, code = code_info
    embed_url = f"{origin}/e/{quote(code)}"
    request = Request(embed_url, headers={"User-Agent": USER_AGENT, "Referer": megamax_url})
    status, final_url, text = read_response(opener, request)
    if status <= 0:
        SMOKE_DIAGNOSTICS.append("Mixdrop host was unreachable")
        return None
    if status >= 400:
        SMOKE_DIAGNOSTICS.append(f"Mixdrop /e request returned HTTP {status}")
        return None
    if source_is_expired(text):
        EXPIRED_PROVIDERS.add("mixdrop")
        SMOKE_DIAGNOSTICS.append("Mixdrop mirror content is expired or deleted")
        return None
    combined = unpack_all(text)
    match = re.search(r"MDCore\.wurl\s*=\s*[\"']([^\"']+)[\"']", combined)
    if not match:
        SMOKE_DIAGNOSTICS.append("Mixdrop embed page exposed no MDCore.wurl")
        return None
    raw_url = match.group(1).strip()
    if raw_url.startswith("//"):
        video_url = "https:" + raw_url
    elif raw_url.startswith(("http://", "https://")):
        video_url = raw_url
    elif raw_url.startswith("/"):
        video_url = origin + raw_url
    else:
        video_url = "https://" + raw_url
    if probe_media(opener, video_url, final_url):
        return video_url, final_url
    SMOKE_DIAGNOSTICS.append("Mixdrop media URL failed video preflight")
    return None


def safe_media_path(path: str) -> str:
    segments = path.strip("/").split("/") if path.strip("/") else []
    if segments and re.fullmatch(r"[A-Za-z0-9_-]{6,}", segments[-1]):
        segments[-1] = "<id>"
    return "/" + "/".join(segments) if segments else "/"


def probe_media(opener, media_url: str, referer: str) -> bool:
    parsed = urlsplit(media_url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return False
    is_hls = ".m3u8" in parsed.path.lower() or "/master.txt" in parsed.path.lower()
    request_headers = {
        "User-Agent": USER_AGENT,
        "Referer": referer,
        "Origin": f"{urlsplit(referer).scheme}://{urlsplit(referer).netloc}",
        "Accept": "*/*",
    }
    if not is_hls:
        request_headers["Range"] = "bytes=0-4095"
    request = Request(media_url, headers=request_headers)
    try:
        with opener.open(request, timeout=30) as response:
            if response.status < 200 or response.status >= 300:
                return False
            body = response.read(8192)
            content_type = response.headers.get("Content-Type", "").lower()
    except (HTTPError, URLError, TimeoutError):
        return False
    if is_hls:
        text = body.decode("utf-8", errors="replace").lstrip("\ufeff")
        return "#EXTM3U" in text or ("m3u8" in content_type and bool(text.strip()))
    return content_type.startswith("video/") or b"ftyp" in body[:64] or body.startswith(b"\x1a\x45\xdf\xa3")


def main() -> int:
    episode_url = os.environ.get("ANIME4UP_EPISODE_URL", DEFAULT_EPISODE_URL).strip()
    jar = http.cookiejar.CookieJar()
    opener = build_opener(HTTPCookieProcessor(jar))
    try:
        final_episode_url, controls = fetch_episode(opener, episode_url)
        episode_id = controls.episode_id or ""
        mega_url = find_megamax_url(opener, final_episode_url, episode_id, controls.watch_ids)
        hash_match = MEGAMAX_ID_RE.search(urlsplit(mega_url).path)
        if not hash_match:
            raise RuntimeError("resolved MegaMax link had no supported media path")
        hash_id = hash_match.group(1)
        mirrors = discover_iframe_mirrors(opener, jar, mega_url, hash_id)
        mirrors.extend(discover_download_mirrors(opener, jar, mega_url, hash_id))

        selected: dict[str, list[Mirror]] = {provider: [] for provider in REQUIRED_PROVIDERS}
        for mirror in mirrors:
            provider = provider_for(mirror)
            if provider and all(existing.url != mirror.url for existing in selected[provider]):
                selected[provider].append(mirror)
        missing = [provider for provider, provider_mirrors in selected.items() if not provider_mirrors]
        if missing:
            raise RuntimeError("MegaMax did not expose required mirror providers: " + ", ".join(missing))

        extractors = {
            "earnvids": extract_earnvids,
            "lulustream": extract_lulustream,
            "mixdrop": extract_mixdrop,
        }
        resolved: list[tuple[str, str, str]] = []
        expired: list[str] = []
        failures: list[str] = []
        for provider in REQUIRED_PROVIDERS:
            diagnostic_start = len(SMOKE_DIAGNOSTICS)
            result = None
            for mirror in selected[provider]:
                result = extractors[provider](opener, mirror, mega_url)
                if result:
                    break
            if not result:
                if provider in EXPIRED_PROVIDERS:
                    expired.append(provider)
                    continue
                details = "; ".join(SMOKE_DIAGNOSTICS[diagnostic_start:][-8:]) or "no provider response details"
                failures.append(f"{provider}: {details}")
                continue
            media_url, _ = result
            parsed = urlsplit(media_url)
            resolved.append((provider, parsed.hostname or "unknown-host", safe_media_path(parsed.path)))
        if failures:
            raise RuntimeError("provider playback failures: " + " | ".join(failures))
        if not resolved:
            raise RuntimeError("no MegaMax provider returned playable media")
    except (HTTPError, URLError, TimeoutError, RuntimeError) as error:
        message = f"MegaMax live playback smoke failed: {error}"
        print(f"::error title=Anime4Up MegaMax live smoke::{message}", file=sys.stderr)
        return 1

    for provider, host, path in resolved:
        print(f"MegaMax {provider} playable: host={host} path={path}")
    for provider in expired:
        print(
            f"::warning title=Anime4Up MegaMax {provider} mirror::The target episode's {provider} file is expired or deleted; no playable media is currently available."
        )
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as summary:
            summary.write("### MegaMax live playback smoke\n\n")
            summary.write("Playable providers returned media URLs:\n\n")
            for provider, host, path in resolved:
                summary.write(f"- **{provider}** — `{host}{path}`\n")
            for provider in expired:
                summary.write(f"- **{provider}** — file expired/deleted on this episode; no media URL available\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
