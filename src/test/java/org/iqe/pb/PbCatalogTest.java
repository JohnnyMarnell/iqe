package org.iqe.pb;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PbCatalogTest {

  @Test
  void theBundleIsInTheJarAndEveryPatternLoads() {
    PbCatalog cat = PbCatalog.bundled();
    assertTrue(cat.size() >= 400, "bundled library has only " + cat.size() + " patterns — run `just pb-sync`");
    int withRender = 0;
    for (PbCatalog.Entry e : cat.all()) {
      PbProgram p = cat.program(e);                  // throws if a .bin is malformed
      assertTrue(p.words.length > 0, e.bin);
      if (p.export("render") != null || p.export("render2D") != null || p.export("render3D") != null) withRender++;
      assertFalse(e.external);
    }
    assertTrue(withRender > cat.size() * 0.9, "only " + withRender + " patterns export a render function");
    assertTrue(cat.origin().startsWith("staff-infection@"), cat.origin());
  }

  @Test
  void everyBundledPatternRendersAFrameWithoutThrowing() {
    PbCatalog cat = PbCatalog.bundled();
    int[] out = new int[30];
    int faulted = 0;
    for (PbCatalog.Entry e : cat.all()) {
      PbEngine eng = new PbEngine(30);
      eng.setPixelMap(new float[][] {{0.1f, 0.2f}, {0.9f, 0.8f}, {0.5f, 0.5f}});   // deliberately short
      eng.setRandom(PbRandom.mulberry32(7));
      eng.load(cat.program(e));
      eng.renderFrame(1000, out);
      eng.renderFrame(1033, out);
      if (eng.isFaulted()) faulted++;
      for (int c : out) assertEquals(0xFF, c >>> 24, e.bin);
    }
    assertEquals(0, faulted, "patterns stopped as runaways");
  }

  @Test
  void sortedByVotesThenDownloadsThenName() {
    List<PbCatalog.Entry> all = PbCatalog.bundled().all();
    for (int i = 1; i < all.size(); i++) {
      assertTrue(PbCatalog.BY_POPULARITY.compare(all.get(i - 1), all.get(i)) <= 0);
      assertTrue(all.get(i - 1).votes >= all.get(i).votes);
    }
  }

  @Test
  void searchAndFacets() {
    PbCatalog cat = PbCatalog.bundled();
    assertEquals(cat.size(), cat.search("").size());
    List<PbCatalog.Entry> fire = cat.search("fire");
    assertFalse(fire.isEmpty());
    assertTrue(fire.size() < cat.size());
    assertEquals(cat.size(), cat.search("fire").size() + cat.search("NOT fire").size());
    assertTrue(cat.search("fire OR spark").size() >= fire.size());

    List<PbCatalog.Entry> d3 = cat.filter(new PbCatalog.Filter().dimension("3D"));
    assertFalse(d3.isEmpty());
    for (PbCatalog.Entry e : d3) assertTrue(e.is3D());

    List<PbCatalog.Entry> audio = cat.filter(new PbCatalog.Filter().audio(true));
    assertFalse(audio.isEmpty());
    for (PbCatalog.Entry e : audio) assertTrue(e.reactsToAudio);
    assertEquals(cat.size(), audio.size() + cat.filter(new PbCatalog.Filter().audio(false)).size());

    String src = cat.sources().get(0);
    for (PbCatalog.Entry e : cat.filter(new PbCatalog.Filter().source(src))) assertEquals(src, e.source);
    for (PbCatalog.Entry e : cat.filter(new PbCatalog.Filter().hasControls(true).feature("perlin").query("2d"))) {
      assertTrue(e.hasControls());
      assertTrue(e.features.contains("perlin"));
    }
    assertTrue(cat.dimensions().containsAll(List.of("1D", "2D", "3D")));
    assertFalse(cat.groups().isEmpty());
    assertFalse(cat.features().isEmpty());

    PbCatalog.Entry kitt = cat.get("KITT");
    assertNotNull(kitt);
    assertSame(kitt, cat.get("KITT.bin"));
    assertNull(cat.get("no such pattern"));
  }

  @Test
  void binsDroppedInADirectoryJoinTheCatalog(@TempDir Path dir) throws Exception {
    PbCatalog base = PbCatalog.bundled();
    PbCatalog.Entry kitt = base.get("KITT.bin");
    Files.write(dir.resolve("My_New_Thing.bin"), base.bytes(kitt));
    Files.write(dir.resolve("Described.bin"), base.bytes(kitt));
    Files.writeString(dir.resolve("Described.json"),
        "{\"name\":\"Playa Special\",\"group\":\"Camp\",\"description\":\"dusty\",\"votes\":99999}", StandardCharsets.UTF_8);
    Files.write(dir.resolve("broken.bin"), new byte[] {1, 2, 3});
    Files.writeString(dir.resolve("notes.txt"), "ignored");

    PbCatalog cat = PbCatalog.load(dir);
    assertEquals(base.size() + 2, cat.size());       // the broken one is skipped
    PbCatalog.Entry mine = cat.get("My_New_Thing.bin");
    assertNotNull(mine);
    assertTrue(mine.external);
    assertEquals("My New Thing", mine.name);
    assertEquals("local", mine.source);
    assertEquals(kitt.is1D(), mine.is1D());
    assertNotNull(cat.program(mine));

    PbCatalog.Entry described = cat.get("Described.bin");
    assertEquals("Playa Special", described.name);
    assertEquals("Camp", described.group);
    assertSame(described, cat.all().get(0));         // most votes sorts first
    assertEquals(List.of(described), cat.search("dusty"));
    assertEquals(2, cat.filter(new PbCatalog.Filter().external(true)).size());
    assertEquals(base.size(), PbCatalog.bundled().size());   // the shared bundle is untouched
  }
}
