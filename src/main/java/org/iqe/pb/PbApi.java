package org.iqe.pb;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * The Pixelblaze built-ins that are not core opcodes — a port of staff-infection's
 * {@code src/emulator/js/pixelblaze-api.js}, working in doubles exactly as the JS does
 * (the VM converts 16.16 → double on the way in and back on the way out).
 *
 * <p>One instance per {@link PbVm}: unlike the JS module, state (transform, palette,
 * PRNG, time base, current pixel colour) is per instance, so many patterns can run in
 * one JVM without leaking into each other.
 *
 * <p>Nothing here allocates on the per-pixel path.
 */
public final class PbApi {

  // ── xcall numbers (pb-isa.js XCALLS) ────────────────────────────────────────────
  public static final int X_HSV = 0, X_TIME = 1, X_WAVE = 2, X_SQUARE = 3, X_TRIANGLE = 4, X_ANALOG_READ = 5,
      X_PIN_MODE = 6, X_DIGITAL_WRITE = 7, X_DIGITAL_READ = 8, X_RGB = 9, X_TOUCH_READ = 10, X_HSV24 = 11,
      X_CLOCK_YEAR = 12, X_CLOCK_MONTH = 13, X_CLOCK_DAY = 14, X_CLOCK_HOUR = 15, X_CLOCK_MINUTE = 16,
      X_CLOCK_SECOND = 17, X_CLOCK_WEEKDAY = 18, X_RESET_TRANSFORM = 19, X_TRANSFORM = 20, X_TRANSLATE = 21,
      X_SCALE = 22, X_ROTATE_X = 23, X_ROTATE_Y = 24, X_ROTATE_Z = 25, X_TRANSLATE_3D = 26, X_SCALE_3D = 27,
      X_PAINT = 28, X_SET_PALETTE = 29, X_PIXEL_MAP_DIMENSIONS = 30, X_HAS_2D_MAP = 31, X_HAS_3D_MAP = 32,
      X_MAP_PIXELS = 33, X_PERLIN = 34, X_PERLIN_RIDGE = 35, X_PERLIN_FBM = 36, X_PERLIN_TURBULENCE = 37,
      X_PRNG_SEED = 38, X_PRNG = 39, X_SET_PERLIN_WRAP = 40, X_NODE_ID = 41, X_SEQUENCER_NEXT = 42,
      X_SEQUENCER_GET_MODE = 43, X_PLAYLIST_GET_POSITION = 44, X_PLAYLIST_SET_POSITION = 45,
      X_PLAYLIST_GET_LENGTH = 46;
  public static final int XCALL_COUNT = 47;

  static final String[] XCALL_NAMES = {
    "hsv", "time", "wave", "square", "triangle", "analogRead", "pinMode", "digitalWrite", "digitalRead", "rgb",
    "touchRead", "hsv24", "clockYear", "clockMonth", "clockDay", "clockHour", "clockMinute", "clockSecond",
    "clockWeekday", "resetTransform", "transform", "translate", "scale", "rotateX", "rotateY", "rotateZ",
    "translate3D", "scale3D", "paint", "setPalette", "pixelMapDimensions", "has2DMap", "has3DMap", "mapPixels",
    "perlin", "perlinRidge", "perlinFbm", "perlinTurbulence", "prngSeed", "prng", "setPerlinWrap", "nodeId",
    "sequencerNext", "sequencerGetMode", "playlistGetPosition", "playlistSetPosition", "playlistGetLength"
  };

  private static final double PI2 = Math.PI * 2;

  // ── injectables ────────────────────────────────────────────────────────────────
  /** Source for {@code random()}; must return [0, 1). */
  public DoubleSupplier random = Math::random;
  /** Epoch milliseconds for the clock* functions. */
  public LongSupplier clockMillis = System::currentTimeMillis;
  public ZoneId zone = ZoneId.systemDefault();
  /** What {@code nodeId()} returns. */
  public double nodeId = 0;

  // ── engine-owned state ─────────────────────────────────────────────────────────
  double timeBase;              // seconds since the pattern started
  int pixelCount = 100;
  int mapDimensions = 1;
  double[][] pixelMap;          // null = no map

  /** The colour the current pixel was last set to, 0..1; the engine zeroes these before each pixel. */
  public double pixelR, pixelG, pixelB;

  // ── pattern-owned state ────────────────────────────────────────────────────────
  private int prngState = 12345;
  private boolean hasTransform;
  private final double[] m = new double[16];     // row-major 4x4
  private final double[] mTmp = new double[16];
  private final double[] mNew = new double[16];
  private double[] palette;                      // stops as pos,r,g,b quads, sorted by pos; null = none
  private int paletteStops;
  double perlinWrapX = 256, perlinWrapY = 256, perlinWrapZ = 256;   // recorded, unused (as in the JS)

  /** Reset everything a pattern can change — the JS {@code _resetState()}. */
  public void resetState() {
    hasTransform = false;
    palette = null;
    paletteStops = 0;
    timeBase = 0;
    prngState = 12345;
    perlinWrapX = perlinWrapY = perlinWrapZ = 256;
    pixelR = pixelG = pixelB = 0;
  }

  // ═══ waveforms & time ══════════════════════════════════════════════════════════

  public double time(double interval) {
    if (!(interval > 0)) return 0;   // JS: `interval <= 0` → 0; NaN cannot occur (fixed-point input)
    double period = 65.536 * interval;
    return (timeBase / period) % 1;
  }

  public static double wave(double x) {
    return (1 + Math.sin(x * PI2)) / 2;
  }

  static double mod1(double x) {
    return ((x % 1) + 1) % 1;
  }

  public static double triangle(double x) {
    x = mod1(x);
    return x < 0.5 ? x * 2 : 2 - x * 2;
  }

  public static double square(double x, double duty) {
    return mod1(x) < duty ? 1 : 0;
  }

  public static double clamp(double v, double lo, double hi) {
    // Math.min(Math.max(v, lo), hi)
    return Math.min(Math.max(v, lo), hi);
  }

  // ═══ perlin ════════════════════════════════════════════════════════════════════

  private static final int[] PERM = new int[512];
  private static final int[] GRAD3 = {
    1, 1, 0, -1, 1, 0, 1, -1, 0, -1, -1, 0,
    1, 0, 1, -1, 0, 1, 1, 0, -1, -1, 0, -1,
    0, 1, 1, 0, -1, 1, 0, 1, -1, 0, -1, -1
  };

  static {
    int[] p = new int[256];
    for (int i = 0; i < 256; i++) p[i] = i;
    long seed = 42;
    for (int i = 255; i > 0; i--) {
      seed = (seed * 16807) % 2147483647L;
      int j = (int) (seed % (i + 1));
      int t = p[i];
      p[i] = p[j];
      p[j] = t;
    }
    for (int i = 0; i < 512; i++) PERM[i] = p[i & 255];
  }

  private static double fade(double t) {
    return t * t * t * (t * (t * 6 - 15) + 10);
  }

  private static double lerp(double t, double a, double b) {
    return a + t * (b - a);
  }

  private static double dot3(int gi, double x, double y, double z) {
    int g = gi * 3;
    return GRAD3[g] * x + GRAD3[g + 1] * y + GRAD3[g + 2] * z;
  }

  /** JS {@code Math.floor(x) & 255} (ToInt32 wraps; any |x| a double can floor to fits a long here). */
  private static int floor255(double fl) {
    return (int) ((long) fl) & 255;
  }

  static double noise3(double x, double y, double z) {
    double fx = Math.floor(x), fy = Math.floor(y), fz = Math.floor(z);
    int X = floor255(fx), Y = floor255(fy), Z = floor255(fz);
    x -= fx;
    y -= fy;
    z -= fz;
    double u = fade(x), v = fade(y), w = fade(z);
    int A = PERM[X] + Y, AA = PERM[A] + Z, AB = PERM[A + 1] + Z;
    int B = PERM[X + 1] + Y, BA = PERM[B] + Z, BB = PERM[B + 1] + Z;
    return lerp(w,
        lerp(v,
            lerp(u, dot3(PERM[AA] % 12, x, y, z), dot3(PERM[BA] % 12, x - 1, y, z)),
            lerp(u, dot3(PERM[AB] % 12, x, y - 1, z), dot3(PERM[BB] % 12, x - 1, y - 1, z))),
        lerp(v,
            lerp(u, dot3(PERM[AA + 1] % 12, x, y, z - 1), dot3(PERM[BA + 1] % 12, x - 1, y, z - 1)),
            lerp(u, dot3(PERM[AB + 1] % 12, x, y - 1, z - 1), dot3(PERM[BB + 1] % 12, x - 1, y - 1, z - 1))));
  }

  public static double perlin(double x, double y, double z, double seed) {
    return (noise3(x, y, z) + 1) / 2;
  }

  public static double perlinFbm(double x, double y, double z, double lacunarity, double gain, double octaves) {
    double sum = 0, amp = 1, freq = 1, maxAmp = 0;
    for (int i = 0; i < octaves; i++) {
      sum += noise3(x * freq, y * freq, z * freq) * amp;
      maxAmp += amp;
      amp *= gain;
      freq *= lacunarity;
    }
    return (sum / maxAmp + 1) / 2;
  }

  public static double perlinRidge(
      double x, double y, double z, double lacunarity, double gain, double offset, double octaves) {
    double sum = 0, amp = 1, freq = 1, prev = 1;
    for (int i = 0; i < octaves; i++) {
      double n = Math.abs(noise3(x * freq, y * freq, z * freq));
      n = offset - n;
      n = n * n;
      sum += n * amp * prev;
      prev = n;
      amp *= gain;
      freq *= lacunarity;
    }
    return clamp(sum, 0, 1);
  }

  public static double perlinTurbulence(
      double x, double y, double z, double lacunarity, double gain, double octaves) {
    double sum = 0, amp = 1, freq = 1, maxAmp = 0;
    for (int i = 0; i < octaves; i++) {
      sum += Math.abs(noise3(x * freq, y * freq, z * freq)) * amp;
      maxAmp += amp;
      amp *= gain;
      freq *= lacunarity;
    }
    return sum / maxAmp;
  }

  public void setPerlinWrap(double x, double y, double z) {
    perlinWrapX = x != 0 ? x : 256;
    perlinWrapY = y != 0 ? y : 256;
    perlinWrapZ = z != 0 ? z : 256;
  }

  // ═══ prng (xorshift32, the emulator's variant: the middle shift is arithmetic) ═

  public double prngSeed(double s) {
    int old = prngState;
    int v = (int) (long) s;          // JS `s | 0`
    prngState = v != 0 ? v : 1;
    return old;
  }

  public double prng(double max) {
    int s = prngState;
    s ^= s << 13;
    s ^= s >> 17;
    s ^= s << 5;
    prngState = s;
    return ((s & 0xffffffffL) / 4294967296.0) * max;
  }

  // ═══ colour ════════════════════════════════════════════════════════════════════

  private void setPixel(double r, double g, double b) {
    pixelR = r >= 0 ? r : 0;
    pixelG = g >= 0 ? g : 0;
    pixelB = b >= 0 ? b : 0;
  }

  public void hsv(double h, double s, double v) {
    h = mod1(h);
    s = clamp(s, 0, 1);
    v = clamp(v, 0, 1);
    double i = Math.floor(h * 6);
    double f = h * 6 - i;
    double p = v * (1 - s);
    double q = v * (1 - f * s);
    double t = v * (1 - (1 - f) * s);
    switch ((int) i % 6) {
      case 0: setPixel(v, t, p); break;
      case 1: setPixel(q, v, p); break;
      case 2: setPixel(p, v, t); break;
      case 3: setPixel(p, q, v); break;
      case 4: setPixel(t, p, v); break;
      default: setPixel(v, p, q); break;
    }
  }

  public void rgb(double r, double g, double b) {
    setPixel(clamp(r, 0, 1), clamp(g, 0, 1), clamp(b, 0, 1));
  }

  // ═══ palette ═══════════════════════════════════════════════════════════════════

  /**
   * {@code setPalette(arr)}: {@code values} is pos,r,g,b quads; fewer than 8 values clears the
   * palette (paint falls back to a rainbow). Stops are sorted by position, stably.
   */
  public void setPalette(double[] values, int length) {
    if (values == null || length < 8) {
      palette = null;
      paletteStops = 0;
      return;
    }
    int n = 0;
    for (int i = 0; i + 3 < length; i += 4) n++;
    if (palette == null || palette.length < n * 4) palette = new double[n * 4];
    System.arraycopy(values, 0, palette, 0, n * 4);
    // stable insertion sort by pos
    for (int i = 1; i < n; i++) {
      double p0 = palette[i * 4], p1 = palette[i * 4 + 1], p2 = palette[i * 4 + 2], p3 = palette[i * 4 + 3];
      int j = i - 1;
      while (j >= 0 && palette[j * 4] > p0) {
        System.arraycopy(palette, j * 4, palette, (j + 1) * 4, 4);
        j--;
      }
      palette[(j + 1) * 4] = p0;
      palette[(j + 1) * 4 + 1] = p1;
      palette[(j + 1) * 4 + 2] = p2;
      palette[(j + 1) * 4 + 3] = p3;
    }
    paletteStops = n;
  }

  public void paint(double value, double brightness) {
    value = mod1(value);
    if (palette == null || paletteStops == 0) {
      hsv(value, 1, brightness);
      return;
    }
    final double[] st = palette;
    int lo = 0, hi = (paletteStops - 1) * 4;
    for (int i = 0; i < paletteStops - 1; i++) {
      if (value >= st[i * 4] && value <= st[(i + 1) * 4]) {
        lo = i * 4;
        hi = (i + 1) * 4;
        break;
      }
    }
    double t = 0;
    double range = st[hi] - st[lo];
    if (range > 0) t = (value - st[lo]) / range;
    double r = (st[lo + 1] + (st[hi + 1] - st[lo + 1]) * t) * brightness;
    double g = (st[lo + 2] + (st[hi + 2] - st[lo + 2]) * t) * brightness;
    double b = (st[lo + 3] + (st[hi + 3] - st[lo + 3]) * t) * brightness;
    setPixel(clamp(r, 0, 1), clamp(g, 0, 1), clamp(b, 0, 1));
  }

  // ═══ transforms (row-major 4x4, new = m · current) ════════════════════════════

  public boolean hasTransform() {
    return hasTransform;
  }

  public void resetTransform() {
    hasTransform = false;
  }

  private void push(double[] n) {
    if (!hasTransform) {
      System.arraycopy(n, 0, m, 0, 16);
      hasTransform = true;
      return;
    }
    final double[] r = mTmp, b = m;
    for (int row = 0; row < 4; row++) {
      for (int col = 0; col < 4; col++) {
        r[row * 4 + col] =
            n[row * 4] * b[col]
                + n[row * 4 + 1] * b[4 + col]
                + n[row * 4 + 2] * b[8 + col]
                + n[row * 4 + 3] * b[12 + col];
      }
    }
    System.arraycopy(r, 0, m, 0, 16);
  }

  private double[] ident() {
    final double[] n = mNew;
    for (int i = 0; i < 16; i++) n[i] = 0;
    n[0] = n[5] = n[10] = n[15] = 1;
    return n;
  }

  /** {@code transform(m00..m33)}, 16 values row-major. */
  public void transform(double[] values) {
    System.arraycopy(values, 0, mNew, 0, 16);
    push(mNew);
  }

  public void translate(double x, double y) {
    double[] n = ident();
    n[3] = x;
    n[7] = y;
    push(n);
  }

  public void scale(double x, double y) {
    double[] n = ident();
    n[0] = x;
    n[5] = y;
    push(n);
  }

  public void rotate(double angle) {
    double c = Math.cos(angle), s = Math.sin(angle);
    double[] n = ident();
    n[0] = c;
    n[1] = -s;
    n[4] = s;
    n[5] = c;
    push(n);
  }

  public void translate3D(double x, double y, double z) {
    double[] n = ident();
    n[3] = x;
    n[7] = y;
    n[11] = z;
    push(n);
  }

  public void scale3D(double x, double y, double z) {
    double[] n = ident();
    n[0] = x;
    n[5] = y;
    n[10] = z;
    push(n);
  }

  public void rotateX(double angle) {
    double c = Math.cos(angle), s = Math.sin(angle);
    double[] n = ident();
    n[5] = c;
    n[6] = -s;
    n[9] = s;
    n[10] = c;
    push(n);
  }

  public void rotateY(double angle) {
    double c = Math.cos(angle), s = Math.sin(angle);
    double[] n = ident();
    n[0] = c;
    n[2] = s;
    n[8] = -s;
    n[10] = c;
    push(n);
  }

  /** Transformed coordinates of the last {@link #transformPoint} call. */
  public double tx, ty, tz;

  public void transformPoint(double x, double y, double z) {
    if (!hasTransform) {
      tx = x;
      ty = y;
      tz = z;
      return;
    }
    tx = m[0] * x + m[1] * y + m[2] * z + m[3];
    ty = m[4] * x + m[5] * y + m[6] * z + m[7];
    tz = m[8] * x + m[9] * y + m[10] * z + m[11];
  }

  // ═══ map queries ═══════════════════════════════════════════════════════════════

  public double pixelMapDimensions() {
    return mapDimensions;
  }

  public double has2DMap() {
    return mapDimensions >= 2 ? 1 : 0;
  }

  public double has3DMap() {
    return mapDimensions >= 3 ? 1 : 0;
  }

  // ═══ clock ═════════════════════════════════════════════════════════════════════

  private ZonedDateTime now() {
    return Instant.ofEpochMilli(clockMillis.getAsLong()).atZone(zone);
  }

  public double clockYear() {
    return now().getYear();
  }

  public double clockMonth() {
    return now().getMonthValue();
  }

  public double clockDay() {
    return now().getDayOfMonth();
  }

  public double clockHour() {
    return now().getHour();
  }

  public double clockMinute() {
    return now().getMinute();
  }

  public double clockSecond() {
    return now().getSecond();
  }

  /** Sunday = 1 … Saturday = 7. */
  public double clockWeekday() {
    return now().getDayOfWeek().getValue() % 7 + 1;
  }
}
