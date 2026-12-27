#!/usr/bin/env python3
"""Create a complete-APK update feed from the cloud build's exact bytes (Mobile & TV, Full & Lite channels)."""
import argparse
import hashlib
import json
import shutil
from pathlib import Path

VALID_CHANNELS = (
    'debug',
    'release',
    'debug-lite',
    'release-lite',
    'debug-tv',
    'release-tv',
    'debug-tv-lite',
    'release-tv-lite',
)


def build_channel_metadata(channel: str, code: int, repo: str, tag_override: str | None = None) -> dict:
    if channel not in VALID_CHANNELS:
        raise ValueError(f'Unsupported channel: {channel}')
    is_release = channel.startswith('release')
    is_tv = '-tv' in channel
    is_lite = channel.endswith('-lite')

    base_pkg = 'com.maifeipin.webmusic.tv' if is_tv else 'com.maifeipin.webmusic'
    package_name = base_pkg if is_release else f'{base_pkg}.debug'
    apk_name = f'webmusic-{channel}-{code}.apk'
    tag = (tag_override or '').strip() or f'android-{channel}-{code}'
    feed_tag = f'android-{channel}-latest'

    if is_tv and is_release and is_lite:
        changelog = 'WebMusic TV Lite 精简正式版（扫码登录 + 纯 Media3 硬解与 FFmpeg 音频扩展）。'
    elif is_tv and is_release:
        changelog = 'WebMusic TV 完整正式版（扫码登录 + 双内核兼容）。'
    elif is_tv and is_lite:
        changelog = 'WebMusic TV Lite 调试版 APK 更新。'
    elif is_tv:
        changelog = 'WebMusic TV 完整调试版 APK 更新。'
    elif is_release and is_lite:
        changelog = 'Lite 精简正式版 APK 更新（纯 Media3 + FFmpeg 音频扩展，体积更小）；安装前保存播放队列与进度。'
    elif is_release:
        changelog = '完整正式版 APK 更新；安装前保存播放队列与进度。'
    elif is_lite:
        changelog = 'Lite 精简调试版 APK 更新；安装前保存播放队列与进度。'
    else:
        changelog = '完整 APK 更新；安装前保存播放队列与进度。'

    return {
        'channel': channel,
        'package_name': package_name,
        'apk_name': apk_name,
        'tag': tag,
        'feed_tag': feed_tag,
        'download_url': f'https://github.com/{repo}/releases/download/{tag}/{apk_name}',
        'changelog': changelog,
    }


def create_manifest(
    apk: Path,
    code: int,
    repo: str,
    channel: str,
    out_dir: Path,
    tag_override: str | None = None,
) -> tuple[Path, Path]:
    meta = build_channel_metadata(channel, code, repo, tag_override=tag_override)
    out_dir.mkdir(parents=True, exist_ok=True)
    apk_out = out_dir / meta['apk_name']
    shutil.copyfile(apk, apk_out)

    apk_bytes = apk.read_bytes()
    manifest = {
        'hasUpdate': True,
        'channel': meta['channel'],
        'versionCode': code,
        'versionName': f'1.1.{code}',
        'packageName': meta['package_name'],
        'sizeBytes': len(apk_bytes),
        'sha256': hashlib.sha256(apk_bytes).hexdigest(),
        'downloadUrl': meta['download_url'],
        'changelog': meta['changelog'],
    }
    manifest_out = out_dir / 'update.json'
    manifest_out.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    return apk_out, manifest_out


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--code', type=int, required=True)
    parser.add_argument('--repo', required=True)
    parser.add_argument('--channel', choices=VALID_CHANNELS, default='debug')
    parser.add_argument('--tag', default=None, help='Optional custom release tag (e.g. timestamp-prefixed tag so Mobile & TV interleave chronologically on GitHub Releases)')
    parser.add_argument('--out-dir', type=Path, default=None)
    args = parser.parse_args()
    out_dir = args.out_dir or (Path('build_apk') / args.channel)
    apk_out, manifest_out = create_manifest(args.apk, args.code, args.repo, args.channel, out_dir, tag_override=args.tag)
    print(f'Generated {apk_out} and {manifest_out} for channel={args.channel}')


if __name__ == '__main__':
    main()
