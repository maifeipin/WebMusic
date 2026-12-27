#!/usr/bin/env python3
"""Unit tests for Mobile & TV (Full & Lite) 8-channel isolation in create_android_update_manifest.py."""
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from create_android_update_manifest import create_manifest


class TestCreateAndroidUpdateManifest(unittest.TestCase):
    def test_all_eight_channels_have_exact_package_tag_and_url(self):
        cases = [
            ('release', 'com.maifeipin.webmusic', 'webmusic-release-100080.apk', 'android-release-100080'),
            ('release-lite', 'com.maifeipin.webmusic', 'webmusic-release-lite-100080.apk', 'android-release-lite-100080'),
            ('debug', 'com.maifeipin.webmusic.debug', 'webmusic-debug-100080.apk', 'android-debug-100080'),
            ('debug-lite', 'com.maifeipin.webmusic.debug', 'webmusic-debug-lite-100080.apk', 'android-debug-lite-100080'),
            ('release-tv', 'com.maifeipin.webmusic.tv', 'webmusic-release-tv-100080.apk', 'android-release-tv-100080'),
            ('release-tv-lite', 'com.maifeipin.webmusic.tv', 'webmusic-release-tv-lite-100080.apk', 'android-release-tv-lite-100080'),
            ('debug-tv', 'com.maifeipin.webmusic.tv.debug', 'webmusic-debug-tv-100080.apk', 'android-debug-tv-100080'),
            ('debug-tv-lite', 'com.maifeipin.webmusic.tv.debug', 'webmusic-debug-tv-lite-100080.apk', 'android-debug-tv-lite-100080'),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            fake_apk = tmp_path / 'sample.apk'
            payload = b'PK\x03\x04fake-apk-bytes-for-test'
            fake_apk.write_bytes(payload)
            expected_sha = hashlib.sha256(payload).hexdigest()

            for channel, expected_pkg, expected_name, expected_tag in cases:
                out_dir = tmp_path / 'out' / channel
                apk_out, manifest_out = create_manifest(
                    apk=fake_apk,
                    code=100080,
                    repo='maifeipin/WebMusic',
                    channel=channel,
                    out_dir=out_dir,
                )
                self.assertEqual(apk_out.name, expected_name)
                self.assertTrue(apk_out.exists())
                manifest = json.loads(manifest_out.read_text(encoding='utf-8'))
                self.assertEqual(manifest['channel'], channel)
                self.assertEqual(manifest['packageName'], expected_pkg)
                self.assertEqual(manifest['versionCode'], 100080)
                self.assertEqual(manifest['versionName'], '1.1.100080')
                self.assertEqual(manifest['sizeBytes'], len(payload))
                self.assertEqual(manifest['sha256'], expected_sha)
                self.assertEqual(
                    manifest['downloadUrl'],
                    f'https://github.com/{repo_name}/releases/download/{expected_tag}/{expected_name}'
                    if (repo_name := 'maifeipin/WebMusic') else '',
                )

    def test_custom_timestamp_tag_overrides_download_url_without_breaking_channel(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            fake_apk = tmp_path / 'sample.apk'
            fake_apk.write_bytes(b'PK\x03\x04custom-tag')

            custom_tag = 'v2026.12.27-063500-mobile-full-100105'
            apk_out, manifest_out = create_manifest(
                apk=fake_apk,
                code=100105,
                repo='maifeipin/WebMusic',
                channel='release',
                out_dir=tmp_path / 'out',
                tag_override=custom_tag,
            )
            self.assertEqual(apk_out.name, 'webmusic-release-100105.apk')
            manifest = json.loads(manifest_out.read_text(encoding='utf-8'))
            self.assertEqual(manifest['channel'], 'release')
            self.assertEqual(manifest['packageName'], 'com.maifeipin.webmusic')
            self.assertEqual(
                manifest['downloadUrl'],
                f'https://github.com/maifeipin/WebMusic/releases/download/{custom_tag}/webmusic-release-100105.apk',
            )


if __name__ == '__main__':
    unittest.main()
