#!/usr/bin/env python3
"""Copy a phone-speed table into the app, without internal rows.

Source: the website's lib/phone-speed-table.json (measured rows plus rows predicted from benchmark scores; rebuilt with
its scripts/phone-speed/build.py), or a bench phone_speed_db.json. The app fetches the website's copy once per version,
so the asset matters on a first run without network.

Rows with "internal": true are dropped (the bench pipeline sets it, e.g. on Google Tensor NPU rows, whose terms forbid
publishing them); the filter is only that flag. The app also ignores them at runtime (shared PhoneSpeedDb.parse) and
PhoneSpeedDbAssetTest fails if one is shipped.

Usage: import_phone_speed_db.py <phone-speed-table.json or bench phone_speed_db.json> [--write]
Without --write the filtered file is printed; with it, app/src/main/assets/phone_speed_db.json is replaced
(it is tracked in git, so the previous version stays in history).
"""
import json
import pathlib
import sys

FIELDS = ["model", "soc_manufacturer", "soc_model", "ram_tier_gb", "backend_default", "model_id",
          "prepare_s", "voice_s", "photo_s", "photo_attached_voice_s", "internal", "basis"]
ASSET = pathlib.Path(__file__).resolve().parents[2] / "app/src/main/assets/phone_speed_db.json"


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    src = json.loads(pathlib.Path(args[0]).read_text())
    if src.get("version") != 1:
        print(f"unsupported version {src.get('version')}", file=sys.stderr)
        return 1
    kept, dropped = [], 0
    for row in src.get("rows", []):
        if row.get("internal") is True:
            dropped += 1
            continue
        if row.get("voice_s") is None or not row.get("model_id"):
            dropped += 1
            continue
        out = {k: row.get(k) for k in FIELDS}
        out["internal"] = False
        out["basis"] = row.get("basis") or "measured"  # bench files are all measured
        kept.append(out)
    doc = {"version": 1, "generated": src.get("generated", ""), "rows": kept}
    text = json.dumps(doc, indent=1, ensure_ascii=False) + "\n"
    print(f"kept {len(kept)} rows, dropped {dropped}", file=sys.stderr)
    if "--write" in sys.argv:
        ASSET.write_text(text)
        print(f"wrote {ASSET}", file=sys.stderr)
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
