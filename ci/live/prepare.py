"""Fetch test-only servers into the hosted runner's temporary directory."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import zipfile

ROOT = Path(os.environ["RUNNER_TEMP"]) / "graves-live"
AGENT = "GraveStonesPlus-CI/1.0 (https://github.com/BenCodez/GraveStonesPlus)"


def download(url, target=None, digest=None):
    if not url.startswith("https://"):
        raise ValueError(url)
    command = ["curl", "-fsSL", "--retry", "3", "--max-time", "180", "-A", AGENT, url]
    if target is None:
        return json.loads(subprocess.check_output(command))
    subprocess.run(command + ["-o", str(target)], check=True)
    if digest:
        with target.open("rb") as stream:
            actual = hashlib.file_digest(stream, digest[0]).hexdigest()
        if actual != digest[1]:
            raise ValueError(f"Wrong checksum for {target}")


def reports(version):
    # Resolve packet numbers from the exact game version instead of assuming they
    # are stable across releases. No game files are published as artifacts.
    manifest = download("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
    meta = next(entry for entry in manifest["versions"] if entry["id"] == version)
    jar = download(meta["url"])["downloads"]["server"]
    vanilla = ROOT / "vanilla.jar"
    download(jar["url"], vanilla, ("sha1", jar["sha1"]))
    with zipfile.ZipFile(vanilla) as bundle:
        game = next(name for name in bundle.namelist()
                    if name.startswith("META-INF/versions/") and name.endswith(".jar"))
        with zipfile.ZipFile(bundle.open(game)) as inner:
            (ROOT / "version.json").write_bytes(inner.read("version.json"))
    subprocess.run(["java", "-DbundlerMainClass=net.minecraft.data.Main", "-jar",
                    str(vanilla), "--reports"], cwd=ROOT, check=True, timeout=180)
    shutil.copy(ROOT / "generated/reports/packets.json", ROOT / "packets.json")


def prepare(server, version):
    target = ROOT / "server.jar"
    if server in ("paper", "folia"):
        builds = download(f"https://fill.papermc.io/v3/projects/{server}/versions/{version}/builds")
        build = next((item for item in builds if item["channel"] == "STABLE"), builds[0])
        print(server, version, build["id"], build["channel"], flush=True)
        jar = build["downloads"]["server:default"]
        download(jar["url"], target, ("sha256", jar["checksums"]["sha256"]))
    elif server == "spigot":
        tools = ROOT / "buildtools"
        tools.mkdir()
        download("https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/"
                 "artifact/target/BuildTools.jar", tools / "BuildTools.jar")
        # BuildTools returned 26.4.1 for the original 26.4 alias.
        revisions = ["26.4.1", "26.4", "26.4.1"] if version == "26.4" else [version] * 3
        for attempt, revision in enumerate(revisions):
            try:
                log = ROOT / f"buildtools-{attempt}.log"
                with log.open("wb") as output:
                    try:
                        subprocess.run(["java", "-jar", "BuildTools.jar", "--rev", revision,
                                        "--compile", "SPIGOT"], cwd=tools, stdout=output,
                                       stderr=subprocess.STDOUT, check=True, timeout=1500)
                    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                        subprocess.run(["tail", "-n", "80", str(log)], check=False)
                        raise
                break
            except subprocess.CalledProcessError:
                # Only retry early network failures, never a completed compilation.
                if attempt == 2 or (tools / "Spigot").exists():
                    raise
                time.sleep(15 * (attempt + 1))
        # A BuildTools revision can advance to a compatible patch release.
        built, = tools.glob("spigot-*.jar")
        resolved = built.stem.removeprefix("spigot-")
        if resolved != version and not resolved.startswith(version + "."):
            raise ValueError(f"Unexpected Spigot revision {resolved}")
        version = resolved
        shutil.copy(built, target)
    else:
        raise ValueError(server)
    (ROOT / "platform").write_text(server)
    return version


if __name__ == "__main__":
    server, version = sys.argv[1:]
    reports(prepare(server, version))
