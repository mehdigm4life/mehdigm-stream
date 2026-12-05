#!/usr/bin/env python3
"""One-shot, redacted probe of CartoonAnime's session/challenge endpoint.

This is a diagnostic request only: no retries, attestation, session creation,
content retrieval, or response secrets are printed.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

API_URL = "https://base-v16.apps-anime.com/session/challenge"
MAX_RESPONSE_BYTES = 32 * 1024


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> None:
        return None


def kotlin_constant(source: str, name: str) -> str:
    match = re.search(rf'\bprivate\s+val\s+{re.escape(name)}\s*=\s*"([^"]+)"', source)
    if match is None:
        raise RuntimeError(f"Could not read Kotlin constant: {name}")
    return match.group(1)


def read_protocol_constants() -> tuple[str, str, str]:
    root = Path(__file__).resolve().parents[2]
    source_path = root / "CartoonAnime/src/main/kotlin/com/cartoonanime/CartoonAnime.kt"
    source = source_path.read_text(encoding="utf-8")
    secret = kotlin_constant(source, "hmacSecret")
    app_version = kotlin_constant(source, "appVersion")
    ua_match = re.search(
        r'\bprivate\s+val\s+ua\s*=\s*((?:"[^"]*"\s*\+?\s*)+)',
        source,
        re.MULTILINE,
    )
    if ua_match is None:
        raise RuntimeError("Could not read Kotlin User-Agent")
    user_agent = "".join(re.findall(r'"([^"]*)"', ua_match.group(1)))
    if not user_agent:
        raise RuntimeError("Kotlin User-Agent is empty")
    return secret, app_version, user_agent


def safe_header(headers: Any, name: str, allowed: str, limit: int = 120) -> str:
    value = headers.get(name, "") if headers is not None else ""
    value = str(value).strip()
    if not value:
        return "none"
    if re.fullmatch(allowed, value[:limit]):
        return value[:limit]
    return "present_unparsed"


def classify(status: int, body: bytes, cf_mitigated: str) -> tuple[str, str]:
    text = body.decode("utf-8", errors="replace")
    lowered = text.lower()
    challenge_present = "unknown"

    if status == 403 and (
        "attention required" in lowered
        or "cloudflare" in lowered
        or cf_mitigated.lower() == "challenge"
    ):
        classification = "cloudflare_edge_block_or_challenge"
    elif status == 429:
        classification = "rate_limited"
    elif 500 <= status <= 599:
        classification = "remote_server_error"
    elif 200 <= status <= 299:
        classification = "session_challenge_api_reached"
        try:
            payload = json.loads(text)
            challenge_present = str(bool(payload.get("challenge"))).lower() if isinstance(payload, dict) else "unknown"
        except (json.JSONDecodeError, UnicodeDecodeError):
            challenge_present = "unknown"
    elif status == 403:
        classification = "forbidden_or_policy_block"
    elif 300 <= status <= 399:
        classification = "redirect_not_followed"
    else:
        classification = "http_error"

    return classification, challenge_present


def escape_workflow_command(value: str) -> str:
    return value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A").replace("::", "%3A%3A")


def publish_result(result: str, fields: dict[str, str]) -> None:
    print(result, flush=True)
    print(f"::notice title=CartoonAnime live probe::{escape_workflow_command(result)}", flush=True)

    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        rows = "\n".join(f"| `{key}` | `{value}` |" for key, value in fields.items())
        with Path(summary_path).open("a", encoding="utf-8") as summary:
            summary.write("## CartoonAnime API probe\n\n| Field | Result |\n|---|---|\n")
            summary.write(rows + "\n\n")
            summary.write("One request was sent; response body, challenge, IID, HMAC, and auth headers were not printed.\n")


def main() -> int:
    try:
        secret, app_version, user_agent = read_protocol_constants()
    except Exception as error:
        message = f"probe=configuration_error type={type(error).__name__}"
        publish_result(message, {"result": "configuration_error", "error_type": type(error).__name__})
        return 1

    timestamp = str(int(time.time()))
    nonce = secrets.token_hex(8)
    iid = secrets.token_hex(16)
    signature = hmac.new(
        secret.encode("utf-8"),
        f"{timestamp}:{nonce}".encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    request_body = json.dumps({"iid": iid}, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        API_URL,
        data=request_body,
        headers={
            "X-AUTH-TS": timestamp,
            "X-AUTH-NON": nonce,
            "X-AUTH-SIG": signature,
            "X-App-Version": app_version,
            "Accept": "application/json",
            "Content-Type": "application/json; charset=utf-8",
            "User-Agent": user_agent,
        },
        method="POST",
    )
    opener = urllib.request.build_opener(NoRedirectHandler)

    try:
        response = opener.open(request, timeout=15)
        status = response.status
        response_headers = response.headers
        body = response.read(MAX_RESPONSE_BYTES + 1)
        response.close()
    except urllib.error.HTTPError as error:
        status = error.code
        response_headers = error.headers
        body = error.read(MAX_RESPONSE_BYTES + 1)
        error.close()
    except Exception as error:
        error_type = type(error).__name__
        reason_type = type(getattr(error, "reason", None)).__name__
        result = f"probe=network_error failure_type={error_type} reason_type={reason_type}"
        publish_result(result, {"result": "network_error", "failure_type": error_type, "reason_type": reason_type})
        return 1

    server = safe_header(response_headers, "Server", r"[A-Za-z0-9._ -]{1,120}")
    content_type = safe_header(response_headers, "Content-Type", r"[A-Za-z0-9._;/= +:-]{1,120}")
    cf_ray = safe_header(response_headers, "CF-Ray", r"[A-Za-z0-9-]{1,120}")
    cf_mitigated = safe_header(response_headers, "CF-Mitigated", r"[A-Za-z0-9._-]{1,120}")
    retry_after = safe_header(response_headers, "Retry-After", r"[A-Za-z0-9,: -]{1,120}")
    classification, challenge_present = classify(status, body[:MAX_RESPONSE_BYTES], cf_mitigated)
    fields = {
        "status": str(status),
        "classification": classification,
        "server": server,
        "content_type": content_type,
        "cf_ray": cf_ray,
        "cf_mitigated": cf_mitigated,
        "retry_after": retry_after,
        "response_bytes_read": str(min(len(body), MAX_RESPONSE_BYTES)),
        "response_truncated": str(len(body) > MAX_RESPONSE_BYTES).lower(),
        "challenge_present": challenge_present,
    }
    result = "probe=session_challenge " + " ".join(f"{key}={value}" for key, value in fields.items())
    publish_result(result, fields)
    return 0


if __name__ == "__main__":
    sys.exit(main())
