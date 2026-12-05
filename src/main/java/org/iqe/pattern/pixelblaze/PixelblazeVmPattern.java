package org.iqe.pattern.pixelblaze;

import com.google.gson.JsonObject;
import heronarts.lx.LX;
import heronarts.lx.LXCategory;
import heronarts.lx.LXComponentName;
import heronarts.lx.audio.GraphicMeter;
import heronarts.lx.color.ColorParameter;
import heronarts.lx.color.LXColor;
import heronarts.lx.model.LXModel;
import heronarts.lx.model.LXPoint;
import heronarts.lx.parameter.BooleanParameter;
import heronarts.lx.parameter.CompoundParameter;
import heronarts.lx.parameter.EnumParameter;
import heronarts.lx.parameter.LXParameter;
import heronarts.lx.parameter.MutableParameter;
import heronarts.lx.parameter.StringParameter;
import heronarts.lx.parameter.TriggerParameter;
import heronarts.lx.pattern.LXPattern;
import org.iqe.LOG;
import org.iqe.pb.PbCatalog;
import org.iqe.pb.PbEngine;

import java.util.ArrayList;
import java.util.List;

/**
 * Any Pixelblaze pattern from the library, as an LX pattern.
 *
 * The pattern runs as Pixelblaze bytecode on {@link org.iqe.pb.PbVm} — the
 * same 16.16 fixed-point machine a real Pixelblaze is, ported from
 * ~/src/staff-infection's emulator — so there is no JavaScript engine, no
 * glue script, and a pattern does here what it does on hardware.
 *
 * What makes it an LX citizen:
 * <ul>
 *   <li><b>The library is the catalog</b> ({@link PbCatalog}): ~500 patterns
 *       bundled in the jar with their metadata, searched and filtered in the
 *       device UI ({@link UIPixelblazeVm}); Prev / Next step through whatever
 *       the search matches, and are triggers a MIDI pad can hit. The choice is
 *       saved by NAME — adding patterns to the library moves nothing.</li>
 *   <li><b>Controls are real parameters.</b> A pattern's sliders land on eight
 *       knobs (K1–K8), its toggles on T1–T4, its triggers on two buttons and a
 *       colour picker on Color: fixed parameters, so they can be MIDI-mapped
 *       and modulated like any other, and relabelled per pattern.</li>
 *   <li><b>Sound is LX's.</b> The sensor-board variables (frequencyData,
 *       energyAverage, maxFrequency …) are filled every frame from LX's own
 *       audio input, folded into the Pixelblaze board's 32 bands.</li>
 *   <li><b>The map is the model.</b> 2D and 3D patterns get each point's real
 *       position, normalised the way a Pixelblaze map is.</li>
 * </ul>
 */
@LXCategory("Pixelblaze")
@LXComponentName("Pixelblaze")
public class PixelblazeVmPattern extends LXPattern {

  public static final int NUM_KNOBS = 8;
  public static final int NUM_TOGGLES = 4;
  public static final int NUM_TRIGGERS = 2;

  /** Which model axes become the Pixelblaze map's x, y (, z). */
  public enum MapMode {
    AUTO("Auto"), // the two (or three) axes the model actually extends along
    XZ("X-Z"), // a ceiling or a floor: the plan view
    XY("X-Y"), // a wall
    ZY("Z-Y"),
    XYZ("3D"),
    INDEX("Index"); // no map: pixel order only, as an unmapped strip

    private final String label;

    MapMode(String label) {
      this.label = label;
    }

    @Override
    public String toString() {
      return this.label;
    }
  }

  public enum Dimension {
    ANY("Any"), D1("1D"), D2("2D"), D3("3D");

    private final String label;

    Dimension(String label) {
      this.label = label;
    }

    @Override
    public String toString() {
      return this.label;
    }
  }

  public final StringParameter pattern =
    new StringParameter("Pattern", "")
    .setDescription("The Pixelblaze pattern, by its library name");

  public final StringParameter search =
    new StringParameter("Search", "")
    .setDescription("Filter the library: words, \"quoted phrases\", AND OR NOT, (parentheses)");

  public final EnumParameter<Dimension> dimension =
    new EnumParameter<Dimension>("Dim", Dimension.ANY)
    .setDescription("Only patterns that render in this many dimensions");

  public final BooleanParameter audioOnly =
    new BooleanParameter("Audio", false)
    .setDescription("Only patterns that react to sound");

  public final TriggerParameter next =
    new TriggerParameter("Next", () -> step(1))
    .setDescription("Next pattern in the filtered list");

  public final TriggerParameter prev =
    new TriggerParameter("Prev", () -> step(-1))
    .setDescription("Previous pattern in the filtered list");

  public final CompoundParameter speed =
    new CompoundParameter("Speed", 1, 0, 4)
    .setDescription("How fast the pattern's clock runs");

  public final CompoundParameter level =
    new CompoundParameter("Level", 1, 0, 1)
    .setDescription("Output brightness");

  public final CompoundParameter audioGain =
    new CompoundParameter("Gain", 1, 0, 8)
    .setExponent(2)
    .setDescription("Trims what the pattern hears, on top of the automatic gain");

  public final EnumParameter<MapMode> mapMode =
    new EnumParameter<MapMode>("Map", MapMode.AUTO)
    .setDescription("Which model axes are the pattern's x and y");

  public final ColorParameter color =
    new ColorParameter("Color", LXColor.hsb(0, 100, 100))
    .setDescription("The pattern's colour picker, when it has one");

  public final CompoundParameter[] knobs = new CompoundParameter[NUM_KNOBS];
  public final BooleanParameter[] toggles = new BooleanParameter[NUM_TOGGLES];
  public final TriggerParameter[] triggers = new TriggerParameter[NUM_TRIGGERS];

  /** Bumped whenever the loaded pattern (and so the meaning of the knobs) changes. */
  public final MutableParameter loaded = new MutableParameter("Loaded", 0);
  /** Bumped whenever the search or a filter changes what the list should show. */
  public final MutableParameter listChanged = new MutableParameter("List", 0);

  private final PbCatalog catalog;
  private final PbEngine engine = new PbEngine();
  private PbCatalog.Entry entry;
  private String status = "";

  private final List<PbEngine.Control> sliderControls = new ArrayList<>();
  private final List<PbEngine.Control> toggleControls = new ArrayList<>();
  private final List<PbEngine.Control> triggerControls = new ArrayList<>();
  private PbEngine.Control pickerControl;

  private int[] frame = new int[0];
  private LXModel mappedModel;
  private MapMode mappedMode;
  private double clockMs = 1000;
  private boolean restoring = false;

  private static final double AGC_TARGET = 0.5;
  private static final double AGC_GATE = 0.0005;
  private double agc = 8;
  private double lastDeltaMs = 16;
  private final double[] raw = new double[32];
  private final float[] bins = new float[32];
  private final double[] binLow = new double[32];
  private final double[] binHigh = new double[32];

  public PixelblazeVmPattern(LX lx) {
    super(lx);
    this.catalog = PbCatalog.load();
    addParameter("pattern", this.pattern);
    addParameter("search", this.search);
    addParameter("dimension", this.dimension);
    addParameter("audioOnly", this.audioOnly);
    addParameter("next", this.next);
    addParameter("prev", this.prev);
    addParameter("speed", this.speed);
    addParameter("level", this.level);
    addParameter("audioGain", this.audioGain);
    addParameter("mapMode", this.mapMode);
    addParameter("color", this.color);
    for (int i = 0; i < NUM_KNOBS; ++i) {
      this.knobs[i] = new CompoundParameter("K" + (i + 1), 0.5, 0, 1)
        .setDescription("Pattern control " + (i + 1));
      addParameter("k" + (i + 1), this.knobs[i]);
    }
    for (int i = 0; i < NUM_TOGGLES; ++i) {
      this.toggles[i] = new BooleanParameter("T" + (i + 1), false)
        .setDescription("Pattern toggle " + (i + 1));
      addParameter("t" + (i + 1), this.toggles[i]);
    }
    for (int i = 0; i < NUM_TRIGGERS; ++i) {
      final int index = i;
      this.triggers[i] = new TriggerParameter("Trig" + (i + 1), () -> fire(index))
        .setDescription("Pattern trigger " + (i + 1));
      addParameter("trig" + (i + 1), this.triggers[i]);
    }

    // The Pixelblaze sensor board's 32 bands: centres are the board's, edges
    // the geometric means between neighbours (staff-infection audio-sensor.js).
    double[] centers = PbEngine.FREQUENCY_BIN_CENTERS_HZ;
    for (int i = 0; i < 32; ++i) {
      double below = i == 0 ? centers[0] * centers[0] / centers[1] : centers[i - 1];
      double above = i == 31 ? centers[31] * centers[31] / centers[30] : centers[i + 1];
      this.binLow[i] = Math.sqrt(below * centers[i]);
      this.binHigh[i] = Math.sqrt(centers[i] * above);
    }
  }

  // ------------------------------------------------------------- the library

  public PbCatalog getCatalog() {
    return this.catalog;
  }

  public PbCatalog.Entry getEntry() {
    return this.entry;
  }

  /** What the search box and the filters currently match, most popular first. */
  public List<PbCatalog.Entry> matches() {
    PbCatalog.Filter filter = new PbCatalog.Filter().query(this.search.getString());
    switch (this.dimension.getEnum()) {
      case D1: filter.dimension("1D"); break;
      case D2: filter.dimension("2D"); break;
      case D3: filter.dimension("3D"); break;
      default: break;
    }
    if (this.audioOnly.isOn()) {
      filter.audio(true);
    }
    return this.catalog.filter(filter);
  }

  private void step(int by) {
    List<PbCatalog.Entry> list = matches();
    if (list.isEmpty()) {
      return;
    }
    int at = this.entry == null ? -1 : list.indexOf(this.entry);
    int to = at < 0 ? (by > 0 ? 0 : list.size() - 1) : Math.floorMod(at + by, list.size());
    this.pattern.setValue(list.get(to).name);
  }

  // ------------------------------------------------------------- loading

  @Override
  public void onParameterChanged(LXParameter p) {
    super.onParameterChanged(p);
    if (p == this.pattern) {
      loadPattern(this.pattern.getString());
    } else if (p == this.search || p == this.dimension || p == this.audioOnly) {
      this.listChanged.bang();
    } else if (p == this.mapMode) {
      this.mappedModel = null;
    } else if (p == this.color) {
      pushColor();
    } else {
      for (int i = 0; i < NUM_KNOBS; ++i) {
        if (p == this.knobs[i]) {
          if (i < this.sliderControls.size()) {
            this.engine.setControl(this.sliderControls.get(i).name, this.knobs[i].getValue());
          }
          return;
        }
      }
      for (int i = 0; i < NUM_TOGGLES; ++i) {
        if (p == this.toggles[i]) {
          if (i < this.toggleControls.size()) {
            this.engine.setControl(this.toggleControls.get(i).name, this.toggles[i].isOn() ? 1 : 0);
          }
          return;
        }
      }
    }
  }

  private void loadPattern(String name) {
    this.sliderControls.clear();
    this.toggleControls.clear();
    this.triggerControls.clear();
    this.pickerControl = null;
    this.entry = name == null || name.isEmpty() ? null : this.catalog.get(name);
    if (this.entry == null) {
      this.engine.unload();
      this.status = name == null || name.isEmpty() ? "No pattern" : "Not in the library: " + name;
    } else {
      boolean ok;
      try {
        ok = this.engine.load(this.catalog.program(this.entry));
      } catch (RuntimeException x) {
        ok = false;
        LOG.error("Pixelblaze: {} could not be loaded: {}", this.entry.name, x.getMessage());
      }
      this.status = ok ? "" : String.valueOf(this.engine.getError());
      for (PbEngine.Control c : this.engine.getControls()) {
        switch (c.type) {
          case SLIDER: this.sliderControls.add(c); break;
          case TOGGLE: this.toggleControls.add(c); break;
          case TRIGGER: this.triggerControls.add(c); break;
          case HSV_PICKER:
          case RGB_PICKER:
            if (this.pickerControl == null) {
              this.pickerControl = c;
            }
            break;
          default: break;
        }
      }
    }
    this.mappedModel = null; // pixel count and map go to the new program
    this.clockMs = 1000;
    if (!this.restoring) {
      // A new pattern starts where the Pixelblaze UI would: sliders in the
      // middle. (A project being loaded keeps the values it saved.)
      for (int i = 0; i < NUM_KNOBS; ++i) {
        this.knobs[i].setValue(0.5);
      }
      for (int i = 0; i < NUM_TOGGLES; ++i) {
        this.toggles[i].setValue(false);
      }
    }
    pushControls();
    this.loaded.bang();
  }

  /** Send every knob, toggle and the picker to the pattern as they stand. */
  private void pushControls() {
    for (int i = 0; i < this.sliderControls.size() && i < NUM_KNOBS; ++i) {
      this.engine.setControl(this.sliderControls.get(i).name, this.knobs[i].getValue());
    }
    for (int i = 0; i < this.toggleControls.size() && i < NUM_TOGGLES; ++i) {
      this.engine.setControl(this.toggleControls.get(i).name, this.toggles[i].isOn() ? 1 : 0);
    }
    pushColor();
  }

  private void pushColor() {
    PbEngine.Control c = this.pickerControl;
    if (c == null) {
      return;
    }
    int argb = this.color.getColor();
    if (c.type == PbEngine.ControlType.HSV_PICKER) {
      this.engine.setControl(c.name, LXColor.h(argb) / 360.0, LXColor.s(argb) / 100.0, LXColor.b(argb) / 100.0);
    } else {
      this.engine.setControl(c.name, ((argb >> 16) & 0xff) / 255.0, ((argb >> 8) & 0xff) / 255.0, (argb & 0xff) / 255.0);
    }
  }

  private void fire(int index) {
    if (index < this.triggerControls.size()) {
      this.engine.fireTrigger(this.triggerControls.get(index).name);
    }
  }

  /** The pattern's own name for knob i, or null when it has no such control. */
  public String knobLabel(int i) {
    return i < this.sliderControls.size() ? this.sliderControls.get(i).label : null;
  }

  public String toggleLabel(int i) {
    return i < this.toggleControls.size() ? this.toggleControls.get(i).label : null;
  }

  public String triggerLabel(int i) {
    return i < this.triggerControls.size() ? this.triggerControls.get(i).label : null;
  }

  public String pickerLabel() {
    return this.pickerControl == null ? null : this.pickerControl.label;
  }

  /** Empty when all is well; otherwise why nothing is showing. */
  public String getStatus() {
    String error = this.engine.getError();
    return error != null && !error.isEmpty() ? error : this.status;
  }

  public boolean usesAudio() {
    return this.engine.isLoaded() && this.engine.usesAudio();
  }

  @Override
  public void load(LX lx, JsonObject obj) {
    // Parameters load in file order, so `pattern` may arrive before or after
    // the knobs that belong to it: hold the reset, then push what was saved.
    this.restoring = true;
    try {
      super.load(lx, obj);
    } finally {
      this.restoring = false;
    }
    pushControls();
  }

  // ------------------------------------------------------------- the map

  private void buildMap(LXModel m) {
    LXPoint[] points = m.points;
    int n = points.length;
    if (this.frame.length != n) {
      this.frame = new int[n];
    }
    this.engine.setPixelCount(n);
    MapMode mode = this.mapMode.getEnum();
    this.mappedModel = m;
    this.mappedMode = mode;
    if (n == 0 || mode == MapMode.INDEX) {
      this.engine.setPixelMap((float[][]) null);
      return;
    }
    float[] range = { m.xRange, m.yRange, m.zRange };
    float[] min = { m.xMin, m.yMin, m.zMin };
    int[] axes;
    switch (mode) {
      case XZ: axes = new int[] { 0, 2 }; break;
      case XY: axes = new int[] { 0, 1 }; break;
      case ZY: axes = new int[] { 2, 1 }; break;
      case XYZ: axes = new int[] { 0, 1, 2 }; break;
      default: {
        // The plane the model really lies in: drop its thinnest axis, unless
        // it is thick in all three.
        float widest = Math.max(range[0], Math.max(range[1], range[2]));
        int thinnest = range[0] <= range[1] && range[0] <= range[2] ? 0 : (range[1] <= range[2] ? 1 : 2);
        if (widest > 0 && range[thinnest] > 0.5f * widest) {
          axes = new int[] { 0, 1, 2 };
        } else {
          axes = thinnest == 0 ? new int[] { 2, 1 } : thinnest == 1 ? new int[] { 0, 2 } : new int[] { 0, 1 };
        }
      }
    }
    float[][] map = new float[n][axes.length];
    for (int i = 0; i < n; ++i) {
      LXPoint p = points[i];
      float[] xyz = { p.x, p.y, p.z };
      for (int a = 0; a < axes.length; ++a) {
        int axis = axes[a];
        // Each axis to 0..1 on its own, as a Pixelblaze map is; an axis with
        // no extent sits in the middle.
        map[i][a] = range[axis] > 0 ? (xyz[axis] - min[axis]) / range[axis] : 0.5f;
      }
    }
    this.engine.setPixelMap(map);
  }

  // ------------------------------------------------------------- sound

  private void feedAudio() {
    if (!this.engine.usesAudio()) {
      return;
    }
    if (!this.lx.engine.audio.enabled.isOn()) {
      java.util.Arrays.fill(this.bins, 0);
      this.engine.setFrequencyData(this.bins);
      this.engine.setAudioSummary(0, 0, 0);
      return;
    }
    GraphicMeter meter = this.lx.engine.audio.meter;
    // |X|/N, as the sensor board (and staff-infection's emulator) scale it;
    // then the meter's own Gain knob (dB), so the one knob in LX's audio
    // panel sets what LX's patterns and Pixelblaze's both hear.
    double scale = 2.0 / meter.fft.getSize() * Math.pow(10, meter.gain.getValue() / 20.0);
    double rawPeak = 0;
    for (int i = 0; i < 32; ++i) {
      double v = meter.fft.getAverage((float) this.binLow[i], (float) this.binHigh[i]) * scale;
      this.raw[i] = v >= 0 ? v : 0;
      rawPeak = Math.max(rawPeak, this.raw[i]);
    }
    // Automatic gain, the emulator's way: patterns are written for a board
    // whose loudest band sits around half scale. Ease the gain toward that —
    // down fast (a loud drop must not white out the room), up slowly — and
    // hold it through silence so the next song does not start at maximum.
    if (rawPeak > AGC_GATE) {
      double want = AGC_TARGET / rawPeak;
      double rate = want < this.agc ? 12.0 : 3.0; // dB per second
      double stepDb = rate * this.lastDeltaMs / 1000.0;
      double diffDb = 20 * Math.log10(want / this.agc);
      this.agc *= Math.pow(10, Math.max(-stepDb, Math.min(stepDb, diffDb)) / 20.0);
      this.agc = Math.max(0.1, Math.min(500, this.agc));
    }
    double gain = this.agc * this.audioGain.getValue();
    double sum = 0, peak = 0, peakHz = 0;
    for (int i = 0; i < 32; ++i) {
      double v = this.raw[i] * gain;
      // Fast up, slower down: the board's own readings are smoothed too, and
      // a raw FFT frame flickers on forty lights.
      float prev = this.bins[i];
      this.bins[i] = (float) (v > prev ? v : prev + (v - prev) * 0.35);
      sum += this.bins[i];
      if (this.bins[i] > peak) {
        peak = this.bins[i];
        peakHz = PbEngine.FREQUENCY_BIN_CENTERS_HZ[i];
      }
    }
    this.engine.setFrequencyData(this.bins);
    this.engine.setAudioSummary(sum / 32, peakHz, peak);
    lastEnergy = sum / 32;
    lastPeak = peak;
  }

  /** The last sensor-board summary any instance fed its pattern: for IQE_AUDIO_DEBUG's log line. */
  public static volatile double lastEnergy, lastPeak;

  // ------------------------------------------------------------- the frame

  @Override
  protected void run(double deltaMs) {
    LXModel m = getModel();
    if (!this.engine.isLoaded()) {
      setColors(LXColor.BLACK);
      return;
    }
    if (m != this.mappedModel || this.mapMode.getEnum() != this.mappedMode) {
      buildMap(m);
    }
    this.clockMs += deltaMs * this.speed.getValue();
    this.lastDeltaMs = deltaMs;
    feedAudio();
    this.engine.setBrightness(this.level.getValue());
    this.engine.renderFrame(this.clockMs, this.frame);
    LXPoint[] points = m.points;
    int[] out = this.colors;
    int[] in = this.frame;
    for (int i = 0; i < points.length; ++i) {
      out[points[i].index] = in[i] | 0xff000000;
    }
  }
}
