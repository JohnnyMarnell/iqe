package org.iqe.dmx;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One DMX fixture type: how many channels, and what each one is.
 *
 * A profile is a JSON file, normally generated from a venue description
 * (~/src/projects/dmx: `just lx-gen` writes one per hex.yaml type), found as
 * `Fixtures/dmx/<name>.json` under the working directory, under $IQE_DMX_DIR,
 * or on the classpath at `/dmx/<name>.json`:
 *
 * <pre>
 * { "id": "elation-zcl-360i-ext", "label": "...", "channels": 21,
 *   "panRangeDeg": 540, "tiltRangeDeg": 360,
 *   "layout": [ {"offset": 1, "name": "pan", "safe": 128}, ... ] }
 * </pre>
 *
 * Channel names LX drives: red green blue white lime (and cellN_red …),
 * dimmer dimmer_fine rgb_dimmer, pan pan_fine tilt tilt_fine, zoom. Every
 * other channel is held at its `safe` byte on every frame — a shutter that is
 * closed at 0, a strobe, a macro, a reset command are never LX's to touch.
 */
public final class DmxProfile {

  public static final class Channel {
    public final int offset; // 1-based within the fixture
    public final String name;
    public final int safe;
    public final int max;

    Channel(int offset, String name, int safe, int max) {
      this.offset = offset;
      this.name = name;
      this.safe = safe;
      this.max = max;
    }
  }

  public final String name;
  public final String label;
  public final int numChannels;
  public final double panRangeDeg;
  public final double tiltRangeDeg;
  public final List<Channel> layout;
  /** How many LX points this fixture is: 1, or one per matrix cell. */
  public final int numCells;
  public final int cellColumns;

  // 0-based offsets, -1 when the type has no such channel
  public final int red, green, blue, white, lime;
  public final int dimmer, dimmerFine;
  public final int pan, panFine, tilt, tiltFine, zoom;
  /** [cell][r,g,b,w] 0-based offsets, -1 where absent. */
  public final int[][] cells;
  private final byte[] safe;

  private DmxProfile(String name, JsonObject obj) {
    this.name = name;
    this.label = obj.has("label") ? obj.get("label").getAsString() : name;
    this.numChannels = obj.get("channels").getAsInt();
    this.panRangeDeg = obj.has("panRangeDeg") ? obj.get("panRangeDeg").getAsDouble() : 540;
    this.tiltRangeDeg = obj.has("tiltRangeDeg") ? obj.get("tiltRangeDeg").getAsDouble() : 270;
    this.cellColumns = obj.has("cellColumns") ? obj.get("cellColumns").getAsInt() : 4;
    List<Channel> list = new ArrayList<>();
    this.safe = new byte[this.numChannels];
    JsonArray layout = obj.getAsJsonArray("layout");
    int maxCell = 0;
    for (JsonElement el : layout) {
      JsonObject c = el.getAsJsonObject();
      int offset = c.get("offset").getAsInt();
      if (offset < 1 || offset > this.numChannels) {
        throw new IllegalArgumentException("DMX profile " + name + ": channel offset " + offset + " outside 1.." + this.numChannels);
      }
      Channel ch = new Channel(offset, c.get("name").getAsString(),
        c.has("safe") ? c.get("safe").getAsInt() : 0,
        c.has("max") ? c.get("max").getAsInt() : 255);
      list.add(ch);
      this.safe[offset - 1] = (byte) ch.safe;
      if (ch.name.startsWith("cell")) {
        int us = ch.name.indexOf('_');
        if (us > 4) {
          maxCell = Math.max(maxCell, Integer.parseInt(ch.name.substring(4, us)));
        }
      }
    }
    this.layout = List.copyOf(list);
    this.red = find("red");
    this.green = find("green");
    this.blue = find("blue");
    this.white = find("white");
    this.lime = find("lime");
    int d = find("dimmer");
    this.dimmer = d >= 0 ? d : find("rgb_dimmer");
    this.dimmerFine = find("dimmer_fine");
    this.pan = find("pan");
    this.panFine = find("pan_fine");
    this.tilt = find("tilt");
    this.tiltFine = find("tilt_fine");
    this.zoom = find("zoom");
    this.cells = new int[maxCell][];
    for (int i = 0; i < maxCell; ++i) {
      String p = "cell" + (i + 1) + "_";
      this.cells[i] = new int[] { find(p + "red"), find(p + "green"), find(p + "blue"), find(p + "white") };
    }
    this.numCells = Math.max(1, maxCell);
  }

  private int find(String channelName) {
    for (Channel c : this.layout) {
      if (c.name.equals(channelName)) {
        return c.offset - 1;
      }
    }
    return -1;
  }

  public boolean isMover() {
    return this.pan >= 0 && this.tilt >= 0;
  }

  public boolean hasColor() {
    return this.red >= 0 || this.cells.length > 0;
  }

  public int maxOf(int offset0) {
    for (Channel c : this.layout) {
      if (c.offset - 1 == offset0) {
        return c.max;
      }
    }
    return 255;
  }

  /** Every channel at its safe byte: the starting point of every frame. */
  public void writeSafe(byte[] out, int at) {
    System.arraycopy(this.safe, 0, out, at, Math.min(this.safe.length, out.length - at));
  }

  // ------------------------------------------------------------------ loading

  private static final Map<String, DmxProfile> CACHE = new ConcurrentHashMap<>();

  public static void clearCache() {
    CACHE.clear();
  }

  /** @throws IllegalArgumentException naming every place that was looked in */
  public static DmxProfile load(String name) {
    DmxProfile cached = CACHE.get(name);
    if (cached != null) {
      return cached;
    }
    List<String> tried = new ArrayList<>();
    try (Reader reader = open(name, tried)) {
      if (reader == null) {
        throw new IllegalArgumentException("No DMX profile \"" + name + "\" (looked in " + String.join(", ", tried) + ")");
      }
      DmxProfile profile = new DmxProfile(name, new Gson().fromJson(reader, JsonObject.class));
      CACHE.put(name, profile);
      return profile;
    } catch (IOException iox) {
      throw new IllegalArgumentException("DMX profile \"" + name + "\" could not be read: " + iox.getMessage(), iox);
    }
  }

  private static Reader open(String name, List<String> tried) throws IOException {
    List<Path> dirs = new ArrayList<>();
    String env = System.getenv("IQE_DMX_DIR");
    if (env != null && !env.isEmpty()) {
      dirs.add(Paths.get(env));
    }
    dirs.add(Paths.get("Fixtures", "dmx"));
    dirs.add(Paths.get(System.getProperty("user.home"), "Chromatik", "Fixtures", "dmx"));
    for (Path dir : dirs) {
      Path file = dir.resolve(name + ".json");
      tried.add(file.toString());
      if (Files.isRegularFile(file)) {
        return Files.newBufferedReader(file, StandardCharsets.UTF_8);
      }
    }
    String resource = "/dmx/" + name + ".json";
    tried.add("classpath:" + resource);
    InputStream in = DmxProfile.class.getResourceAsStream(resource);
    return in == null ? null : new InputStreamReader(in, StandardCharsets.UTF_8);
  }
}
