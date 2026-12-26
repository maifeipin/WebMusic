#!/usr/bin/env python3
"""
Three-layer Lite APK purity verifier (CI & local gate):
  1. Gradle RuntimeClasspath dependency graph: ZERO org.videolan / libvlc entries.
  2. APK ZIP native libraries (.so): ZERO *vlc* native libs, AND verifies both arm64-v8a & armeabi-v7a exist.
  3. DEX bytecode string/type descriptor scan across ALL classes*.dex: ZERO Lorg/videolan/ or libvlc references.
  4. Optional Lite vs Full APK size comparison report.
"""
import argparse
import struct
import sys
import zipfile
from pathlib import Path


FORBIDDEN_DEPENDENCY_TOKENS = ('org.videolan', 'libvlc')
FORBIDDEN_SO_TOKENS = ('libvlc', 'vlcjni')
FORBIDDEN_DEX_TOKENS = ('Lorg/videolan/', 'org.videolan.libvlc', 'libvlcjni', 'VlcSessionBridgePlayer', 'VlcVideoPlayerView')
REQUIRED_ABIS = ('arm64-v8a', 'armeabi-v7a')


def read_uleb128(data: bytes, offset: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        byte = data[offset]
        offset += 1
        result |= (byte & 0x7F) << shift
        if (byte & 0x80) == 0:
            break
        shift += 7
    return result, offset


def iter_dex_strings(dex_bytes: bytes):
    """Parse DEX header string_ids table using Python stdlib only."""
    if len(dex_bytes) < 112 or not dex_bytes.startswith(b'dex\n'):
        raise ValueError('Invalid DEX file header')
    string_ids_size, string_ids_off = struct.unpack_from('<II', dex_bytes, 56)
    for i in range(string_ids_size):
        (str_data_off,) = struct.unpack_from('<I', dex_bytes, string_ids_off + i * 4)
        _, text_off = read_uleb128(dex_bytes, str_data_off)
        end = dex_bytes.find(b'\x00', text_off)
        if end == -1:
            continue
        yield dex_bytes[text_off:end].decode('utf-8', errors='replace')


def check_dependencies_file(deps_path: Path) -> list[str]:
    text = deps_path.read_text(encoding='utf-8', errors='replace')
    violations = []
    for line_no, line in enumerate(text.splitlines(), start=1):
        lower = line.lower()
        if any(tok in lower for tok in FORBIDDEN_DEPENDENCY_TOKENS):
            violations.append(f'{deps_path.name}:{line_no}: {line.strip()}')
    return violations


def check_apk_native_and_dex(apk_path: Path) -> tuple[list[str], list[str], dict[str, list[tuple[str, int]]]]:
    so_violations = []
    dex_violations = []
    abis_map: dict[str, list[tuple[str, int]]] = {}
    dex_count = 0

    with zipfile.ZipFile(apk_path, 'r') as zf:
        for info in zf.infolist():
            name = info.filename
            if name.startswith('lib/') and name.endswith('.so'):
                parts = name.split('/')
                abi = parts[1] if len(parts) >= 3 else 'unknown'
                so_name = parts[-1]
                abis_map.setdefault(abi, []).append((so_name, info.file_size))
                lower_so = so_name.lower()
                if any(tok in lower_so for tok in FORBIDDEN_SO_TOKENS):
                    so_violations.append(f'{name} ({info.file_size} bytes)')
            elif name.startswith('classes') and name.endswith('.dex') and '/' not in name:
                dex_count += 1
                dex_bytes = zf.read(info)
                for s in iter_dex_strings(dex_bytes):
                    for tok in FORBIDDEN_DEX_TOKENS:
                        if tok in s:
                            dex_violations.append(f'{name}: {s[:160]}')
                            break

    for req_abi in REQUIRED_ABIS:
        if req_abi not in abis_map:
            so_violations.append(f'MISSING required ABI directory: lib/{req_abi}/ (required for Skyworth TV / phone)')

    if dex_count == 0:
        dex_violations.append('No classes*.dex found in APK')

    return so_violations, dex_violations, abis_map


def fmt_mb(size_bytes: int) -> str:
    return f'{size_bytes / (1024 * 1024):.2f} MB ({size_bytes:,} bytes)'


def main() -> int:
    parser = argparse.ArgumentParser(description='Verify Lite APK contains zero LibVLC dependencies, .so libs, or DEX references.')
    parser.add_argument('--lite-apk', type=Path, required=True)
    parser.add_argument('--full-apk', type=Path, default=None)
    parser.add_argument('--deps-file', type=Path, default=None, help='Output of ./gradlew :app:dependencies --configuration liteReleaseRuntimeClasspath')
    args = parser.parse_args()

    failed = False
    print(f'=== Lite APK 3-Layer Purity Verification ===')
    print(f'Lite APK: {args.lite_apk} -> {fmt_mb(args.lite_apk.stat().st_size)}')
    if args.full_apk and args.full_apk.exists():
        lite_sz = args.lite_apk.stat().st_size
        full_sz = args.full_apk.stat().st_size
        saved = full_sz - lite_sz
        pct = (saved / full_sz * 100.0) if full_sz > 0 else 0.0
        print(f'Full APK: {args.full_apk} -> {fmt_mb(full_sz)}')
        print(f'Size Reduction: -{fmt_mb(saved)} (-{pct:.1f}%)')

    # Layer 1: Dependency graph
    if args.deps_file:
        dep_violations = check_dependencies_file(args.deps_file)
        if dep_violations:
            failed = True
            print('[FAIL] Layer 1 (Dependency Graph): Found forbidden LibVLC dependencies:')
            for v in dep_violations[:20]:
                print(f'  - {v}')
        else:
            print('[PASS] Layer 1 (Dependency Graph): 0 org.videolan / libvlc entries in Lite RuntimeClasspath.')
    else:
        print('[SKIP] Layer 1 (Dependency Graph): --deps-file not supplied.')

    # Layer 2 & 3: Native .so and DEX bytecode scan
    so_violations, dex_violations, abis_map = check_apk_native_and_dex(args.lite_apk)

    print('Native libraries in Lite APK:')
    for abi in sorted(abis_map.keys()):
        libs = sorted(abis_map[abi])
        total_abi = sum(sz for _, sz in libs)
        names = ', '.join(f'{n} ({sz / 1024:.0f} KB)' for n, sz in libs)
        print(f'  - {abi} [{total_abi / (1024 * 1024):.2f} MB]: {names}')

    if so_violations:
        failed = True
        print('[FAIL] Layer 2 (Native .so & ABI Check):')
        for v in so_violations[:20]:
            print(f'  - {v}')
    else:
        print('[PASS] Layer 2 (Native .so & ABI Check): 0 LibVLC native libs; arm64-v8a & armeabi-v7a both present.')

    if dex_violations:
        failed = True
        print('[FAIL] Layer 3 (DEX Class & String Scan): Found forbidden LibVLC references:')
        for v in dex_violations[:20]:
            print(f'  - {v}')
    else:
        print('[PASS] Layer 3 (DEX Class & String Scan): 0 Lorg/videolan/ or LibVLC references across all classes*.dex.')

    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
