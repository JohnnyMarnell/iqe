#!/usr/bin/env python3
"""Does a DmxFixture put the right bytes on the wire?  (`just dmx-wire-test`)

Builds a one-pattern project over the venue structure (every light solid red),
runs the real Chromatik engine headless with its DMX output pointed at a UDP
socket this script owns, and checks the Art-Net it receives against the
profiles: colour and dimmer where the profile says, pan/tilt moving on the
heads, every other channel at its safe byte, one packet per universe.

Needs `just build` first. Touches no port a running rig uses.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / "scripts" / "lxproject"))


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--structure", default=str(REPO / "venues" / "hexhouse.structure.lxp"))
    ap.add_argument("--port", type=int, default=16470)
    ap.add_argument("--seconds", type=float, default=8)
    a = ap.parse_args()

    from lxp import Project, effect, modulator, pattern

    jar = REPO / "target" / "iqe-1.0-SNAPSHOT-jar-with-dependencies.jar"
    if not jar.is_file():
        raise SystemExit(f"{jar} is missing: just build")
    structure = json.loads(Path(a.structure).read_text())
    fixtures = [f["parameters"] for f in structure["model"]["fixtures"]]

    p = Project.from_structure(a.structure)
    p.channel("Test", [pattern("heronarts.lx.pattern.color.SolidPattern", "Red",
                               **{"color/hue": 0.0, "color/saturation": 100.0, "color/brightness": 100.0})])
    p.master(effect("org.iqe.GlobalControls", "Global Controls"), effect("org.iqe.Audio$NO_TOUCHY", "NO_TOUCHY"),
             effect("org.iqe.dmx.Movers", "Movers", program=1, size=0.2, sync=False, rate=0.5))
    p.modulators.append(modulator("org.iqe.AudioModulators$Root", "NO_TOUCHY"))

    work = Path(tempfile.mkdtemp(prefix="dmx-wire-"))
    try:
        for name in ("Fixtures", "src", "vendor", "target"):
            (work / name).symlink_to(REPO / name)
        (work / "Projects").mkdir()
        p.save(work / "Projects" / "wire.lxp")
        shutil.copy(REPO / ".lxpreferences", work / ".lxpreferences")

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("127.0.0.1", a.port))
        sock.settimeout(0.5)
        lx = subprocess.Popen(
            ["java", "-cp", "target/iqe-1.0-SNAPSHOT-jar-with-dependencies.jar:vendor/glxstudio.jar",
             "heronarts.lx.studio.ChromatikIQE", "--headless", "--force-output", "wire.lxp"],
            cwd=work, env={**os.environ, "IQE_DMX_TARGET": f"127.0.0.1:{a.port}"},
            stdout=open(work / "lx.log", "wb"), stderr=subprocess.STDOUT)
        frames: dict[int, list[bytes]] = {}
        packets = 0
        deadline = time.time() + a.seconds + 20
        first = None
        try:
            while time.time() < deadline:
                if lx.poll() is not None:
                    raise SystemExit("LX exited early:\n" + (work / "lx.log").read_text(errors="replace")[-3000:])
                try:
                    d, _ = sock.recvfrom(2048)
                except socket.timeout:
                    continue
                if d[:8] != b"Art-Net\0" or d[8:10] != b"\x00\x50":
                    raise SystemExit(f"not an ArtDmx packet: {d[:12]!r}")
                first = first or time.time()
                packets += 1
                frames.setdefault(d[14] | (d[15] << 8), []).append(d[18:18 + ((d[16] << 8) | d[17])])
                if time.time() - first > a.seconds:
                    break
        finally:
            lx.terminate()
            try:
                lx.wait(timeout=10)
            except subprocess.TimeoutExpired:
                lx.kill()
            sock.close()

        if not frames:
            raise SystemExit("no Art-Net arrived:\n" + (work / "lx.log").read_text(errors="replace")[-3000:])

        failures: list[str] = []
        checked = 0

        def check(what: str, ok: bool) -> None:
            nonlocal checked
            checked += 1
            if not ok:
                failures.append(what)

        universes = sorted({f["universe"] for f in fixtures})
        check(f"universes on the wire are {universes} (got {sorted(frames)})", sorted(frames) == universes)
        for f in fixtures:
            prof = json.loads((REPO / "Fixtures" / "dmx" / f"{f['profile']}.json").read_text())
            seq = frames.get(f["universe"], [])
            if not seq:
                continue
            last = seq[-1]
            base = f["address"] - 1
            by = {c["name"]: c for c in prof["layout"]}
            at = lambda name: last[base + by[name]["offset"] - 1]  # noqa: E731
            label = f["label"]
            check(f"{label}: universe packet reaches its last channel", len(last) >= base + prof["channels"])
            if len(last) < base + prof["channels"]:
                continue
            driven = {"red", "green", "blue", "white", "lime", "dimmer", "dimmer_fine", "rgb_dimmer",
                      "pan", "pan_fine", "tilt", "tilt_fine", "zoom"}
            for c in prof["layout"]:
                if c["name"] in driven or c["name"].startswith("cell"):
                    continue
                check(f"{label}.{c['name']} is held at its safe byte {c['safe']} (got {at(c['name'])})",
                      at(c["name"]) == c["safe"])
            if "red" in by:
                check(f"{label} is red: r=255 g=0 b=0 (got {at('red')},{at('green')},{at('blue')})",
                      (at("red"), at("green"), at("blue")) == (255, 0, 0))
            cells = [n for n in by if n.startswith("cell") and n.endswith("_red")]
            for n in cells:
                check(f"{label}.{n} is 255 (got {at(n)})", at(n) == 255)
            dim = "dimmer" if "dimmer" in by else "rgb_dimmer" if "rgb_dimmer" in by else None
            if dim:
                check(f"{label}.{dim} is full (got {at(dim)})", at(dim) == 255)
            if "dimmer_fine" in by:
                check(f"{label}.dimmer_fine is full: 16-bit dimmer (got {at('dimmer_fine')})", at("dimmer_fine") == 255)
            if "pan" in by:
                pans = {s[base + by["pan"]["offset"] - 1] for s in seq if len(s) > base + prof["channels"] - 1}
                tilts = {s[base + by["tilt"]["offset"] - 1] for s in seq if len(s) > base + prof["channels"] - 1}
                check(f"{label} pans (saw {len(pans)} pan values)", len(pans) > 3)
                check(f"{label} tilts (saw {len(tilts)} tilt values)", len(tilts) > 3)

        per_universe = {u: len(s) for u, s in frames.items()}
        print(f"{packets} packets, per universe {per_universe}, {len(fixtures)} fixtures, {checked} checks")
        if failures:
            print(f"\n{len(failures)} FAILED:")
            for f in failures[:40]:
                print("  " + f)
            return 1
        print("all checks passed")
        return 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
