"""Boot one disposable, loopback-only server per scenario, always tear down."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import queue
import re
import shutil
import subprocess
import sys
import threading
import time

from client import play
from prepare import ROOT, download


def fixture(directory):
    plugins = directory / "plugins"
    plugin = plugins / "GraveStonesPlus"
    plugin.mkdir(parents=True)
    shutil.copy("GraveStonesPlus/target/GraveStonesPlus.jar", plugins)
    shutil.copy(ROOT / "LiveProbe.jar", plugins)
    config = Path("GraveStonesPlus/src/main/resources/Config.yml").read_text()
    marker = {"head": "PLAYER_HEAD", "display": "DISPLAY_ENTITY"}.get(directory.name, "CHEST")
    if marker != "CHEST":
        shutil.copy(ROOT / "PlaceholderAPI.jar", plugins)
    config = config.replace("GraveDisplayType: PLAYER_HEAD", "GraveDisplayType: " + marker)
    config = config.replace("RequireInventorySpace: false", "RequireInventorySpace: true")
    if directory.name == "paid":
        shutil.copy("GraveStonesPlus/target/ProbeEconomy.jar", plugins)
        config = config.replace("RemoteRecoveryCost: 0", "RemoteRecoveryCost: 14")
    if directory.name == "mysql":
        config = config.replace("DataStorage: FLATFILE", "DataStorage: MYSQL")
        config = config.replace('Password: ""', 'Password: "root"')
    (plugin / "Config.yml").write_text(config)
    (directory / "eula.txt").write_text("eula=true\n")
    # OfflinePlayer:PerkTester is the only whitelisted identity, never an operator.
    (directory / "whitelist.json").write_text(
        '[{"uuid":"a3fee217-77dc-343c-9975-9cf4c124f713","name":"PerkTester"}]')
    (directory / "server.properties").write_text("""server-ip=127.0.0.1
server-port=25565
online-mode=false
white-list=true
enforce-secure-profile=false
network-compression-threshold=-1
enable-rcon=false
enable-query=false
spawn-protection=0
view-distance=3
simulation-distance=3
level-type=minecraft:flat
generator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:grass_block","height":3}],"biome":"minecraft:plains"}
difficulty=peaceful
generate-structures=false
""")


# These scenarios finish before a player could join.
PLAYERLESS = {"extra-slimefun", "extra-records-stop"}


def boot(directory, scenario, checkpoint=None, options=()):
    spigot = (ROOT / "platform").read_text().strip() == "spigot"
    # Use the same heap and native runner CPU count on both servers.
    options = ["-Xms512M", "-Xmx2G", *options]
    command = ["java", *options, "-Dlive.scenario=" + scenario, "-jar", str(ROOT / "server.jar")]
    if spigot:
        command.append("--nojline")
    command.append("nogui")
    lines = queue.Queue()
    controls = queue.Queue()
    interact = None
    with subprocess.Popen(command, cwd=directory, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True, errors="replace") as server:
        def capture():
            with (ROOT / (scenario + ".log")).open("w") as log:
                for line in server.stdout:
                    log.write(line)
                    print(line, end="", flush=True)
                    lines.put(line)
                lines.put(None)

        reader = threading.Thread(target=capture, daemon=True)
        reader.start()
        pool = ThreadPoolExecutor(max_workers=2)
        helper_action = None
        helper_controls = queue.Queue()
        helper = None
        killed = False
        client = None
        deadline = time.monotonic() + 300
        passed = False
        try:
            while time.monotonic() < deadline:
                if helper and helper.done() and scenario != "extra-quit":
                    helper.result()
                    raise RuntimeError("helper left")
                if client and client.done():
                    client.result()
                    raise RuntimeError("player left")
                try:
                    line = lines.get(timeout=1)
                except queue.Empty:
                    continue
                if line is None:
                    raise RuntimeError("server stopped before completing " + scenario)
                if "PROBE_FAILED" in line or "Could not pass event" in line or "Error occurred while enabling" in line:
                    raise RuntimeError(line)
                if scenario not in PLAYERLESS and client is None and "Done (" in line and "For help" in line:
                    client = pool.submit(play, ROOT, controls)
                    if scenario.startswith("extra-race") or scenario in (
                            "extra-hooks", "extra-quit", "extra-return", "extra-load", "extra-regions", "extra-regions-check"):
                        helper = pool.submit(play, ROOT, helper_controls, "HelperTester")
                    deadline = time.monotonic() + (150 if scenario in ("extra-outage", "extra-load", "extra-collect") else 75)
                if client and checkpoint and checkpoint(line):
                    server.kill()
                    if server.wait(timeout=10) != -9:
                        raise RuntimeError("child JVM survived SIGKILL")
                    killed = True
                    passed = True
                    break
                if client and "[LiveProbe] PROBE_ACTION " in line:
                    cue = line.split("PROBE_ACTION ", 1)[1].strip()
                    if cue == "helper-respawn":
                        if not helper_action:
                            helper_action = helper_controls.get(timeout=5)
                        helper_action("respawn")
                    else:
                        interact = interact or controls.get(timeout=5)
                        interact(cue)
                if (client or scenario in PLAYERLESS) and "[LiveProbe] PROBE_PASSED " + scenario in line:
                    passed = True
                    break
            if not passed:
                raise TimeoutError(scenario)
        finally:
            forced = False
            if server.poll() is None:
                try:
                    server.stdin.write("stop\n")
                    server.stdin.flush()
                    server.wait(timeout=90)
                except (BrokenPipeError, subprocess.TimeoutExpired):
                    server.kill()
                    server.wait()
                    forced = True
            reader.join(timeout=10)
            pool.shutdown(wait=True)
            if forced:
                raise RuntimeError("Spigot or Paper did not stop cleanly")
        if reader.is_alive():
            raise RuntimeError("Incomplete server log")
        if server.returncode != 0 and not killed:
            raise RuntimeError(f"Server exited {server.returncode}")
        log = (ROOT / (scenario + ".log")).read_text()
        # Inspect shutdown output too, including warnings missed by severity-only checks.
        log = re.sub(r"\x1b\[[0-9;]*m|§.", "", log)
        if "PROBE_FAILED" in log:
            raise RuntimeError("probe failure during " + scenario)
        if not scenario.startswith("extra-") and (ROOT / "platform").read_text().strip() in ("paper", "spigot"):
            if scenario.endswith("-death"):
                required = {"items-and-fee", "policies-and-placement", "protection"}
                if scenario == "paid-death":
                    required.add("paid-retry")
                    if re.findall(r"TEST_DEBIT ([0-9]+)", log) != ["1", "2"]:
                        raise RuntimeError("Expected one declined charge followed by one successful charge")
                elif scenario in ("head-death", "display-death"):
                    required.update({"placeholders", "historical-recreation", "expiry"})
                else:
                    required.update({"reminder", "denied-grant", "track-grant", "navigation-and-menu", "reload"})
            elif scenario.endswith("-claim"):
                required = {"reminder", "revoke", "recover-grant", "preview"}
            else:
                required = {"paid-archive", "replay-denied"}
            seen = set(re.findall(r"\[LiveProbe\] FEATURE_OK " + re.escape(scenario) + r" ([a-z-]+)", log))
            if required - seen:
                raise RuntimeError(f"{scenario} missing feature checks {sorted(required - seen)}")
        if scenario == "extra-outage" and "[LiveProbe] OUTAGE_RESULT HELD" in log:
            # JDBC may exhaust its deadline before the service resumes. Only a
            # durable, explicitly retained transition qualifies for replay.
            expected = ("SQL transition retained for durable recovery; SQL acknowledgment unavailable.",
                        "Grave payout completed but completion record could not be saved; durable reservation still prevents replay.")
            before, _, after = log.partition("[LiveProbe] DISCONNECT_DATABASE")
            if not all(after.count(message) == 1 for message in expected):
                raise RuntimeError("missing retained transition evidence")
            log = before + "\n".join(line for line in after.splitlines()
                    if not line.endswith(expected + ("[STDERR] Unable to obtain a SQL pool connection",)))
        if scenario == "extra-damaged":
            expected = "[GraveStonesPlus] Grave reload owner publication failed; inspect configuration before retrying."
            if log.count(expected) != 1 or "[LiveProbe] INVALID_RELOAD" not in log:
                raise RuntimeError("missing failed configuration reload")
            log = "\n".join(line for line in log.splitlines() if not line.endswith(expected))
        error = re.search(r"[ /](?:ERROR|SEVERE)\]:\s*\[GraveStonesPlus\].*", log)
        if error:
            raise RuntimeError(error.group())
        for failure in ("Error occurred while disabling", "generated an exception", "Could not pass event",
                        "Failed to shut down",
                        "Could not save grave", "zip file closed"):
            if failure in log:
                raise RuntimeError(failure)


if __name__ == "__main__":
    case = sys.argv[1]
    work = ROOT / case
    if case == "mysql-migrated":
        # Reuse the stopped pre-claim world, player data, and ledger. Only SQL
        # may supply the grave. A fallback to the source YAML must fail.
        folder = work / "plugins" / "GraveStonesPlus"
        source, = folder.rglob("Graves.yml")
        source.rename(ROOT / "unused-source.yml")
        config = folder / "Config.yml"
        text = Path("GraveStonesPlus/src/main/resources/Config.yml").read_text()
        text = text.replace("GraveDisplayType: PLAYER_HEAD", "GraveDisplayType: CHEST")
        text = text.replace("RequireInventorySpace: false", "RequireInventorySpace: true")
        text = text.replace("DataStorage: FLATFILE", "DataStorage: MYSQL")
        text = text.replace('Password: ""', 'Password: "root"')
        text = text.replace('Database: "gravestones"', 'Database: "migration"')
        if 'Database: "migration"' not in text:
            raise RuntimeError("Migration database not selected")
        config.write_text(text)
        for phase in ("claim", "verify"):
            boot(work, case + "-" + phase)
        sys.exit(0)
    if case == "markers":
        # The Maven compile dependency omits bStats. Use the installable 2.12.3 release.
        release = download("https://api.modrinth.com/v2/version/pIvQcXW8")
        if release["project_id"] != "lKEzGugV" or release["version_number"] != "2.12.3":
            raise RuntimeError("Unexpected PlaceholderAPI release")
        jar, = [entry for entry in release["files"] if entry["primary"]]
        if not jar["url"].startswith("https://cdn.modrinth.com/data/lKEzGugV/versions/pIvQcXW8/"):
            raise RuntimeError("Unexpected PlaceholderAPI artifact")
        download(jar["url"], ROOT / "PlaceholderAPI.jar", ("sha512", jar["hashes"]["sha512"]))
        for kind in ("head", "display"):
            fixture(ROOT / kind)
            boot(ROOT / kind, kind + "-death")
        sys.exit(0)
    fixture(work)
    if case == "paid":
        boot(work, "paid-death")
        sys.exit(0)
    for phase in ("death", "claim", "verify"):
        boot(work, case + "-" + phase)
        if case == "flatfile" and phase == "death":
            shutil.copytree(work, ROOT / "mysql-migrated")
            shutil.copytree(work, ROOT / "seed")
            source, = (work / "plugins" / "GraveStonesPlus").rglob("Graves.yml")
            shutil.copy(source, ROOT / "before-claim.yml")
