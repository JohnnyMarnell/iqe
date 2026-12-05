package org.iqe.pb;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Headless renderer for compiled Pixelblaze patterns — the Java side of the differential test
 * against staff-infection's Node reference, plus a benchmark and a catalog lister.
 *
 * <pre>
 *   PbRender --bin X.bin --pixels N [--map none|strip|grid:WxH|cube:N|FILE.json] --frames F --seed S
 *            [--start MS] [--step MS] [--freq a,b,…] [--var name=v] [--control name=v[,v,v]]
 *            [--clock EPOCH_MS] [--brightness B] [--budget INSTRUCTIONS_PER_FRAME]
 *       one line of lowercase hex RGB (6 digits per pixel) per frame
 *   PbRender --jobs FILE      many renders in one JVM (see scripts/pb-conformance.mjs)
 *   PbRender --bench [--bin X.bin …] [--pixels N] [--map …] [--frames F]
 *   PbRender --list [QUERY]   the bundled catalog (+ $PB_BIN_DIR), filtered
 * </pre>
 *
 * {@code --bin} takes a path, or the name of a pattern in the catalog.
 */
public final class PbRender {
  private PbRender() {}

  static final class Job {
    String id = "";
    String bin;
    int pixels = 100;
    String map = "none";
    int frames = 1;
    int seed = 1;
    double start = 1000, step = 33;
    double[] freq;
    final Map<String, double[]> vars = new LinkedHashMap<>();
    final Map<String, double[]> controls = new LinkedHashMap<>();
    long clock = -1;
    double brightness = 1;
    long budget = 0;
  }

  public static void main(String[] args) throws IOException {
    if (args.length == 0 || has(args, "--help") || has(args, "-h")) {
      usage(System.out);
      return;
    }
    if (has(args, "--list")) {
      list(args);
      return;
    }
    if (has(args, "--jobs")) {
      jobs(Paths.get(value(args, "--jobs")));
      return;
    }
    if (has(args, "--bench")) {
      bench(args);
      return;
    }
    Job j = parseJob(args);
    if (j.bin == null) {
      usage(System.err);
      System.exit(2);
    }
    StringBuilder sb = new StringBuilder();
    String err = render(j, loadBin(j.bin), sb);
    System.out.print(sb);
    if (err != null) {
      System.err.println("pattern error: " + err);
      System.exit(1);
    }
  }

  private static void usage(PrintStream out) {
    out.println("PbRender --bin X.bin --pixels N [--map none|strip|grid:WxH|cube:N|FILE.json] --frames F --seed S");
    out.println("         [--start MS] [--step MS] [--freq a,b,..] [--var name=v] [--control name=v[,v,v]]");
    out.println("         [--clock EPOCH_MS] [--brightness B] [--budget INSTRUCTIONS_PER_FRAME]");
    out.println("    prints one line of hex RGB per frame");
    out.println("PbRender --jobs FILE       batch: one job per line, the same flags, plus --id");
    out.println("PbRender --bench [--bin X.bin ...] [--pixels 10080] [--map grid:420x24] [--frames 200]");
    out.println("PbRender --list [QUERY]    catalog entries matching QUERY");
  }

  private static boolean has(String[] args, String flag) {
    for (String a : args) if (a.equals(flag)) return true;
    return false;
  }

  private static String value(String[] args, String flag) {
    for (int i = 0; i < args.length - 1; i++) if (args[i].equals(flag)) return args[i + 1];
    throw new IllegalArgumentException(flag + " needs a value");
  }

  private static double[] doubles(String csv) {
    if (csv.isEmpty()) return new double[0];
    String[] p = csv.split(",");
    double[] out = new double[p.length];
    for (int i = 0; i < p.length; i++) out[i] = Double.parseDouble(p[i].trim());
    return out;
  }

  static Job parseJob(String[] args) {
    Job j = new Job();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--id": j.id = args[++i]; break;
        case "--bin": j.bin = args[++i]; break;
        case "--pixels": j.pixels = Integer.parseInt(args[++i]); break;
        case "--map": j.map = args[++i]; break;
        case "--frames": j.frames = Integer.parseInt(args[++i]); break;
        case "--seed": j.seed = (int) Long.parseLong(args[++i]); break;
        case "--start": j.start = Double.parseDouble(args[++i]); break;
        case "--step": j.step = Double.parseDouble(args[++i]); break;
        case "--freq": j.freq = doubles(args[++i]); break;
        case "--clock": j.clock = Long.parseLong(args[++i]); break;
        case "--brightness": j.brightness = Double.parseDouble(args[++i]); break;
        case "--budget": j.budget = Long.parseLong(args[++i]); break;
        case "--var":
        case "--control": {
          String kv = args[++i];
          int eq = kv.indexOf('=');
          if (eq < 0) throw new IllegalArgumentException(a + " wants name=value, got " + kv);
          (a.equals("--var") ? j.vars : j.controls).put(kv.substring(0, eq), doubles(kv.substring(eq + 1)));
          break;
        }
        case "--bench":
        case "--all":
          break;
        default:
          throw new IllegalArgumentException("unknown argument: " + a);
      }
    }
    return j;
  }

  /** A path to a .bin, or a catalog key. */
  static byte[] loadBin(String bin) throws IOException {
    Path p = Paths.get(bin);
    if (Files.isRegularFile(p)) return Files.readAllBytes(p);
    PbCatalog cat = PbCatalog.load();
    PbCatalog.Entry e = cat.get(bin);
    if (e == null) throw new IOException("no such file or catalog pattern: " + bin);
    return cat.bytes(e);
  }

  // ── maps (must generate exactly what staff-infection's fixtures.js does) ────────

  /** {@code none}, {@code strip}, {@code grid:WxH}, {@code cube:N}, or a JSON file of [[x,y(,z)],…]. */
  public static double[][] makeMap(String spec, int pixels) throws IOException {
    if (spec == null || spec.equals("none") || spec.isEmpty()) return null;
    if (spec.equals("strip")) {
      // fixtures.strip: vertical, cell-centred
      double[][] m = new double[pixels][];
      for (int i = 0; i < pixels; i++) m[i] = new double[] {0.5, (i + 0.5) / pixels};
      return m;
    }
    if (spec.startsWith("grid:")) {
      String[] wh = spec.substring(5).split("x");
      int cols = Integer.parseInt(wh[0]), rows = Integer.parseInt(wh[1]);
      int total = Math.min(pixels, rows * cols);
      double[][] m = new double[total][];
      for (int i = 0; i < total; i++) {
        int row = i / cols, col = i % cols;
        if (row % 2 == 1) col = cols - 1 - col;   // zigzag
        m[i] = new double[] {(col + 0.5) / cols, (row + 0.5) / rows};
      }
      return m;
    }
    if (spec.startsWith("cube:")) {
      int n = Integer.parseInt(spec.substring(5));
      int total = Math.min(pixels, n * n * n);
      double[][] m = new double[total][];
      for (int i = 0; i < total; i++) {
        int x = i % n, y = (i / n) % n, z = i / (n * n);
        m[i] = new double[] {(x + 0.5) / n, (y + 0.5) / n, (z + 0.5) / n};
      }
      return m;
    }
    JsonArray arr = JsonParser.parseString(Files.readString(Paths.get(spec))).getAsJsonArray();
    double[][] m = new double[arr.size()][];
    for (int i = 0; i < m.length; i++) {
      JsonArray p = arr.get(i).getAsJsonArray();
      m[i] = new double[p.size()];
      int k = 0;
      for (JsonElement e : p) m[i][k++] = e.getAsDouble();
    }
    return m;
  }

  static PbEngine engineFor(Job j, byte[] bin) throws IOException {
    PbEngine e = new PbEngine(j.pixels);
    e.setPixelMap(makeMap(j.map, j.pixels));
    e.setRandom(PbRandom.mulberry32(j.seed));
    if (j.clock >= 0) {
      final long t = j.clock;
      e.setClock(() -> t);
    }
    e.setBrightness(j.brightness);
    if (j.budget > 0) e.setFrameBudget(j.budget);
    e.load(bin);
    for (Map.Entry<String, double[]> c : j.controls.entrySet()) e.setControl(c.getKey(), c.getValue());
    return e;
  }

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /** Render a job, appending one hex line per frame; returns the engine's last error or null. */
  static String render(Job j, byte[] bin, StringBuilder out) throws IOException {
    PbEngine e = engineFor(j, bin);
    int[] argb = new int[j.pixels];
    String firstError = e.getError();
    for (int f = 0; f < j.frames; f++) {
      if (j.freq != null) e.setVar("frequencyData", j.freq, j.freq.length);
      for (Map.Entry<String, double[]> v : j.vars.entrySet()) {
        if (v.getValue().length == 1) e.setVar(v.getKey(), v.getValue()[0]);
        else e.setVar(v.getKey(), v.getValue(), v.getValue().length);
      }
      e.renderFrame(j.start + f * j.step, argb);
      for (int i = 0; i < j.pixels; i++) {
        int c = argb[i];
        for (int s = 20; s >= 0; s -= 4) out.append(HEX[(c >> s) & 15]);
      }
      out.append('\n');
      if (firstError == null) firstError = e.getError();
    }
    return firstError;
  }

  // ── batch ───────────────────────────────────────────────────────────────────────

  /**
   * Each input line is a job's flags, tab-separated ({@code --id}, {@code --bin}, …). Output per job:
   * {@code # id}, the frame lines, then {@code ! message} if the pattern reported an error.
   */
  private static void jobs(Path file) throws IOException {
    Map<String, byte[]> cache = new LinkedHashMap<>();
    try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), 1 << 16)) {
      StringBuilder sb = new StringBuilder();
      for (String line : Files.readString(file, StandardCharsets.UTF_8).split("\n")) {   // names may hold \r
        if (line.isEmpty() || line.startsWith("#")) continue;
        Job j = parseJob(line.split("\t"));
        sb.setLength(0);
        String err;
        try {
          byte[] bin = cache.get(j.bin);
          if (bin == null) {
            bin = loadBin(j.bin);
            cache.put(j.bin, bin);
          }
          err = render(j, bin, sb);
        } catch (RuntimeException | IOException | StackOverflowError ex) {
          sb.setLength(0);
          err = "harness: " + ex;
        }
        w.write("# " + j.id + "\n");
        w.write(sb.toString());
        if (err != null) w.write("! " + err.replace('\n', ' ') + "\n");
      }
    }
  }

  // ── benchmark ───────────────────────────────────────────────────────────────────

  private static final String[] DEFAULT_BENCH = {
    "KITT.bin", "0JG-2D_Spiral_Twirls.bin", "Perlin-Simplex_Noise_2D.bin", "Doom_Fire_v2.0_2D.bin",
    "Coral_Plasma.bin", "sound_-_spectromatrix_optim.bin", "RYB_colors.bin", "Worleynoise2d.bin",
    "Glittering_Jewels.bin", "Frogger_2D.bin"
  };

  private static void bench(String[] args) throws IOException {
    List<String> bins = new ArrayList<>();
    List<String> rest = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      if (args[i].equals("--bin")) bins.add(args[++i]);
      else rest.add(args[i]);
    }
    Job base = parseJob(rest.toArray(new String[0]));
    if (!has(args, "--pixels")) base.pixels = 10080;
    if (!has(args, "--map")) base.map = "grid:420x24";
    final boolean all = has(args, "--all");
    if (!has(args, "--frames")) base.frames = all ? 30 : 200;
    PbCatalog cat = PbCatalog.load();
    if (all) for (PbCatalog.Entry en : cat.all()) bins.add(en.bin);
    if (bins.isEmpty()) for (String b : DEFAULT_BENCH) if (cat.get(b) != null) bins.add(b);
    List<Double> times = new ArrayList<>();

    System.out.printf("%d pixels, map %s, %d timed frames after %d warm-up (%s, %s)%n", base.pixels, base.map,
        base.frames, Math.max(20, base.frames / 2), System.getProperty("java.vm.name"),
        System.getProperty("os.arch"));
    System.out.println("* median frame time, single thread");
    System.out.printf("%-40s %4s %10s %10s %12s %8s%n", "pattern", "mode", "ms/frame*", "fps", "ops/frame", "Mops/s");
    float[] freq = new float[32];
    for (String b : bins) {
      byte[] bin = loadBin(b);
      PbEngine e = engineFor(base, bin);
      int[] argb = new int[base.pixels];
      int warm = Math.max(20, base.frames / 2);
      double t = 1000;
      for (int f = 0; f < warm; f++, t += 16.667) {
        fillFreq(freq, f);
        e.setFrequencyData(freq);
        e.renderFrame(t, argb);
      }
      long ops = 0;
      long[] ns = new long[base.frames];
      for (int f = 0; f < base.frames; f++, t += 16.667) {
        fillFreq(freq, f);
        e.setFrequencyData(freq);
        long t0 = System.nanoTime();
        e.renderFrame(t, argb);
        ns[f] = System.nanoTime() - t0;
        ops += e.getLastFrameOps();
      }
      java.util.Arrays.sort(ns);
      double ms = ns[base.frames / 2] / 1e6;   // median frame: robust to a noisy machine
      String name = b.length() > 40 ? b.substring(0, 40) : b;
      System.out.printf("%-40s %3dD %10.3f %10.1f %12d %8.0f%s%n", name, e.activeRenderMode(), ms, 1000 / ms,
          ops / base.frames, ops / base.frames / ms / 1000,
          e.getError() != null ? "   ! " + e.getError() : "");
      times.add(ms);
    }
    if (times.size() > 3) {
      java.util.Collections.sort(times);
      int n = times.size();
      long over60 = times.stream().filter(x -> x > 1000.0 / 60).count();
      long over30 = times.stream().filter(x -> x > 1000.0 / 30).count();
      System.out.printf("%n%d patterns: median %.2f ms, p90 %.2f ms, p99 %.2f ms, max %.2f ms/frame%n", n,
          times.get(n / 2), times.get((int) (n * 0.9)), times.get(Math.min(n - 1, (int) (n * 0.99))), times.get(n - 1));
      System.out.printf("%d (%.1f%%) hold 60 fps on one core, %d (%.1f%%) hold 30 fps%n", n - over60,
          100.0 * (n - over60) / n, n - over30, 100.0 * (n - over30) / n);
    }
  }

  private static void fillFreq(float[] freq, int f) {
    for (int i = 0; i < 32; i++) freq[i] = (float) (0.5 + 0.5 * Math.sin(f * 0.2 + i * 0.7)) * 0.6f;
  }

  // ── catalog listing ─────────────────────────────────────────────────────────────

  private static void list(String[] args) {
    StringBuilder q = new StringBuilder();
    boolean after = false;
    for (String a : args) {
      if (a.equals("--list")) {
        after = true;
        continue;
      }
      if (after) q.append(q.length() > 0 ? " " : "").append(a);
    }
    PbCatalog cat = PbCatalog.load();
    List<PbCatalog.Entry> found = cat.search(q.toString());
    for (PbCatalog.Entry e : found) {
      System.out.printf("%-44s %-8s %-6s %5d▲ %-22s %s%n", e.bin, String.join("/", e.dimensions),
          e.reactsToAudio ? "audio" : "", e.votes, e.group, e.name);
    }
    System.out.println(found.size() + " of " + cat.size() + " patterns — " + cat.origin());
  }
}
