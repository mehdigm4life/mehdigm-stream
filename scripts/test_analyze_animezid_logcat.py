import json
import unittest

from scripts.analyze_animezid_logcat import analyze_logcat, format_report


class AnimezidLogcatAnalyzerTest(unittest.TestCase):
    def sample_logcat(self):
        return "\n".join([
            "Animezid I playback.load.start casting=false",
            "Animezid I playback.watch.fetch.finish http=200",
            "Animezid I playback.play.fetch.finish http=200 bootstrap=true",
            "Animezid I playback.session.create.request host=animezid.org auth=proof cookie_header_present=true cookie_header_count=2 origin_animezid=true referer_animezid=true warm_present=false rotation=0",
            "Animezid I playback.session.create.response attempt=1 http=403 decoded=false mime=text/html server=cloudflare cf_mitigated=absent cf_gate_signal=true api_error=challenge body_chars=4096 request_cookie=private-cookie",
            "Animezid I playback.session.create.response attempt=2 http=403 decoded=false mime=text/html server=cloudflare cf_mitigated=absent cf_gate_signal=true api_error=challenge body_chars=4096",
            "Animezid I playback.session.create.response attempt=3 http=403 decoded=false mime=text/html server=cloudflare cf_mitigated=absent cf_gate_signal=true api_error=challenge body_chars=4096",
            "Animezid I playback.session.create.failure attempts=3",
            "Animezid I playback.legacy.start candidates=0",
            "Animezid I playback.load.finish result=false sources=0 links=0 duration_ms=5974 url=https://animezid.org/play.php?vid=private-id&token=private-signed-token",
        ])

    def test_finds_session_creation_403_and_stops_at_correct_stage(self):
        report = analyze_logcat(self.sample_logcat())
        self.assertEqual(report["watch_http"], 200)
        self.assertEqual(report["play_http"], 200)
        self.assertTrue(report["play_bootstrap"])
        self.assertEqual(report["session_request"]["auth_mode"], "proof")
        self.assertTrue(report["session_request"]["cookie_header_present"])
        self.assertEqual([item["http"] for item in report["session_create_responses"]], [403, 403, 403])
        self.assertEqual(report["session_create_responses"][0]["mime"], "text/html")
        self.assertEqual(report["session_create_responses"][0]["server"], "cloudflare")
        self.assertTrue(report["session_create_responses"][0]["cf_gate_signal"])
        self.assertEqual(report["session_create_responses"][0]["api_error"], "challenge")
        self.assertIn("mime=text/html", format_report(report))
        self.assertEqual(report["failure_stage"], "session_create_http_rejection")
        self.assertEqual(report["legacy_candidates"], 0)
        self.assertEqual(report["load"]["links"], 0)

    def test_successful_retry_does_not_mislabel_an_earlier_403_as_final_failure(self):
        logcat = "\n".join([
            "Animezid I playback.session.create.response attempt=1 http=403 decoded=false mime=text/html server=cloudflare cf_mitigated=absent cf_gate_signal=true api_error=challenge body_chars=500",
            "Animezid I playback.session.create.response attempt=2 http=201 decoded=true mime=application/json server=cloudflare cf_mitigated=absent cf_gate_signal=false api_error=not_checked body_chars=200",
            "Animezid I playback.session.create.finish sources=2 types={embedded_web=2}",
            "Animezid I playback.load.finish result=false sources=2 links=0 duration_ms=8000",
        ])
        report = analyze_logcat(logcat)
        self.assertEqual(report["failure_stage"], "source_resolution_or_extraction")
        self.assertEqual(report["session_sources"], 2)
        self.assertIn("playback session sources: 2", format_report(report))

    def test_report_does_not_copy_urls_tokens_or_cookie_values(self):
        report = analyze_logcat(self.sample_logcat())
        serialized = json.dumps(report)
        rendered = format_report(report)
        for secret in ("private-cookie", "private-id", "private-signed-token", "https://animezid.org"):
            self.assertNotIn(secret, serialized)
            self.assertNotIn(secret, rendered)

    def test_untrusted_response_fields_are_reduced_to_safe_labels(self):
        logcat = "Animezid I playback.session.create.response attempt=1 http=403 decoded=false mime=text/html%0aCookie=secret server=cloudflare%0dtoken=secret cf_mitigated=challenge%0aCookie=secret cf_gate_signal=maybe api_error=private-token body_chars=40"
        report = analyze_logcat(logcat)
        response = report["session_create_responses"][0]
        self.assertEqual(response["mime"], "unknown")
        self.assertEqual(response["server"], "unknown")
        self.assertEqual(response["cf_mitigated"], "unknown")
        self.assertIsNone(response["cf_gate_signal"])
        self.assertEqual(response["api_error"], "unknown")
        self.assertNotIn("secret", format_report(report))

    def test_old_logcat_without_response_metadata_remains_useful(self):
        logcat = "\n".join([
            "Animezid I playback.session.create.response attempt=1 http=403 decoded=false",
            "Animezid I playback.session.create.failure attempts=1",
            "Animezid I playback.load.finish result=false sources=0 links=0 duration_ms=600",
        ])
        report = analyze_logcat(logcat)
        self.assertEqual(report["failure_stage"], "session_create_http_rejection")
        self.assertEqual(report["session_create_responses"][0]["server"], "unknown")
        self.assertEqual(report["load"]["duration_ms"], 600)

    def test_ignores_unrelated_app_log_lines(self):
        report = analyze_logcat("AndroidRuntime E Crash: private-token\nOtherPlugin I playback.load.finish result=true")
        self.assertEqual(report["animezid_events"], 0)
        self.assertEqual(format_report(report), "No Animezid playback diagnostics found in this logcat.\n")


if __name__ == "__main__":
    unittest.main()
