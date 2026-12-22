"""Release-boundary scenarios, each using a private stopped server copy."""
import shutil
import sys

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


if __name__ == "__main__":
    {"regions": regions, "boundaries": boundaries, "damaged": damaged}[sys.argv[1]]()
