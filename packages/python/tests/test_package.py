import json, os, sys, unittest
HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(REPO, "conformance"))
import fake_s3
from zoflib_cloud import (CloudError, CancelToken, Credential, S3Config, CONTRACT_VERSION, MemoryBackend, CloudStore,
                          s3_store, load_presets, config_from_preset, CODES)
from zoflib_cloud.errors import redact
from zoflib_cloud import thumbnails


class S3Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.srv = fake_s3.serve(0)
        cls.ep = f"http://127.0.0.1:{cls.srv.server_address[1]}"

    @classmethod
    def tearDownClass(cls): cls.srv.shutdown()

    def store(self, bucket="b1", secret=fake_s3.SECRET, **kw):
        cfg = S3Config(self.ep, "us-east-1", "ref:x", bucket, allow_insecure_http=True)
        return s3_store(cfg, lambda ref, tok: Credential(fake_s3.ACCESS, secret), **kw)

    def test_operations(self):
        s = self.store("ops")
        s.upload("docs/a b/ü.txt", b"hello")
        self.assertEqual(s.download("docs/a b/ü.txt")["content"], b"hello")
        self.assertEqual([i["path"] for i in s.list("docs/")["items"]], ["docs/a b/"])
        self.assertEqual(s.stat("docs/a b")["kind"], "folder")
        self.assertEqual(s.search("Ü")["items"][0]["name"], "ü.txt")
        self.assertEqual(s.upload("docs/a b/ü.txt", b"2", {"overwrite": "rename"})["items"][0]["path"], "docs/a b/ü (1).txt")
        self.assertEqual(s.copy("docs/a b/ü.txt", "c.txt")["state"], "completed")
        self.assertEqual(s.move("c.txt", "d.txt", {"destructive": True})["state"], "source_deleted")
        with self.assertRaises(CloudError) as e: s.delete("d.txt")
        self.assertEqual(e.exception.code, "confirmation_required")
        self.assertEqual(s.delete("docs/", {"destructive": True, "recursive": True})["state"], "completed")
        self.assertEqual([i["path"] for i in s.list("")["items"]], ["d.txt"])

    def test_multipart_17_mib(self):
        s = self.store("mp")
        data = os.urandom(17 * 1024 * 1024)
        s.upload("big.bin", data)
        self.assertEqual(s.download("big.bin")["content"], data)
        self.assertEqual(s.stat("big.bin")["size"], len(data))

    def test_errors(self):
        with self.assertRaises(CloudError) as e: self.store(secret="wrong").list("")
        self.assertEqual(e.exception.code, "authentication")
        with self.assertRaises(CloudError) as e: self.store("throttle").list("")
        self.assertEqual((e.exception.code, e.exception.retry_after_ms, e.exception.retry), ("throttled", 2000, True))
        dead = S3Config("http://127.0.0.1:1", "us-east-1", "r", "b", allow_insecure_http=True)
        with self.assertRaises(CloudError) as e: s3_store(dead, lambda *a: Credential("a", "b")).list("")
        self.assertEqual(e.exception.code, "network")

    def test_cancel(self):
        tok = CancelToken(); s = self.store("cx", cancel=tok); tok.cancel()
        with self.assertRaises(CloudError) as e: s.list("")
        self.assertEqual(e.exception.code, "cancelled")

    def test_config_safety(self):
        for cfg in (S3Config("http://example.com", "r", "c", "b"), S3Config("http://example.com", "r", "c", "b", allow_insecure_http=True)):
            with self.assertRaises(CloudError) as e: cfg.validate()
            self.assertEqual(e.exception.code, "invalid_config")
        self.assertNotIn("secret", repr(Credential("access-id-value", "topsecretvalue")))


class CoreTests(unittest.TestCase):
    def test_contract_version_and_codes(self):
        spec = json.load(open(os.path.join(REPO, "spec", "errors.json"), encoding="utf-8"))
        self.assertEqual(CONTRACT_VERSION, spec["contract_version"])
        self.assertEqual(list(CODES), [e["code"] for e in spec["errors"]])
        self.assertEqual(CONTRACT_VERSION, json.load(open(os.path.join(REPO, "spec", "contract.json"), encoding="utf-8"))["contract_version"])

    def test_redaction(self):
        sig, key = "abcdef" + "0123456789", "AK" + "IA" + "IOSFODNN7EXAMPLE"  # built at run time: no secret-looking literals
        text = redact(f"GET https://h/x?X-Amz-Signature={sig}&a=1 {key} Authorization: AWS4-HMAC-SHA256 Credential=x")
        for bad in (sig, key, "Credential=x"): self.assertNotIn(bad, text)

    def test_presets(self):
        p = load_presets(os.path.join(REPO, "spec", "providers.json"))
        self.assertEqual(len(p), 24)
        with self.assertRaises(ValueError): config_from_preset(p["minio"], "b", "ref")
        cfg = config_from_preset(p["minio"], "b", "ref", endpoint="https://minio.example.org")
        self.assertEqual(cfg.addressing, "path")

    def test_paging_and_search_bounds(self):
        b = MemoryBackend()
        for i in range(25): b.seed(f"p/f{i:02}", b"x")
        s = CloudStore(b, "r")
        seen, tok = [], None
        while True:
            pg = s.list("p/", tok, {"page_size": 10}); seen += [i["path"] for i in pg["items"]]; tok = pg["next_token"]
            if not tok: break
        self.assertEqual(seen, [f"p/f{i:02}" for i in range(25)])
        r = s.search("f", "p/", {"limit": 7}); self.assertEqual((len(r["items"]), r["truncated"]), (7, True))


class ThumbnailTests(unittest.TestCase):
    def test_fixtures(self):
        with open(os.path.join(REPO, "fixtures", "thumbnails", "names.json"), encoding="utf-8") as f: cases = json.load(f)["cases"]
        self.assertGreaterEqual(len(cases), 20)
        for c in cases:
            key, size, note = c["key"], c["size"], c["note"]
            self.assertEqual(key.encode("utf-8").hex(), c["key_utf8_hex"], note)
            self.assertEqual(thumbnails.name(key, size), c["name"], note)
            self.assertEqual(thumbnails.eligible(key, size), c["eligible"], note)
            self.assertEqual(thumbnails.is_reserved(key), c["hidden"], note)

    def test_constants_match_spec(self):
        with open(os.path.join(REPO, "spec", "thumbnails.json"), encoding="utf-8") as f: s = json.load(f)
        img = s["image"]
        self.assertEqual((s["folder"], s["reserved_first_segment_prefix"]), (thumbnails.FOLDER, thumbnails.RESERVED_PREFIX))
        self.assertEqual((img["format"], img["long_side_px"], img["quality_start"]),
                         (thumbnails.CONTENT_TYPE, thumbnails.LONG_SIDE_PX, thumbnails.QUALITY_START))
        self.assertEqual((img["target_max_bytes"], img["writer_max_bytes"], img["reader_max_bytes"]),
                         (thumbnails.TARGET_MAX_BYTES, thumbnails.WRITER_MAX_BYTES, thumbnails.READER_MAX_BYTES))
        self.assertEqual(s["metadata"]["max_body_bytes"], thumbnails.MAX_META_BYTES)
        self.assertEqual((s["first_view_max_source_bytes"], s["stale_after_seconds"], s["missing_retry_seconds"],
                          s["local_cache_default_bytes"]),
                         (thumbnails.FIRST_VIEW_MAX_SOURCE_BYTES, thumbnails.STALE_AFTER_SECONDS,
                          thumbnails.MISSING_RETRY_SECONDS, thumbnails.LOCAL_CACHE_DEFAULT_BYTES))

    def test_nfc_nfd_and_bad_size(self):
        self.assertNotEqual(thumbnails.name("caf\u00e9.jpg", 10), thumbnails.name("cafe\u0301.jpg", 10))
        for bad in (-1, 1.5, True, "3"):
            with self.assertRaises(ValueError): thumbnails.name("a", bad)

    def test_reserved_keys_hidden_from_store_listings(self):
        b = MemoryBackend()
        for k in (".zofle-thumbs/v1/ab/x.jpg", ".zofle-inbox/x.zofle", "a.jpg", "photos/.zofle-thumbs/b.jpg"): b.seed(k, b"xyz")
        items = CloudStore(b, "r").list("")["items"]
        self.assertEqual([i["path"] for i in thumbnails.visible(items)], ["a.jpg", "photos/"])
        by = {i["path"]: i for i in items}
        self.assertEqual(thumbnails.name_for(by["a.jpg"]), thumbnails.name("a.jpg", 3))
        self.assertIsNone(thumbnails.name_for(by["photos/"]))
        self.assertIsNone(thumbnails.name_for(by[".zofle-thumbs/"]))

    def test_scaled_size_and_stale(self):
        self.assertEqual(thumbnails.scaled_size(4032, 3024), (400, 300))
        self.assertEqual(thumbnails.scaled_size(3024, 4032), (300, 400))
        self.assertEqual(thumbnails.scaled_size(20000, 10), (400, 1))
        self.assertEqual(thumbnails.scaled_size(640, 480, thumbnails.SMALL_LONG_SIDE_PX), (320, 240))
        self.assertEqual(thumbnails.scaled_size(200, 100), (200, 100))
        with self.assertRaises(ValueError): thumbnails.scaled_size(0, 10)
        self.assertFalse(thumbnails.is_stale(1, 1 + 3600))
        self.assertTrue(thumbnails.is_stale(1, 2 + 3600))


if __name__ == "__main__": unittest.main()
