package org.iqe.pb;

import static org.iqe.pb.PbAsm.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class PbEngineTest {

  /**
   * <pre>
   *   export var level            (slot 1)
   *   export var frequencyData    (slot 2, starts as the number 0)
   *   export function sliderLevel(v) { level = v }
   *   export function hsvPickerTint(h, s, v) { tint = s }     (tint = slot 3, exported)
   *   export function render(i)      { rgb(level, 0, 0) }
   *   export function render2D(i,x,y){ rgb(x, y, frequencyData[1]) }
   * </pre>
   */
  private static PbAsm pattern() {
    PbAsm a = new PbAsm();
    int pSlider = a.placeholder();
    a.store(4);
    int pPicker = a.placeholder();
    a.store(5);
    int pRender = a.placeholder();
    a.store(6);
    int pRender2D = a.placeholder();
    a.store(7);
    a.num(0.25).store(1).op(END);
    a.patch(pSlider, a.here());
    a.op(SINIT, 0, 1 << 8).op(SLOAD, 0, -1).store(1).op(RETURN0);
    a.patch(pPicker, a.here());
    a.op(SINIT, 0, 3 << 8).op(SLOAD, 0, -2).store(3).op(RETURN0);
    a.patch(pRender, a.here());
    a.op(SINIT, 0, 1 << 8).op(GLOAD, 0, 1).num(0).num(0).op(XCALL, 3, PbApi.X_RGB).op(POP, 1, 0).op(RETURN0);
    a.patch(pRender2D, a.here());
    a.op(SINIT, 0, 3 << 8).op(SLOAD, 0, -2).op(SLOAD, 0, -1).op(GLOAD, 0, 2).num(1).op(ALOAD, 2, 0)
        .op(XCALL, 3, PbApi.X_RGB).op(POP, 1, 0).op(RETURN0);
    a.export("level", 1).export("frequencyData", 2).export("tint", 3).export("sliderLevel", 4)
        .export("hsvPickerTint", 5).export("render", 6).export("render2D", 7);
    return a;
  }

  @Test
  void controlsAreDiscoveredFromExportNames() {
    PbEngine e = new PbEngine(4);
    assertTrue(e.load(pattern().bin()));
    List<PbEngine.Control> cs = e.getControls();
    assertEquals(2, cs.size());
    assertEquals("sliderLevel", cs.get(0).name);
    assertEquals(PbEngine.ControlType.SLIDER, cs.get(0).type);
    assertEquals("Level", cs.get(0).label);
    assertArrayEquals(new double[] {0.5}, cs.get(0).defaults);
    assertEquals(PbEngine.ControlType.HSV_PICKER, cs.get(1).type);
    assertEquals("Tint", cs.get(1).label);
    assertArrayEquals(new double[] {0, 1, 1}, cs.get(1).defaults);
    assertEquals(List.of("level", "frequencyData", "tint"), e.getVarNames());
    assertTrue(e.usesAudio());
    // a slider is NOT fired at load (the pattern's own default stands); a picker is, with its default
    assertEquals(0.25, e.getVar("level"));
    assertEquals(1.0, e.getVar("tint"));
  }

  @Test
  void rendersOneDimensionalWithoutAMapAndAppliesControlsAndBrightness() {
    PbEngine e = new PbEngine(4);
    e.load(pattern().bin());
    assertEquals(1, e.activeRenderMode());
    int[] out = new int[4];
    e.renderFrame(1000, out);
    assertEquals(0xFF400000, out[0]);                // 0.25 → round(63.75) = 64
    e.setControl("sliderLevel", 1.0);
    e.renderFrame(1033, out);
    assertEquals(0xFFFF0000, out[3]);
    e.setBrightness(0.5);
    e.renderFrame(1066, out);
    assertEquals(0xFF800000, out[3]);
    assertNull(e.getError());
  }

  @Test
  void mapSelectsRender2DAndSensorArraysAreCopiedInPlace() {
    PbEngine e = new PbEngine(2);
    e.setPixelMap(new float[][] {{0f, 1f}, {1f, 0.5f}});
    e.load(pattern().bin());
    assertEquals(2, e.activeRenderMode());
    assertEquals(-1, e.getVarLength("frequencyData"));
    float[] bins = new float[32];
    bins[1] = 1f;
    e.setFrequencyData(bins);                        // first push turns the number into an array
    assertEquals(32, e.getVarLength("frequencyData"));
    int[] out = new int[2];
    e.renderFrame(1000, out);
    assertEquals(0xFF00FFFF, out[0]);
    assertEquals(0xFFFF80FF, out[1]);
    bins[1] = 0f;
    e.setFrequencyData(bins);                        // later pushes go element by element
    e.renderFrame(1033, out);
    assertEquals(0xFF00FF00, out[0]);
    e.setVar("nope", 3);                             // unknown names are ignored
    e.setRenderMode(1);
    assertEquals(1, e.activeRenderMode());
  }

  @Test
  void aRunawayPatternIsStoppedNotThrown() {
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1).op(END);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 1 << 8);
    int loop = a.here();
    a.op(JMP, 0, loop);
    a.export("render", 1);
    PbEngine e = new PbEngine(8);
    assertTrue(e.load(a.bin()));
    e.setFrameBudget(100_000);
    int[] out = new int[8];
    java.util.Arrays.fill(out, 0x12345678);
    e.renderFrame(1000, out);
    assertTrue(e.isFaulted());
    assertNotNull(e.getError());
    for (int c : out) assertEquals(0xFF000000, c);
    long errors = e.getErrorCount();
    e.renderFrame(1033, out);                        // stays stopped: no second budget burn
    assertEquals(errors, e.getErrorCount());
    assertTrue(e.reset());                           // reset gives it another go
    assertFalse(e.isFaulted());
  }

  @Test
  void aFaultingRenderLeavesBlackPixelsAndAnError() {
    // render(i) calls global 9, which is not a function
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1).op(END);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 1 << 8).op(GCALL, 0, 9).op(POP, 1, 0).op(RETURN0);
    a.export("render", 1);
    PbEngine e = new PbEngine(3);
    assertTrue(e.load(a.bin()));
    int[] out = new int[3];
    e.renderFrame(1000, out);
    assertFalse(e.isFaulted());                      // not a runaway: it keeps being called, like the JS engine
    assertTrue(e.getError().startsWith("render("), e.getError());
    assertArrayEquals(new int[] {0xFF000000, 0xFF000000, 0xFF000000}, out);
  }

  @Test
  void garbageInputIsAnErrorNotAnException() {
    PbEngine e = new PbEngine(3);
    assertFalse(e.load(new byte[] {1, 2, 3}));
    assertNotNull(e.getError());
    int[] out = {7, 7, 7};
    e.renderFrame(0, out);
    assertArrayEquals(new int[] {0xFF000000, 0xFF000000, 0xFF000000}, out);
  }
}
