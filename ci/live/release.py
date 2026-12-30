"""Release-boundary scenarios, each using a private stopped server copy."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import base64
import re
import shutil
import sys
import threading

from prepare import ROOT
from resilience import pair, paid, PLUGIN, TARGET
from run import boot, fixture


def regions():
    work = pair("regions")
    boot(work, "extra-regions")
    boot(work, "extra-regions-check")


def boundaries():
    work = pair("disconnect")
    boot(work, "extra-quit")
    boot(work, "extra-return")

    work = shutil.copytree(ROOT / "seed", ROOT / "charged")
    paid(work)
    service = work / "plugins/ProbeEconomy.jar"
    shutil.copy(TARGET / service.name, service)
    boot(work, "extra-revoke")
    if (work / "debits").exists():
        raise RuntimeError("revoked permission still charged")
    boot(work, "extra-charged", lambda line: "[Vault] CRASH_AFTER_DEBIT" in line)
    boot(work, "extra-held")
    if (work / "debits").read_text() != "14\n":
        raise RuntimeError("expected exactly one durable debit")

    work = ROOT / "cargo"
    fixture(work)
    boot(work, "extra-cargo")
    boot(work, "extra-collect")
    boot(work, "extra-check")
    work = pair("load")
    boot(work, "extra-load")


def damaged():
    import yaml
    work = shutil.copytree(ROOT / "seed", ROOT / "damaged")
    source, = (work / PLUGIN).rglob("Graves.yml")
    doc = yaml.safe_load(source.read_text())
    row, = doc["graves"]
    bad = dict(row, Time=row["Time"] - 1, X=row["X"] + 32, ItemsEncoded="not-valid-base64!")
    doc["graves"].append(bad)
    source.write_text(yaml.safe_dump(doc, sort_keys=False))
    boot(work, "extra-damaged")
    boot(work, "extra-recheck")
    if yaml.safe_load(source.read_text())["graves"] != [bad]:
        raise RuntimeError("damaged record lost or rewritten")


@contextmanager
def rate_limited_profiles():
    """Stand in for the account services and answer every request with 429."""
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def refuse(self):
            requests.append(self.path)
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            self.send_response(429)
            self.send_header("Content-Length", "0")
            self.end_headers()

        do_GET = do_POST = refuse

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as service:
        threading.Thread(target=service.serve_forever, daemon=True).start()
        host = f"http://127.0.0.1:{service.server_port}"
        # Up to 1.21.11 all three hosts are needed. Later versions ask one discovery host.
        names = ("session", "services", "profiles", "discovery")
        try:
            yield requests, [f"-Dminecraft.api.{name}.host={host}" for name in names]
        finally:
            service.shutdown()


def head_fixture(name):
    work = ROOT / name
    fixture(work)
    config = work / PLUGIN / "Config.yml"
    config.write_text(config.read_text().replace("GraveDisplayType: CHEST", "GraveDisplayType: PLAYER_HEAD"))
    if "GraveDisplayType: PLAYER_HEAD" not in config.read_text():
        raise RuntimeError("player head marker not selected")
    return work


def recover(work, name, options=()):
    """Claim after a clean restart, then prove the payout and the saved grave after another one."""
    boot(work, f"extra-{name}-claim", options=options)
    boot(work, f"extra-{name}-check", options=options)
    source, = (work / PLUGIN).rglob("Graves.yml")
    text = source.read_text()
    if "graves: []" not in text.splitlines() or text.count("Destroyed: true") != 1:
        raise RuntimeError("expected exactly one saved grave, marked as recovered")


def legacy_record(work):
    """Rewrite the saved grave as releases before 2.0 stored it: an item map and no marker type."""
    source, = (work / PLUGIN).rglob("Graves.yml")
    text, removed = re.subn(r"(?m)^  (?:ItemsEncoded|GraveDisplayType): .*\n(?:    .*\n)*", "", source.read_text())
    items = "  Items:\n"
    for slot, kind, amount in ((0, "DIAMOND", 13), (-1, "IRON_HELMET", 1), (-5, "EMERALD", 3)):
        items += (f"    {slot}:\n      ==: org.bukkit.inventory.ItemStack\n      v: 3465\n"
                  f"      type: {kind}\n      amount: {amount}\n")
    text, added = re.subn(r"(?m)^  EXP: 17$", lambda row: items + row.group(), text)
    if (removed, added) != (2, 1):
        raise RuntimeError("unexpected grave record")
    source.write_text(text)


def water():
    work = head_fixture("water")
    boot(work, "extra-water")
    recover(work, "water")


def profiles():
    work = head_fixture("profile")
    with rate_limited_profiles() as (requests, options):
        boot(work, "extra-profile", options=options)
        legacy = shutil.copytree(work, ROOT / "records")
        recover(work, "profile", options)
    if not requests:
        raise RuntimeError("no profile request reached the rate-limited service")
    print("Refused account service requests:", len(requests), sorted(set(requests)))
    # The same head marker is what a release before 2.0 left in the world.
    legacy_record(legacy)
    boot(legacy, "extra-records-stop")
    recover(legacy, "records")


def held(work):
    """The saved grave and the reservation with its evidence, for a recovery that was never paid."""
    graves, claims = ((work / PLUGIN / name).read_text() for name in ("Graves.yml", "selected-claims.yml"))
    reservation = re.search(r"RESERVED:[0-9a-f-]{36}:([\w+/=]+)", claims)
    evidence = base64.b64decode(reservation.group(1)).decode().upper() if reservation else ""
    if "brokengraves: []" not in graves or graves.count("Destroyed: false") != 1 or "  EXP: 17\n" not in graves:
        raise RuntimeError("the interrupted recovery lost its saved grave")
    if any(text not in evidence for text in ("EXPERIENCE: 17", "DIAMOND", "IRON_HELMET", "EMERALD")):
        raise RuntimeError("the interrupted recovery lost its evidence")
    return graves, claims


def stopping():
    """Shut down after a claim is reserved, then in the tick of a payout."""
    work = shutil.copytree(ROOT / "seed", ROOT / "stopping")
    boot(work, "extra-stopping")
    saved = held(work)
    for phase in ("claim", "check"):
        boot(work, f"extra-stopping-{phase}")
        if held(work) != saved:
            raise RuntimeError("a restart changed the held recovery")
    work = shutil.copytree(ROOT / "seed", ROOT / "paying")
    for phase in ("", "-claim", "-check"):
        boot(work, f"extra-paying{phase}")


def recovery():
    water()
    profiles()
    stopping()


if __name__ == "__main__":
    {"regions": regions, "boundaries": boundaries, "damaged": damaged, "recovery": recovery}[sys.argv[1]]()
