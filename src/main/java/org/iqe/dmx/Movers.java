package org.iqe.dmx;

import heronarts.lx.LX;
import heronarts.lx.LXCategory;
import heronarts.lx.effect.LXEffect;
import heronarts.lx.parameter.BooleanParameter;
import heronarts.lx.parameter.CompoundParameter;
import heronarts.lx.parameter.EnumParameter;
import heronarts.lx.structure.LXFixture;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the moving heads point.
 *
 * LX 0.4.2 has pixels and nothing else: a fixture is points with colours, and
 * a pattern cannot say "pan". So the heads' motion is this effect — put it on
 * the master bus. It changes no colour; each frame it works out a pan, tilt
 * and zoom for every {@link DmxFixture} whose profile has pan/tilt, and
 * {@link DmxFixture} writes them beside the colour the mixer gave that head.
 *
 * Being an effect makes it a normal LX citizen: saved in the project, on
 * screen in the device bin, every knob mappable to MIDI and modulatable (hang
 * an audio modulator on Size and the heads breathe with the bass).
 *
 * Pan and tilt are 0..1 across the fixture's whole travel, 0.5 centred. A
 * venue's safety engine still slews what arrives; this only says where.
 */
@LXCategory("DMX")
public class Movers extends LXEffect {

  public enum Program {
    HOLD("Hold"),
    CIRCLE("Circle"),
    FIGURE8("Figure 8"),
    SWEEP("Sweep"),
    NOD("Nod"),
    FAN("Fan"),
    WAVE("Wave"),
    CROSS("Cross");

    private final String label;

    Program(String label) {
      this.label = label;
    }

    @Override
    public String toString() {
      return this.label;
    }
  }

  /** One head's target. zoom &lt; 0 means "leave zoom alone". */
  public static final class Aim {
    public final double pan, tilt, zoom;

    public Aim(double pan, double tilt, double zoom) {
      this.pan = pan;
      this.tilt = tilt;
      this.zoom = zoom;
    }
  }

  private static final Aim CENTER = new Aim(0.5, 0.5, -1);
  private static final Map<DmxFixture, Aim> AIMS = new ConcurrentHashMap<>();
  private static volatile Aim fallback = CENTER;

  /** What {@link DmxFixture} writes. Centre until a Movers effect has run. */
  public static Aim aimFor(DmxFixture fixture) {
    Aim aim = AIMS.get(fixture);
    return aim != null ? aim : fallback;
  }

  public final EnumParameter<Program> program =
    new EnumParameter<Program>("Program", Program.CIRCLE)
    .setDescription("The movement the heads make");

  public final CompoundParameter size =
    new CompoundParameter("Size", 0.06, 0, 0.5)
    .setDescription("How far from centre the movement reaches, as a fraction of full travel");

  public final CompoundParameter rate =
    new CompoundParameter("Rate", 0.1, 0.005, 2)
    .setExponent(2)
    .setDescription("Cycles per second when not tempo-synced");

  public final BooleanParameter sync =
    new BooleanParameter("Sync", true)
    .setDescription("One cycle every Beats beats of the project tempo instead of Rate");

  public final CompoundParameter beats =
    new CompoundParameter("Beats", 16, 1, 64)
    .setDescription("Beats per cycle when tempo-synced");

  public final CompoundParameter spread =
    new CompoundParameter("Spread", 0.5, 0, 1)
    .setDescription("Phase offset from one head to the next: 0 moves them as one, 1 spreads a full cycle across them");

  public final CompoundParameter pan =
    new CompoundParameter("Pan", 0.5, 0, 1)
    .setDescription("Centre of the movement: pan");

  public final CompoundParameter tilt =
    new CompoundParameter("Tilt", 0.5, 0, 1)
    .setDescription("Centre of the movement: tilt");

  public final CompoundParameter audio =
    new CompoundParameter("Audio", 0, 0, 1)
    .setDescription("How much the bass widens the movement (LX audio input)");

  public final CompoundParameter zoom =
    new CompoundParameter("Zoom", 0.5, 0, 1)
    .setDescription("Beam zoom, for heads that have one (a venue engine may hold it until armed)");

  public final BooleanParameter driveZoom =
    new BooleanParameter("Drive Zoom", false)
    .setDescription("Send Zoom at all");

  private double phase = 0;
  private double bass = 0;
  private final List<DmxFixture> heads = new ArrayList<>();
  private int lastGeneration = -1;

  public Movers(LX lx) {
    super(lx);
    addParameter("program", this.program);
    addParameter("size", this.size);
    addParameter("rate", this.rate);
    addParameter("sync", this.sync);
    addParameter("beats", this.beats);
    addParameter("spread", this.spread);
    addParameter("pan", this.pan);
    addParameter("tilt", this.tilt);
    addParameter("audio", this.audio);
    addParameter("zoom", this.zoom);
    addParameter("driveZoom", this.driveZoom);
  }

  private void findHeads() {
    int generation = System.identityHashCode(this.lx.getModel());
    if (generation == this.lastGeneration) {
      return;
    }
    this.lastGeneration = generation;
    this.heads.clear();
    collect(this.lx.structure.fixtures);
    // Left to right across the room, then front to back: "the next head".
    this.heads.sort(Comparator
      .comparingDouble((DmxFixture f) -> f.x.getValue())
      .thenComparingDouble(f -> f.z.getValue()));
    AIMS.keySet().retainAll(this.heads);
  }

  private void collect(List<LXFixture> fixtures) {
    for (LXFixture fixture : fixtures) {
      if (fixture instanceof DmxFixture) {
        DmxProfile p = ((DmxFixture) fixture).getProfile();
        if (p != null && p.isMover()) {
          this.heads.add((DmxFixture) fixture);
        }
      }
    }
  }

  @Override
  protected void run(double deltaMs, double enabledAmount) {
    findHeads();
    double cyclesPerMs = this.sync.isOn()
      ? this.lx.engine.tempo.bpm() / 60000.0 / Math.max(1, this.beats.getValue())
      : this.rate.getValue() / 1000.0;
    this.phase = (this.phase + deltaMs * cyclesPerMs) % 1.0;

    double level = 0;
    if (this.audio.getValue() > 0 && this.lx.engine.audio.enabled.isOn()) {
      int bands = this.lx.engine.audio.meter.numBands;
      level = this.lx.engine.audio.meter.getAverage(0, Math.max(1, bands / 4));
    }
    // Follow the bass up quickly, let go slowly: a head should not twitch.
    double k = level > this.bass ? Math.min(1, deltaMs / 80.0) : Math.min(1, deltaMs / 600.0);
    this.bass += (level - this.bass) * k;

    double reach = this.size.getValue() * (1 + this.audio.getValue() * 2 * this.bass) * enabledAmount;
    double cp = this.pan.getValue();
    double ct = this.tilt.getValue();
    double z = this.driveZoom.isOn() ? this.zoom.getValue() : -1;
    Program prog = this.program.getEnum();
    int n = this.heads.size();
    for (int i = 0; i < n; ++i) {
      double t = n > 1 ? i / (double) n : 0; // 0..1 across the heads
      double a = 2 * Math.PI * (this.phase + this.spread.getValue() * t);
      double side = n > 1 ? (i / (double) (n - 1)) * 2 - 1 : 0; // -1..1 across the heads
      double dp = 0, dt = 0;
      switch (prog) {
        case HOLD:
          break;
        case CIRCLE:
          dp = Math.cos(a);
          dt = Math.sin(a);
          break;
        case FIGURE8:
          dp = Math.sin(a);
          dt = Math.sin(2 * a) * 0.5;
          break;
        case SWEEP:
          dp = Math.sin(a);
          break;
        case NOD:
          dt = Math.sin(a);
          break;
        case FAN:
          // Heads splay out from the middle and breathe in and out together.
          dp = side * (0.5 + 0.5 * Math.sin(2 * Math.PI * this.phase));
          break;
        case WAVE:
          dt = Math.sin(a);
          dp = side * 0.5;
          break;
        case CROSS:
          // Alternate heads move against each other.
          dp = Math.sin(a) * ((i & 1) == 0 ? 1 : -1);
          dt = Math.cos(a) * 0.5;
          break;
      }
      AIMS.put(this.heads.get(i), new Aim(clamp(cp + dp * reach), clamp(ct + dt * reach), z));
    }
    fallback = new Aim(clamp(cp), clamp(ct), z);
  }

  private static double clamp(double v) {
    return v < 0 ? 0 : Math.min(v, 1);
  }

  @Override
  protected void onDisable() {
    // Hold where they are: a head that snaps to centre when an effect is
    // switched off is the last thing a room wants.
  }

  @Override
  public void dispose() {
    AIMS.keySet().removeAll(this.heads);
    super.dispose();
  }
}
