#!/usr/bin/env python3
"""Comprehensive stdlib unittest suite for tools/mumla-hub/server.py."""

import base64
import concurrent.futures
import gzip
import hashlib
import http.client
import io
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

# Ensure tools/mumla-hub is importable when run via `python -m unittest discover -s tools/mumla-hub -v`
HUB_DIR = Path(__file__).resolve().parent
if str(HUB_DIR) not in sys.path:
    sys.path.insert(0, str(HUB_DIR))

import server as hub  # noqa: E402


WRITE_TOKEN = "write-secret-token-0123456789abcdef"
VIEW_PASSWORD = "view-secret-password-fedcba9876543210"


class HubServerTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmpdir.name)

        self._saved_attrs = {
            "HUB_TOKEN": hub.HUB_TOKEN,
            "LOG_VIEW_PASSWORD": hub.LOG_VIEW_PASSWORD,
            "ALLOW_SHARED_VIEW_TOKEN": hub.ALLOW_SHARED_VIEW_TOKEN,
            "TRUST_PROXY_HEADERS": hub.TRUST_PROXY_HEADERS,
            "DATA_DIR": hub.DATA_DIR,
            "APK_CACHE_DIR": hub.APK_CACHE_DIR,
            "LOG_DIR": hub.LOG_DIR,
            "GPS_DIR": hub.GPS_DIR,
            "HEALTH_FILE": hub.HEALTH_FILE,
            "MAX_LOG_BYTES": hub.MAX_LOG_BYTES,
            "MAX_LOG_DECOMPRESSED_BYTES": hub.MAX_LOG_DECOMPRESSED_BYTES,
            "MAX_LOCAL_LOGS": hub.MAX_LOCAL_LOGS,
            "MAX_LOG_TOTAL_BYTES": hub.MAX_LOG_TOTAL_BYTES,
            "MAX_GPS_BODY_BYTES": hub.MAX_GPS_BODY_BYTES,
            "MAX_GPS_DECOMPRESSED_BYTES": hub.MAX_GPS_DECOMPRESSED_BYTES,
            "MAX_GPS_POINTS_PER_REQ": hub.MAX_GPS_POINTS_PER_REQ,
            "MAX_GPS_DAY_BYTES": hub.MAX_GPS_DAY_BYTES,
            "MAX_METRICS_BYTES": hub.MAX_METRICS_BYTES,
            "MAX_CACHED_APKS": hub.MAX_CACHED_APKS,
            "AUTH_RATE_LIMIT_MAX_FAILURES": hub.AUTH_RATE_LIMIT_MAX_FAILURES,
            "AUTH_RATE_LIMIT_WINDOW_SEC": hub.AUTH_RATE_LIMIT_WINDOW_SEC,
            "_cached_release": hub._cached_release,
            "_cached_release_ts": hub._cached_release_ts,
            "_device_health_cache": hub._device_health_cache,
        }

        hub.HUB_TOKEN = WRITE_TOKEN
        hub.LOG_VIEW_PASSWORD = VIEW_PASSWORD
        hub.ALLOW_SHARED_VIEW_TOKEN = False
        hub.TRUST_PROXY_HEADERS = False
        hub.DATA_DIR = self.data_dir
        hub.APK_CACHE_DIR = self.data_dir / "cache"
        hub.LOG_DIR = self.data_dir / "logs"
        hub.GPS_DIR = self.data_dir / "gps"
        hub.HEALTH_FILE = self.data_dir / "device_health.json"
        hub._ensure_data_dirs()
        hub._cached_release = None
        hub._cached_release_ts = 0.0
        hub._device_health_cache = None
        hub._auth_rate_limiter.reset()

        self.httpd = hub.BoundedThreadingHTTPServer(("127.0.0.1", 0), hub.HubHandler, max_concurrent=16)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=3)
        hub._auth_rate_limiter.reset()
        for k, v in self._saved_attrs.items():
            setattr(hub, k, v)
        self.tmpdir.cleanup()

    def _request(self, method: str, path: str, body: bytes = b"", headers: dict = None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            req_headers = dict(headers or {})
            if body and "Content-Length" not in req_headers:
                req_headers["Content-Length"] = str(len(body))
            conn.request(method, path, body=body if body else None, headers=req_headers)
            resp = conn.getresponse()
            data = resp.read()
            return resp.status, dict(resp.getheaders()), data
        finally:
            conn.close()

    def _basic_auth(self, password: str, user: str = "admin") -> str:
        raw = f"{user}:{password}".encode("utf-8")
        return "Basic " + base64.b64encode(raw).decode("ascii")

    # 1. Fail-Closed Auth
    def test_fail_closed_when_tokens_missing_or_too_short(self) -> None:
        for bad_write, bad_view in (("", ""), ("too-short-15chr", "too-short11")):
            hub.HUB_TOKEN = bad_write
            hub.LOG_VIEW_PASSWORD = bad_view
            hub.ALLOW_SHARED_VIEW_TOKEN = False

            status, _, data = self._request("GET", "/health")
            self.assertEqual(status, 200)
            payload = json.loads(data)
            self.assertFalse(payload["write_auth_ready"])
            self.assertFalse(payload["view_auth_ready"])

            st_log, _, _ = self._request(
                "POST", "/log", b"hello", {"X-Mumla-Token": bad_write}
            )
            self.assertEqual(st_log, 503)

            st_gps, _, _ = self._request(
                "POST", "/gps", b'{"lat":36.7,"lng":137.8}', {"X-Mumla-Token": bad_write}
            )
            self.assertEqual(st_gps, 503)

            for view_route in ("/logs", "/map", "/api/gps", "/api/health"):
                st_view, _, _ = self._request("GET", view_route, headers={"X-Mumla-Token": bad_view})
                self.assertEqual(st_view, 503, f"{view_route} must fail-closed with 503")

    # 2. Read/Write Secret Separation & Opt-In Fallback
    def test_read_write_secret_separation(self) -> None:
        # HUB_TOKEN works for writes, rejected on reads
        st, _, _ = self._request("POST", "/log", b"test log body", {"X-Mumla-Token": WRITE_TOKEN})
        self.assertEqual(st, 200)

        for view_route in ("/logs", "/map", "/api/gps", "/api/health"):
            st, _, _ = self._request("GET", view_route, headers={"X-Mumla-Token": WRITE_TOKEN})
            self.assertEqual(st, 401, f"HUB_TOKEN must not authorize {view_route}")

        # LOG_VIEW_PASSWORD works for reads (both X-Mumla-Token and Basic Auth), rejected on writes
        for view_route in ("/logs", "/map", "/api/gps", "/api/health"):
            st_tok, _, _ = self._request("GET", view_route, headers={"X-Mumla-Token": VIEW_PASSWORD})
            self.assertEqual(st_tok, 200, f"LOG_VIEW_PASSWORD token failed on {view_route}")
            st_basic, _, _ = self._request(
                "GET", view_route, headers={"Authorization": self._basic_auth(VIEW_PASSWORD)}
            )
            self.assertEqual(st_basic, 200, f"LOG_VIEW_PASSWORD Basic auth failed on {view_route}")

        st_w_log, _, _ = self._request("POST", "/log", b"x", {"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_w_log, 401)
        st_w_gps, _, _ = self._request(
            "POST", "/gps", b'{"lat":36.7,"lng":137.8}', {"X-Mumla-Token": VIEW_PASSWORD}
        )
        self.assertEqual(st_w_gps, 401)

        # Unset LOG_VIEW_PASSWORD defaults to fail-closed 503 unless ALLOW_SHARED_VIEW_TOKEN=True
        hub.LOG_VIEW_PASSWORD = ""
        hub.ALLOW_SHARED_VIEW_TOKEN = False
        st_503, _, _ = self._request("GET", "/api/health", headers={"X-Mumla-Token": WRITE_TOKEN})
        self.assertEqual(st_503, 503)

        hub.ALLOW_SHARED_VIEW_TOKEN = True
        st_200, _, _ = self._request("GET", "/api/health", headers={"X-Mumla-Token": WRITE_TOKEN})
        self.assertEqual(st_200, 200)

    # 3. Sliding-Window Rate Limit 429
    def test_auth_rate_limit_blocks_with_429_and_ignores_spoofed_xff(self) -> None:
        hub.AUTH_RATE_LIMIT_MAX_FAILURES = 5
        hub.AUTH_RATE_LIMIT_WINDOW_SEC = 300
        hub.TRUST_PROXY_HEADERS = False

        for i in range(4):
            st, _, _ = self._request(
                "GET",
                "/api/health",
                headers={
                    "X-Mumla-Token": "wrong-password-1234567890",
                    "X-Forwarded-For": f"198.51.100.{i + 1}",
                },
            )
            self.assertEqual(st, 401)

        # 5th failure hits threshold -> 429 with Retry-After
        st5, hdr5, _ = self._request(
            "GET",
            "/api/health",
            headers={
                "X-Mumla-Token": "wrong-password-1234567890",
                "X-Forwarded-For": "198.51.100.99",
            },
        )
        self.assertEqual(st5, 429)
        self.assertIn("Retry-After", hdr5)

        # Even valid password is now blocked from this IP until window expires
        st6, _, _ = self._request("GET", "/api/health", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st6, 429)

    # 4. /map & /logs XSS Sanitization, CSP Nonce, and Leaflet SRI
    def test_map_xss_sanitization_csp_and_sri(self) -> None:
        malicious_point = {
            "user": '<img src=x onerror=alert("xss")>',
            "lat": 36.7012,
            "lng": 137.8412,
            "bat": 77,
            "src": "<script>evil()</script>",
            "note": '<b>note</b> "quoted"',
        }
        st, _, _ = self._request(
            "POST",
            "/gps",
            json.dumps(malicious_point).encode("utf-8"),
            {"X-Mumla-Token": WRITE_TOKEN, "Content-Type": "application/json"},
        )
        self.assertEqual(st, 200)

        st_api, _, api_data = self._request("GET", "/api/gps", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_api, 200)
        gps_json = json.loads(api_data)
        self.assertEqual(len(gps_json["users"]), 1)
        stored_user, entry = next(iter(gps_json["users"].items()))
        for forbidden in ("<", ">", '"', "'", "="):
            self.assertNotIn(forbidden, stored_user)
            self.assertNotIn(forbidden, entry["latest"]["src"])
            self.assertNotIn(forbidden, entry["latest"].get("note", ""))

        st_map, map_hdrs, map_body = self._request("GET", "/map", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_map, 200)
        csp = map_hdrs.get("Content-Security-Policy", "")
        self.assertIn("script-src 'nonce-", csp)
        self.assertNotIn("script-src 'unsafe-inline'", csp)
        self.assertEqual(map_hdrs.get("X-Content-Type-Options"), "nosniff")
        self.assertEqual(map_hdrs.get("X-Frame-Options"), "DENY")

        html_text = map_body.decode("utf-8")
        self.assertIn(f'integrity="{hub.LEAFLET_CSS_SRI}"', html_text)
        self.assertIn(f'integrity="{hub.LEAFLET_JS_SRI}"', html_text)
        self.assertIn('crossorigin=""', html_text)
        self.assertIn("function escapeHtml(", html_text)
        self.assertNotIn("card.innerHTML =", html_text)
        self.assertNotIn("dateSel.innerHTML =", html_text)

        st_logs, logs_hdrs, _ = self._request("GET", "/logs", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_logs, 200)
        self.assertIn("default-src 'none'", logs_hdrs.get("Content-Security-Policy", ""))

    # 5. Gzip Bomb Blocking for BOTH /log and /gps
    def test_gzip_bomb_blocked_on_log_and_gps(self) -> None:
        hub.MAX_LOG_DECOMPRESSED_BYTES = 16 * 1024
        hub.MAX_GPS_DECOMPRESSED_BYTES = 16 * 1024

        # 512 KB of zeroes compresses to < 1 KB (classic high-ratio gzip bomb)
        bomb_gz = gzip.compress(b"0" * (512 * 1024))
        self.assertLess(len(bomb_gz), 4096)

        st_log, _, log_body = self._request(
            "POST",
            "/log",
            bomb_gz,
            {"X-Mumla-Token": WRITE_TOKEN, "Content-Encoding": "gzip"},
        )
        self.assertEqual(st_log, 413)
        self.assertEqual(json.loads(log_body)["error"], "decompressed_too_large")

        # Bomb crafted as JSON-like whitespace/padding for /gps must be intercepted BEFORE json.loads
        gps_bomb_gz = gzip.compress(b"[" + (b" " * (512 * 1024)) + b"]")
        self.assertLess(len(gps_bomb_gz), 4096)
        st_gps, _, gps_body = self._request(
            "POST",
            "/gps",
            gps_bomb_gz,
            {"X-Mumla-Token": WRITE_TOKEN, "Content-Encoding": "gzip"},
        )
        self.assertEqual(st_gps, 413)
        self.assertEqual(json.loads(gps_body)["error"], "decompressed_too_large")

        # Invalid gzip payload returns 400
        st_bad, _, bad_body = self._request(
            "POST",
            "/log",
            b"not-valid-gzip-bytes",
            {"X-Mumla-Token": WRITE_TOKEN, "Content-Encoding": "gzip"},
        )
        self.assertEqual(st_bad, 400)
        self.assertEqual(json.loads(bad_body)["error"], "invalid_gzip")

        # Normal gzipped /gps within limits succeeds
        valid_gz = gzip.compress(json.dumps({"user": "Hiyoko", "lat": 36.7, "lng": 137.8}).encode("utf-8"))
        st_ok, _, _ = self._request(
            "POST",
            "/gps",
            valid_gz,
            {"X-Mumla-Token": WRITE_TOKEN, "Content-Encoding": "gzip"},
        )
        self.assertEqual(st_ok, 200)

    # 6. Path Traversal Protection
    def test_logs_path_traversal_blocked(self) -> None:
        secret_file = self.data_dir / "secret.log"
        secret_file.write_text("TOP SECRET", encoding="utf-8")

        for attack in (
            "/logs/../secret.log",
            "/logs/%2e%2e/secret.log",
            "/logs/2026-12-03/../../secret.log",
            "/logs/../../etc/passwd",
        ):
            st, _, _ = self._request("GET", attack, headers={"X-Mumla-Token": VIEW_PASSWORD})
            self.assertEqual(st, 404, f"Traversal path must return 404: {attack}")

    # 7. Concurrent /log Writes, Byte Quota Pruning & Safe stat()
    def test_concurrent_log_writes_no_overwrite_and_total_byte_quota(self) -> None:
        def send_one(idx: int):
            payload = f"log-entry-{idx}".encode("utf-8")
            return self._request(
                "POST",
                "/log",
                payload,
                {
                    "X-Mumla-Token": WRITE_TOKEN,
                    "X-Device-Name": "G393_Sam",
                    "X-Log-Reason": "manual",
                },
            )

        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
            results = list(pool.map(send_one, range(12)))

        paths = set()
        for st, _, data in results:
            self.assertEqual(st, 200)
            paths.add(json.loads(data)["path"])
        self.assertEqual(len(paths), 12)
        self.assertEqual(len(hub._list_local_logs()), 12)

        # Total byte quota pruning
        hub.MAX_LOG_TOTAL_BYTES = 2500
        for i in range(5):
            st, _, _ = self._request(
                "POST",
                "/log",
                (f"chunk-{i}-" + ("A" * 900)).encode("utf-8"),
                {"X-Mumla-Token": WRITE_TOKEN, "X-Device-Name": "G393_Hiyoko", "X-Log-Reason": "crash"},
            )
            self.assertEqual(st, 200)
        remaining = hub._list_local_logs_with_stat()
        total_size = sum(st.st_size for _, st in remaining)
        self.assertLessEqual(total_size, hub.MAX_LOG_TOTAL_BYTES)

        # Reason filter works on /logs?reason=crash&format=json
        st_f, _, f_data = self._request(
            "GET", "/logs?reason=crash&format=json", headers={"X-Mumla-Token": VIEW_PASSWORD}
        )
        self.assertEqual(st_f, 200)
        self.assertGreaterEqual(json.loads(f_data)["count"], 1)

        # _list_local_logs_with_stat tolerates FileNotFoundError during concurrent deletion
        ghost_path = hub.LOG_DIR / "2026-12-03" / "vanished.log"
        with mock.patch.object(Path, "rglob", return_value=[ghost_path]):
            entries = hub._list_local_logs_with_stat()
            self.assertEqual(entries, [])

    # 8. GPS Batch Limit & Daily Quota
    def test_gps_point_limit_and_daily_file_quota(self) -> None:
        too_many = [{"user": "Sam", "lat": 36.7 + i * 0.0001, "lng": 137.8} for i in range(101)]
        st, _, data = self._request(
            "POST",
            "/gps",
            json.dumps(too_many).encode("utf-8"),
            {"X-Mumla-Token": WRITE_TOKEN},
        )
        self.assertEqual(st, 400)
        self.assertIn("too_many_gps_points", json.loads(data)["error"])

        # Daily file quota
        hub.MAX_GPS_DAY_BYTES = 180
        pt = {"user": "Sam", "lat": 36.7, "lng": 137.8, "bat": 90}
        st1, _, _ = self._request("POST", "/gps", json.dumps(pt).encode("utf-8"), {"X-Mumla-Token": WRITE_TOKEN})
        self.assertEqual(st1, 200)
        st2, _, data2 = self._request(
            "POST", "/gps", json.dumps(pt).encode("utf-8"), {"X-Mumla-Token": WRITE_TOKEN}
        )
        self.assertEqual(st2, 413)
        self.assertIn("quota", json.loads(data2)["error"])

    # 9. Optional Telemetry Metrics Piggyback & /api/health
    def test_gps_metrics_piggyback_and_api_health(self) -> None:
        payload = {
            "user": "Hiyoko",
            "lat": 36.705,
            "lng": 137.845,
            "bat": 64,
            "charging": False,
            "src": "GPS",
            "metrics": {
                "rtt_ms": 38,
                "packet_loss_pct": 0.4,
                "reconnects": 2,
                "fgs_active": True,
                "dirty_exit": False,
                "app_sha": "abc1234",
            },
        }
        st, _, _ = self._request(
            "POST",
            "/gps",
            json.dumps(payload).encode("utf-8"),
            {"X-Mumla-Token": WRITE_TOKEN},
        )
        self.assertEqual(st, 200)

        # /api/health requires LOG_VIEW_PASSWORD
        st_unauth, _, _ = self._request("GET", "/api/health")
        self.assertEqual(st_unauth, 401)

        st_h, _, h_data = self._request("GET", "/api/health", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_h, 200)
        h_json = json.loads(h_data)
        self.assertEqual(h_json["device_count"], 1)
        dev = h_json["devices"]["Hiyoko"]
        self.assertEqual(dev["bat"], 64)
        self.assertEqual(dev["metrics"]["rtt_ms"], 38)
        self.assertEqual(dev["metrics"]["packet_loss_pct"], 0.4)
        self.assertEqual(dev["metrics"]["reconnects"], 2)
        self.assertTrue(dev["metrics"]["fgs_active"])
        self.assertFalse(dev["metrics"]["dirty_exit"])

        # /api/gps also includes health info
        st_g, _, g_data = self._request("GET", "/api/gps", headers={"X-Mumla-Token": VIEW_PASSWORD})
        self.assertEqual(st_g, 200)
        g_json = json.loads(g_data)
        self.assertEqual(g_json["users"]["Hiyoko"]["health"]["rtt_ms"], 38)
        self.assertIn("Hiyoko", g_json["device_health"])

        # Oversized metrics (> 4KB) rejected with 413
        big_metrics = {"blob": "x" * (hub.MAX_METRICS_BYTES + 200)}
        bad_payload = {"user": "Hiyoko", "lat": 36.706, "lng": 137.846, "metrics": big_metrics}
        st_big, _, _ = self._request(
            "POST", "/gps", json.dumps(bad_payload).encode("utf-8"), {"X-Mumla-Token": WRITE_TOKEN}
        )
        self.assertEqual(st_big, 413)

    # 10. OTA sha256, Range Resume & Previous-1-Version Retention
    def test_ota_sha256_range_and_previous_apk_retention(self) -> None:
        apk_bytes = b"PK\x03\x04" + bytes(range(256)) * 600  # ~153 KB fake APK
        expected_sha256 = hashlib.sha256(apk_bytes).hexdigest()
        cached_apk = hub.APK_CACHE_DIR / "mumla-abc1234.apk"
        cached_apk.write_bytes(apk_bytes)

        fake_release = {
            "sha": "abc1234",
            "sha256": expected_sha256,
            "tag": "dev-latest",
            "title": "Dev Latest (abc1234)",
            "notes": f"SHA256: `{expected_sha256}`",
            "published_at": "2026-12-03T07:00:00Z",
            "published_ms": 1796281200000,
            "apk_name": "mumla-latest-debug.apk",
            "size": len(apk_bytes),
            "download_url": "https://example.invalid/mumla-latest-debug.apk",
        }

        with mock.patch.object(hub, "fetch_latest_release", return_value=fake_release):
            # Both /latest and /api/apk/latest return sha256
            for meta_route in ("/latest", "/api/apk/latest"):
                st, _, data = self._request("GET", meta_route)
                self.assertEqual(st, 200)
                meta = json.loads(data)
                self.assertEqual(meta["sha"], "abc1234")
                self.assertEqual(meta["sha256"], expected_sha256)

            # Full download includes Accept-Ranges & X-Mumla-Sha256
            st_full, hdr_full, body_full = self._request("GET", "/latest.apk")
            self.assertEqual(st_full, 200)
            self.assertEqual(hdr_full.get("Accept-Ranges"), "bytes")
            self.assertEqual(hdr_full.get("X-Mumla-Sha256"), expected_sha256)
            self.assertEqual(body_full, apk_bytes)

            # HEAD works without body
            st_head, hdr_head, body_head = self._request("HEAD", "/latest.apk")
            self.assertEqual(st_head, 200)
            self.assertEqual(hdr_head.get("Content-Length"), str(len(apk_bytes)))
            self.assertEqual(body_head, b"")

            # Range: bytes=0-99
            st_r1, hdr_r1, body_r1 = self._request("GET", "/latest.apk", headers={"Range": "bytes=0-99"})
            self.assertEqual(st_r1, 206)
            self.assertEqual(hdr_r1.get("Content-Range"), f"bytes 0-99/{len(apk_bytes)}")
            self.assertEqual(body_r1, apk_bytes[:100])

            # Open-ended Range: bytes=100-
            st_r2, hdr_r2, body_r2 = self._request("GET", "/latest.apk", headers={"Range": "bytes=100-"})
            self.assertEqual(st_r2, 206)
            self.assertEqual(hdr_r2.get("Content-Range"), f"bytes 100-{len(apk_bytes) - 1}/{len(apk_bytes)}")
            self.assertEqual(body_r2, apk_bytes[100:])

            # Suffix Range: bytes=-64
            st_r3, hdr_r3, body_r3 = self._request("GET", "/latest.apk", headers={"Range": "bytes=-64"})
            self.assertEqual(st_r3, 206)
            self.assertEqual(body_r3, apk_bytes[-64:])

            # Invalid Range -> 416
            st_416, hdr_416, _ = self._request("GET", "/latest.apk", headers={"Range": "bytes=99999999-"})
            self.assertEqual(st_416, 416)
            self.assertEqual(hdr_416.get("Content-Range"), f"bytes */{len(apk_bytes)}")

        # Previous-1-version retention when caching 3 successive APKs
        cached_apk.unlink()
        hub.MAX_CACHED_APKS = 2
        payloads = {
            "1111111": b"PK\x03\x04" + b"1" * 120_000,
            "2222222": b"PK\x03\x04" + b"2" * 120_000,
            "3333333": b"PK\x03\x04" + b"3" * 120_000,
        }

        def fake_urlopen(req, timeout=120):
            sha_key = req.full_url.rsplit("/", 1)[-1]
            return io.BytesIO(payloads[sha_key])

        with mock.patch.object(hub.urllib.request, "urlopen", side_effect=fake_urlopen):
            for idx, sha_key in enumerate(("1111111", "2222222", "3333333")):
                rel = {"sha": sha_key, "download_url": f"https://example.invalid/{sha_key}"}
                path, digest = hub.ensure_cached_apk(rel)
                self.assertEqual(digest, hashlib.sha256(payloads[sha_key]).hexdigest())
                # Bump mtime monotonically so retention order is deterministic on fast filesystems
                ts = time.time() + idx * 10
                os.utime(path, (ts, ts))

        remaining_apks = sorted(p.name for p in hub.APK_CACHE_DIR.glob("mumla-*.apk"))
        self.assertEqual(remaining_apks, ["mumla-2222222.apk", "mumla-3333333.apk"])

    # 11. Atomic clobber release timestamp preference & sha256 parsing
    def test_fetch_latest_release_prefers_newer_asset_updated_at(self) -> None:
        sample_sha256 = "a" * 64
        gh_response = {
            "tag_name": "dev-latest",
            "name": "Dev Latest (deadbee)",
            "body": f"Auto-built from `deadbee`\nSHA256: `{sample_sha256}`",
            "published_at": "2026-11-01T00:00:00Z",
            "assets": [
                {
                    "name": "mumla-latest-debug.apk",
                    "size": 1234567,
                    "updated_at": "2026-12-03T10:00:00Z",
                    "browser_download_url": "https://example.invalid/mumla-latest-debug.apk",
                }
            ],
        }
        fake_resp = io.BytesIO(json.dumps(gh_response).encode("utf-8"))
        with mock.patch.object(hub.urllib.request, "urlopen", return_value=fake_resp):
            rel = hub.fetch_latest_release(force=True)
        self.assertEqual(rel["sha"], "deadbee")
        self.assertEqual(rel["sha256"], sample_sha256)
        self.assertEqual(rel["published_at"], "2026-12-03T10:00:00Z")


if __name__ == "__main__":
    unittest.main()
