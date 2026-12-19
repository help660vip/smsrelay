#!/usr/bin/env python3
"""Check a local module ZIP against this checkout's explicit packaging whitelist."""
import argparse
import hashlib
import io
from pathlib import Path
import re
import stat
import zipfile
import build


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('zip', type=Path)
    args = parser.parse_args()
    with zipfile.ZipFile(args.zip) as outer:
        expected = set(build.MODULE_FILES) | {'smsrelay.jar', 'LICENSE', 'THIRD_PARTY_NOTICES.md'}
        assert set(outer.namelist()) == expected and len(outer.namelist()) == len(expected), 'package whitelist'
        for item in outer.infolist():
            build.safe_name(item.filename)
            mode = item.external_attr >> 16
            assert stat.S_ISREG(mode), 'non-regular member'
            assert stat.S_IMODE(mode) == (0o755 if item.filename in build.EXECUTABLES else 0o644), 'mode'
            if item.filename != 'smsrelay.jar':
                data = outer.read(item)
                assert b'\r' not in data and not data.startswith(b'\xef\xbb\xbf'), 'LF/UTF-8'
        assert outer.read('config/config.json') == build.text_bytes(build.ROOT / 'module/config/config.json'), 'non-template config'
        prop = outer.read('module.prop').decode()
        version = re.search(r'^version=(.*)$', prop, re.M)[1]
        source = (build.ROOT / 'src/dev/smsrelay/RelayCore.java').read_text()
        assert f'VERSION = "{version}"' in source, 'version mismatch'
        with zipfile.ZipFile(io.BytesIO(outer.read('smsrelay.jar'))) as jar:
            assert not any(n.endswith('.class') for n in jar.namelist()), 'host class packaged'
            for library in ('android-mail', 'android-activation'):
                assert any(n.startswith(f'third-party/{library}/') for n in jar.namelist()), 'license missing'
            dex = [n for n in jar.namelist() if re.fullmatch(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex', n)]
            assert 'classes.dex' in dex, 'DEX missing'
            for name in dex:
                data = jar.read(name)
                # DEX 037 is supported since Android 7; requiring only 035 would reject valid min-api25 output.
                assert data[:8] in (b'dex\n035\0', b'dex\n037\0'), 'DEX version exceeds min-api25'
                for fixture in (b'DeliveryFixture', b'ControlSocketTest', b'UpgradeAudit'):
                    assert fixture not in data, 'device-only fixture packaged'
        print('\n'.join(sorted(expected)))
    digest = hashlib.sha256(args.zip.read_bytes()).hexdigest()
    expected_sha = args.zip.with_name(args.zip.name + '.sha256').read_text().split()[0]
    assert digest == expected_sha, 'SHA-256 sidecar mismatch'
    print(f'PACKAGE_CHECK_OK version={version} members={len(expected)} sha256={digest}')


if __name__ == '__main__':
    main()
