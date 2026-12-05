package org.iqe.pb;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Frames captured from staff-infection's JS VM under Node ({@code node scripts/pb-conformance.mjs
 * --golden}); the Java VM must reproduce them byte for byte. The full differential run over the
 * whole library is {@code just pb-conformance}; this is the slice that runs under {@code mvn test}.
 */
class PbGoldenTest {

  @TestFactory
  List<DynamicTest> framesMatchTheJsVm() throws Exception {
    InputStream in = PbGoldenTest.class.getResourceAsStream("/pixelblaze/golden.json");
    assertNotNull(in, "src/test/resources/pixelblaze/golden.json is missing");
    JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
    JsonArray renders = root.getAsJsonArray("renders");
    assertTrue(renders.size() >= 10, "golden set has only " + renders.size() + " renders");
    PbCatalog cat = PbCatalog.bundled();
    List<DynamicTest> tests = new ArrayList<>();
    for (JsonElement el : renders) {
      JsonObject r = el.getAsJsonObject();
      String bin = r.get("bin").getAsString();
      tests.add(DynamicTest.dynamicTest(bin + " [" + r.get("cfg").getAsString() + "]", () -> {
        PbCatalog.Entry entry = cat.get(bin);
        assertNotNull(entry, bin + " is in the golden set but not in the bundled library");
        PbRender.Job j = new PbRender.Job();
        j.pixels = r.get("pixels").getAsInt();
        j.map = r.get("map").getAsString();
        j.frames = r.get("frames").getAsInt();
        j.seed = r.get("seed").getAsInt();
        j.start = r.get("start").getAsDouble();
        j.step = r.get("step").getAsDouble();
        j.clock = r.get("clock").getAsLong();
        if (r.has("freq") && r.get("freq").isJsonArray()) {
          JsonArray f = r.getAsJsonArray("freq");
          j.freq = new double[f.size()];
          for (int i = 0; i < j.freq.length; i++) j.freq[i] = f.get(i).getAsDouble();
        }
        for (Map.Entry<String, JsonElement> v : r.getAsJsonObject("vars").entrySet()) {
          j.vars.put(v.getKey(), new double[] {v.getValue().getAsDouble()});
        }
        for (Map.Entry<String, JsonElement> c : r.getAsJsonObject("controls").entrySet()) {
          j.controls.put(c.getKey(), new double[] {c.getValue().getAsDouble()});
        }
        StringBuilder sb = new StringBuilder();
        PbRender.render(j, cat.bytes(entry), sb);
        String[] got = sb.toString().split("\n");
        JsonArray want = r.getAsJsonArray("hex");
        assertEquals(want.size(), got.length, "frame count");
        boolean lit = false;
        for (int f = 0; f < got.length; f++) {
          assertEquals(want.get(f).getAsString(), got[f], "frame " + f);
          lit |= got[f].chars().anyMatch(ch -> ch != '0');
        }
        assertTrue(lit, "golden render is all black — it proves nothing");
      }));
    }
    return tests;
  }
}
