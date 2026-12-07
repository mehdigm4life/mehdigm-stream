import gzip
import unittest

from a4sl_live_diagnostic import (
    ProbeResult,
    _status_summary,
    _vnx_html_rejection,
    canonical_vnx_url,
    decode_body,
    extract_vnx_media_candidates,
    normalize_play_url,
    target_kind,
)
from a4sl_live_smoke import a4sl_endpoint


class A4slDiagnosticHelperTest(unittest.TestCase):
    def test_a4sl_endpoint_uses_exact_value_one_switch_and_replaces_old_value(self):
        self.assertEqual(
            "https://4k.qqv2tio.shop/episode/example/?foo=bar&a4sl_media=1",
            a4sl_endpoint(
                "https://4k.qqv2tio.shop/episode/example/?foo=bar&a4sl_media=0#autoplay"
            ),
        )

    def test_vnx_target_summary_keeps_server_number_but_not_episode_path(self):
        host, kind = target_kind(
            "https://4k.qqv2tio.shop/Anime4up-S4/mal/64459/12/sub/?token=private-value"
        )
        self.assertEqual(host, "4k.qqv2tio.shop")
        self.assertEqual(kind, "VNX-S4")
        self.assertNotIn("64459", kind)
        self.assertNotIn("private-value", kind)

    def test_provider_target_summary_does_not_include_link_id_or_query(self):
        host, kind = target_kind("https://megamax.me/iframe/private-id?token=private-value")
        self.assertEqual(host, "megamax.me")
        self.assertEqual(kind, "MegaMax")

    def test_status_summary_never_prints_signed_play_url(self):
        secret_url = "https://cdn1.friwduh.shop/?token=do-not-log-this"
        result = ProbeResult(
            kind="watch",
            index=1,
            status=200,
            content_type="application/json",
            outcome="play",
            target_host="cdn1.friwduh.shop",
            target_type="VNX-CDN",
            play_url=secret_url,
        )
        summary = _status_summary([result])
        self.assertIn("HTTP 200 play: 1", summary)
        self.assertIn("cdn1.friwduh.shop/VNX-CDN", summary)
        self.assertNotIn("do-not-log-this", summary)
        self.assertNotIn("token=", summary)

    def test_gzip_response_body_is_decoded(self):
        self.assertEqual(decode_body(gzip.compress(b'{"play":"ok"}'), "gzip"), b'{"play":"ok"}')

    def test_legacy_vnx_host_is_rebased_to_the_plugin_mirror(self):
        self.assertEqual(
            canonical_vnx_url("https://4x.c1oiijc.shop/Anime4up-S1/mal/secret/12/sub/?token=secret"),
            "https://4j.qmeh2db.shop/Anime4up-S1/mal/secret/12/sub/?token=secret",
        )
        self.assertIsNone(canonical_vnx_url("https://attacker.example/Anime4up-S1/player/"))

    def test_vnx_html_gate_matches_the_app_validator(self):
        self.assertIsNone(_vnx_html_rejection(200, "x" * 510 + "let streamUrl = 'https://cdn.example/'"))
        self.assertEqual(_vnx_html_rejection(200, "x" * 510 + "let streamurl = 'wrong-case'"), "player-markers-missing")
        self.assertEqual(_vnx_html_rejection(503, "short error"), "cloudflare-challenge")

    def test_extracts_primary_and_backup_vnx_playlist_urls_without_logging_them(self):
        html = (
            "x" * 510
            + "let streamUrl = 'https://cdn1.friwduh.shop/?token=private-token'; "
            + "const backup = 'https://cdn2.fbpue2d.shop/master.m3u8?token=backup-token';"
        )
        candidates, has_stream = extract_vnx_media_candidates(html, "https://4k.qqv2tio.shop/Anime4up-S1/")
        self.assertTrue(has_stream)
        self.assertEqual(len(candidates), 2)
        self.assertIn("private-token", candidates[0])
        self.assertIn("backup-token", candidates[1])

    def test_normalizes_protocol_relative_and_rejects_credentials(self):
        self.assertEqual(
            normalize_play_url("//uqload.vc/e/example", "https://4k.qqv2tio.shop/episode/"),
            "https://uqload.vc/e/example",
        )
        self.assertIsNone(
            normalize_play_url("https://user:pass@uqload.vc/e/example", "https://4k.qqv2tio.shop/")
        )


if __name__ == "__main__":
    unittest.main()
