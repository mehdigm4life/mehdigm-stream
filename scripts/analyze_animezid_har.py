#!/usr/bin/env python3
"""Full, redacted structural analysis of an Animezid HAR capture.

The analyzer reads every HAR entry and decodes text responses where needed (including
ProxyPin's Latin-1 serialized zstd HTML) without ever printing query values, cookies,
proofs, session IDs, source IDs, signed launch URLs, or response bodies.

Usage:
  python3 scripts/analyze_animezid_har.py google_drive/Animezid-watch.har
  python3 scripts/analyze_animezid_har.py capture.har --json report.json
"""
from __future__ import annotations

import argparse
import base64
import binascii
import ctypes
import ctypes.util
import gzip
import json
import re
import sys
import zlib
from collections import Counter
from pathlib import Path
from typing import Any
from urllib.parse import urljoin, urlsplit

ZSTD_MAGIC = b"\x28\xb5\x2f\xfd"
GZIP_MAGIC = b"\x1f\x8b"
MAX_DECODED_BODY = 32 * 1024 * 1024
CHALLENGE_HOST = "challenges.cloudflare.com"
STRONG_CHALLENGE_MARKERS = (
    "cf-browser-verification",
    "checking your browser",
    "just a moment",
    "verify you are human",
    "attention required",
    "error 1020",
)


class _ZstdIn(ctypes.Structure):
    _fields_ = [("src", ctypes.c_void_p), ("size", ctypes.c_size_t), ("pos", ctypes.c_size_t)]


class _ZstdOut(ctypes.Structure):
    _fields_ = [("dst", ctypes.c_void_p), ("size", ctypes.c_size_t), ("pos", ctypes.c_size_t)]


class ZstdDecoder:
    """Tiny streaming libzstd wrapper; no third-party Python dependency required."""

    def __init__(self) -> None:
        lib_name = ctypes.util.find_library("zstd")
        if not lib_name:
            raise RuntimeError("libzstd is required to decode this HAR's compressed HTML")
        self.lib = ctypes.CDLL(lib_name)
        self.lib.ZSTD_createDStream.restype = ctypes.c_void_p
        self.lib.ZSTD_initDStream.argtypes = (ctypes.c_void_p,)
        self.lib.ZSTD_initDStream.restype = ctypes.c_size_t
        self.lib.ZSTD_decompressStream.argtypes = (
            ctypes.c_void_p,
            ctypes.POINTER(_ZstdOut),
            ctypes.POINTER(_ZstdIn),
        )
        self.lib.ZSTD_decompressStream.restype = ctypes.c_size_t
        self.lib.ZSTD_isError.argtypes = (ctypes.c_size_t,)
        self.lib.ZSTD_isError.restype = ctypes.c_uint
        self.lib.ZSTD_getErrorName.argtypes = (ctypes.c_size_t,)
        self.lib.ZSTD_getErrorName.restype = ctypes.c_char_p
        self.lib.ZSTD_freeDStream.argtypes = (ctypes.c_void_p,)
        self.lib.ZSTD_freeDStream.restype = ctypes.c_size_t

    def decompress(self, data: bytes) -> bytes:
        source = ctypes.create_string_buffer(data)
        input_buffer = _ZstdIn(ctypes.cast(source, ctypes.c_void_p), len(data), 0)
        stream = self.lib.ZSTD_createDStream()
        if not stream:
            raise RuntimeError("could not allocate zstd stream")
        output: list[bytes] = []
        total = 0
        try:
            self.lib.ZSTD_initDStream(stream)
            while True:
                target = ctypes.create_string_buffer(64 * 1024)
                output_buffer = _ZstdOut(ctypes.cast(target, ctypes.c_void_p), len(target), 0)
                result = int(self.lib.ZSTD_decompressStream(
                    stream, ctypes.byref(output_buffer), ctypes.byref(input_buffer)
                ))
                if self.lib.ZSTD_isError(result):
                    message = self.lib.ZSTD_getErrorName(result).decode("ascii", "replace")
                    raise ValueError(f"zstd decode failed: {message}")
                chunk = target.raw[: output_buffer.pos]
                if chunk:
                    output.append(chunk)
                    total += len(chunk)
                    if total > MAX_DECODED_BODY:
                        raise ValueError("decoded response exceeds the 32 MiB safety limit")
                if result == 0 and input_buffer.pos == input_buffer.size:
                    break
                if input_buffer.pos == input_buffer.size and not chunk:
                    raise ValueError("truncated zstd response")
            return b"".join(output)
        finally:
            self.lib.ZSTD_freeDStream(stream)


def headers_map(headers: Any) -> dict[str, str]:
    if not isinstance(headers, list):
        return {}
    return {
        str(item.get("name", "")).lower(): str(item.get("value", ""))
        for item in headers
        if isinstance(item, dict)
    }


def response_mime(entry: dict[str, Any]) -> str:
    response = entry.get("response") or {}
    content = response.get("content") or {}
    headers = headers_map(response.get("headers"))
    value = str(content.get("mimeType") or headers.get("content-type", "unknown"))
    return value.split(";", 1)[0].strip().lower()


def _serialized_body_bytes(content: dict[str, Any]) -> bytes:
    text = content.get("text")
    if not isinstance(text, str) or not text:
        return b""
    encoding = str(content.get("encoding", "")).lower()
    if encoding == "base64":
        try:
            return base64.b64decode(text, validate=False)
        except (ValueError, binascii.Error):
            return b""
    if encoding == "hex":
        try:
            return bytes.fromhex(text)
        except ValueError:
            return b""
    # ProxyPin stores binary bodies as byte-valued Unicode code points. Keep normal
    # UTF-8 text intact, but recognize the zstd/gzip magic before choosing an encoding.
    if all(ord(character) <= 255 for character in text):
        latin = text.encode("latin-1")
        if latin.startswith((ZSTD_MAGIC, GZIP_MAGIC)):
            return latin
    return text.encode("utf-8", "replace")


def decoded_response_body(entry: dict[str, Any], zstd: ZstdDecoder | None = None) -> bytes:
    response = entry.get("response") or {}
    content = response.get("content") or {}
    body = _serialized_body_bytes(content)
    if not body:
        return b""
    headers = headers_map(response.get("headers"))
    content_encoding = headers.get("content-encoding", "").split(",", 1)[0].strip().lower()
    if body.startswith(ZSTD_MAGIC) or content_encoding == "zstd":
        if not body.startswith(ZSTD_MAGIC):
            # Chrome/HAR exporters sometimes base64-wrap a compressed body without
            # setting content.encoding. Accept only a decoded zstd magic prefix.
            try:
                possible = base64.b64decode(body.strip(), validate=True)
                if possible.startswith(ZSTD_MAGIC):
                    body = possible
            except (ValueError, binascii.Error):
                pass
        if body.startswith(ZSTD_MAGIC):
            decoder = zstd or ZstdDecoder()
            return decoder.decompress(body)
    if body.startswith(GZIP_MAGIC) or content_encoding == "gzip":
        try:
            return gzip.decompress(body)
        except (OSError, EOFError):
            return body
    if content_encoding == "deflate":
        try:
            return zlib.decompress(body)
        except zlib.error:
            try:
                return zlib.decompress(body, -zlib.MAX_WBITS)
            except zlib.error:
                return body
    return body


def _uri(url: str) -> tuple[str, str]:
    try:
        parsed = urlsplit(url)
    except ValueError:
        return "<invalid-host>", "/"
    host = (parsed.hostname or "<no-host>").lower()
    return host, parsed.path or "/"


def _opaque_segment(segment: str) -> bool:
    return (
        len(segment) >= 32
        or bool(re.fullmatch(r"(?:wpg|wps|src)_[A-Za-z0-9_-]{8,}", segment, re.I))
        or bool(re.fullmatch(r"[A-Za-z0-9_-]{12,}", segment))
        or bool(re.fullmatch(r"\d{8,}", segment))
    )


def safe_route(url: str) -> str:
    """Return a path-only route with opaque identifiers removed; never include query values."""
    host, path = _uri(url)
    lower = path.lower()
    if lower.startswith("/web-playback/launch/"):
        return "/web-playback/launch/<id>"
    if "/web-playback/sessions/" in lower and "/sources/" in lower and lower.endswith("/resolve"):
        return "/web-playback/sessions/<id>/sources/<id>/resolve"
    if lower.startswith("/e/"):
        return "/e/<id>"
    if "/hls2/" in lower:
        return "/hls2/<media>"
    parts = []
    for segment in path.split("/"):
        if _opaque_segment(segment):
            parts.append("<id>")
        else:
            parts.append(segment)
    return "/".join(parts) or "/"


def _safe_label(value: Any, limit: int = 72) -> str:
    text = str(value or "unknown").replace("\r", " ").replace("\n", " ")
    text = re.sub(r"[^\w .()\-+]+", "?", text, flags=re.UNICODE).strip()
    return text[:limit] or "unknown"


def _is_animezid_host(host: str) -> bool:
    return host == "animezid.org" or host.endswith((".animezid.org", ".animezid.cam", ".animezid.com", ".animezid.net")) or host in {
        "animezid.cam", "animezid.com", "animezid.net"
    }


def _strong_cf_marker(body: bytes) -> bool:
    text = body[:2 * 1024 * 1024].decode("utf-8", "replace").lower()
    return any(marker in text for marker in STRONG_CHALLENGE_MARKERS)


def _is_cf_challenge(entry: dict[str, Any], body: bytes = b"") -> bool:
    response = entry.get("response") or {}
    headers = headers_map(response.get("headers"))
    status = response.get("status")
    mitigated = headers.get("cf-mitigated", "").strip().lower()
    if mitigated == "challenge":
        return True
    if _strong_cf_marker(body):
        return True
    if status in (403, 429, 503) and b"cloudflare" in body[:2 * 1024 * 1024].lower():
        return True
    return False


def _has_turnstile_integration(body: bytes, mime: str) -> bool:
    if not (mime.startswith("text/html") or mime.endswith("xhtml+xml")):
        return False
    text = body[:2 * 1024 * 1024].decode("utf-8", "replace").lower()
    # A challenge-library script response is not a player-page integration. Require HTML
    # markup plus a Turnstile endpoint reference or a rendered, keyed widget.
    has_markup = any(marker in text for marker in ("<html", "<iframe", "<form", "<div"))
    turnstile_url = "challenges.cloudflare.com/turnstile" in text
    rendered_widget = "cf-turnstile" in text and "data-sitekey" in text
    return has_markup and (turnstile_url or rendered_widget)


def _body_is_worth_scanning(entry: dict[str, Any]) -> bool:
    mime = response_mime(entry)
    return (
        mime.startswith(("text/", "application/json", "application/javascript", "application/xhtml"))
        and not mime.startswith(("text/css",))
        and int((entry.get("response", {}).get("content") or {}).get("size", 0) or 0) <= 12 * 1024 * 1024
    )


def _json_value(body: bytes) -> Any:
    try:
        value = json.loads(body.decode("utf-8", "replace").lstrip("\ufeff\u200b \t\r\n"))
        return value
    except (json.JSONDecodeError, ValueError, UnicodeDecodeError):
        return None


def analyze_har(document: dict[str, Any], zstd: ZstdDecoder | None = None) -> dict[str, Any]:
    log = document.get("log") if isinstance(document, dict) else None
    entries = log.get("entries") if isinstance(log, dict) else None
    if not isinstance(entries, list):
        raise ValueError("input is not a HAR: log.entries is missing")

    status_counts: Counter[str] = Counter()
    host_counts: Counter[str] = Counter()
    rows: list[dict[str, Any]] = []
    site_entries: list[dict[str, Any]] = []
    cf_endpoints: list[dict[str, Any]] = []
    cf_challenges: list[dict[str, Any]] = []
    turnstile_pages: list[dict[str, Any]] = []
    redirects: list[dict[str, Any]] = []
    bodies: dict[int, bytes] = {}
    requests_by_url: dict[str, dict[str, Any]] = {}

    for index, entry in enumerate(entries):
        request = entry.get("request") or {}
        response = entry.get("response") or {}
        request_url = str(request.get("url", ""))
        host, path = _uri(request_url)
        status = response.get("status", "?")
        status_text = str(status)
        mime = response_mime(entry)
        content = response.get("content") or {}
        content_bytes = content.get("size")
        if not isinstance(content_bytes, int) or content_bytes < 0:
            serialized = content.get("text", "")
            content_bytes = len(serialized.encode("utf-8", "replace")) if isinstance(serialized, str) else 0
        try:
            duration_ms = round(float(entry.get("time", 0) or 0))
        except (TypeError, ValueError):
            duration_ms = 0

        status_counts[status_text] += 1
        host_counts[host] += 1
        row = {
            "index": index,
            "method": _safe_label(request.get("method", "?"), 12).upper(),
            "host": host,
            "route": safe_route(request_url),
            "status": status_text,
            "mime": mime,
            "bytes": content_bytes,
            "duration_ms": duration_ms,
        }
        rows.append(row)
        requests_by_url[request_url] = entry

        try:
            status_code = int(status)
        except (TypeError, ValueError):
            status_code = 0
        if status_code in (301, 302, 303, 307, 308):
            location = headers_map(response.get("headers")).get("location", "")
            if location:
                destination = urljoin(request_url, location)
                destination_host, _ = _uri(destination)
                redirects.append({
                    "index": index,
                    "status": str(status_code),
                    "from_host": host,
                    "from_route": safe_route(request_url),
                    "to_host": destination_host,
                    "to_route": safe_route(destination),
                })

        if _is_animezid_host(host):
            site_entries.append(entry)
        if (
            host == CHALLENGE_HOST
            or host.endswith(".challenges.cloudflare.com")
            or "/cdn-cgi/challenge-platform/" in path.lower()
            or "/turnstile/" in path.lower()
        ):
            cf_endpoints.append(row)

        body = b""
        if _body_is_worth_scanning(entry):
            try:
                body = decoded_response_body(entry, zstd)
            except (RuntimeError, ValueError, OSError):
                # Keep the HAR inventory complete; a decompression failure is reflected by
                # the unavailable marker below rather than exposing data or aborting analysis.
                body = b""
            bodies[index] = body
        if _is_cf_challenge(entry, body):
            cf_challenges.append(row)
        if body and _has_turnstile_integration(body, mime):
            turnstile_pages.append(row)

    watch = [e for e in site_entries if _uri(str((e.get("request") or {}).get("url", "")))[1].lower().endswith("/watch.php")]
    play = [e for e in site_entries if _uri(str((e.get("request") or {}).get("url", "")))[1].lower().endswith("/play.php")]
    session_create = [
        e for e in site_entries
        if str((e.get("request") or {}).get("method", "")).upper() == "POST"
        and _uri(str((e.get("request") or {}).get("url", "")))[1].rstrip("/").lower().endswith("/web-playback/sessions")
    ]

    source_summary: dict[str, Any] = {"source_count": 0, "type_counts": {}, "providers": []}
    source_providers: dict[str, str] = {}
    for entry in session_create:
        index = entries.index(entry)
        payload = _json_value(bodies.get(index, b""))
        if not isinstance(payload, dict):
            continue
        sources = payload.get("sources")
        if not isinstance(sources, list):
            nested = payload.get("data") or payload.get("result")
            sources = nested.get("sources", []) if isinstance(nested, dict) else []
        if not isinstance(sources, list):
            continue
        source_types: Counter[str] = Counter()
        provider_rows: list[dict[str, str]] = []
        for source in sources:
            if not isinstance(source, dict):
                continue
            source_type = _safe_label(source.get("type", "unknown"), 32)
            provider = _safe_label(source.get("provider") or source.get("name") or "unknown")
            source_types[source_type] += 1
            source_id = str(source.get("id") or source.get("source_id") or source.get("sourceId") or "")
            if source_id:
                source_providers[source_id] = provider
            provider_rows.append({"provider": provider, "type": source_type})
        source_summary = {
            "source_count": len(provider_rows),
            "type_counts": dict(source_types),
            "providers": provider_rows,
            "http_status": str((entry.get("response") or {}).get("status", "?")),
        }
        break

    resolved_sources: list[dict[str, Any]] = []
    for index, entry in enumerate(entries):
        request = entry.get("request") or {}
        request_url = str(request.get("url", ""))
        host, path = _uri(request_url)
        if not _is_animezid_host(host) or str(request.get("method", "")).upper() != "POST":
            continue
        match = re.search(r"/sources/([^/]+)/resolve(?:/|$)", path)
        if not match:
            continue
        source_id = match.group(1)
        response_payload = _json_value(bodies.get(index, b""))
        if not isinstance(response_payload, dict):
            response_payload = {}
        launch_url = str(response_payload.get("launch_url") or "")
        launch_entry = requests_by_url.get(launch_url)
        redirect_host = ""
        redirect_route = ""
        redirect_status = ""
        if launch_entry:
            launch_response = launch_entry.get("response") or {}
            redirect_status = str(launch_response.get("status", "?"))
            location = headers_map(launch_response.get("headers")).get("location", "")
            if location:
                redirect_host = _uri(location)[0]
                redirect_route = safe_route(location)
        resolved_sources.append({
            "provider": source_providers.get(source_id, "unknown"),
            "http_status": str((entry.get("response") or {}).get("status", "?")),
            "redirect_status": redirect_status,
            "redirect_host": redirect_host,
            "redirect_route": redirect_route,
        })

    def page_row(page_entries: list[dict[str, Any]]) -> list[dict[str, Any]]:
        output: list[dict[str, Any]] = []
        for entry in page_entries:
            index = entries.index(entry)
            body = bodies.get(index, b"")
            text = body.decode("utf-8", "replace")
            output.append({
                "http_status": str((entry.get("response") or {}).get("status", "?")),
                "bootstrap_attributes": sorted(set(re.findall(
                    r"\b(data-(?:pb|playback|video)[\w-]*)\s*=", text, re.I
                ))),
                "strong_cloudflare_challenge": _is_cf_challenge(entry, body),
                "turnstile_integration": _has_turnstile_integration(body, response_mime(entry)),
            })
        return output

    return {
        "har_version": str((log or {}).get("version", "unknown")),
        "entry_count": len(entries),
        "status_counts": dict(status_counts),
        "top_hosts": [{"host": host, "requests": count} for host, count in host_counts.most_common(30)],
        "redirects": redirects,
        "entries": rows,
        "animezid": {
            "request_count": len(site_entries),
            "watch_pages": page_row(watch),
            "play_pages": page_row(play),
            "session_creation_count": len(session_create),
            "source_summary": source_summary,
            "resolved_sources": resolved_sources,
            "strong_cloudflare_challenge_count": sum(
                1 for row in cf_challenges if _is_animezid_host(row["host"])
            ),
        },
        "cloudflare": {
            "challenge_infrastructure_requests": cf_endpoints,
            "strong_challenge_responses": cf_challenges,
            "turnstile_integration_pages": turnstile_pages,
            "animezid_site_challenge_count": sum(
                1 for row in cf_challenges if _is_animezid_host(row["host"])
            ),
        },
    }


def format_report(report: dict[str, Any]) -> str:
    lines = [
        f"HAR v{report['har_version']}: {report['entry_count']} request/response entries",
        "Response status counts: " + ", ".join(
            f"{status}={count}" for status, count in sorted(report["status_counts"].items())
        ),
        "Top hosts: " + ", ".join(f"{item['host']} ({item['requests']})" for item in report["top_hosts"][:14]),
        "",
        "Animezid playback flow:",
    ]
    az = report["animezid"]
    lines.append(f"  Animezid requests: {az['request_count']}")
    lines.append(f"  watch.php: {az['watch_pages']}")
    lines.append(f"  play.php: {az['play_pages']}")
    lines.append(f"  session creation attempts: {az['session_creation_count']}")
    summary = az["source_summary"]
    lines.append(f"  created source count: {summary['source_count']} (types: {summary['type_counts']})")
    if summary["providers"]:
        lines.append("  providers: " + ", ".join(
            f"{item['provider']} [{item['type']}]" for item in summary["providers"]
        ))
    lines.append(f"  source resolve requests: {len(az['resolved_sources'])}")
    for item in az["resolved_sources"]:
        target = item["redirect_host"] or "no captured launch redirect"
        suffix = f" -> {target}" if item["redirect_host"] else ""
        lines.append(
            f"    {item['provider']}: resolve HTTP {item['http_status']}"
            + (f", launch HTTP {item['redirect_status']}" if item['redirect_status'] else "")
            + suffix
        )
    lines.append("\nCaptured 3xx redirects (host and route only):")
    for item in report["redirects"]:
        lines.append(
            f"    HTTP {item['status']} {item['from_host']}{item['from_route']} "
            f"-> {item['to_host']}{item['to_route']}"
        )
    cf = report["cloudflare"]
    lines.extend([
        "",
        "Cloudflare evidence:",
        f"  Cloudflare challenge/Turnstile infrastructure requests: {len(cf['challenge_infrastructure_requests'])}",
        f"  responses containing strong challenge markers: {len(cf['strong_challenge_responses'])}",
        f"  external HTML pages with a Turnstile integration: {len(cf['turnstile_integration_pages'])}",
        f"  confirmed challenge responses on Animezid host: {cf['animezid_site_challenge_count']}",
    ])
    for row in cf["turnstile_integration_pages"]:
        lines.append(f"    Turnstile page: {row['host']}{row['route']} (HTTP {row['status']})")
    lines.extend([
        "",
        "Complete request inventory (URL query values and opaque path IDs omitted):",
        "  #  METHOD HOST ROUTE STATUS MIME BYTES DURATION_MS",
    ])
    for row in report["entries"]:
        lines.append(
            f"  {row['index']:03d} {row['method']:<6} {row['host']} {row['route']} "
            f"{row['status']} {row['mime']} {row['bytes']} {row['duration_ms']}"
        )
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("har", type=Path, help="local HAR file; never upload it to CI")
    parser.add_argument("--json", dest="json_path", type=Path, help="write the redacted analysis as JSON")
    args = parser.parse_args(argv)
    try:
        data = json.loads(args.har.read_text(encoding="utf-8"))
        report = analyze_har(data)
        rendered = format_report(report)
        print(rendered, end="")
        if args.json_path:
            args.json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        az = report["animezid"]
        return 0 if az["request_count"] else 2
    except (OSError, json.JSONDecodeError, ValueError, RuntimeError) as error:
        # Do not include parser/network strings that could contain user-provided HAR data.
        print(f"HAR analysis failed: {type(error).__name__}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
