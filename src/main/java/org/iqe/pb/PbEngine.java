package org.iqe.pb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Runs one compiled Pixelblaze pattern: the bytecode half of staff-infection's
 * {@code pattern-engine.js} (loadBytecode, controls, setVar, the frame loop and its map rules).
 *
 * <p>Typical use from a host (an LX pattern, the CLI):
 *
 * <pre>
 *   PbEngine e = new PbEngine(model.size);
 *   e.setPixelMap(coords);              // float[n][2|3], normalised 0..1 — before load()
 *   e.load(catalog.program(entry));
 *   for (PbEngine.Control c : e.getControls()) …   // build parameters
 *   // every frame:
 *   e.setFrequencyData(bins32);         // only reaches patterns that export it
 *   e.setControl("sliderSpeed", 0.3);   // when a parameter changes
 *   e.renderFrame(nowMs, colors);       // ARGB, alpha always 0xFF
 * </pre>
 *
 * <p>Not thread-safe: call everything from one thread (LX's engine thread).
 *
 * <p>A pattern can never throw out of {@link #renderFrame}: faults are captured ({@link
 * #getError()}), the affected pixels stay black, and a pattern that blows its per-frame instruction
 * budget is stopped ({@link #isFaulted()}) until {@link #reset()}.
 */
public final class PbEngine {

  public enum ControlType {
    SLIDER("slider"),
    HSV_PICKER("hsvPicker"),
    RGB_PICKER("rgbPicker"),
    INPUT_NUMBER("inputNumber"),
    SHOW_NUMBER("showNumber"),
    GAUGE("gauge"),
    TOGGLE("toggle"),
    TRIGGER("trigger");

    public final String prefix;

    ControlType(String prefix) {
      this.prefix = prefix;
    }

    /** True for controls the host writes (slider, toggle, pickers, inputNumber, trigger). */
    public boolean isInput() {
      return this != SHOW_NUMBER && this != GAUGE;
    }

    /** Number of values the control's callback takes: 3 for pickers, 0 for trigger / outputs, else 1. */
    public int valueCount() {
      switch (this) {
        case HSV_PICKER:
        case RGB_PICKER:
          return 3;
        case TRIGGER:
        case SHOW_NUMBER:
        case GAUGE:
          return 0;
        default:
          return 1;
      }
    }
  }

  /** A UI control the pattern exports (an {@code export function sliderSpeed(v)} and friends). */
  public static final class Control {
    /** The export name, e.g. {@code sliderSpeed} — the key for {@link PbEngine#setControl}. */
    public final String name;
    public final ControlType type;
    /** The name without its type prefix, e.g. {@code Speed}. */
    public final String label;
    /**
     * The value the emulator UI starts at: slider 0.5, toggle 0, inputNumber 0, hsvPicker {0,1,1},
     * rgbPicker {1,0,0}; empty for trigger / showNumber / gauge. Only the pickers' defaults are
     * actually sent to the pattern at load — sliders and toggles keep the pattern's own initial state.
     */
    public final double[] defaults;
    final int slot;
    final double[] value;

    Control(String name, ControlType type, int slot, double[] defaults) {
      this.name = name;
      this.type = type;
      this.label = name.substring(type.prefix.length());
      this.slot = slot;
      this.defaults = defaults;
      this.value = defaults.clone();
    }

    /** The last value set (or the default). */
    public double[] value() {
      return value.clone();
    }

    @Override
    public String toString() {
      return type + " " + name;
    }
  }

  /** Sensor-board variables a pattern can export. */
  public static final String[] SENSOR_VARS = {
    "frequencyData", "energyAverage", "maxFrequency", "maxFrequencyMagnitude", "light", "accelerometer",
    "analogInputs"
  };

  /** Centre frequency (Hz) of each of the 32 {@code frequencyData} bins on the sensor board. */
  public static final double[] FREQUENCY_BIN_CENTERS_HZ = {
    37.5, 50, 75, 100, 125, 163, 195, 234, 312, 391, 469, 586, 703, 859, 976, 1170, 1370, 1560, 1800, 2070,
    2380, 2730, 3120, 3590, 4100, 4650, 5310, 6020, 6840, 7770, 8790, 9960
  };

  private static final String[] FN_PREFIXES = {
    "render", "beforeRender", "slider", "toggle", "trigger", "hsvPicker", "rgbPicker", "inputNumber",
    "showNumber", "gauge"
  };

  private static final int BLACK = 0xFF000000;

  // ── configuration ───────────────────────────────────────────────────────────────
  private int pixelCount;
  private double brightness = 1;
  private double[][] map;          // null = no map
  private int mapDimensions = 1;
  private int[] fixedMap;          // toFixed(map coords), 3 per pixel — valid while no transform is set
  private int renderMode;          // 0 auto, 1/2/3 forced
  private long frameBudget = -1;   // < 0 = derive from pixelCount
  private long initBudget = PbVm.DEFAULT_MAX_OPS;

  private DoubleSupplier random = Math::random;
  private LongSupplier clockMillis = System::currentTimeMillis;

  // ── loaded pattern ──────────────────────────────────────────────────────────────
  private PbProgram program;
  private PbVm vm;
  private final PbApi api = new PbApi();
  private final Map<String, Integer> fnSlots = new LinkedHashMap<>();
  private final Map<String, Integer> varSlots = new LinkedHashMap<>();
  private final Map<String, Control> controls = new LinkedHashMap<>();
  private List<Control> controlList = Collections.emptyList();
  private final Map<String, double[]> appliedControls = new LinkedHashMap<>();
  private int slotBeforeRender = -1, slotRender = -1, slotRender2D = -1, slotRender3D = -1;
  private boolean usesMapPixels;

  // ── run state ───────────────────────────────────────────────────────────────────
  private double startTime, lastTime;      // 0 = unset, as in the JS (`if (!this._startTime)`)
  private String error;
  private long errorCount;
  private int frameErrors;
  private boolean faulted;
  private long lastFrameOps;

  public PbEngine() {
    this(100);
  }

  public PbEngine(int pixelCount) {
    this.pixelCount = Math.max(1, pixelCount);
  }

  // ═══ loading ════════════════════════════════════════════════════════════════════

  /**
   * Load a program and run its initialisers with the current pixel count and map. Returns false —
   * with {@link #getError()} set and the engine rendering black — if the program faults at load.
   */
  public boolean load(PbProgram program) {
    this.program = program;
    appliedControls.clear();
    return start();
  }

  /** Parse and load a {@code .bin}. Returns false (error set) if it is malformed or faults at load. */
  public boolean load(byte[] bin) {
    PbProgram p;
    try {
      p = PbProgram.parse(bin);
    } catch (RuntimeException e) {
      unload();
      error = "bad bytecode: " + e.getMessage();
      errorCount++;
      faulted = true;
      return false;
    }
    return load(p);
  }

  /** Drop the pattern; {@link #renderFrame} then outputs black. */
  public void unload() {
    program = null;
    vm = null;
    clearTables();
    error = null;
    faulted = false;
  }

  /**
   * Reload the current program from scratch (fresh globals, time restarts at 0, fault cleared) and
   * replay every control value that was set with {@link #setControl}.
   */
  public boolean reset() {
    if (program == null) return false;
    Map<String, double[]> replay = new LinkedHashMap<>(appliedControls);
    boolean ok = start();
    if (ok) {
      for (Map.Entry<String, double[]> e : replay.entrySet()) setControl(e.getKey(), e.getValue());
    }
    return ok;
  }

  private void clearTables() {
    fnSlots.clear();
    varSlots.clear();
    controls.clear();
    controlList = Collections.emptyList();
    slotBeforeRender = slotRender = slotRender2D = slotRender3D = -1;
    usesMapPixels = false;
  }

  private boolean start() {
    clearTables();
    vm = null;
    error = null;
    faulted = false;
    frameErrors = 0;
    startTime = lastTime = 0;

    api.resetState();
    api.random = random;
    api.clockMillis = clockMillis;
    api.pixelCount = pixelCount;
    api.mapDimensions = mapDimensions;
    api.pixelMap = map;
    usesMapPixels = program.usesXcall(PbApi.X_MAP_PIXELS);

    PbVm m;
    try {
      // The constructor runs main (global initialisers) under the default budget.
      m = new PbVm(program, api, pixelCount);
    } catch (PbVmError | StackOverflowError e) {
      fail("load: " + e.getMessage(), true);
      return false;
    }
    vm = m;

    for (PbProgram.Export ex : program.exports) {
      if (isFunctionName(ex.name) && vm.isFunctionSlot(ex.slot)) {
        fnSlots.put(ex.name, ex.slot);
        varSlots.remove(ex.name);
      } else {
        varSlots.put(ex.name, ex.slot);
        fnSlots.remove(ex.name);
      }
    }
    slotBeforeRender = fnSlots.getOrDefault("beforeRender", -1);
    slotRender = fnSlots.getOrDefault("render", -1);
    slotRender2D = fnSlots.getOrDefault("render2D", -1);
    slotRender3D = fnSlots.getOrDefault("render3D", -1);
    buildControls();
    return true;
  }

  private static boolean isFunctionName(String name) {
    for (String p : FN_PREFIXES) if (name.startsWith(p)) return true;
    return false;
  }

  private void buildControls() {
    List<Control> list = new ArrayList<>();
    for (Map.Entry<String, Integer> e : fnSlots.entrySet()) {
      String name = e.getKey();
      int slot = e.getValue();
      Control c = null;
      // Same order of tests as pattern-engine.js _buildControls.
      if (name.startsWith("slider")) {
        c = new Control(name, ControlType.SLIDER, slot, new double[] {0.5});
      } else if (name.startsWith("hsvPicker")) {
        c = new Control(name, ControlType.HSV_PICKER, slot, new double[] {0, 1, 1});
        // Fired once with the default so globals the callback assigns exist before the first render.
        callQuietly(slot, 3, 0, 1, 1);
      } else if (name.startsWith("rgbPicker")) {
        c = new Control(name, ControlType.RGB_PICKER, slot, new double[] {1, 0, 0});
        callQuietly(slot, 3, 1, 0, 0);
      } else if (name.startsWith("inputNumber")) {
        c = new Control(name, ControlType.INPUT_NUMBER, slot, new double[] {0});
      } else if (name.startsWith("showNumber")) {
        c = new Control(name, ControlType.SHOW_NUMBER, slot, new double[0]);
      } else if (name.startsWith("gauge")) {
        c = new Control(name, ControlType.GAUGE, slot, new double[0]);
      } else if (name.startsWith("toggle")) {
        c = new Control(name, ControlType.TOGGLE, slot, new double[] {0});
      } else if (name.startsWith("trigger")) {
        c = new Control(name, ControlType.TRIGGER, slot, new double[0]);
      }
      if (c != null) {
        controls.put(name, c);
        list.add(c);
      }
    }
    controlList = Collections.unmodifiableList(list);
    // Sliders and toggles are deliberately NOT called on load — the pattern's own defaults stand.
  }

  /** A load-time control callback; errors are swallowed, exactly as the JS does. */
  private void callQuietly(int slot, int argc, double a0, double a1, double a2) {
    try {
      vm.setBudget(initBudget);
      vm.call(slot, argc, PbVm.toFixed(a0), PbVm.toFixed(a1), PbVm.toFixed(a2), 0);
    } catch (PbVmError | StackOverflowError e) {
      // ignored
    }
  }

  // ═══ configuration ══════════════════════════════════════════════════════════════

  public boolean isLoaded() {
    return vm != null;
  }

  public PbProgram getProgram() {
    return program;
  }

  public int getPixelCount() {
    return pixelCount;
  }

  /**
   * Change the pixel count. Unlike the JS engine (which only updates the {@code pixelCount} global),
   * a loaded pattern is reloaded, because most patterns size their arrays from it at init.
   */
  public void setPixelCount(int n) {
    n = Math.max(1, n);
    if (n == pixelCount) return;
    pixelCount = n;
    fixedMap = null;
    if (program != null) reset();
  }

  /** Normalised (0..1) coordinates, 2 or 3 per pixel; null or empty for no map. Copied. */
  public void setPixelMap(float[][] coords) {
    if (coords == null || coords.length == 0) {
      setPixelMap((double[][]) null);
      return;
    }
    double[][] m = new double[coords.length][];
    for (int i = 0; i < coords.length; i++) {
      float[] p = coords[i];
      m[i] = new double[p == null ? 0 : p.length];
      for (int k = 0; k < m[i].length; k++) m[i][k] = p[k];
    }
    setMapInternal(m);
  }

  /** As {@link #setPixelMap(float[][])}, in doubles (what the CLI uses, to match Node exactly). Copied. */
  public void setPixelMap(double[][] coords) {
    if (coords == null || coords.length == 0) {
      setMapInternal(null);
      return;
    }
    double[][] m = new double[coords.length][];
    for (int i = 0; i < coords.length; i++) m[i] = coords[i] == null ? new double[0] : coords[i].clone();
    setMapInternal(m);
  }

  private void setMapInternal(double[][] m) {
    map = m;
    mapDimensions = m == null ? 1 : Math.max(1, m[0].length);
    fixedMap = null;
    api.pixelMap = map;
    api.mapDimensions = mapDimensions;
    // mapPixels() walks the map during init; a pattern that uses it must see the new one.
    if (program != null && usesMapPixels) reset();
  }

  /** 1 with no map, else the number of coordinates per point (2 or 3). */
  public int getMapDimensions() {
    return mapDimensions;
  }

  /** 0 = pick by map dimensions (default); 1, 2 or 3 force render / render2D / render3D when exported. */
  public void setRenderMode(int mode) {
    renderMode = mode;
  }

  /** Output scale 0..1 (applied as {@code min(c * brightness, 1)} per channel). */
  public void setBrightness(double b) {
    brightness = b;
  }

  public double getBrightness() {
    return brightness;
  }

  /**
   * Instructions one frame (beforeRender + every pixel) may execute before the pattern is stopped
   * as a runaway. Default (≤ 0): 20,000,000 + 10,000 per pixel.
   */
  public void setFrameBudget(long ops) {
    frameBudget = ops;
  }

  public long getFrameBudget() {
    return frameBudget > 0 ? frameBudget : 20_000_000L + 10_000L * pixelCount;
  }

  /** Source for the pattern's {@code random()} — [0, 1). Default {@code Math.random}. */
  public void setRandom(DoubleSupplier r) {
    random = r;
    api.random = r;
  }

  /** Epoch-millisecond source for clockHour() and friends. Default the system clock. */
  public void setClock(LongSupplier epochMillis) {
    clockMillis = epochMillis;
    api.clockMillis = epochMillis;
  }

  // ═══ controls ═══════════════════════════════════════════════════════════════════

  /** Controls in export order. */
  public List<Control> getControls() {
    return controlList;
  }

  public Control getControl(String name) {
    return controls.get(name);
  }

  /**
   * Set a control and call its callback: one value for slider / toggle / inputNumber, three for
   * hsvPicker (h, s, v) and rgbPicker (r, g, b), none for a trigger. Unknown names are ignored.
   */
  public void setControl(String name, double... values) {
    Control c = controls.get(name);
    if (c == null || vm == null) return;
    int n = Math.min(values.length, 4);
    for (int i = 0; i < c.value.length && i < n; i++) c.value[i] = values[i];
    appliedControls.put(name, values.clone());
    try {
      vm.setBudget(initBudget);
      vm.call(c.slot, n,
          n > 0 ? PbVm.toFixed(values[0]) : 0, n > 1 ? PbVm.toFixed(values[1]) : 0,
          n > 2 ? PbVm.toFixed(values[2]) : 0, n > 3 ? PbVm.toFixed(values[3]) : 0);
    } catch (PbVmError | StackOverflowError e) {
      fail(name + ": " + e.getMessage(), false);
    }
  }

  /** Call a trigger's callback. */
  public void fireTrigger(String name) {
    Control c = controls.get(name);
    if (c == null || vm == null) return;
    try {
      vm.setBudget(initBudget);
      vm.call(c.slot, 0, 0, 0, 0, 0);
    } catch (PbVmError | StackOverflowError e) {
      fail(name + ": " + e.getMessage(), false);
    }
  }

  /** Call a showNumber / gauge callback (or any exported function) and return what it returns. */
  public double readControl(String name) {
    Integer slot = fnSlots.get(name);
    if (slot == null || vm == null) return 0;
    try {
      vm.setBudget(initBudget);
      return PbVm.fromFixed(vm.call(slot, 0, 0, 0, 0, 0));
    } catch (PbVmError | StackOverflowError e) {
      fail(name + ": " + e.getMessage(), false);
      return 0;
    }
  }

  // ═══ exported variables ═════════════════════════════════════════════════════════

  /** Names of the pattern's exported variables (not functions), in export order. */
  public List<String> getVarNames() {
    return new ArrayList<>(varSlots.keySet());
  }

  public boolean hasVar(String name) {
    return varSlots.containsKey(name);
  }

  /** The sensor-board variables this pattern exports — empty if it does not listen to a sensor. */
  public List<String> sensorVarsUsed() {
    List<String> out = new ArrayList<>();
    for (String s : SENSOR_VARS) if (varSlots.containsKey(s)) out.add(s);
    return out;
  }

  /** True if the pattern exports any of the audio variables. */
  public boolean usesAudio() {
    return hasVar("frequencyData") || hasVar("energyAverage") || hasVar("maxFrequency")
        || hasVar("maxFrequencyMagnitude");
  }

  /** Set an exported number. Unknown names are ignored, as the device does. */
  public void setVar(String name, double value) {
    Integer slot = varSlots.get(name);
    if (slot == null || vm == null) return;
    vm.setGlobal(slot, value);
  }

  /**
   * Set an exported array: copied element by element into the pattern's own array (extra elements
   * dropped, a shorter input leaves the tail alone), so a reference the pattern took at init keeps
   * seeing new data. If the variable does not hold an array yet it becomes a new one. Unknown names
   * are ignored. Allocation-free once the array exists.
   */
  public void setVar(String name, double[] values, int length) {
    Integer slot = varSlots.get(name);
    if (slot == null || vm == null) return;
    int have = vm.arrayGlobalLength(slot);
    if (have >= 0) {
      int n = Math.min(length, have);
      for (int i = 0; i < n; i++) vm.setGlobalElement(slot, i, values[i]);
    } else {
      vm.setGlobalArray(slot, values, length);
    }
  }

  public void setVar(String name, double[] values) {
    setVar(name, values, values.length);
  }

  private final double[] floatScratch = new double[64];

  /** As {@link #setVar(String, double[], int)} for a float source (at most 64 elements). */
  public void setVar(String name, float[] values, int length) {
    int n = Math.min(Math.min(length, values.length), floatScratch.length);
    for (int i = 0; i < n; i++) floatScratch[i] = values[i];
    setVar(name, floatScratch, n);
  }

  /** Push the 32 sensor-board frequency bins (see {@link #FREQUENCY_BIN_CENTERS_HZ}); ignored unless exported. */
  public void setFrequencyData(float[] bins32) {
    setVar("frequencyData", bins32, 32);
  }

  /** Push the scalar audio variables; each is ignored unless the pattern exports it. */
  public void setAudioSummary(double energyAverage, double maxFrequency, double maxFrequencyMagnitude) {
    setVar("energyAverage", energyAverage);
    setVar("maxFrequency", maxFrequency);
    setVar("maxFrequencyMagnitude", maxFrequencyMagnitude);
  }

  /** An exported number (0 for unknown names and arrays). */
  public double getVar(String name) {
    Integer slot = varSlots.get(name);
    return slot == null || vm == null ? 0 : vm.getGlobal(slot);
  }

  /** Length of an exported array, or -1 if the variable is unknown or not an array. */
  public int getVarLength(String name) {
    Integer slot = varSlots.get(name);
    return slot == null || vm == null ? -1 : vm.arrayGlobalLength(slot);
  }

  public double getVarElement(String name, int i) {
    Integer slot = varSlots.get(name);
    return slot == null || vm == null ? 0 : vm.getGlobalElement(slot, i);
  }

  // ═══ errors ═════════════════════════════════════════════════════════════════════

  /** The most recent fault's message, or null if there has been none since load / reset / clearError. */
  public String getError() {
    return error;
  }

  public void clearError() {
    error = null;
  }

  /** Faults since the engine was created. */
  public long getErrorCount() {
    return errorCount;
  }

  /** True once the pattern has been stopped (failed to load, or ran away); it renders black until {@link #reset()}. */
  public boolean isFaulted() {
    return faulted;
  }

  /** Instructions the last frame executed. */
  public long getLastFrameOps() {
    return lastFrameOps;
  }

  private void fail(String message, boolean fatal) {
    error = message;
    errorCount++;
    if (fatal) faulted = true;
  }

  // ═══ the frame ══════════════════════════════════════════════════════════════════

  /** Which render function a frame would use: 1, 2, 3, or 0 if the pattern exports none. */
  public int activeRenderMode() {
    final boolean r3 = slotRender3D >= 0, r2 = slotRender2D >= 0, r1 = slotRender >= 0;
    if (renderMode == 3 && r3) return 3;
    if (renderMode == 2 && r2) return 2;
    if (renderMode == 1 && r1) return 1;
    final boolean hasMap = map != null;
    if (r3 && mapDimensions >= 3) return 3;
    if (r2 && mapDimensions >= 2) return 2;
    if (r3 && hasMap) return 3;
    if (r2 && hasMap) return 2;
    if (r1) return 1;
    if (r2) return 2;
    if (r3) return 3;
    return 0;
  }

  /**
   * Render one frame into {@code argbOut} (0xFFRRGGBB per pixel; entries past the pixel count are
   * left alone). {@code timestampMs} is any monotonic clock — the pattern's time starts at the first
   * frame after load. Never throws for a pattern fault.
   */
  public void renderFrame(double timestampMs, int[] argbOut) {
    final int count = pixelCount;
    final int outN = Math.min(count, argbOut.length);
    final PbVm vm = this.vm;
    if (vm == null || faulted) {
      for (int i = 0; i < outN; i++) argbOut[i] = BLACK;
      return;
    }
    if (startTime == 0) startTime = timestampMs;
    if (lastTime == 0) lastTime = timestampMs;
    final double delta = timestampMs - lastTime;
    lastTime = timestampMs;
    final PbApi api = this.api;
    api.timeBase = (timestampMs - startTime) / 1000;
    vm.setPixelCount(count);
    final long budget = getFrameBudget();
    vm.setBudget(budget);
    frameErrors = 0;

    try {
      if (slotBeforeRender >= 0) {
        try {
          vm.call(slotBeforeRender, 1, PbVm.toFixed(delta), 0, 0, 0);
        } catch (PbVmError e) {
          if (e.isBudget()) throw e;
          fail("beforeRender: " + e.getMessage(), false);
        }
      }

      final int mode = activeRenderMode();
      if (mode == 0) {
        for (int i = 0; i < outN; i++) argbOut[i] = BLACK;
        lastFrameOps = budget - vm.budgetLeft();
        return;
      }
      final int slot = mode == 3 ? slotRender3D : mode == 2 ? slotRender2D : slotRender;
      final double[][] map = this.map;
      final int mapLen = map == null ? 0 : map.length;
      final double bright = brightness;
      final double denom = Math.max(count - 1, 1);
      int[] fmap = null;
      if (mode != 1 && map != null) {
        if (fixedMap == null) buildFixedMap();
        fmap = fixedMap;
      }

      for (int i = 0; i < count; i++) {
        api.pixelR = 0;
        api.pixelG = 0;
        api.pixelB = 0;
        try {
          final int fi = PbVm.toFixed(i);
          if (mode == 1) {
            vm.call(slot, 1, fi, 0, 0, 0);
          } else if (i < mapLen) {
            if (!api.hasTransform()) {
              // Transforms can change mid-frame, so this is tested per pixel.
              vm.call(slot, mode + 1, fi, fmap[i * 3], fmap[i * 3 + 1], mode == 3 ? fmap[i * 3 + 2] : 0);
            } else {
              final double[] p = map[i];
              api.transformPoint(PbVm.coord(p, 0), PbVm.coord(p, 1), mode == 3 ? PbVm.coord(p, 2) : 0);
              vm.call(slot, mode + 1, fi, PbVm.toFixed(api.tx), PbVm.toFixed(api.ty),
                  mode == 3 ? PbVm.toFixed(api.tz) : 0);
            }
          } else if (mode == 2) {
            api.transformPoint(i / denom, 0, 0);
            vm.call(slot, 3, fi, PbVm.toFixed(api.tx), PbVm.toFixed(api.ty), 0);
          } else {
            api.transformPoint(0.5, 0.5, i / denom);
            vm.call(slot, 4, fi, PbVm.toFixed(api.tx), PbVm.toFixed(api.ty), PbVm.toFixed(api.tz));
          }
        } catch (PbVmError e) {
          if (e.isBudget()) throw e;
          if (frameErrors++ < 5) fail("render(" + i + "): " + e.getMessage(), false);
          else errorCount++;
        }
        if (i < outN) {
          argbOut[i] = BLACK
              | (int) Math.round(Math.min(api.pixelR * bright, 1) * 255) << 16
              | (int) Math.round(Math.min(api.pixelG * bright, 1) * 255) << 8
              | (int) Math.round(Math.min(api.pixelB * bright, 1) * 255);
        }
      }
      lastFrameOps = budget - vm.budgetLeft();
    } catch (PbVmError e) {
      // Budget blown: stop the pattern rather than stall the host every frame.
      fail("frame budget exceeded (" + budget + " instructions) — pattern stopped", true);
      for (int i = 0; i < outN; i++) argbOut[i] = BLACK;
      lastFrameOps = budget;
    } catch (StackOverflowError e) {
      fail("native stack overflow — pattern stopped", true);
      for (int i = 0; i < outN; i++) argbOut[i] = BLACK;
    }
  }

  private void buildFixedMap() {
    final double[][] map = this.map;
    int[] f = new int[map.length * 3];
    for (int i = 0; i < map.length; i++) {
      f[i * 3] = PbVm.toFixed(PbVm.coord(map[i], 0));
      f[i * 3 + 1] = PbVm.toFixed(PbVm.coord(map[i], 1));
      f[i * 3 + 2] = PbVm.toFixed(PbVm.coord(map[i], 2));
    }
    fixedMap = f;
  }
}
