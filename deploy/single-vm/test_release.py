import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import release


class FrontendReleaseTest(unittest.TestCase):
    def test_stage_switch_and_retained_rollback(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive, approved = root / 'source.zip', root / 'approved.json'
            manifest = {'index.html': release.digest(b'approved'), release.AZURE_CONFIG: release.digest(b'private')}
            approved.write_text(json.dumps(manifest))
            with ZipFile(archive, 'w') as source:
                source.writestr('index.html', b'approved')
                source.writestr(release.AZURE_CONFIG, b'private')
            frontend = 'a' * 40
            with patch.dict(release.PINS, frontend=frontend, staticFiles=2, publicFiles=1,
                            manifestSha256=release.file_hash(approved), frontendZipSha256=release.file_hash(archive)):
                release.stage(root / 'edge', archive, approved)
                edge = root / 'edge'
                current = edge / 'current'
                target = 'releases/' + frontend
                prior_sha = 'b' * 40
                past = edge / 'releases' / prior_sha
                past.mkdir()
                (past / 'index.html').write_bytes(b'earlier')
                (edge / 'manifests' / (prior_sha + '.json')).write_text(
                    json.dumps({'index.html': release.digest(b'earlier')}),
                )
                current.symlink_to('releases/' + prior_sha)
                release.switch(edge, target)
                self.assertFalse((current / release.AZURE_CONFIG).exists())
                self.assertEqual((current / 'index.html').read_bytes(), b'approved')
                release.switch(edge, None, rollback=True)
                self.assertEqual((current / 'index.html').read_bytes(), b'earlier')
                (edge / target / 'index.html').write_bytes(b'changed')
                with self.assertRaisesRegex(SystemExit, 'payload failed verification'):
                    release.switch(edge, target)
                self.assertEqual((current / 'index.html').read_bytes(), b'earlier')
                archive.write_bytes(b'changed')
                with self.assertRaisesRegex(SystemExit, 'ZIP checksum mismatch'):
                    release.stage(edge, archive, approved)

    def test_caddy_api_prefix_must_match_frozen_release(self):
        with TemporaryDirectory() as tmp:
            base, output = Path(tmp) / 'base', Path(tmp) / 'Caddyfile'
            base.write_text('unexpected API proxy')
            with self.assertRaisesRegex(SystemExit, 'Base Caddyfile differs'):
                release.config(base, output)
            self.assertFalse(output.exists())


if __name__ == '__main__':
    unittest.main()
