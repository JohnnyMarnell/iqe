# LX for a DMX venue: fixtures, moving heads, the Hex House project

LX 0.4.2 (the Chromatik this repo runs) knows pixels: a fixture is points, a
point is a colour, and the built-in outputs write RGB. A club's rig is not
that — pars with a dimmer channel, moving heads with pan and tilt, a panel
with eight cells, and on every one of them channels that must never be
touched (a strobe, a macro, a reset command). `org.iqe.dmx` is the missing
half, and `Projects/hexhouse.lxp` is the first venue built on it.

```
venue patch (hex.yaml, ~/src/projects/dmx)
   │  just hexhouse-sync            profiles + structure
   ▼
Fixtures/dmx/hexhouse/*.json   venues/hexhouse.structure.lxp
   │  just hexhouse-project         + venues/hexhouse_mix.py (the show)
   ▼
Projects/hexhouse.lxp ──just hexhouse──▶ LX ──Art-Net──▶ the venue engine's ingress
                                                          (limiter) ──▶ the lights
```

## The pieces

| class | what it is |
|---|---|
| `DmxProfile` | One fixture type as JSON: channel count and each channel's name, safe byte and max. `Fixtures/dmx/<venue>/<type>.json`, generated from the venue's patch. |
| `DmxFixture` | An LX fixture for any DMX light. One LX point (or one per matrix cell), so every pattern, effect and blend reaches it. Parameters: profile, host, port, universe, address (1-based, as patched), invert pan/tilt. |
| `DmxOutput` | Art-Net out for all of them: **one packet per universe per frame** carrying every fixture on it. (A fixture that sends its own universe packet zeroes everyone else's channels — the old par-can flicker.) |
| `Movers` | A master **effect** that aims the moving heads: Hold, Circle, Figure 8, Sweep, Nod, Fan, Wave, Cross; size, rate or tempo-sync, spread across heads, centre, bass-widening, zoom. LX has no "pan" — an effect makes head motion a normal LX device: saved, on screen, MIDI-mappable, modulatable. |
| `UIRoomView` | A plan view of the rig in the LX window (over the 3D preview when the model has DMX fixtures): each light in its mixer colour, each head's beam where `Movers` points it, LX's audio meter. |

What a `DmxFixture` writes each frame, from its profile:

- **colour** to `red/green/blue` (or each `cellN_*`), at full scale, and the
  brightest channel to the **master dimmer** — 16-bit where the type has
  `dimmer_fine` — so a dim pixel uses the dimmer's resolution;
- **pan / tilt** (16-bit) from `Movers`, **zoom** if `Movers` drives it;
- **every other channel at its `safe` byte**: a Blizzard bar's shutter is
  closed at 0 and is held at 8; strobes, macros, programs and reset commands
  are never LX's to write.

`just dmx-wire-test` checks exactly that against the real engine (headless
Chromatik, a UDP socket, every fixture, ~300 assertions).

## Running it

```
just build                      # once; on Linux the GUI's natives ride in the jar
just hexhouse                   # the GUI on Projects/hexhouse.lxp
```

At the venue the engine must be listening for LX — in `~/src/projects/dmx`:
`just engine --sink artnet --ingress-port 6454`, then
`just act '{"type":"mode","mode":"ingress"}'`. LX sends to `127.0.0.1:6454`
(each fixture's host/port); the engine de-renders it, limits it, and is the
only thing that talks to the node. **Never point a fixture at the node.**

| env | effect |
|---|---|
| `IQE_DMX_TARGET=host:port` | Send every DMX fixture there instead of to its saved host/port: a rehearsal emulator, the engine on another machine. |
| `IQE_AUDIO_INPUT=name` | Pick LX's audio input by (part of) its name on every project open, and turn audio on. A project stores the input as an index into the saving machine's device list, which means nothing on another machine. `BlackHole` on the laptop, `default` on Linux. |
| `IQE_AUDIO_DEBUG=1` | Log what the meter hears every 2 s. |
| `IQE_ROOM_VIEW=off\|on` | Keep the 3D preview / force the plan view (default: plan view when there are DMX fixtures). |

## The Hex House mix (`venues/hexhouse_mix.py`)

Four channels and a master, written in Python on `scripts/lxproject/lxp.py`
(a small builder for LX 0.4.2 project JSON) so the show survives the patch
changing:

1. **Color** — palette gradients across the room; the palette drifts through six swatches from the IQE project.
2. **Texture** (multiply) — slow noise, chevrons, planes, glints: where the light is.
3. **Spectrum** (multiply, fader down) — IQE's EQ visualizer: push it up and the spectrum draws the colour field.
4. **Pixelblaze** (normal) — sound-reactive and plain library patterns, auto-cycling; a slow LFO rides its fader, so the show breathes between LX's look and Pixelblaze's. See `docs/PIXELBLAZE-VM.md`.

Master: `GlobalControls`, `NO_TOUCHY` (IQE's audio housekeeping, with the
`AudioModulators$Root` modulator — without the three, IQE's audio analysis
does not run), and `Movers`.

Nothing strobes and nothing is fast: the venue's engine low-passes everything
at 2 Hz and slews it, so a look has to be good slow. LX runs at 40 fps, the
venue's Art-Net rate.

## A new venue

1. A profile per fixture type in `Fixtures/dmx/<venue>/` (by hand from the
   manual, or generated like Hex House's).
2. In the GUI: add `DMX` fixtures (category DMX), set profile / universe /
   address / position — or write a structure file and a mix like
   `venues/hexhouse_mix.py`.
3. `Movers` on the master if anything moves.

The 2025 par cans fit the same mould (a 7-channel profile: dimmer, r, g, b and
three channels held at 0); `SmoothDMXParCanFixture` is still there, unchanged.

## Recording it (`just venue-demo`)

`scripts/record/venue_demo.py` records the LX window and the venue's emulator
side by side with the song, on a box with no screen or sound card: two Xvfb
displays, a private PulseAudio null sink that LX listens to through ALSA,
ffmpeg grabbing both displays and the sink's monitor in one process. It fails
the run if the LX window ever stops updating. Things learnt the hard way:

- **LX and a browser cannot share an X display**: GLX polls the X clipboard
  every UI frame, and with Chromium on the display that call blocks for
  seconds — the LX window updated once every ~7 s.
- **A device panel must not add a UI loop task** (`ui.addLoopTask`) while it
  is being built: the UI is iterating that list, and the
  `ConcurrentModificationException` takes the window down. `UiPump` is the
  one loop task; panels add pollers to it. And LX parameters change on the
  engine thread — a listener that rebuilds a list or a label belongs on the
  pump, not in the listener.
- **LX's 3D point cloud does not draw under Mesa's software OpenGL** (the 2D
  UI does). `UIRoomView` is plain 2D, so it does. On a Mac the preview is
  fine.
- **Chromatik 0.4.2's jar has macOS natives only**; LWJGL 3.3.1's Linux
  natives come from Maven Central through `pom.xml`'s Linux profiles.
