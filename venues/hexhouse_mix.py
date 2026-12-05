#!/usr/bin/env python3
"""The Hex House mix: channels, patterns, effects and modulation laid over the
venue's fixtures.  `just hexhouse-project` writes Projects/hexhouse.lxp.

The fixtures come from the venue's patch (venues/hexhouse.structure.lxp, made
by ~/src/projects/dmx `just lx-gen`); this file is everything else, so the
patch can change without losing the show.

The room is ~40 lights, not 10,000 pixels: four columns of ceiling spots, a
spine of moving heads down the middle, three more on the truss, three bars on
the wall, an 8-cell panel. So the looks are the ones the IQE ceiling taught us
read well at low resolution — a colour field multiplied by a slow moving
texture — and nothing strobes: the venue's engine low-passes everything at
2 Hz anyway, so a look has to be beautiful slow.
"""

from __future__ import annotations

import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts" / "lxproject"))

from lxp import Project, audio, effect, lfo, modulator, palette, pattern, tempo  # noqa: E402

import os

CAM_RADIUS = float(os.environ.get("CAM_RADIUS", 330))
CAM_THETA = float(os.environ.get("CAM_THETA", 0))
CAM_PHI = float(os.environ.get("CAM_PHI", 89))
LX = "heronarts.lx.pattern."


def gradient(label: str, **kw):
    """A palette gradient across the room. x is across, z is front to back."""
    base = dict(xAmount=0.0, yAmount=0.0, zAmount=0.0, colorMode=1, blendMode=0, gradient=1.0,
                paletteIndex=1, paletteStops=3, gradientRange=200.0, rotate=False)
    return pattern(LX + "color.GradientPattern", label, **{**base, **kw})


def noise(label: str, **kw):
    base = dict(midpoint=45.0, contrast=110.0, minLevel=38.0, maxLevel=100.0, scale=1.0, minScale=1.0, maxScale=10.0,
                xScale=0.2, yScale=0.0, zScale=0.3, motion=True, motionSpeed=0.25, motionSpeedRange=12.0,
                xMotion=0.3, yMotion=0.0, zMotion=0.6, algorithm=0, octaves=2)
    return pattern(LX + "texture.NoisePattern", label, **{**base, **kw})


def chevron(label: str, **kw):
    base = dict(x=0.5, y=0.5, z=0.5, xAmt=0.5, yAmt=0.0, zAmt=1.0, stripes=0.25, sharp=0.2,
                speedBipolar=18.0, speedIsBipolar=True, speedRange=0.4, level=1.0, rotate=False)
    return pattern(LX + "form.ChevronPattern", label, **{**base, **kw})


def build(structure: Path, pixelblaze: bool = True) -> Project:
    p = Project.from_structure(structure)
    # 40 fps is the venue's Art-Net rate: sending faster only makes the engine's
    # ingress drop frames.
    p.engine_params.update(framesPerSecond=40.0, speed=1.0)
    p.tempo = tempo(116.0)
    # LX's own audio input. The device is chosen by name at run time
    # (IQE_AUDIO_INPUT); the meter is what everything audio-reactive reads.
    p.audio = audio(device=0, gain=0.0, range_db=36.0, attack=12.0, release=220.0, slope=4.5)
    p.palette = palette([
        ("Sunset", [(33, 84, 100), (317, 92, 78), (61, 86, 100)]),
        ("Moody", [(0, 100, 100), (317, 92, 59), (39, 100, 87)]),
        ("Undersea", [(202, 74, 100), (235, 68, 100), (4, 84, 98)]),
        ("Disco", [(302, 100, 100), (35, 100, 100), (179, 100, 100)]),
        ("Lagoon", [(179, 100, 100), (215, 100, 100), (91, 100, 100)]),
        ("Ember", [(17, 75, 100), (0, 100, 100), (311, 88, 87)]),
    ], autocycle_s=48.0, transition_s=6.0)

    # 1 — the colour field. Always on; the palette drifts under it.
    p.channel("Color", [
        gradient("Across", xAmount=1.0),
        gradient("Front to back", zAmount=1.0),
        gradient("Diagonal", xAmount=0.7, zAmount=0.7),
        gradient("Counter diagonal", xAmount=-0.7, zAmount=0.7),
        gradient("Wide", xAmount=0.4, zAmount=0.2, paletteStops=2),
    ], blend="add", autocycle_s=40.0, transition_s=6.0)

    # 2 — texture, multiplied onto the colour: where the light is.
    p.channel("Texture", [
        noise("Clouds"),
        chevron("Tide", zAmt=1.0, xAmt=0.0, stripes=0.2),
        noise("Slow ridges", algorithm=3, xScale=0.35, zScale=0.15, motionSpeed=0.18, minLevel=40.0),
        chevron("Arrow", xAmt=0.8, zAmt=0.8, stripes=0.3, speedBipolar=-14.0),
        pattern(LX + "form.PlanesPattern", "Planes"),
        noise("Drift", xScale=0.1, zScale=0.5, xMotion=-0.4, zMotion=0.2, contrast=90.0, minLevel=45.0),
        pattern(LX + "texture.SparklePattern", "Glints", density=30.0, speed=0.3, variation=40.0, duration=100.0,
                sharp=-0.4, baseLevel=35.0, minLevel=55.0, maxLevel=100.0),
    ], blend="multiply", autocycle_s=32.0, transition_s=5.0)

    # 3 — the music, straight from LX's meter: low bands on one side of the
    # room, high on the other. Multiplied in, so the fader goes from "the
    # colour field as it is" to "the colour field drawn by the spectrum".
    p.channel("Spectrum", [
        pattern("org.iqe.pattern.EqVisualizerPattern", "EQ across the room"),
    ], blend="multiply", fader=0.0, transition_s=None)

    if pixelblaze:
        from hexhouse_pixelblaze import pixelblaze_channel
        pixelblaze_channel(p)

    # Master: IQE's two housekeeping effects first (its OSC orchestration
    # addresses master effect 1 by position), then the heads.
    p.master(
        effect("org.iqe.GlobalControls", "Global Controls", speed=0.0),
        effect("org.iqe.Audio$NO_TOUCHY", "NO_TOUCHY", limitBassRetrigger=True),
        effect("org.iqe.dmx.Movers", "Movers", program=1, size=0.07, sync=True, beats=16.0, spread=0.5,
               pan=0.5, tilt=0.42, audio=0.5),
    )

    # The 3D preview: look straight down at the room, front wall at the bottom,
    # the way the venue's own emulator and the Lightkey plot draw it.
    p.ui = {
        "preview": {
            "projection": 0, "perspective": 30.0,
            "camera": {"active": True, "radius": CAM_RADIUS, "theta": CAM_THETA, "phi": CAM_PHI, "x": 65.0, "y": 300.0, "z": 64.0},
            "focus": 0,
            "pointCloud": {"pointSize": 60.0, "depthTest": False, "ledStyle": 0},
            "grid": {"visible": False},
            "axes": {"visible": False},
        },
    }

    # IQE's audio analysis only runs while this modulator exists.
    root = modulator("org.iqe.AudioModulators$Root", "NO_TOUCHY")
    p.modulators.append(root)
    return p


if __name__ == "__main__":
    import argparse

    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--structure", default=str(HERE / "hexhouse.structure.lxp"))
    ap.add_argument("--out", default=str(HERE.parent / "Projects" / "hexhouse.lxp"))
    ap.add_argument("--no-pixelblaze", action="store_true", help="leave the Pixelblaze channel out")
    a = ap.parse_args()
    project = build(Path(a.structure), pixelblaze=not a.no_pixelblaze)
    project.save(a.out)
    print(f"wrote {a.out}: {len(project.channels)} channels, "
          f"{sum(len(c['patterns']) for c in project.channels)} patterns, {len(project.model['fixtures'])} fixtures")
