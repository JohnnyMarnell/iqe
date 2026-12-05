#!/usr/bin/env python3
"""Pull a venue's fixtures out of its patch.  (`just hexhouse-sync`)

The Hex House patch lives in ~/src/projects/dmx (hex.yaml). Its own generator
(`just lx-gen` there) writes one DMX profile per fixture type and a
structure-only LX project; this copies both here:

    Fixtures/dmx/hexhouse/*.json      what org.iqe.dmx.DmxFixture loads
    venues/hexhouse.structure.lxp     what venues/hexhouse_mix.py builds on

Then `just hexhouse-project` rewrites Projects/hexhouse.lxp. `--check` only
says whether this repo's copies are stale.
"""

from __future__ import annotations

import argparse
import filecmp
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dmx", default=str(REPO.parent / "projects" / "dmx"), help="the dmx checkout")
    ap.add_argument("--venue", default="hexhouse")
    ap.add_argument("--check", action="store_true", help="exit 1 if this repo's copies are stale; write nothing")
    a = ap.parse_args()
    dmx = Path(a.dmx).expanduser()
    if not (dmx / "lx" / "scripts" / "gen.ts").is_file():
        raise SystemExit(f"{dmx} is not the dmx checkout (--dmx, or DMX_DIR)")
    with tempfile.TemporaryDirectory(prefix="venue-sync-") as tmp:
        subprocess.run(["bun", "lx/scripts/gen.ts", "--venue", "hex.yaml", "--out-dir", tmp], cwd=dmx, check=True,
                       stdout=subprocess.DEVNULL)
        pairs = [(Path(tmp) / "Projects" / f"{a.venue}.lxp", REPO / "venues" / f"{a.venue}.structure.lxp")]
        src_profiles = Path(tmp) / "Fixtures" / "dmx" / a.venue
        dst_profiles = REPO / "Fixtures" / "dmx" / a.venue
        pairs += [(f, dst_profiles / f.name) for f in sorted(src_profiles.glob("*.json"))]
        extra = [f for f in dst_profiles.glob("*.json") if not (src_profiles / f.name).exists()] if dst_profiles.is_dir() else []
        stale = [dst for src, dst in pairs if not dst.is_file() or not filecmp.cmp(src, dst, shallow=False)]
        if a.check:
            for f in stale:
                print(f"stale: {f.relative_to(REPO)}")
            for f in extra:
                print(f"no longer in the patch: {f.relative_to(REPO)}")
            if stale or extra:
                return 1
            print(f"{a.venue}: {len(pairs) - 1} profiles and the structure are up to date")
            return 0
        dst_profiles.mkdir(parents=True, exist_ok=True)
        for src, dst in pairs:
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dst)
        for f in extra:
            f.unlink()
        print(f"{a.venue}: wrote {len(pairs) - 1} profiles and venues/{a.venue}.structure.lxp ({len(stale)} changed)")
        return 0


if __name__ == "__main__":
    sys.exit(main())
