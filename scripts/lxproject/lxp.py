"""Build a Chromatik / LX 0.4.2 project file (.lxp) from Python.

A project made in the GUI is the normal way; this is for a project that has
to be *derived* — a venue's fixtures come from its patch, and the mix laid
over them should survive the patch changing. LX's loader keeps the default
for any parameter a file leaves out, so only what differs is written here.

    from lxp import Project, pattern, effect, channel, modulator
    p = Project.from_structure("venues/hexhouse.structure.lxp")
    p.channel("Wash", [pattern("heronarts.lx.pattern.color.GradientPattern", "Gradient")])
    p.save("Projects/hexhouse.lxp")
"""

from __future__ import annotations

import itertools
import json
from pathlib import Path
from typing import Any

_ids = itertools.count(1000)


def _component(cls: str, label: str, params: dict[str, Any] | None = None, **extra: Any) -> dict[str, Any]:
    return {
        "id": next(_ids),
        "class": cls,
        "internal": {},
        "parameters": {"label": label, **(params or {})},
        "children": {},
        **extra,
    }


def _device(cls: str, label: str, params: dict[str, Any], modulators: list | None = None, modulations: list | None = None) -> dict[str, Any]:
    d = _component(cls, label, params, deviceVersion=-1)
    d["internal"] = {"expanded": True, "modulationExpanded": bool(modulators)}
    d["children"]["modulation"] = _component(
        "heronarts.lx.modulation.LXModulationEngine", "Modulation",
        modulators=modulators or [], modulations=modulations or [], triggers=[],
    )
    return d


def pattern(cls: str, label: str, enabled: bool = True, **params: Any) -> dict[str, Any]:
    """A pattern. `enabled=False` keeps it in the list but out of auto-cycle."""
    return _device(cls, label, {"enabled": enabled, **params})


def effect(cls: str, label: str, enabled: bool = True, **params: Any) -> dict[str, Any]:
    return _device(cls, label, {"enabled": enabled, **params})


def modulator(cls: str, label: str, **params: Any) -> dict[str, Any]:
    return _component(cls, label, {"running": True, **params})


def lfo(label: str, period_s: float, wave: int = 0, **params: Any) -> dict[str, Any]:
    """A VariableLFO. wave: 0 sine, 1 triangle, 2 ramp up, 3 ramp down, 4 square."""
    return modulator("heronarts.lx.modulator.VariableLFO", label, loop=True, tempoSync=False,
                     clockMode=1, periodFast=period_s * 1000.0, periodSlow=period_s * 1000.0, wave=wave, **params)


BLEND = {"add": 0, "multiply": 1, "subtract": 2, "difference": 3, "normal": 4, "dodge": 5, "burn": 6,
         "highlight": 7, "spotlight": 8, "dissolve": 9, "lightest": 10, "darkest": 11}


class Project:
    def __init__(self, model: dict[str, Any], version: str = "0.4.2-SNAPSHOT"):
        self.version = version
        self.model = model
        self.channels: list[dict[str, Any]] = []
        self.master_effects: list[dict[str, Any]] = []
        self.modulators: list[dict[str, Any]] = []
        self.modulations: list[dict[str, Any]] = []
        self.engine_params: dict[str, Any] = {"framesPerSecond": 60.0, "speed": 1.0, "multithreaded": True}
        self.audio: dict[str, Any] | None = None
        self.tempo: dict[str, Any] | None = None
        self.palette: dict[str, Any] | None = None
        self.ui: dict[str, Any] = {}
        self.focus_channel = 0

    @classmethod
    def from_structure(cls, path: str | Path) -> "Project":
        doc = json.loads(Path(path).read_text())
        return cls(doc["model"], doc.get("version", "0.4.2-SNAPSHOT"))

    # -- mixer ---------------------------------------------------------------

    def channel(self, label: str, patterns: list[dict[str, Any]], effects: list[dict[str, Any]] | None = None,
                blend: str = "add", fader: float = 1.0, enabled: bool = True,
                autocycle_s: float | None = None, transition_s: float | None = 2.0, random: bool = False,
                start: int = 0, **params: Any) -> dict[str, Any]:
        """A channel. `autocycle_s` steps through its enabled patterns; `random` shuffles."""
        p: dict[str, Any] = {
            "fader": fader, "enabled": enabled, "blendMode": BLEND[blend],
            "autoCycleEnabled": autocycle_s is not None, "autoCycleMode": 1 if random else 0,
            "transitionEnabled": transition_s is not None, "focusedPattern": start, **params,
        }
        if autocycle_s is not None:
            p["autoCycleTimeSecs"] = autocycle_s
        if transition_s is not None:
            p["transitionTimeSecs"] = transition_s
        ch = _component("heronarts.lx.mixer.LXChannel", label, p,
                        effects=effects or [], clips=[], patternIndex=start, patterns=patterns)
        self.channels.append(ch)
        return ch

    def master(self, *effects: dict[str, Any]) -> None:
        self.master_effects.extend(effects)

    # -- modulation ----------------------------------------------------------

    def modulate(self, source: dict[str, Any], target_path: str, amount: float, polarity: int = 0) -> None:
        """Global modulator -> any parameter, by OSC-style path, e.g.
        "/mixer/master/effect/3/size" (effects and channels count from 1).
        polarity 0 = unipolar, 1 = bipolar."""
        if source not in self.modulators:
            self.modulators.append(source)
        index = self.modulators.index(source) + 1
        component_path, _, parameter = target_path.rpartition("/")
        component = self._resolve(component_path)
        self.modulations.append({
            "source": {"id": source["id"], "path": f"/modulation/modulator/{index}"},
            "target": {"componentId": component["id"], "parameterPath": parameter, "path": target_path},
            **_component("heronarts.lx.modulation.LXCompoundModulation", "LX",
                         {"enabled": True, "polarity": polarity, "range": amount}),
        })

    def _resolve(self, path: str) -> dict[str, Any]:
        parts = [s for s in path.split("/") if s]
        try:
            if parts[:2] == ["mixer", "master"]:
                if len(parts) == 2:
                    raise KeyError
                return self.master_effects[int(parts[3]) - 1]
            if parts[:2] == ["mixer", "channel"]:
                ch = self.channels[int(parts[2]) - 1]
                if len(parts) == 3:
                    return ch
                kind = {"pattern": "patterns", "effect": "effects"}[parts[3]]
                return ch[kind][int(parts[4]) - 1]
        except (IndexError, KeyError, ValueError):
            pass
        raise ValueError(f"cannot resolve modulation target {path!r}")

    # -- output --------------------------------------------------------------

    def build(self) -> dict[str, Any]:
        children: dict[str, Any] = {
            "mixer": _component(
                "heronarts.lx.mixer.LXMixerEngine", "Mixer", {"focusedChannel": self.focus_channel},
                channels=self.channels,
            ),
            "modulation": _component(
                "heronarts.lx.modulation.LXModulationEngine", "Modulation",
                modulators=self.modulators, modulations=self.modulations, triggers=[],
            ),
            "output": _component("heronarts.lx.LXEngine$Output", "Output", {"enabled": True, "brightness": 1.0}),
        }
        children["mixer"]["children"]["master"] = _component(
            "heronarts.lx.mixer.LXMasterBus", "Master", {"fader": 1.0}, effects=self.master_effects, clips=[])
        if self.audio:
            children["audio"] = self.audio
        if self.tempo:
            children["tempo"] = self.tempo
        if self.palette:
            children["palette"] = self.palette
        engine = _component("heronarts.lx.LXEngine", "Engine", self.engine_params)
        engine["children"] = children
        return {"version": self.version, "timestamp": 0, "model": self.model, "engine": engine,
                "externals": {"ui": self.ui} if self.ui else {}}

    def save(self, path: str | Path) -> None:
        Path(path).write_text(json.dumps(self.build(), indent=1) + "\n")


def audio(device: int = 0, gain: float = 0.0, range_db: float = 48.0, attack: float = 10.0, release: float = 100.0,
          slope: float = 4.5, enabled: bool = True) -> dict[str, Any]:
    """LX's own audio input + 16-band meter (what every audio-reactive thing here reads)."""
    a = _component("heronarts.lx.audio.LXAudioEngine", "Audio", {"enabled": enabled, "mode": 0})
    a["children"] = {
        "input": _component("heronarts.lx.audio.LXAudioInput", "Input", {"device": device}),
        "meter": _component("heronarts.lx.audio.GraphicMeter", "Meter",
                            {"running": True, "gain": gain, "range": range_db, "attack": attack,
                             "release": release, "slope": slope}),
    }
    return a


def tempo(bpm: float) -> dict[str, Any]:
    return _component("heronarts.lx.Tempo", "Tempo",
                      {"clockSource": 0, "period": 60000.0 / bpm, "bpm": bpm, "beatsPerMeasure": 4, "enabled": True})


def palette(swatches: list[tuple[str, list[tuple[float, float, float]]]], autocycle_s: float | None = 40.0,
            transition_s: float = 4.0) -> dict[str, Any]:
    """Swatches as (name, [(hue, saturation, brightness), ...]); the first is active."""
    def swatch(name: str, colors: list[tuple[float, float, float]]) -> dict[str, Any]:
        return _component("heronarts.lx.color.LXSwatch", name, {"autoCycleEligible": True}, colors=[
            _component("heronarts.lx.color.LXDynamicColor", "LX",
                       {"mode": 0, "primary/hue": h, "primary/saturation": s, "primary/brightness": b})
            for (h, s, b) in colors
        ])
    p = _component("heronarts.lx.color.LXPalette", "Color Palette",
                   {"transitionEnabled": True, "transitionTimeSecs": transition_s, "transitionMode": 1,
                    "autoCycleEnabled": autocycle_s is not None, "autoCycleMode": 0,
                    "autoCycleTimeSecs": autocycle_s or 60.0},
                   swatches=[swatch(n, c) for n, c in swatches])
    p["children"] = {"swatch": swatch(*swatches[0])}
    return p
