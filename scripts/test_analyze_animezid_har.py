import json
import unittest
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from scripts.analyze_animezid_har import analyze_har, format_report, safe_route  # noqa: E402


class AnimezidHarAnalyzerTest(unittest.TestCase):
    @staticmethod
    def entry(url, method="GET", status=200, mime="text/html", body="", headers=None, request_headers=None):
        return {
            "request": {
                "method": method,
                "url": url,
                "headers": request_headers or [],
                "postData": {"mimeType": "application/json", "text": "{}"} if method == "POST" else {},
            },
            "response": {
                "status": status,
                "headers": headers or [],
                "content": {"mimeType": mime, "size": len(body.encode()), "text": body},
            },
            "time": 12.5,
        }

    def sample_har(self):
        play_html = (
            '<div data-pb-a="private-sealed-a" data-pb-b="private-sealed-b" '
            'data-playback-create-url="/web-playback/sessions" data-video-uniq="private-video"></div>'
        )
        session = json.dumps({
            "session_id": "private-session-id",
            "sources": [
                {"id": "private-embed-source", "provider": "StreamRuby", "type": "embedded_web"},
                {"id": "private-download-source", "provider": "Multi quality", "type": "download", "quality": "1080"},
            ],
        })
        resolve = json.dumps({"launch_url": "https://animezid.org/web-playback/launch/private-signed-launch"})
        challenge_html = '<html><iframe src="https://challenges.cloudflare.com/turnstile/x"></iframe><div class="cf-turnstile"></div></html>'
        return {"log": {"version": "1.2", "entries": [
            self.entry(
                "https://animezid.org/watch.php?vid=private-video-id",
                headers=[{"name": "Server", "value": "cloudflare"}],
                request_headers=[{"name": "Cookie", "value": "PHPSESSID=private-cookie-value"}],
            ),
            self.entry("https://animezid.org/play.php?vid=private-video-id", body=play_html),
            self.entry(
                "https://animezid.org/web-playback/sessions",
                method="POST",
                status=201,
                mime="application/json",
                body=session,
                request_headers=[{"name": "X-Playback-Proof", "value": "private-proof-value"}],
            ),
            self.entry(
                "https://animezid.org/web-playback/sessions/private-session-id/sources/private-embed-source/resolve",
                method="POST",
                status=201,
                mime="application/json",
                body=resolve,
            ),
            self.entry(
                "https://animezid.org/web-playback/launch/private-signed-launch",
                status=302,
                mime="text/html",
                body="",
                headers=[{"name": "Location", "value": "https://rubyvidhub.com/e/private-video?token=private-signed-token"}],
            ),
            self.entry(
                "https://rubyvidhub.com/e/private-video?token=private-signed-token",
                status=301,
                body="",
                headers=[{"name": "Location", "value": "https://rotating.example/e/private-video?signature=private-redirect-signature"}],
            ),
            self.entry("https://rotating.example/e/private-video?token=private-signed-token", body=challenge_html),
            self.entry(
                "https://challenges.cloudflare.com/turnstile/v0/api.js?render=private-key",
                mime="application/javascript",
                body="var asset = 'cf-turnstile https://challenges.cloudflare.com/turnstile/api.js';",
            ),
        ]}}

    def test_safe_route_redacts_opaque_ids_and_omits_query_values(self):
        route = safe_route(
            "https://animezid.org/web-playback/sessions/wps_PRIVATESESSIONID123/sources/src_PRIVATESOURCEID123/resolve?token=private-signed-token"
        )
        self.assertEqual(route, "/web-playback/sessions/<id>/sources/<id>/resolve")
        self.assertNotIn("PRIVATE", route)
        self.assertNotIn("private-signed-token", route)

    def test_full_report_counts_sources_resolves_and_cloudflare_evidence(self):
        report = analyze_har(self.sample_har())
        self.assertEqual(report["entry_count"], 8)
        self.assertEqual(report["animezid"]["source_summary"]["source_count"], 2)
        self.assertEqual(
            report["animezid"]["source_summary"]["type_counts"],
            {"embedded_web": 1, "download": 1},
        )
        self.assertEqual(len(report["animezid"]["resolved_sources"]), 1)
        self.assertEqual(report["animezid"]["resolved_sources"][0]["provider"], "StreamRuby")
        self.assertEqual(report["animezid"]["resolved_sources"][0]["redirect_host"], "rubyvidhub.com")
        self.assertTrue(any(
            item["from_host"] == "rubyvidhub.com" and item["to_host"] == "rotating.example"
            for item in report["redirects"]
        ))
        self.assertEqual(report["cloudflare"]["animezid_site_challenge_count"], 0)
        self.assertEqual(len(report["cloudflare"]["turnstile_integration_pages"]), 1)

    def test_report_never_prints_cookie_proof_ids_or_signed_query_values(self):
        report = analyze_har(self.sample_har())
        rendered = format_report(report)
        serialized = json.dumps(report)
        for secret in (
            "private-cookie-value",
            "private-proof-value",
            "private-session-id",
            "private-embed-source",
            "private-download-source",
            "private-signed-launch",
            "private-signed-token",
            "private-redirect-signature",
            "private-video-id",
            "private-key",
        ):
            self.assertNotIn(secret, rendered)
            self.assertNotIn(secret, serialized)
        self.assertIn("Multi quality [download]", rendered)
        self.assertIn("StreamRuby [embedded_web]", rendered)

    def test_cloudflare_cdn_assets_are_not_mistaken_for_site_challenge(self):
        report = analyze_har(self.sample_har())
        self.assertEqual(report["animezid"]["watch_pages"][0]["strong_cloudflare_challenge"], False)
        self.assertEqual(report["animezid"]["play_pages"][0]["strong_cloudflare_challenge"], False)

    def test_counts_strong_challenges_on_supported_animezid_domains(self):
        document = self.sample_har()
        document["log"]["entries"].append(self.entry(
            "https://animezid.cam/watch.php?vid=private-video-id",
            status=403,
            body="<title>Just a moment...</title>Cloudflare",
        ))
        report = analyze_har(document)
        self.assertEqual(report["animezid"]["strong_cloudflare_challenge_count"], 1)
        self.assertEqual(report["cloudflare"]["animezid_site_challenge_count"], 1)

    def test_rejects_non_har_shape(self):
        with self.assertRaises(ValueError):
            analyze_har({"entries": []})


if __name__ == "__main__":
    unittest.main()
