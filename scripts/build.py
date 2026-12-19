#!/usr/bin/env python3
"""Offline-first, isolated, deterministic Linux build (no device operations)."""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parent.parent
STAMP = (2026, 1, 1, 0, 0, 0)
MODULE_FILES = (
    "module.prop", "service.sh", "notify-stopped.sh", "action.sh", "smsrelay",
    "uninstall.sh", "customize.sh", "skip_mount", "config/config.json",
    "webctl", "webroot/index.html",
)
EXECUTABLES = {"service.sh", "notify-stopped.sh", "action.sh", "smsrelay",
               "uninstall.sh", "customize.sh", "webctl"}


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def locks():
    windows = json.loads((ROOT / "scripts/tools.lock.json").read_text("utf-8"))
    linux = json.loads((ROOT / "scripts/tools-linux.lock.json").read_text("utf-8"))
    return {item["name"]: item for item in windows}, linux


def verify(path, item):
    path = Path(path)
    if not path.is_file():
        raise ValueError(f"Missing dependency: {path}; provide the locked file at this path. "
                         "build.py --fetch-deps can fetch build dependencies, not host-only tools.")
    actual = digest(path)
    if actual != item["sha256"]:
        raise ValueError(f"SHA256 mismatch: {path}; expected {item['sha256']}, got {actual}. "
                         "Existing files are never replaced automatically.")
    return path


def download(path, item):
    """Publish only a complete verified download, without overwriting existing files."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".dependency-", dir=path.parent) as temp:
        incoming = Path(temp) / "download"
        print(f"Download {item['url']}", flush=True)
        with urllib.request.urlopen(item["url"], timeout=90) as source, incoming.open("wb") as out:
            shutil.copyfileobj(source, out)
        verify(incoming, item)
        # A hard link publishes atomically and fails if another process created path.
        os.link(incoming, path)


def dependency(tools, item, fetch=False):
    path = tools / item["name"]
    if not path.exists() and fetch:
        download(path, item)
    return verify(path, item)


def dependencies(tools, fetch=False, with_r8=True):
    common, linux = locks()
    android = tools / "android.jar"
    if not android.exists() and fetch:
        archive = dependency(tools, common[linux["android"]["archive_lock"]], True)
        with zipfile.ZipFile(archive) as src:
            payload = src.read(linux["android"]["member"])
        if hashlib.sha256(payload).hexdigest() != linux["android"]["sha256"]:
            raise ValueError("Locked SDK archive contains an unexpected android.jar")
        with android.open("xb") as dest:
            dest.write(payload)
    result = {"android.jar": verify(android, linux["android"])}
    names = ["android-mail.jar", "android-activation.jar"]
    if with_r8:
        names.append("r8.jar")
    for name in names:
        result[name] = dependency(tools, common[name], fetch)
    return result


def jdk_tools(path):
    path = Path(path).expanduser().resolve()
    bindir = path if path.name == "bin" else path / "bin"
    result = {name: bindir / name for name in ("java", "javac")}
    for binary in result.values():
        if not binary.is_file() or not os.access(binary, os.X_OK):
            raise ValueError(f"Missing executable: {binary}; pass --jdk JDK_HOME (or its bin directory)")
    version = subprocess.run([str(result["java"]), "-version"], check=True,
                             capture_output=True, text=True)
    text = (version.stdout + version.stderr).strip()
    if not re.search(r'version "17[.\"]', text):
        raise ValueError(f"JDK 17 required for the pinned D8 toolchain; found {text}")
    result["version"] = text
    return result


def execute(command, cwd=ROOT, env=None):
    print("+ " + " ".join(map(str, command)), flush=True)
    subprocess.run(list(map(str, command)), cwd=cwd, env=env, check=True)


def new_run(label):
    base = ROOT / "build"
    base.mkdir(exist_ok=True)
    return Path(tempfile.mkdtemp(prefix=label + "-", dir=base))


def text_bytes(path):
    return path.read_text(encoding="utf-8-sig").replace("\r\n", "\n").replace("\r", "\n").encode("utf-8")


def safe_name(name):
    parsed = PurePosixPath(name)
    if not name or "\\" in name or parsed.is_absolute() or ".." in parsed.parts:
        raise ValueError(f"Unsafe archive member: {name!r}")


def archive(path, entries):
    """Stored ZIP avoids dependence on host zlib versions; all metadata is explicit."""
    with zipfile.ZipFile(path, "x", compression=zipfile.ZIP_STORED) as out:
        for name, (data, mode) in sorted(entries.items()):
            safe_name(name)
            info = zipfile.ZipInfo(name, STAMP)
            info.create_system = 3
            info.external_attr = (stat.S_IFREG | mode) << 16
            info.compress_type = zipfile.ZIP_STORED
            out.writestr(info, data)


def snapshot_sources(run, paths):
    sources, hashes = [], {}
    for path in sorted(paths):
        relative = path.relative_to(ROOT)
        if path.is_symlink():
            raise ValueError(f"Refusing source symlink: {relative}")
        data = text_bytes(path)
        dest = run / "snapshot" / relative
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        sources.append(dest)
        hashes[relative.as_posix()] = hashlib.sha256(data).hexdigest()
    if not sources:
        raise ValueError("No Java source files found")
    return sources, hashes


def compile_java(jdk, sources, classes, classpath):
    classes.mkdir(parents=True)
    execute([jdk["javac"], "-encoding", "UTF-8", "-source", "8", "-target", "8",
             "-classpath", os.pathsep.join(map(str, classpath)), "-d", classes, *sources])


def sha_file(path):
    value = digest(path)
    path.with_name(path.name + ".sha256").write_text(f"{value}  {path.name}\n", encoding="utf-8")
    print(f"{path} SHA256={value}", flush=True)
    return value


def build(args):
    tools = args.tools.expanduser().resolve()
    deps = dependencies(tools, args.fetch_deps)
    jdk = jdk_tools(args.jdk)
    run = new_run("linux")
    print(f"Build run: {run}", flush=True)
    sources, inputs = snapshot_sources(run, (ROOT / "src").rglob("*.java"))
    classes, dex = run / "classes", run / "dex"
    compile_java(jdk, sources, classes, [deps[n] for n in
                 ("android.jar", "android-mail.jar", "android-activation.jar")])
    archive(run / "classes.jar", {p.relative_to(classes).as_posix(): (p.read_bytes(), 0o644)
                                for p in classes.rglob("*.class")})
    dex.mkdir()
    execute([jdk["java"], "-cp", deps["r8.jar"], "com.android.tools.r8.D8", "--min-api", "25",
             "--lib", deps["android.jar"], "--output", dex, run / "classes.jar",
             deps["android-mail.jar"], deps["android-activation.jar"]])
    entries = {}
    for path in sorted(dex.glob("*.dex")):
        if not re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", path.name):
            raise ValueError(f"Unexpected DEX name: {path.name}")
        payload = path.read_bytes()
        if not payload.startswith(b"dex\n"):
            raise ValueError(f"Invalid DEX magic: {path.name}")
        entries[path.name] = (payload, 0o644)
    if "classes.dex" not in entries:
        raise ValueError("D8 did not produce classes.dex")
    for dep in ("android-mail", "android-activation"):
        licenses = 0
        with zipfile.ZipFile(deps[dep + ".jar"]) as src:
            for item in sorted(src.infolist(), key=lambda info: info.filename):
                name = item.filename
                if item.is_dir() or name.endswith(".class") or re.fullmatch(
                        r"META-INF/(MANIFEST\.MF|.*\.(SF|RSA|DSA|EC))", name, re.I):
                    continue
                safe_name(name)
                if re.search("LICENSE|NOTICE|COPYING", name, re.I):
                    name = f"third-party/{dep}/{name}"
                    licenses += 1
                payload = src.read(item)
                if name in entries:
                    if entries[name][0] != payload:
                        raise ValueError(f"Conflicting dependency resource: {name}")
                    continue
                entries[name] = (payload, 0o644)
        if not licenses:
            raise ValueError(f"No license/notice found in {dep}.jar")
    jar = run / "smsrelay.jar"
    archive(jar, entries)
    outputs = {jar.name: sha_file(jar)}
    if not args.probe_only:
        package = {}
        for name in MODULE_FILES:
            source = ROOT / "module" / name
            if source.is_symlink():
                raise ValueError(f"Refusing module symlink: {name}")
            payload = b"" if name == "skip_mount" else text_bytes(source)
            package[name] = (payload, 0o755 if name in EXECUTABLES else 0o644)
            inputs["module/" + name] = hashlib.sha256(payload).hexdigest()
        version = re.search(r"^version=([^\n]+)$", package["module.prop"][0].decode(), re.M)
        if not version or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+-]*", version[1]):
            raise ValueError("module.prop must contain a safe nonempty version")
        package["smsrelay.jar"] = (jar.read_bytes(), 0o644)
        for name in ("LICENSE", "THIRD_PARTY_NOTICES.md"):
            payload = text_bytes(ROOT / name)
            package[name] = (payload, 0o644)
            inputs[name] = hashlib.sha256(payload).hexdigest()
        output = run / f"smsrelay-{version[1]}.zip"
        archive(output, package)
        outputs[output.name] = sha_file(output)
    report = {"jdk": jdk["version"], "zip_timestamp": list(STAMP), "zip_compression": "stored",
              "minimum_android_api": 25, "inputs_sha256": inputs,
              "dependencies_sha256": {name: digest(path) for name, path in deps.items()},
              "outputs_sha256": outputs, "probe_only": args.probe_only}
    (run / "build-report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", "utf-8")
    print(f"Audit report: {run / 'build-report.json'}")
    return run


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tools", required=True, type=Path, help="Directory containing locked dependency JARs")
    parser.add_argument("--jdk", required=True, type=Path, help="Explicit JDK 17 home or bin directory")
    parser.add_argument("--fetch-deps", action="store_true", help="Download missing locked public dependencies")
    parser.add_argument("--probe-only", action="store_true", help="Build DEX JAR only; do not make module ZIP")
    args = parser.parse_args()
    try:
        build(args)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
