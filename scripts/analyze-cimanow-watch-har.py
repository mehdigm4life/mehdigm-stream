#!/usr/bin/env python3
"""Offline, redacted structural audit for the original CimaNow Watch HAR.

The HAR stores some Content-Encoding: zstd response bytes as Latin-1 characters.
This script decodes the complete capture (including gzip/zstd where still raw),
then prints a chronological handoff/player-flow report without query values,
cookies, signatures, or media URLs.

Usage:
  python3 scripts/analyze-cimanow-watch-har.py google_drive/Cimanow-Watch.har
  python3 scripts/analyze-cimanow-watch-har.py google_drive/Cimanow-Watch.har --report google_drive/Cimanow-Watch.analysis.md
"""
from __future__ import annotations

import argparse
import base64
import binascii
import ctypes
import ctypes.util
import gzip
import html
import json
import re
import zlib
from collections import Counter
from pathlib import Path
from urllib.parse import parse_qsl, unquote, urlsplit

ZSTD_MAGIC = b"\x28\xb5\x2f\xfd"
GZIP_MAGIC = b"\x1f\x8b"
MAX_ZSTD_OUTPUT = 256 * 1024 * 1024


class ZstdDecoder:
    """Small libzstd wrapper, avoiding a Python-package dependency."""

    def __init__(self) -> None:
        libname = ctypes.util.find_library("zstd")
        if not libname:
            raise RuntimeError("libzstd is required to decode this HAR's zstd responses")
        self.lib = ctypes.CDLL(libname)
        self.lib.ZSTD_decompressBound.argtypes = (ctypes.c_void_p, ctypes.c_size_t)
        self.lib.ZSTD_decompressBound.restype = ctypes.c_ulonglong
        self.lib.ZSTD_decompress.argtypes = (
            ctypes.c_void_p,
            ctypes.c_size_t,
            ctypes.c_void_p,
            ctypes.c_size_t,
        )
        self.lib.ZSTD_decompress.restype = ctypes.c_size_t
        self.lib.ZSTD_isError.argtypes = (ctypes.c_size_t,)
        self.lib.ZSTD_isError.restype = ctypes.c_uint
        self.lib.ZSTD_getErrorName.argtypes = (ctypes.c_size_t,)
        self.lib.ZSTD_getErrorName.restype = ctypes.c_char_p

    def decompress(self, data: bytes) -> bytes:
        src = ctypes.create_string_buffer(data)
        bound = int(self.lib.ZSTD_decompressBound(src, len(data)))
        if bound <= 0 or bound > MAX_ZSTD_OUTPUT:
            raise ValueError(f"refusing zstd output bound {bound}")
        dst = ctypes.create_string_buffer(bound)
        size = int(self.lib.ZSTD_decompress(dst, bound, src, len(data)))
        if self.lib.ZSTD_isError(size):
            message = self.lib.ZSTD_getErrorName(size).decode("ascii", "replace")
            raise ValueError(f"zstd decode failed: {message}")
        return dst.raw[:size]


def header_map(headers: list[dict]) -> dict[str, str]:
    return {str(h.get("name", "")).lower(): str(h.get("value", "")) for h in headers}


def content_bytes(entry: dict) -> tuple[bytes, str]:
    content = entry.get("response", {}).get("content", {})
    text = content.get("text")
    if not isinstance(text, str) or not text:
        return b"", "empty"

    encoding = str(content.get("encoding", "")).lower()
    if encoding == "base64":
        return base64.b64decode(text), "base64"
    if encoding == "hex":
        return bytes.fromhex(text), "hex"

    # ProxyPin serializes binary zstd/gzip bytes as code points 0..255. For
    # ordinary text it serializes Unicode, so preserve that as UTF-8 instead.
    if all(ord(ch) <= 255 for ch in text):
        latin = text.encode("latin-1")
        if latin.startswith((ZSTD_MAGIC, GZIP_MAGIC)):
            return latin, "raw-binary-text"
    return text.encode("utf-8"), "text"


def decode_response(entry: dict, zstd: ZstdDecoder) -> tuple[bytes, str]:
    raw, representation = content_bytes(entry)
    if not raw:
        return raw, representation

    response = entry.get("response", {})
    headers = header_map(response.get("headers", []))
    encoding = headers.get("content-encoding", "").split(",", 1)[0].strip().lower()

    # Some HAR creators retain Content-Encoding after Chrome has already
    # decompressed the body; only decode when the wire magic is still present.
    # ProxyPin's image entries also contain base64 text for a zstd frame without
    # setting content.encoding=base64, so detect that wrapper by its decoded magic.
    if encoding == "zstd" and not raw.startswith(ZSTD_MAGIC):
        try:
            wrapped = base64.b64decode(raw.strip(), validate=True)
            if wrapped.startswith(ZSTD_MAGIC):
                raw = wrapped
                representation = "implicit-base64-zstd"
        except (ValueError, binascii.Error):
            pass
    if raw.startswith(ZSTD_MAGIC):
        kind = "zstd-base64" if representation == "implicit-base64-zstd" else "zstd"
        return zstd.decompress(raw), kind
    if raw.startswith(GZIP_MAGIC):
        return gzip.decompress(raw), "gzip"
    if encoding == "deflate":
        try:
            return zlib.decompress(raw), "deflate"
        except zlib.error:
            try:
                return zlib.decompress(raw, -zlib.MAX_WBITS), "deflate-raw"
            except zlib.error:
                pass
    if encoding == "br":
        try:
            import brotli  # type: ignore[import-not-found]

            return brotli.decompress(raw), "brotli"
        except ImportError:
            pass
    return raw, "already-decoded" if encoding else representation


def parse_json_body(body: bytes) -> dict | list | None:
    text = body.decode("utf-8", "replace").lstrip("\ufeff\u200b \t\r\n")
    start = min((i for i in (text.find("{"), text.find("[")) if i >= 0), default=-1)
    if start < 0:
        return None
    try:
        value = json.loads(text[start:])
        return value if isinstance(value, (dict, list)) else None
    except (json.JSONDecodeError, ValueError):
        return None


def safe_path(url: str) -> str:
    parts = urlsplit(url)
    host = (parts.hostname or "").lower()
    path = parts.path or "/"

    if host == "cimanow.cc" and "/watching/" in path:
        suffix = path[path.lower().find("/watching/"):]
        path = "/<item>" + suffix
    if host == "filesunny-play.com" and path.startswith("/e/"):
        segments = path.split("/")
        for position, label in ((2, "<expiry>"), (3, "<signature>"), (4, "<video>"), (6, "<rendition>")):
            if len(segments) > position:
                segments[position] = label
        path = "/".join(segments)

    cleaned = []
    for segment in path.split("/"):
        if not segment:
            cleaned.append(segment)
            continue
        decoded = unquote(segment)
        extension = ""
        if "." in decoded and len(decoded.rsplit(".", 1)[-1]) <= 7:
            extension = "." + decoded.rsplit(".", 1)[-1]
        opaque = (
            len(segment) > 56
            or segment.lower().startswith("%")
            or (segment.isdigit() and len(segment) >= 8)
            or (
                segment.lower() != "redirectingfree"
                and bool(re.search(r"[A-Za-z0-9_-]{12,}", segment))
            )
        )
        cleaned.append("<opaque>" + extension if opaque else segment)
    return "/".join(cleaned) or "/"


def safe_route(url: str) -> str:
    p = urlsplit(url)
    host = (p.hostname or "<no-host>").lower()
    path = safe_path(url)
    query_names: list[str] = []
    for key, _ in parse_qsl(p.query, keep_blank_values=True):
        if key.startswith(("http://", "https://", "//")) or len(key) > 48:
            key = "redirect-target"
        elif not re.fullmatch(r"[A-Za-z0-9_.-]{1,48}", key):
            key = "other"
        if key not in query_names:
            query_names.append(key)
    query_names.sort()
    suffix = "?" + ",".join(query_names[:12]) if query_names else ""
    if len(query_names) > 12:
        suffix += f",+{len(query_names) - 12} more"
    return host + path + suffix


def mime_type(entry: dict) -> str:
    content = entry.get("response", {}).get("content", {})
    headers = header_map(entry.get("response", {}).get("headers", []))
    return str(content.get("mimeType") or headers.get("content-type", "unknown")).split(";", 1)[0].strip().lower()


def body_kind(body: bytes, mime: str) -> str:
    if not body:
        return "empty"
    text = body[:512].decode("utf-8", "replace").lstrip("\ufeff \t\r\n").lower()
    if text.startswith("#extm3u"):
        return "hls"
    if text.startswith(("{", "[")):
        return "json"
    if text.startswith(("<!doctype html", "<html", "<script", "<iframe", "<div")) or "html" in mime:
        return "html"
    if any(k in mime for k in ("javascript", "ecmascript")):
        return "javascript"
    if mime.startswith("text/") or "xml" in mime or "json" in mime:
        return "text"
    return "binary"


def query_values(url: str, name: str) -> list[str]:
    return [v for k, v in parse_qsl(urlsplit(url).query, keep_blank_values=True) if k == name]


def request_fields(entry: dict) -> list[str]:
    post = entry.get("request", {}).get("postData", {})
    names = {str(x.get("name", "")) for x in post.get("params", []) if x.get("name")}
    text = post.get("text")
    if isinstance(text, str) and text:
        names.update(k for k, _ in parse_qsl(text, keep_blank_values=True) if k)
    return sorted(names)


def json_keys(value: dict | list | None) -> str:
    return ", ".join(sorted(value.keys())) if isinstance(value, dict) else "—"


def v15_core_u_is_relative(stage2: str) -> bool:
    match = re.search(r'''var\s+_coreU\s*=\s*(["'])(.*?)\1''', stage2, re.S)
    if not match:
        return False
    raw = match.group(2).replace(r"\/", "/").replace(r"\u0026", "&")
    parsed = urlsplit(raw)
    return not parsed.scheme and raw.startswith("/")


def decode_v15_stage2(html_body: bytes) -> str | None:
    """Decode the page's Latin-1-atob + little-endian xorshift bootstrap payload."""
    text = html_body.decode("utf-8", "replace")
    match = re.search(r"(?is)<script\b[^>]*\bdata-rgz2yf2\s*=\s*['\"]([^'\"]+)", text)
    if not match:
        return None
    try:
        encrypted = base64.b64decode(match.group(1), validate=True)
    except (ValueError, binascii.Error):
        return None
    if len(encrypted) < 5:
        return None

    state = int.from_bytes(encrypted[:4], "little") or 1
    plain = bytearray(len(encrypted) - 4)
    for index, value in enumerate(encrypted[4:]):
        state = (state ^ ((state << 13) & 0xFFFFFFFF)) & 0xFFFFFFFF
        state = (state ^ (state >> 17)) & 0xFFFFFFFF
        state = (state ^ ((state << 5) & 0xFFFFFFFF)) & 0xFFFFFFFF
        plain[index] = value ^ ((state >> 16) & 0xFF)
    return plain.decode("utf-8", "replace")


def extract_redirects(text: str) -> list[str]:
    found = []
    patterns = (
        r"(?is)window\s*\.\s*location(?:\s*\.\s*href)?\s*=\s*['\"]([^'\"]+)",
        r"(?is)location\s*\.\s*href\s*=\s*['\"]([^'\"]+)",
        r"(?is)<meta[^>]+http-equiv=['\"]?refresh['\"]?[^>]+content=['\"][^'\"]*?url\s*=\s*([^'\";]+)",
    )
    for pattern in patterns:
        for match in re.finditer(pattern, text):
            target = html.unescape(match.group(1).strip())
            if target not in found:
                found.append(target)
    return found


def get_entry(entries: list[dict], index: int) -> dict | None:
    return entries[index - 1] if 1 <= index <= len(entries) else None


def report(har_path: Path, har: dict, entries: list[dict], decoded: list[bytes], methods: Counter, statuses: Counter, encodings: Counter, magic_decodes: Counter, kinds: Counter, decode_errors: list[str]) -> str:
    lines: list[str] = []
    log = har.get("log", {})
    pages = log.get("pages", [])
    lines.append("# تدقيق HAR الأصلي: Cimanow-Watch")
    lines.append("")
    lines.append(f"- الملف: `{har_path}` — HAR `{log.get('version', '?')}`، {len(pages)} صفحة و{len(entries)} إدخالًا.")
    if pages:
        page_start = str(pages[0].get("startedDateTime", "غير متاح"))
        lines.append(f"- بداية الصفحة المسجلة داخل HAR: `{page_start}` (كما وردت في الملف).")
        # Use the session's trusted reference date rather than the sandbox clock.
        if page_start[:10] > "2026-10-23":
            lines.append("- تنبيه زمني: timestamp الالتقاط لاحق من تاريخ المراجعة المرجعي 2026-10-23؛ أُورد كما هو دون افتراض صحة ساعة الجهاز.")
    lines.append(f"- فُكّت/قُرئت أجسام الاستجابات الـ{len(entries)} كاملة؛ أخطاء فكّ الضغط: **{len(decode_errors)}**.")
    lines.append("- لم تُدرج قيم cookies أو الرموز أو معاملات query أو روابط الوسائط الموقعة في هذا التقرير.")
    lines.append("")

    lines.append("## جرد الالتقاط كاملًا")
    lines.append("")
    lines.append("- الطرق: " + "; ".join(f"`{k}` {v}" for k, v in methods.most_common()))
    lines.append("- الحالات: " + "; ".join(f"`{k}` {v}" for k, v in sorted(statuses.items(), key=lambda kv: str(kv[0]))))
    lines.append("- Content-Encoding: " + "; ".join(f"`{k}` {v}" for k, v in encodings.most_common()))
    lines.append("- أجسام بقيت مضغوطة داخل HAR وفُكّت هنا: " + "; ".join(f"{k} {v}" for k, v in magic_decodes.most_common()))
    if magic_decodes.get("zstd-base64"):
        lines.append(f"- ملاحظة تمثيل: {magic_decodes['zstd-base64']} أجسام صور zstd كانت Base64 نصيًا رغم غياب `content.encoding=base64`؛ كُشف الغلاف من magic bytes ثم فُكّ.")
    lines.append("- أنواع المحتوى بعد الفحص: " + "; ".join(f"{k} {v}" for k, v in kinds.most_common()))
    if decode_errors:
        lines.append("- تفاصيل أخطاء فك الضغط: " + "; ".join(decode_errors[:8]))
    lines.append("")
    lines.append("ترتيب الأحداث أدناه زمني حسب `startedDateTime`، لا حسب موضع الإدخال في مصفوفة HAR.")
    lines.append("")

    lines.append("## التسلسل الحقيقي: بوابة CimaNow ثم صفحة المشاهدة")
    lines.append("")
    for idx in (728, 726, 723, 722, 721, 720, 704, 624, 607, 590, 573):
        entry = get_entry(entries, idx)
        if not entry:
            continue
        request = entry.get("request", {})
        response = entry.get("response", {})
        url = request.get("url", "")
        text = decoded[idx - 1].decode("utf-8", "replace")
        time = str(entry.get("startedDateTime", ""))[11:23]
        size = len(decoded[idx - 1])
        details = ""
        if idx in (728, 721, 722):
            redirects = [safe_route(x) for x in extract_redirects(text)]
            if redirects:
                details = "؛ تحويل داخل الصفحة إلى " + "، ".join(redirects[:2])
            elif idx == 722 and "http-equiv" in text.lower():
                details = "؛ meta-refresh إلى صفحة redirectingfree"
        elif idx in (720, 704):
            details = "؛ HTML لصفحة blog-post مع سكربتات/بيانات بوابة كبيرة بعد فك Content-Encoding"
        elif idx in (624, 607):
            action = query_values(url, "action")
            fields = ",".join(request_fields(entry)) or "—"
            payload = parse_json_body(decoded[idx - 1])
            details = f"؛ action={action[0] if action else '?'}؛ POST fields={fields}؛ response keys={json_keys(payload)}"
            if idx == 624 and isinstance(payload, dict) and isinstance(payload.get("blob"), str):
                blob_part = payload["blob"].split(".", 1)[0]
                try:
                    raw = base64.urlsafe_b64decode(blob_part + "=" * ((4 - len(blob_part) % 4) % 4))
                    claims = json.loads(raw.decode("utf-8", "replace"))
                    details += f"؛ claims keys={','.join(sorted(claims))} (values hidden)"
                except (ValueError, json.JSONDecodeError):
                    details += "؛ blob موجود لكن لم يُحلّل"
            if idx == 607 and isinstance(payload, dict) and isinstance(payload.get("url"), str):
                details += f"؛ minted target={safe_route(payload['url'])}"
        elif idx == 590:
            attrs = re.search(r"(?is)<script\b[^>]*\bdata-[^=]+=['\"]V15A:[^'\"]+", text)
            stage1 = re.search(r"(?is)<script\b[^>]*\bid=['\"]([^'\"]+)['\"][^>]*\bdata-[^=]+=['\"]([^'\"]+)", text)
            boot = re.search(r"(?is)<script\b[^>]*\bid=['\"]([^'\"]+)['\"][^>]*\bdata-rgz2yf2=['\"]([^'\"]+)", text)
            details = "؛ صفحة Vault من إصدار V15؛ "
            details += f"marker V15A={'نعم' if attrs else 'لا'}"
            if stage1:
                details += f"؛ حقل الحاوية {len(stage1.group(2)):,} حرفًا"
            if boot:
                details += f"؛ بيانات bootstrap الثنائية {len(boot.group(2)):,} حرفًا"
            stage2 = decode_v15_stage2(decoded[idx - 1])
            if stage2:
                markers = [
                    name for name, needle in (
                        ("kx/XHR", "_kxThenRender"),
                        ("AES fallback", "_cnAesRenderFallback"),
                        ("V15 iframe decoder", "__cnBootFrameV15"),
                    ) if needle in stage2
                ]
                if v15_core_u_is_relative(stage2):
                    markers.append("relative _coreU")
                details += f"؛ stage-2 JS المفكوك {len(stage2):,} حرفًا؛ مؤشرات {', '.join(markers) or 'غير معروفة'}"
        elif idx == 573:
            payload = parse_json_body(decoded[idx - 1])
            details = f"؛ action=kx؛ query keys={','.join(sorted(k for k, _ in parse_qsl(urlsplit(url).query)))}؛ handshake JSON keys={json_keys(payload)}"
        lines.append(
            f"- `{time}` HAR #{idx}: `{request.get('method', '?')} {safe_route(url)}` → `{response.get('status', '?')}`، {size:,} بايت مفكوكة{details}."
        )

    lines.append("")
    lines.append("الاستنتاج: التسلسل ليس قفزة مباشرة من `/loadon/` إلى `/watching/`. يوجد redirect داخل JavaScript، تحدّي `href.li` (محاولة 403 منفصلة ثم نجاح لاحق)، redirectingfree ثم blog-post؛ بعدها POST `fbchallenge` ثم `fbverify` إلى `get-link.php`. الاستجابة الثانية تعيد عنوان `/watching/?token=…` المطابق لطلب المشاهدة. لا تُعامل استجابة href.li ذات 403 على أنها تجاوز ناجح.")
    lines.append("")

    lines.append("## فك صفحة المشاهدة وطلبات core.php")
    lines.append("")
    core_events = []
    for idx, entry in enumerate(entries, 1):
        url = entry.get("request", {}).get("url", "")
        if not urlsplit(url).path.lower().endswith("/core.php"):
            continue
        response = entry.get("response", {})
        action = query_values(url, "action")
        action_name = action[0] if action and re.fullmatch(r"[a-z0-9_-]{1,20}", action[0], re.I) else "?"
        payload = parse_json_body(decoded[idx - 1])
        attrs = sorted(set(re.findall(r"(?i)\b(data-[\w-]+)\s*=", decoded[idx - 1].decode("utf-8", "replace"))))
        time = str(entry.get("startedDateTime", ""))[11:23]
        core_events.append((entry.get("startedDateTime", ""), f"`{time}` #{idx}: action `{action_name}`, status `{response.get('status', '?')}`, query keys `{','.join(sorted(k for k, _ in parse_qsl(urlsplit(url).query)))}`, JSON keys `{json_keys(payload)}`, iframe attrs `{','.join(attrs) or '—'}`."))
    for _, line in sorted(core_events):
        lines.append("- " + line)
    lines.append("")
    lines.append("`action=kx` هو handshake السابق لفك AES-GCM في V15؛ جسمه JSON يحوي `sh`, `sid`, `t`, `exp`. استجابات `action=switch` السبع ترجع iframe بصفة `data-v15`، لا URL plaintext. يستعمل كود الصفحة المشغّل نفسه لفك الإطار، لذا يجب الحفاظ على سياق JavaScript/التوكن والـsession عند استخراج التبويبات.")
    lines.append("")

    lines.append("## مسارات التشغيل والتنزيل التي ظهرت في كامل الالتقاط")
    lines.append("")
    provider_rows: list[str] = []
    vk_reported = False
    for idx, entry in enumerate(entries, 1):
        url = entry.get("request", {}).get("url", "")
        host = (urlsplit(url).hostname or "").lower()
        path = urlsplit(url).path.lower()
        response = entry.get("response", {})
        status = response.get("status", "?")
        body = decoded[idx - 1]
        parsed = parse_json_body(body)

        if host == "player.forafile.com" and path.endswith("/api/resolve") and isinstance(parsed, dict):
            qualities = parsed.get("qualities")
            if isinstance(qualities, list):
                labels = [str(x.get("name", "?")) for x in qualities if isinstance(x, dict)]
                provider_rows.append(f"- Forafile (`#{idx}`): `/api/resolve?data=…` JSON يعيد {len(labels)} جودات: `{', '.join(labels)}`؛ كل عنصر يحوي `name`, `url`, `filename` (قيم URL مخفية).")
        elif host == "filesunny-play.com" and path.endswith("/api/stream") and isinstance(parsed, dict):
            data = parsed.get("data")
            nested = sorted(data.keys()) if isinstance(data, dict) else []
            provider_rows.append(f"- FileSunny (`#{idx}`): `/api/stream?s=…` يعيد غلاف `data` بمفاتيح `{', '.join(nested)}`؛ بعده سُجل master وvariant playlists وشرائح HLS.")
        elif host in ("api.vkvideo.ru", "api.vk.ru") and isinstance(parsed, dict) and not vk_reported:
            vk_response = parsed.get("response")
            video = (vk_response.get("current_video") or vk_response.get("video")) if isinstance(vk_response, dict) else None
            if isinstance(video, dict):
                files = video.get("files")
                file_keys = sorted(files.keys()) if isinstance(files, dict) else []
                if file_keys:
                    provider_rows.append(f"- VK Video (`#{idx}`): كائن الفيديو يعرض مفاتيح stream `{', '.join(file_keys)}` (تتضمن HLS/DASH حسب الرد)؛ لم تُطبع الروابط الموقعة.")
                    vk_reported = True
        elif "/api/videos/" in path and path.endswith("/embed/details") and isinstance(parsed, dict):
            provider_rows.append(f"- Byse (`#{idx}`): `/api/videos/<code>/embed/details` JSON keys `{', '.join(sorted(parsed.keys()))}`؛ سجل HAR أيضًا settings وطلبات تشغيل لاحقة.")

    # OK.ru's MP4/HLS inventory is embedded in its captured data-options object.
    ok_summary = None
    for idx, entry in enumerate(entries, 1):
        url = entry.get("request", {}).get("url", "")
        if (urlsplit(url).hostname or "").lower() not in ("ok.ru", "www.ok.ru") or "videoembed" not in urlsplit(url).path:
            continue
        text = decoded[idx - 1].decode("utf-8", "replace")
        match = re.search(r"(?is)data-options=['\"]([^'\"]+)['\"]", text)
        if not match:
            continue
        try:
            options = json.loads(html.unescape(match.group(1)))
            flash = options.get("flashvars", {})
            metadata = flash.get("metadata", {})
            if isinstance(metadata, str):
                metadata = json.loads(metadata)
            if isinstance(metadata, dict):
                videos = metadata.get("videos", [])
                labels = [str(v.get("name", "?")) for v in videos if isinstance(v, dict)]
                ok_summary = f"- Ok.ru (`#{idx}`): `data-options → flashvars.metadata` يحوي {len(labels)} جودات ({', '.join(labels)}) وحقول HLS/DASH/metadata؛ دليل واضح على مسار مباشر متعدد الجودة."
                break
        except (ValueError, json.JSONDecodeError, TypeError):
            continue
    if ok_summary:
        provider_rows.append(ok_summary)

    # Count every captured HLS playlist and successful/empty direct MP4 attempt.
    playlist_rows = []
    for idx, entry in enumerate(entries, 1):
        body = decoded[idx - 1]
        if not body.lstrip(b"\xef\xbb\xbf \t\r\n").startswith(b"#EXTM3U"):
            continue
        text = body.decode("utf-8", "replace")
        lines_hls = [line.strip() for line in text.splitlines() if line.strip()]
        stream_count = sum(line.startswith("#EXT-X-STREAM-INF:") for line in lines_hls)
        uri_hosts = Counter()
        for line in lines_hls:
            if line.startswith("http://") or line.startswith("https://"):
                h = (urlsplit(line).hostname or "").lower()
                if h:
                    uri_hosts[h] += 1
        playlist_rows.append(
            f"- HLS `{safe_route(entry.get('request', {}).get('url', ''))}` (`#{idx}`, HTTP {entry.get('response', {}).get('status', '?')}): {len(lines_hls):,} سطرًا، {stream_count} تعريفات stream؛ hosts الشرائح {', '.join(f'{h}×{n}' for h, n in uri_hosts.most_common(3)) or 'relative'} ."
        )

    lines.extend(provider_rows)
    if playlist_rows:
        lines.extend(playlist_rows[:12])
        if len(playlist_rows) > 12:
            lines.append(f"- توجد {len(playlist_rows) - 12} قوائم HLS إضافية في الإدخالات المتبقية.")
    no_response_mp4 = [
        idx for idx, entry in enumerate(entries, 1)
        if urlsplit(entry.get("request", {}).get("url", "")).path.lower().endswith(".mp4")
        and entry.get("response", {}).get("status") in (0, "0")
    ]
    if no_response_mp4:
        lines.append(f"- محاولات MP4 بلا استجابة HTTP مسجلة: {len(no_response_mp4)} (status 0؛ لا تثبت نجاح التشغيل ولا فشله).")
    lines.append("")
    lines.append("الاستنتاج الاستخراجي: مسار Forafile موثّق كـresolver JSON لأربع جودات، وFileSunny وUqload يقدّمان قوائم HLS فعلية، بينما VK وOk.ru يقدّمان metadata/ملفات متعددة الجودة. طلبات worldcdn MP4 في هذا HAR حالتها `0`؛ لا يجوز اعتبارها تشغيلًا ناجحًا. روابط التوقيع والسلاسل الزمنية بقيت محجوبة.")
    lines.append("")
    lines.append("## أثر التحليل على كود CimaNow")
    lines.append("")
    lines.append("تُظهر صفحة V15 سلوكًا لا يظهر من فهرس الطلبات وحده: `atob()` يقرأ bytes ثنائية، ويُحمّل stage-2 عبر `Blob`/`URL.createObjectURL`، ثم يرسل XHR بعنوان `_coreU` نسبي إلى `core.php?action=kx` قبل كتابة HTML المفكوك. مسار Rhino السابق كان يعيد binary كـUTF-8، لا يحاكي Blob URL، ولا يجيب عن XHR؛ لذلك لا يصل إلى DOM قابل للاستخراج. عولجت هذه النقاط في `CimaNowCrypto`، وربط `CimaNowExtractors` طلب handshake بنفس HTTP session بعد حله على أصل صفحة المشاهدة، مع تقييده إلى المسار وحقول kx المتوقعة. أضيف اختبار fixture يشفّر bootstrap ببايتات أعلى من ASCII ويتحقق من Blob/XHR والـiframe المستخرج.")
    lines.append("")
    lines.append("لم تُستخدم HAR نفسها كـfixture أو تضمينها في Git. الملف الأصلي يبقى محليًا في `google_drive/Cimanow-Watch.har`، والتقرير لا يحتوي قيم cookies أو tokens أو روابط موقعة.")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("har", nargs="?", default="google_drive/Cimanow-Watch.har", type=Path)
    parser.add_argument("--report", type=Path, help="write the redacted Markdown report to this path")
    args = parser.parse_args()

    with args.har.open("r", encoding="utf-8") as stream:
        har = json.load(stream)
    entries = har.get("log", {}).get("entries", [])
    zstd = ZstdDecoder()
    decoded: list[bytes] = []
    methods: Counter = Counter()
    statuses: Counter = Counter()
    encodings: Counter = Counter()
    magic_decodes: Counter = Counter()
    kinds: Counter = Counter()
    errors: list[str] = []

    for idx, entry in enumerate(entries, 1):
        request = entry.get("request", {})
        response = entry.get("response", {})
        methods[str(request.get("method", "?"))] += 1
        statuses[str(response.get("status", "?"))] += 1
        headers = header_map(response.get("headers", []))
        encodings[headers.get("content-encoding", "identity") or "identity"] += 1
        try:
            body, decode_kind = decode_response(entry, zstd)
        except Exception as exc:  # continue the complete audit and report each failed entry
            errors.append(f"#{idx}:{type(exc).__name__}:{str(exc)[:100]}")
            body, decode_kind = b"", "error"
        decoded.append(body)
        if decode_kind in ("zstd", "zstd-base64", "gzip", "deflate", "deflate-raw", "brotli"):
            magic_decodes[decode_kind] += 1
        kinds[body_kind(body, mime_type(entry))] += 1

    output = report(args.har, har, entries, decoded, methods, statuses, encodings, magic_decodes, kinds, errors)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(output, encoding="utf-8")
    print(output)
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
