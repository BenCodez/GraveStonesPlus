"""Offline export of modern Graves.yml records. Never connects to a database."""
import argparse
import base64
from pathlib import Path
from uuid import UUID

import yaml

COLUMNS = ("broken", "player_uuid", "player_name", "death_message", "time", "exp",
           "destroyed", "destroyed_time", "world_uuid", "x", "y", "z", "display_uuid",
           "interact_uuid", "grave_display_type", "items_encoded")


class StrictYaml(yaml.SafeLoader):
    def construct_mapping(self, node, deep=False):
        mapping = super().construct_mapping(node, deep)
        if len(mapping) != len(node.value):
            raise ValueError("Duplicate YAML key")
        return mapping


def number(value, bits=32, signed=False):
    if type(value) is not int or not (-(1 << (bits-1)) if signed else 0) <= value < 1 << (bits-1):
        raise ValueError("Invalid numeric value")
    return str(value)


def literal(value, limit):
    if not isinstance(value, str) or len(value.encode()) > limit:
        raise ValueError("Missing or oversized text")
    return "CONVERT(X'" + value.encode().hex() + "' USING utf8mb4)"


def identifier(value):
    return literal(str(UUID(value)), 36)


def export(document):
    data = yaml.load(document, Loader=StrictYaml)
    if not isinstance(data, dict) or not data or set(data) - {"graves", "brokengraves"}:
        raise ValueError("Expected a Graves.yml document")
    rows, identities = [], set()
    for broken, section in enumerate(("graves", "brokengraves")):
        records = data.get(section, [])
        if not isinstance(records, list):
            raise ValueError("Expected a list of grave records")
        for r in records:
            if r.get("Destroyed") is not bool(broken) or "Items" in r:
                raise ValueError("Inconsistent state or legacy inventory")
            payload = r["ItemsEncoded"]
            if not base64.b64decode(payload, validate=True).startswith(bytes.fromhex("aced0005")):
                raise ValueError("Missing serialized inventory header")
            display = r["GraveDisplayType"]
            if display not in ("PLAYER_HEAD", "DISPLAY_ENTITY", "CHEST"):
                raise ValueError("Unknown display type")
            row = [str(broken), identifier(r["UUID"]), literal(r["PlayerName"], 64),
                   literal(r.get("DeathMessage") or "", 65535), number(r["Time"], 64),
                   number(r["EXP"]), str(broken), number(r["DestroyedTime"], 64),
                   identifier(r["World"]), *(number(r[k], signed=True) for k in "XYZ"),
                   *(identifier(r[k]) if r.get(k) else "NULL" for k in ("DisplayUUID", "InteractUUID")),
                   literal(display, 32), literal(payload, 16777215)]
            identity = tuple(row[i] for i in (1, 4, 8, 9, 10, 11))
            if identity in identities:
                raise ValueError("Duplicate grave identity")
            identities.add(identity)
            rows.append("(" + ",".join(row) + ")")
    if not rows:
        raise ValueError("No records to export")
    columns = ",".join("`" + name + "`" for name in COLUMNS)
    # One atomic insert into a new InnoDB table. Never overwrite matching rows.
    return len(rows), ("SET SESSION sql_mode='STRICT_ALL_TABLES';\n"
                       "INSERT INTO `gravestones_graves` (" + columns + ") VALUES\n"
                       + ",\n".join(rows) + ";\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--output", type=Path, help="New SQL file. Omit for validation only.")
    options = parser.parse_args()
    count, sql = export(options.source.read_text(encoding="utf-8"))
    if options.output:
        with options.output.open("x", encoding="ascii") as target:
            target.write(sql)
    print(f"Validated {count} grave records, {len(sql)} SQL bytes")
