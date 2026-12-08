#!/usr/bin/env python3
"""Summarize Animezid playback diagnostics from logcat without printing raw log fields.

Only numeric statuses/counts, booleans, and fixed allow-listed labels are returned. URLs,
cookies, tokens, provider data, and arbitrary response text are never copied into the report.

Usage:
  python3 scripts/analyze_animezid_logcat.py /path/to/logcat.txt
  python3 scripts/analyze_animezid_logcat.py /path/to/logcat.txt --json report.json
"""
from __future__ import annotations

import argparse
import json
import re
from pathlib import Path
from typing import Any

EVENT_RE = re.compile(r"\bAnimezid\s+I\s+playback\.([a-z0-9._-]+)(?:\s+(.*))?$", re.IGNORECASE)
FIELD_RE = re.compile(r"([a-z][a-z0-9_]*)=([^\s]+)", re.IGNORECASE)
MIME_RE = re.compile(r"[a-z0-9.+_-]+/[a-z0-9.+_-]+")


def _fields(raw: str) -> dict[str, str]:
    return {match.group(1).lower(): match.group(2) for match in FIELD_RE.finditer(raw)}


def _integer(values: dict[str, str], key: str) -> int | None:
    try:
        return int(values[key])
    except (KeyError, TypeError, ValueError):
        return None


def _boolean(values: dict[str, str], key: str) -> bool | None:
    value = values.get(key, "").lower()
    if value == "true":
        return True
    if value == "false":
        return False
    return None


def analyze_logcat(text: str) -> dict[str, Any]:
    result: dict[str, Any] = {
        "animezid_events": 0,
        "watch_http": None,
        "play_http": None,
        "play_bootstrap": None,
        "session_request": None,
        "session_create_responses": [],
        "session_create_failed": False,
        "session_sources": None,
        "legacy_candidates": None,
        "load": None,
        "failure_stage": "unknown",
    }

    for line in text.splitlines():
        match = EVENT_RE.search(line.strip())
        if not match:
            continue
        event = match.group(1).lower()
        values = _fields(match.group(2) or "")
        result["animezid_events"] += 1

        if event == "watch.fetch.finish":
            result["watch_http"] = _integer(values, "http")
        elif event == "play.fetch.finish":
            result["play_http"] = _integer(values, "http")
            result["play_bootstrap"] = _boolean(values, "bootstrap")
        elif event == "session.create.request":
            auth = values.get("auth", "").lower()
            result["session_request"] = {
                "auth_mode": auth if auth in {"csrf", "proof", "missing"} else "unknown",
                "cookie_header_present": _boolean(values, "cookie_header_present"),
                "cookie_header_count": _integer(values, "cookie_header_count"),
                "origin_is_animezid": _boolean(values, "origin_animezid"),
                "referer_is_animezid": _boolean(values, "referer_animezid"),
                "warm_header_present": _boolean(values, "warm_present"),
                "rotation": _integer(values, "rotation"),
            }
        elif event == "session.create.response":
            result["session_create_responses"].append({
                "attempt": _integer(values, "attempt"),
                "http": _integer(values, "http"),
                "decoded": _boolean(values, "decoded"),
                "mime": _safe_mime(values.get("mime")),
                "server": _allowlisted(values.get("server"), {"cloudflare", "other", "absent"}),
                "cf_mitigated": _allowlisted(values.get("cf_mitigated"), {"challenge", "other", "absent"}),
                "cf_gate_signal": _boolean(values, "cf_gate_signal"),
                "api_error": _allowlisted(
                    values.get("api_error"),
                    {"empty", "challenge", "proof_rejected", "csrf_rejected", "rate_limited", "unauthorized", "forbidden", "unclassified", "not_checked"},
                ),
                "body_chars": _integer(values, "body_chars"),
            })
        elif event == "session.create.failure":
            result["session_create_failed"] = True
        elif event == "session.create.finish":
            result["session_sources"] = _integer(values, "sources")
        elif event == "legacy.start":
            result["legacy_candidates"] = _integer(values, "candidates")
        elif event == "load.finish":
            result["load"] = {
                "result": _boolean(values, "result"),
                "sources": _integer(values, "sources"),
                "links": _integer(values, "links"),
                "duration_ms": _integer(values, "duration_ms"),
            }

    statuses = [item["http"] for item in result["session_create_responses"] if item["http"] is not None]
    last_status = statuses[-1] if statuses else None
    if last_status is not None and last_status >= 400:
        result["failure_stage"] = "session_create_http_rejection"
    elif result["session_create_failed"]:
        result["failure_stage"] = "session_create"
    elif result["session_sources"] == 0:
        result["failure_stage"] = "session_created_no_sources"
    elif result["session_sources"] is not None and result["load"] and result["load"]["result"] is False:
        result["failure_stage"] = "source_resolution_or_extraction"
    elif result["load"] and result["load"]["result"] is True:
        result["failure_stage"] = "links_emitted"
    return result


def _allowlisted(value: str | None, allowed: set[str]) -> str:
    normalized = (value or "").lower()
    return normalized if normalized in allowed else "unknown"


def _safe_mime(value: str | None) -> str:
    normalized = (value or "").lower()
    return normalized if len(normalized) <= 80 and MIME_RE.fullmatch(normalized) is not None else "unknown"


def format_report(report: dict[str, Any]) -> str:
    if report["animezid_events"] == 0:
        return "No Animezid playback diagnostics found in this logcat.\n"

    lines = ["Animezid playback logcat diagnosis:"]
    if report["watch_http"] is not None:
        lines.append(f"  watch page HTTP: {report['watch_http']}")
    if report["play_http"] is not None:
        lines.append(
            f"  play page HTTP: {report['play_http']} (bootstrap={report['play_bootstrap']})"
        )
    request = report["session_request"]
    if request is not None:
        lines.append(
            "  session request profile: "
            f"auth={request['auth_mode']} cookie_header_present={request['cookie_header_present']} "
            f"cookie_header_count={request['cookie_header_count']} origin_ok={request['origin_is_animezid']} "
            f"referer_ok={request['referer_is_animezid']} warm={request['warm_header_present']} "
            f"rotation={request['rotation']}"
        )
    if report["session_create_responses"]:
        statuses = ", ".join(
            f"attempt {item['attempt'] or '?'}: HTTP {item['http'] or '?'}"
            for item in report["session_create_responses"]
        )
        lines.append(f"  session create: {statuses}")
        latest = report["session_create_responses"][-1]
        if latest["cf_gate_signal"] is not None:
            lines.append(
                "  response classification: "
                f"mime={latest['mime']} server={latest['server']} "
                f"cf_mitigated={latest['cf_mitigated']} cf_gate_signal={latest['cf_gate_signal']} "
                f"api_error={latest['api_error']}"
            )
    if report["session_sources"] is not None:
        lines.append(f"  playback session sources: {report['session_sources']}")
    if report["legacy_candidates"] is not None:
        lines.append(f"  legacy embed candidates: {report['legacy_candidates']}")
    if report["load"] is not None:
        load = report["load"]
        lines.append(
            f"  final load: result={load['result']} sources={load['sources']} "
            f"links={load['links']} duration_ms={load['duration_ms']}"
        )
    lines.append(f"  failure boundary: {report['failure_stage']}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logcat", type=Path, help="local logcat capture")
    parser.add_argument("--json", dest="json_path", type=Path, help="write a safe structured report")
    args = parser.parse_args(argv)

    try:
        text = args.logcat.read_text(encoding="utf-8", errors="replace")
    except OSError as error:
        parser.error(f"could not read logcat: {error.__class__.__name__}")
    report = analyze_logcat(text)
    if args.json_path:
        args.json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(format_report(report), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
