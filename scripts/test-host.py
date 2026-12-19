#!/usr/bin/env python3
"""Run isolated synthetic host regressions; never start the daemon or contact a device."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

sys.dont_write_bytecode = True
import build


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tools", required=True, type=Path)
    parser.add_argument("--jdk", required=True, type=Path)
    parser.add_argument("--host-json", required=True, type=Path,
                        help="Locked android-json.jar (real host JSON, not SDK stubs)")
    parser.add_argument("--node", default="node", help="Node executable for offline WebUI tests")
    parser.add_argument("--node-modules", type=Path, help="Explicit directory containing jsdom 26.1.0")
    parser.add_argument("--skip-web", action="store_true", help="Explicitly skip both Node test suites")
    parser.add_argument("--skip-web-race", action="store_true", help="Explicitly skip jsdom race tests")
    args = parser.parse_args()
    try:
        deps = build.dependencies(args.tools.expanduser().resolve(), with_r8=False)
        _, linux = build.locks()
        host_json = build.verify(args.host_json.expanduser().resolve(), linux["host_json"])
        jdk = build.jdk_tools(args.jdk)
        env = os.environ.copy()
        if args.node_modules:
            env["NODE_PATH"] = str(args.node_modules.expanduser().resolve())
        if not args.skip_web:
            node = shutil.which(args.node)
            if not node:
                raise ValueError(f"Missing Node executable: {args.node}; provide --node or explicitly --skip-web")
            args.node = str(Path(node).resolve())
            if not args.skip_web_race:
                check = subprocess.run([args.node, "-e", "console.log(require('jsdom/package.json').version)"],
                                       cwd=build.ROOT, env=env, text=True, capture_output=True)
                if check.returncode or check.stdout.strip() != "26.1.0":
                    raise ValueError("jsdom 26.1.0 required; provide --node-modules or explicitly --skip-web-race. "
                                     "No packages are installed automatically.")
        run = build.new_run("host")
        print(f"Host test run: {run}", flush=True)
        # Snapshot only public test fixtures. Tests' relative build paths remain inside this run.
        fixture = run / "module/config/config.json"
        fixture.parent.mkdir(parents=True)
        fixture.write_bytes(build.text_bytes(build.ROOT / "module/config/config.json"))
        (run / "build").mkdir()
        production, hashes = build.snapshot_sources(run, (build.ROOT / "src").rglob("*.java"))
        test_paths = [*(build.ROOT / "tests").glob("*.java"),
                      *(build.ROOT / "tests/host").rglob("*.java")]
        tests, test_hashes = build.snapshot_sources(run, test_paths)
        hashes.update(test_hashes)
        production_classes, host_classes = run / "classes-production", run / "classes-host"
        # Production is compiled against the real SDK independently of all test stubs.
        build.compile_java(jdk, production, production_classes,
                           [deps[n] for n in ("android.jar", "android-mail.jar", "android-activation.jar")])
        cp = [host_json, deps["android.jar"], deps["android-mail.jar"], deps["android-activation.jar"]]
        build.compile_java(jdk, tests, host_classes, [production_classes, *cp])
        executed = []
        # Deliberately do not launch Main, SelfTest or a device/transport integration test.
        for name in ("RulesTest", "dev.smsrelay.SampleMailTest", "dev.smsrelay.SmsMailTest", "dev.smsrelay.AutoMailTest", "dev.smsrelay.MaintenanceTest",
                     "dev.smsrelay.LifecycleTest", "dev.smsrelay.QueueConfigTest"):
            build.execute([jdk["java"], "-cp", os.pathsep.join(map(str,
                          [host_classes, production_classes, *cp])), name], cwd=run)
            executed.append(name)
        skipped = []
        for filename, skip in (("WebUiTest.cjs", args.skip_web),
                               ("WebUiRaceTest.cjs", args.skip_web or args.skip_web_race)):
            if skip:
                print(f"SKIPPED explicitly: {filename}")
                skipped.append(filename)
            else:
                for relative in ("module/webroot/index.html", "tests/" + filename):
                    target = run / relative
                    if not target.exists():
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(build.text_bytes(build.ROOT / relative))
                    hashes[relative] = build.digest(target)
                build.execute([args.node, run / "tests" / filename], cwd=run, env=env)
                executed.append(filename)
        report = {"executed": executed, "skipped": skipped, "jdk": jdk["version"],
                  "sources_sha256": hashes, "fixture_sha256": build.digest(fixture),
                  "dependencies_sha256": {name: build.digest(path) for name, path in deps.items()},
                  "host_json_sha256": build.digest(host_json)}
        (run / "test-report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", "utf-8")
        print(f"HOST_TESTS_OK suites={len(executed)} skipped={len(skipped)} report={run / 'test-report.json'}")
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
