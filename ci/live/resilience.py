"""Destructive checkpoints apply only to the disposable CI child JVM and runner-local database."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from prepare import ROOT, download
from run import boot, fixture

TARGET = Path("GraveStonesPlus/target")
PLUGIN = Path("plugins/GraveStonesPlus")


def paid(work):
    config = work / PLUGIN / "Config.yml"
    config.write_text(config.read_text().replace("RemoteRecoveryCost: 0", "RemoteRecoveryCost: 14"))


def upgrade():
    work = ROOT / "upgrade"
    fixture(work)
    jar = work / "plugins/GraveStonesPlus.jar"
    shutil.copy(TARGET / "legacy.jar", jar)
    shutil.copy(TARGET / "legacy.yml", work / PLUGIN / "Config.yml")
    boot(work, "extra-legacy")
    if "ItemsEncoded" not in (work / PLUGIN / "Graves.yml").read_text():
        raise RuntimeError("2.0 did not publish a grave")
    shutil.copy(TARGET / "GraveStonesPlus.jar", jar)
    boot(work, "extra-upgrade")
    boot(work, "extra-upgraded")


def pair(name):
    work = shutil.copytree(ROOT / "seed", ROOT / name)
    whitelist = work / "whitelist.json"
    users = json.loads(whitelist.read_text())
    users.append({"name": "HelperTester", "uuid": "f56a0aaa-b57f-355b-8dad-58187ad2f64b"})
    whitelist.write_text(json.dumps(users))
    return work


def race():
    work = pair("race")
    boot(work, "extra-race")
    boot(work, "extra-race-restart")


def crash():
    work = ROOT / "crash"
    fixture(work)
    boot(work, "extra-warm")  # Persist world identity and empty player state.

    def published(line):
        if "[LiveProbe] CRASH_AFTER_CREATE" not in line:
            return False
        for _ in range(100):
            grave = next((work / PLUGIN).rglob("Graves.yml"), None)
            if grave is not None and grave.exists() and "ItemsEncoded" in grave.read_text():
                return True
            time.sleep(.1)
        raise RuntimeError("no published grave before interruption")

    boot(work, "extra-create", published)
    boot(work, "extra-restart")
    work = shutil.copytree(ROOT / "seed", ROOT / "interrupted")
    paid(work)
    service = work / "plugins/ProbeEconomy.jar"
    shutil.copy(TARGET / service.name, service)
    boot(work, "extra-interrupt", lambda line: "[Vault] CRASH_BEFORE_DEBIT" in line)
    service.unlink()
    boot(work, "extra-held")


def outage():
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        raise RuntimeError("requires a disposable GitHub-hosted runner")
    work = shutil.copytree(ROOT / "seed", ROOT / "outage")
    folder = work / PLUGIN
    source, = folder.rglob("Graves.yml")
    source.unlink()
    config = folder / "Config.yml"
    config.write_text((ROOT / "mysql-migrated" / PLUGIN / "Config.yml").read_text().replace(
        'Database: "migration"', 'Database: "outage"\n  UseSSL: true'))
    if 'Database: "outage"' not in config.read_text():
        raise RuntimeError("outage database not selected")
    mysql = ["mysql", "-uroot", "-proot", "-N", "outage"]
    with (ROOT.parent / "graves.sql").open() as sql:
        subprocess.run(mysql, stdin=sql, check=True)

    if any(folder.rglob("*.sql")):
        raise RuntimeError("dirty journal before outage")

    def cut(line):
        if "[LiveProbe] DISCONNECT_DATABASE" in line:
            subprocess.run(["sudo", "systemctl", "stop", "mysql"], check=True, timeout=25)
            if subprocess.run(["mysqladmin", "-uroot", "-proot", "ping"], timeout=5).returncode == 0:
                raise RuntimeError("database still reachable")
            (work / "disconnected").touch()
            for _ in range(150):
                if any(folder.rglob("*.sql")):
                    time.sleep(1)
                    subprocess.run(["sudo", "systemctl", "start", "mysql"], check=True, timeout=30)
                    # Verify the restarted test account can authenticate over TLS.
                    subprocess.run(mysql + ["--protocol=TCP", "--ssl-mode=REQUIRED", "-e", "SELECT 1"],
                                   check=True, timeout=10)
                    return False
                time.sleep(.1)
            raise RuntimeError("no durable SQL intent during outage")
        return False

    try:
        boot(work, "extra-outage", cut)
    finally:
        subprocess.run(["sudo", "systemctl", "start", "mysql"], check=True, timeout=30)
    if not (work / "disconnected").exists():
        raise RuntimeError("missing outage")
    boot(work, "extra-reconnected")
    rows = subprocess.check_output(mysql + ["-e", "SELECT broken FROM gravestones_graves"], text=True)
    if rows.strip() != "1" or any(folder.rglob("*.sql")):
        raise RuntimeError("unsettled journal or incorrect database state " + rows)


def modrinth(project, version, target):
    release = download("https://api.modrinth.com/v2/version/" + version)
    if release["project_id"] != project or release["id"] != version:
        raise RuntimeError("unexpected release " + version)
    jar = next(f for f in release["files"] if f["primary"])
    if not jar["url"].startswith("https://cdn.modrinth.com/data/" + project + "/versions/" + version + "/"):
        raise RuntimeError("unexpected artifact " + version)
    print(project, release["id"], jar["filename"], flush=True)
    download(jar["url"], target, ("sha512", jar["hashes"]["sha512"]))


def hooks():
    work = pair("hooks")
    paid(work)
    plugins = work / "plugins"
    download("https://nexus.bencodez.com/repository/maven-public/me/chancesd/pvpmanager/pvpmanager/4.0.30/pvpmanager-4.0.30.jar",
             plugins / "PvPManager.jar", ("sha256", "3cdcdee7b07374216e3b544c180a8d63e52f06dac1e3bd5278609e62db7b45d1"))
    download("https://repo.codemc.org/repository/maven-public/de/tr7zw/item-nbt-api-plugin/2.16.2/item-nbt-api-plugin-2.16.2.jar",
             plugins / "NBTAPI.jar", ("sha256", "5808e514107bc6c0b62a71f1bfa0a605e5467c7983c70bae2f41ff31b17e4ef4"))
    modrinth("1u6JkXh5", "YFnqiUlL", plugins / "worldedit.jar")
    modrinth("DKY9btbd", "pI4UHLJL", plugins / "worldguard.jar")
    modrinth("hXiIvTyT", "B0EYVC8h", plugins / "essentialsx.jar")
    download("https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar", plugins / "Vault.jar")
    regions = plugins / "WorldGuard/worlds/world/regions.yml"
    regions.parent.mkdir(parents=True, exist_ok=True)
    regions.write_text("""regions:
  release_control:
    type: cuboid
    min: {x: 64, y: -64, z: 0}
    max: {x: 70, y: 319, z: 7}
    priority: 0
    members: {}
    owners: {}
    flags: {block-break: deny}
""")
    boot(work, "extra-hooks")


def slimefun():
    from prepare import prepare
    prepare("paper", "1.20.4")
    work = ROOT / "slimefun"
    fixture(work)
    download("https://jitpack.io/com/github/Slimefun/Slimefun4/RC-36/Slimefun4-RC-36.jar",
             work / "plugins/Slimefun.jar", ("sha256", "707eb1cbdb84adcab841487ecb172bda8ddeaff156cc700245bda61af99c5f4b"))
    boot(work, "extra-slimefun")


if __name__ == "__main__":
    {"slimefun": slimefun, "upgrade": upgrade, "race": race, "crash": crash, "outage": outage, "hooks": hooks}[sys.argv[1]]()
