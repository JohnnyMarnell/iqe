#!/usr/bin/env python3
"""Record the LX GUI and the venue's DMX emulator side by side, with sound.

    just venue-demo --song ~/Documents/media/5NV6Rdv1a3I.m4a --out /tmp/venue-demo

One screen, two windows, one clock:

    left   Chromatik (this repo's GUI) running Projects/<project>, hearing the
           song through LX's OWN audio input
    right  the venue's emulator (~/src/projects/dmx) drawing the Art-Net it
           receives from the venue engine, which got it from LX:

           LX --Art-Net--> engine ingress --limiter--> mirror --> emulator

It needs no screen and no sound card: Xvfb is the display, a private
PulseAudio null sink is the sound card (the song plays into it, Java Sound
captures it back through ALSA's pulse plugin, ffmpeg records its monitor), and
ffmpeg grabs picture and sound in ONE process so they share a clock.

Nothing here touches the user's own display, PulseAudio, or the ports a
running rig uses: every port is the recording's own (see --help), and the LX
run happens in a scratch working directory so the checkout's .lxpreferences
and Logs/ are left alone. Everything started is stopped on the way out.
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


def parse() -> argparse.Namespace:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--song", required=True, help="audio file LX listens to (and the video's soundtrack)")
    p.add_argument("--start", type=float, default=0, help="seconds into the song to start at")
    p.add_argument("--duration", type=float, default=120, help="seconds to record")
    p.add_argument("--project", default="hexhouse.lxp", help="file under Projects/")
    p.add_argument("--out", default="/tmp/venue-demo", help="output directory")
    p.add_argument("--dmx", default=os.environ.get("DMX_DIR", "~/src/projects/dmx"),
                   help="the venue engine + emulator checkout (~/src/projects/dmx)")
    p.add_argument("--size", default="1920x1080", help="screen size")
    p.add_argument("--split", type=int, default=1180, help="width of the LX window; the emulator gets the rest")
    p.add_argument("--ingress-port", type=int, default=16460, help="engine's Art-Net in (LX sends here)")
    p.add_argument("--mirror-port", type=int, default=16461, help="emulator's Art-Net in (engine mirrors here)")
    p.add_argument("--engine-port", type=int, default=8830)
    p.add_argument("--emu-port", type=int, default=8831)
    p.add_argument("--direct", action="store_true",
                   help="LX straight to the emulator, no engine: the raw bytes, unlimited")
    p.add_argument("--warmup", type=float, default=25, help="seconds to let LX load before the song starts")
    p.add_argument("--keep", action="store_true", help="keep the work directory")
    p.add_argument("--script", help="JSON file of timed OSC messages: [{\"t\": 12, \"osc\": \"/lx/...\", \"args\": [1]}]")
    return p.parse_args()


class Rig:
    def __init__(self) -> None:
        self.procs: list[tuple[str, subprocess.Popen]] = []

    def spawn(self, name: str, argv: list[str], log: Path, env: dict[str, str] | None = None, cwd: str | None = None) -> subprocess.Popen:
        f = open(log, "wb")
        proc = subprocess.Popen(argv, stdout=f, stderr=subprocess.STDOUT, env=env, cwd=cwd, start_new_session=True)
        self.procs.append((name, proc))
        return proc

    def stop(self, proc: subprocess.Popen, sig: int = signal.SIGTERM, wait: float = 8) -> None:
        if proc.poll() is not None:
            return
        try:
            os.killpg(proc.pid, sig)
            proc.wait(timeout=wait)
        except (ProcessLookupError, subprocess.TimeoutExpired):
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    def stop_all(self) -> None:
        for _name, proc in reversed(self.procs):
            self.stop(proc)


def until(what: str, check, timeout: float) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            if check():
                return
        except Exception:
            pass
        time.sleep(0.25)
    raise SystemExit(f"timed out waiting for {what}")


def http_ok(url: str) -> bool:
    with urllib.request.urlopen(url, timeout=2) as r:
        return r.status == 200


def free_display() -> int:
    for n in range(120, 160):
        if not os.path.exists(f"/tmp/.X11-unix/X{n}") and not os.path.exists(f"/tmp/.X{n}-lock"):
            return n
    raise SystemExit("no free X display in :120-:159")


def osc_send(port: int, address: str, args: list) -> None:
    import socket
    import struct

    def pad(b: bytes) -> bytes:
        return b + b"\0" * (4 - len(b) % 4)

    tags, payload = ",", b""
    for a in args:
        if isinstance(a, float):
            tags += "f"
            payload += struct.pack(">f", a)
        elif isinstance(a, int):
            tags += "i"
            payload += struct.pack(">i", a)
        else:
            tags += "s"
            payload += pad(str(a).encode())
    msg = pad(address.encode()) + pad(tags.encode()) + payload
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.sendto(msg, ("127.0.0.1", port))


def main() -> int:
    a = parse()
    song = Path(a.song).expanduser()
    if not song.is_file():
        raise SystemExit(f"no such song: {song}")
    project = REPO / "Projects" / a.project
    if not project.is_file():
        raise SystemExit(f"no such project: {project} (just hexhouse-project builds it)")
    jar = REPO / "target" / "iqe-1.0-SNAPSHOT-jar-with-dependencies.jar"
    if not jar.is_file():
        raise SystemExit(f"{jar} is missing: just build")
    dmx = Path(a.dmx).expanduser()
    if not (dmx / "e2e" / "emulator.ts").is_file():
        raise SystemExit(f"{dmx} is not the dmx checkout (--dmx)")
    chrome = sorted(glob.glob(os.path.expanduser("~/.cache/ms-playwright/chromium-*/chrome-linux*/chrome")))
    if not chrome:
        raise SystemExit("no Playwright Chromium under ~/.cache/ms-playwright")
    for tool in ("Xvfb", "pulseaudio", "pactl", "ffmpeg", "java", "bun"):
        if not shutil.which(tool):
            raise SystemExit(f"{tool} is not on PATH")

    width, height = (int(v) for v in a.size.split("x"))
    out = Path(a.out).expanduser()
    out.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="venue-demo-"))
    rig = Rig()
    display = free_display()
    env = dict(os.environ)
    env["DISPLAY"] = f":{display}"
    env["LIBGL_ALWAYS_SOFTWARE"] = "1"
    # A private PulseAudio must not find the session bus: a second one would
    # die "D-Bus name org.PulseAudio1 already taken".
    env["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=/nonexistent"

    try:
        # --- display -----------------------------------------------------------
        rig.spawn("xvfb", ["Xvfb", f":{display}", "-screen", "0", f"{width}x{height}x24", "-nolisten", "tcp"], out / "xvfb.log")
        until("Xvfb", lambda: os.path.exists(f"/tmp/.X11-unix/X{display}"), 10)

        # --- sound card ----------------------------------------------------------
        pulse_dir = work / "pulse"
        pulse_dir.mkdir()
        sock = pulse_dir / "native"
        rig.spawn("pulseaudio", [
            "pulseaudio", "-n", "--daemonize=no", "--exit-idle-time=-1", "--disallow-exit",
            "-L", f"module-native-protocol-unix socket={sock} auth-anonymous=1",
            "-L", "module-null-sink sink_name=rec rate=48000 sink_properties=device.description=rec",
            "-L", "module-always-sink",
        ], out / "pulse.log", env={**env, "PULSE_RUNTIME_PATH": str(pulse_dir)})
        until("PulseAudio", sock.exists, 10)
        env["PULSE_SERVER"] = f"unix:{sock}"
        subprocess.run(["pactl", "set-default-sink", "rec"], env=env, check=True)
        subprocess.run(["pactl", "set-default-source", "rec.monitor"], env=env, check=True)
        # Java Sound only speaks ALSA: route ALSA's default device to that server.
        asound = work / "asound.conf"
        asound.write_text("</usr/share/alsa/alsa.conf>\npcm.!default { type pulse }\nctl.!default { type pulse }\n")

        # --- the venue: emulator, then the engine that feeds it ------------------
        art_target = a.mirror_port if a.direct else a.ingress_port
        emu_venue: list[str] = []
        if a.direct:
            # LX sends our universe numbers; the wire offset is the engine's to apply.
            venue = (dmx / "hex.yaml").read_text().replace("universe_offset: -1", "universe_offset: 0")
            (work / "hex.direct.yaml").write_text(venue)
            emu_venue = ["--venue", str(work / "hex.direct.yaml")]
        rig.spawn("emulator", ["bun", "e2e/emulator.ts", "--port", str(a.mirror_port), "--http", str(a.emu_port),
                               "--fixture-curve", "gamma", *emu_venue], out / "emulator.log", cwd=str(dmx))
        until("the emulator", lambda: http_ok(f"http://127.0.0.1:{a.emu_port}/api/stats"), 30)
        if not a.direct:
            rig.spawn("engine", ["bun", "engine/src/hot/host.ts", "--sink", "null",
                                 "--mirror", f"127.0.0.1:{a.mirror_port}", "--ingress-port", str(a.ingress_port),
                                 "--audio", "none", "--midi", "off", "--port", str(a.engine_port), "--osc-port", "0",
                                 "--no-watch"], out / "engine.log", cwd=str(dmx))
            until("the engine", lambda: http_ok(f"http://127.0.0.1:{a.engine_port}/api/health"), 40)
            req = urllib.request.Request(f"http://127.0.0.1:{a.engine_port}/api/action",
                                         data=json.dumps({"type": "mode", "mode": "ingress"}).encode(),
                                         headers={"content-type": "application/json"})
            urllib.request.urlopen(req, timeout=5).read()

        # --- LX, in a scratch working directory ----------------------------------
        home = work / "lx"
        home.mkdir()
        for name in ("Projects", "Fixtures", "src", "vendor", "target"):
            (home / name).symlink_to(REPO / name)
        prefs = json.loads((REPO / ".lxpreferences").read_text())
        prefs.update({"projectFileName": a.project, "windowWidth": a.split, "windowHeight": height,
                      "windowPosX": 0, "windowPosY": 0, "showHelpBar": False})
        (home / ".lxpreferences").write_text(json.dumps(prefs, indent=2))
        lx_env = {**env, "ALSA_CONFIG_PATH": str(asound), "IQE_AUDIO_INPUT": "default",
                  "IQE_DMX_TARGET": f"127.0.0.1:{art_target}"}
        lx = rig.spawn("lx", ["java", "-XX:-OmitStackTraceInFastThrow",
                              "-cp", "target/iqe-1.0-SNAPSHOT-jar-with-dependencies.jar:vendor/glxstudio.jar",
                              "heronarts.lx.studio.ChromatikIQE", "--opengl", "--force-output", a.project],
                       out / "lx.log", env=lx_env, cwd=str(home))

        # --- the emulator's page, beside it ---------------------------------------
        rig.spawn("chromium", [chrome[-1], "--no-sandbox", "--disable-gpu", f"--user-data-dir={work / 'chrome'}",
                               "--no-first-run", "--disable-infobars", "--hide-scrollbars",
                               f"--window-position={a.split},0", f"--window-size={width - a.split},{height}",
                               f"--app=http://127.0.0.1:{a.emu_port}/"], out / "chromium.log", env=env)

        def lx_ready() -> bool:
            if lx.poll() is not None:
                raise SystemExit(f"LX exited early: see {out / 'lx.log'}")
            return "Project loaded successfully" in (out / "lx.log").read_text(errors="replace")

        until("LX to load the project", lx_ready, 180)
        time.sleep(a.warmup)

        # --- record, then play ----------------------------------------------------
        video = out / "venue-demo.mp4"
        ff = rig.spawn("ffmpeg", [
            "ffmpeg", "-y", "-loglevel", "warning",
            "-f", "x11grab", "-framerate", "30", "-video_size", f"{width}x{height}", "-i", f":{display}",
            "-f", "pulse", "-i", "rec.monitor",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", str(video),
        ], out / "ffmpeg.log", env=env)
        time.sleep(1.5)
        player = rig.spawn("song", ["ffmpeg", "-loglevel", "error", "-re", "-ss", str(a.start), "-i", str(song),
                                    "-t", str(a.duration), "-f", "pulse", "-device", "rec", "song"],
                           out / "song.log", env=env)
        t0 = time.time()
        script = sorted(json.loads(Path(a.script).read_text()), key=lambda s: s["t"]) if a.script else []
        while time.time() - t0 < a.duration:
            now = time.time() - t0
            while script and script[0]["t"] <= now:
                step = script.pop(0)
                osc_send(3030, step["osc"], step.get("args", []))
                print(f"  {now:6.1f}s  {step['osc']} {step.get('args', [])}")
            if lx.poll() is not None:
                raise SystemExit(f"LX died during the recording: see {out / 'lx.log'}")
            time.sleep(0.1)
        rig.stop(player)
        time.sleep(1.0)

        stats = {}
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{a.emu_port}/api/stats", timeout=3) as r:
                stats = json.loads(r.read()).get("stats", {})
        except Exception as x:  # the recording still stands; say so
            stats = {"error": str(x)}
        (out / "emulator-stats.json").write_text(json.dumps(stats, indent=2))

        rig.stop(ff, signal.SIGINT, wait=20)
        if not video.is_file() or video.stat().st_size < 100_000:
            raise SystemExit(f"no usable video was written: see {out / 'ffmpeg.log'}")
        print(f"\n{video}  ({video.stat().st_size / 1e6:.1f} MB)")
        print(f"emulator: {json.dumps({k: stats.get(k) for k in ('packets', 'pps', 'pinnedViolations', 'snaps', 'seqGaps')})}")
        return 0
    finally:
        rig.stop_all()
        if not a.keep:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
