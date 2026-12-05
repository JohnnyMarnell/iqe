"""The Pixelblaze channel of the Hex House mix.

Every name here is a pattern in the bundled library (src/main/resources/
pixelblaze/vm/library.zip, synced from ~/src/staff-infection by `just
pb-sync`). They were picked by running every 2D/3D and sound-reactive pattern
in the library on this room's real layout (scripts/pb_room_eval — `just
pb-room-eval venues/hexhouse.structure.lxp`) and keeping the ones that fill
the room, move, and never flicker: on ~40 lights a pattern made for a 16×16
panel is mostly noise, and the venue's engine low-passes at 2 Hz anyway.
"""

from __future__ import annotations

from lxp import Project, lfo, pattern

PB = "org.iqe.pattern.pixelblaze.PixelblazeVmPattern"

# (library name, speed, extra parameters)
SOUND = [
    ("Spectro Waterfall", 1.0, {}),
    ("Spectro Ribbons", 1.0, {}),
    ("Spectro Vortex", 1.0, {}),
    ("Cinder Current", 1.0, {}),
    ("Spectrum Wings", 1.0, {}),
    ("Spectro Fire", 0.8, {}),
]
LOOKS = [
    ("Wavy Bands", 0.6, {}),
    ("Swirlpool 2D", 0.6, {}),
    ("Twinsuns2d", 0.7, {}),
    ("Icefloes2d", 0.8, {}),
    ("Wandering Pulsar2d", 0.6, {}),
    ("honeycomb 2D_3D", 0.7, {}),
    ("Rgbplasma No2", 0.5, {}),
    ("Worleynoise2d", 0.6, {}),
    ("Sinus", 0.7, {}),
    ("Magma Tunnel2d", 0.8, {}),
]


def pb(name: str, speed: float, **params):
    return pattern(PB, name, pattern=name, speed=speed, mapMode=1, **params)  # mapMode 1 = X-Z, the plan


def pixelblaze_channel(p: Project) -> None:
    # Sound-reactive and not, interleaved, so a cycle alternates between the
    # room dancing to the music and the room simply looking good.
    order = []
    for i in range(max(len(SOUND), len(LOOKS))):
        if i < len(SOUND):
            order.append(SOUND[i])
        if i < len(LOOKS):
            order.append(LOOKS[i])
    p.channel("Pixelblaze", [pb(name, speed, **extra) for name, speed, extra in order],
              blend="normal", fader=0.0, autocycle_s=30.0, transition_s=4.0)
    index = len(p.channels)
    # The show breathes between two worlds: LX's colour × texture, and
    # Pixelblaze over the top of it. A slow LFO rides the Pixelblaze fader —
    # bipolar and wider than the fader, so it rests at each end.
    look = lfo("LX <-> Pixelblaze", 120.0, wave=0, phase=0.75)
    p.modulate(look, f"/mixer/channel/{index}/fader", 0.9, polarity=1)
    p.channels[index - 1]["parameters"]["fader"] = 0.5
    p.focus_channel = index - 1
