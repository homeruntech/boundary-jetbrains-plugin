import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import release_assets


class ReleaseAssetsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.archive = Path(directory.name) / "boundary-jetbrains-plugin-1.2.3-signed.zip"
        self.archive.write_bytes(b"reviewed candidate")
        self.sha = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        self.checksum = self.archive.with_suffix(".zip.sha256")
        self.checksum.write_bytes(f"{self.sha}  {self.archive.name}\n".encode())
        self.notes = self.archive.with_name("notes.md")
        self.notes.write_text("### Added\n\n- Example change.", encoding="utf-8")
        self.repo = "example/plugin"
        self.commit = "a" * 40
        self.assets = [
            {"name": p.name, "state": "uploaded", "digest": "sha256:" + hashlib.sha256(p.read_bytes()).hexdigest()}
            for p in (self.archive, self.checksum)
        ]
        self.draft = dict(draft=True, tag_name="v1.2.3", target_commitish=self.commit,
                          assets=self.assets, html_url="https://example.invalid/draft")
        self.gh = self.enterContext(patch.object(release_assets, "gh"))

    def prepare(self):
        release_assets.run(self.repo, "1.2.3", self.archive, self.sha,
                           notes=self.notes, commit=self.commit, run_id=42)

    def test_draft_downloads_are_available_before_publication(self):
        self.gh.side_effect = ['[{"ref":"refs/tags/v1.2.30"}]', '[[]]', "", json.dumps([[self.draft]])]
        self.prepare()
        create, = [call for call in self.gh.call_args_list if call.args[:2] == ("release", "create")]
        self.assertIn("--draft", create.args)
        self.assertEqual(create.args[create.args.index("--target") + 1], self.commit)
        self.assertIn(str(self.archive), create.args)
        self.assertIn(str(self.checksum), create.args)
        body = create.kwargs["body"]
        self.assertIn(f"https://github.com/example/plugin/releases/download/v1.2.3/{self.archive.name}", body)
        self.assertIn("Example change.", body)
        self.assertIn(f"Candidate run: 42\nSHA-256: {self.sha}\n", body)

    def test_missing_zip_on_github_fails_even_if_upload_reported_success(self):
        self.draft["assets"] = [self.assets[1]]
        self.gh.side_effect = ["[]", "[[]]", "", json.dumps([[self.draft]])]
        with self.assertRaisesRegex(SystemExit, "release asset: .*signed.zip"):
            self.prepare()

    def test_no_writes_for_an_existing_tag_or_a_draft_on_a_later_page(self):
        for responses in (['[{"ref":"refs/tags/v1.2.3"}]'], ["[]", json.dumps([[], [self.draft]])]):
            with self.subTest(requests=len(responses)):
                self.gh.side_effect = responses
                with self.assertRaisesRegex(SystemExit, "already exists|existing release"):
                    self.prepare()
                self.assertTrue(all(c.args[0] == "api" and "--method" not in c.args for c in self.gh.call_args_list))

    def test_changed_candidate_or_checksum_never_reaches_github(self):
        for path in (self.archive, self.checksum):
            with self.subTest(file=path.name):
                original = path.read_bytes()
                path.write_bytes(b"changed")
                with self.assertRaisesRegex(SystemExit, "SHA-256|checksum"):
                    self.prepare()
                path.write_bytes(original)
                self.gh.assert_not_called()

    def test_marketplace_gate_checks_both_published_assets(self):
        def verify():
            self.gh.return_value = json.dumps(dict(self.draft, draft=False))
            release_assets.run(self.repo, "1.2.3", self.archive, self.sha, release_id=123)

        verify()
        for asset in self.assets:
            with self.subTest(file=asset["name"]):
                digest = asset["digest"]
                asset["digest"] = "sha256:" + "0" * 64
                with self.assertRaisesRegex(SystemExit, "mismatched"):
                    verify()
                asset["digest"] = digest
