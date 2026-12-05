package org.iqe;

import heronarts.lx.LX;
import heronarts.lx.audio.LXAudioInput;

/**
 * Pick LX's audio input by NAME.
 *
 * A project file stores the input as an index into whatever list of devices
 * the machine that saved it happened to have ("device": 2), so the same file
 * listens to a different device — or none — on the next machine. Setting
 * `IQE_AUDIO_INPUT` (or -Diqe.audio.input=) to part of a device name selects
 * the first input whose name contains it, on every project open:
 *
 *   IQE_AUDIO_INPUT=BlackHole   the loopback on the laptop
 *   IQE_AUDIO_INPUT=default     ALSA's default on Linux (PulseAudio / PipeWire)
 *
 * It also turns the audio engine on, since asking for an input by name means
 * wanting it heard. Unset, the project's own index stands.
 */
public final class AudioInputSelect {

  private AudioInputSelect() {}

  private static boolean monitoring = false;

  /** `IQE_AUDIO_DEBUG=1`: log what the meter hears every two seconds — "is LX getting sound at all?" */
  private static void monitor(LX lx) {
    if (monitoring || System.getenv("IQE_AUDIO_DEBUG") == null) {
      return;
    }
    monitoring = true;
    final double[] since = { 0 };
    lx.engine.addLoopTask(deltaMs -> {
      since[0] += deltaMs;
      if (since[0] >= 2000) {
        since[0] = 0;
        heronarts.lx.audio.LXAudioEngine audio = lx.engine.audio;
        LOG.info("Audio: enabled={} input={} level={} dB normalized={} bass={} | pixelblaze energyAverage={} peak={}",
          audio.enabled.isOn(), audio.input.device.getObject(),
          String.format("%.1f", audio.meter.getDecibels()), String.format("%.2f", audio.meter.getNormalized()),
          String.format("%.2f", audio.meter.getAverage(0, Math.max(1, audio.meter.numBands / 4))),
          String.format("%.4f", org.iqe.pattern.pixelblaze.PixelblazeVmPattern.lastEnergy),
          String.format("%.4f", org.iqe.pattern.pixelblaze.PixelblazeVmPattern.lastPeak));
      }
    });
  }

  public static void apply(LX lx) {
    monitor(lx);
    String want = System.getProperty("iqe.audio.input", System.getenv("IQE_AUDIO_INPUT"));
    LXAudioInput input = lx.engine.audio.input;
    LXAudioInput.Device[] devices = input.device.getObjects();
    StringBuilder names = new StringBuilder();
    for (int i = 0; i < devices.length; ++i) {
      names.append(i == 0 ? "" : ", ").append(i).append(": ").append(devices[i]);
    }
    LOG.info("Audio inputs: {}", names.length() == 0 ? "(none)" : names.toString());
    if (want == null || want.isBlank()) {
      return;
    }
    String needle = want.trim().toLowerCase();
    for (int i = 0; i < devices.length; ++i) {
      if (String.valueOf(devices[i]).toLowerCase().contains(needle)) {
        input.device.setValue(i);
        lx.engine.audio.enabled.setValue(true);
        LOG.info("Audio input: IQE_AUDIO_INPUT={} selected {}: {}", want, i, devices[i]);
        return;
      }
    }
    LOG.error("Audio input: IQE_AUDIO_INPUT={} matches none of: {}", want, names.toString());
  }
}
