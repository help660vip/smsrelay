#!/usr/bin/env python3
"""Build a separate synthetic Android fixture JAR; never install or operate a device."""
import argparse
import json
from pathlib import Path
import zipfile
import build


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tools', type=Path, required=True)
    parser.add_argument('--jdk', type=Path, required=True)
    args = parser.parse_args()
    args.fetch_deps = False
    args.probe_only = True
    run = build.build(args)
    deps = build.dependencies(args.tools.resolve())
    jdk = build.jdk_tools(args.jdk)
    sources, hashes = build.snapshot_sources(run, (build.ROOT / 'tests/device').glob('*.java'))
    classes = run / 'device-classes'
    build.compile_java(jdk, sources, classes, [run / 'classes.jar', deps['android.jar']])
    fixture = run / 'fixture-classes.jar'
    build.archive(fixture, {p.relative_to(classes).as_posix(): (p.read_bytes(), 0o644)
                            for p in classes.rglob('*.class')})
    dex = run / 'device-dex'
    dex.mkdir()
    build.execute([jdk['java'], '-cp', deps['r8.jar'], 'com.android.tools.r8.D8',
                   '--min-api', '25', '--lib', deps['android.jar'], '--output', dex,
                   fixture, run / 'classes.jar', deps['android-mail.jar'], deps['android-activation.jar']])
    with zipfile.ZipFile(run / 'smsrelay.jar') as original:
        entries = {n: (original.read(n), 0o644) for n in original.namelist() if not n.endswith('.dex')}
    entries.update({p.name: (p.read_bytes(), 0o644) for p in dex.glob('*.dex')})
    output = run / 'smsrelay-device-tests.jar'
    build.archive(output, entries)
    digest = build.sha_file(output)
    (run / 'device-test-build.json').write_text(json.dumps({
        'fixture_sources_sha256': hashes, 'output_sha256': digest,
        'production_report': 'build-report.json', 'installable_module': False,
    }, indent=2) + '\n', encoding='utf-8')
    print('DEVICE_FIXTURE_ONLY: this is not a Magisk installation ZIP')


if __name__ == '__main__':
    main()
