package org.iqe.pb;

import static org.iqe.pb.PbAsm.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PbVmTest {
  private static final int ONE = 65536;

  // ── fixed-point helpers ─────────────────────────────────────────────────────────

  @Test
  void toFixedRoundsHalfUpAndSaturates() {
    assertEquals(ONE, PbVm.toFixed(1));
    assertEquals(-ONE, PbVm.toFixed(-1));
    assertEquals(1, PbVm.toFixed(0.5 / ONE));        // .5 rounds up
    assertEquals(0, PbVm.toFixed(-0.5 / ONE));       // …toward +inf, like Math.round in JS
    assertEquals(-1, PbVm.toFixed(-0.51 / ONE));
    assertEquals(Integer.MAX_VALUE, PbVm.toFixed(40000));
    assertEquals(Integer.MIN_VALUE, PbVm.toFixed(-40000));
    assertEquals(Integer.MAX_VALUE, PbVm.toFixed(Double.POSITIVE_INFINITY));
    assertEquals(Integer.MIN_VALUE, PbVm.toFixed(Double.NEGATIVE_INFINITY));
    assertEquals(0, PbVm.toFixed(Double.NaN));
    assertEquals(2.5, PbVm.fromFixed(PbVm.toFixed(2.5)));
  }

  @Test
  void fmulFloors() {
    assertEquals(PbVm.toFixed(7), PbVm.fmul(PbVm.toFixed(3.5), PbVm.toFixed(2)));
    assertEquals(0, PbVm.fmul(1, 1));                       // tiny * tiny floors to 0
    assertEquals(-1, PbVm.fmul(-1, 1));                     // …and a negative one floors to -1 LSB
    assertEquals(PbVm.toFixed(-7), PbVm.fmul(PbVm.toFixed(-3.5), PbVm.toFixed(2)));
    // overflow wraps to int32, as `| 0` does
    assertEquals((int) (((long) PbVm.toFixed(300) * PbVm.toFixed(300)) >> 16), PbVm.fmul(PbVm.toFixed(300), PbVm.toFixed(300)));
    // beyond 2^53 the JS VM's double product has rounded; we reproduce the double, not the exact long
    int a = Integer.MAX_VALUE, b = Integer.MAX_VALUE - 2;
    assertEquals((int) (long) Math.floor(((double) a * (double) b) / 65536.0), PbVm.fmul(a, b));
  }

  @Test
  void fdivTruncatesAndDivideByZeroIsZero() {
    assertEquals(PbVm.toFixed(2.5), PbVm.fdiv(PbVm.toFixed(5), PbVm.toFixed(2)));
    assertEquals(0, PbVm.fdiv(PbVm.toFixed(5), 0));
    assertEquals(21845, PbVm.fdiv(ONE, 3 * ONE));           // 1/3 truncated
    assertEquals(-21845, PbVm.fdiv(-ONE, 3 * ONE));         // toward zero, not floor
  }

  @Test
  void floorCeilRoundTrunc() {
    int x = PbVm.toFixed(-2.5);
    assertEquals(PbVm.toFixed(-3), PbVm.ffloor(x));
    assertEquals(PbVm.toFixed(-2), PbVm.fceil(x));
    assertEquals(PbVm.toFixed(-2), PbVm.fround(x));         // half rounds up
    assertEquals(PbVm.toFixed(-2), PbVm.ftrunc(x));
    assertEquals(PbVm.toFixed(2), PbVm.ftrunc(PbVm.toFixed(2.9)));
    assertEquals(PbVm.toFixed(3), PbVm.fround(PbVm.toFixed(2.5)));
  }

  // ── opcode probes: main computes into a global ──────────────────────────────────

  private static int eval(PbAsm a) {
    a.store(1).op(END);
    return a.vm().getGlobalRaw(1);
  }

  private static int bin(double x, double y, int opcode) {
    return eval(new PbAsm().num(x).num(y).op(opcode, 2, 0));
  }

  @Test
  void arithmetic() {
    assertEquals(PbVm.toFixed(5.5), bin(3.5, 2, ADD));
    assertEquals(PbVm.toFixed(1.5), bin(3.5, 2, SUB));
    assertEquals(PbVm.toFixed(7), bin(3.5, 2, MUL));
    assertEquals(PbVm.toFixed(1.75), bin(3.5, 2, DIV));
    assertEquals(0, bin(3.5, 0, DIV));
    assertEquals(PbVm.toFixed(-1.5), bin(-3.5, 2, REM));    // % keeps the dividend's sign
    assertEquals(PbVm.toFixed(0.5), bin(-3.5, 2, MOD));     // mod is always positive
    assertEquals(0, bin(3.5, 0, MOD));
  }

  @Test
  void bitwiseActsOnTheRawWord() {
    assertEquals(PbVm.toFixed(1.25), bin(2.5, 1, SHR));     // >> halves, fraction included
    assertEquals(PbVm.toFixed(5), bin(2.5, 1, SHL));
    assertEquals(PbVm.toFixed(2), bin(2.5, 2, AND));
  }

  @Test
  void unaryMath() {
    assertEquals(PbVm.toFixed(-3), eval(new PbAsm().num(-2.5).op(FLOOR, 1, 0)));
    assertEquals(PbVm.toFixed(-2), eval(new PbAsm().num(-2.5).op(CEIL, 1, 0)));
    assertEquals(PbVm.toFixed(0.5), eval(new PbAsm().num(-2.5).op(FRAC, 1, 0)));
    assertEquals(PbVm.toFixed(-2), eval(new PbAsm().num(-2.5).op(TRUNC, 1, 0)));
    assertEquals(PbVm.toFixed(3), eval(new PbAsm().num(9).op(SQRT, 1, 0)));
    assertEquals(0, eval(new PbAsm().num(-9).op(SQRT, 1, 0)));
    assertEquals(PbVm.toFixed(2.5), eval(new PbAsm().num(2).num(4).num(0.25).op(MIX, 3, 0)));
  }

  @Test
  void pixelCountIsGlobalZero() {
    assertEquals(100 * ONE, eval(new PbAsm().op(GLOAD, 0, 0)));
  }

  @Test
  void arrayLiteralIndexingFloorsAndOutOfRangeReadsZero() {
    // g2 = [10, 20, 30]
    PbAsm a = new PbAsm().num(3).op(ARRAY, 1, 0).num(10).num(20).num(30).op(ARRAY_REPLACE, 4, 0).store(2);
    a.op(GLOAD, 0, 2).num(1.7).op(ALOAD, 2, 0).store(3);       // arr[1.7] → arr[1]
    a.op(GLOAD, 0, 2).num(7).op(ALOAD, 2, 0).store(4);         // out of range → 0
    a.op(GLOAD, 0, 2).num(-1).op(ALOAD, 2, 0).store(5);
    a.num(99).op(GLOAD, 0, 2).num(9).op(ASTORE, 3, 0).op(POP, 1, 0);   // write past the end: dropped
    a.op(GLOAD, 0, 2).op(ARRAY_SUM, 1, 0).store(6);
    a.op(GLOAD, 0, 2).op(ARRAY_LENGTH, 1, 0).store(7);
    a.op(END);
    PbVm vm = a.vm();
    assertTrue(vm.isArrayGlobal(2));
    assertEquals(3, vm.arrayGlobalLength(2));
    assertEquals(20, vm.getGlobal(3));
    assertEquals(0, vm.getGlobal(4));
    assertEquals(0, vm.getGlobal(5));
    assertEquals(60, vm.getGlobal(6));
    assertEquals(3, vm.getGlobal(7));
  }

  @Test
  void arraySortIsNumeric() {
    PbAsm a = new PbAsm().num(4).op(ARRAY, 1, 0).num(3).num(-1).num(20).num(0.5).op(ARRAY_REPLACE, 5, 0);
    a.op(ARRAY_SORT, 1, 0).store(2).op(END);
    PbVm vm = a.vm();
    assertArrayEquals(new double[] {-1, 0.5, 3, 20},
        new double[] {vm.getGlobalElement(2, 0), vm.getGlobalElement(2, 1), vm.getGlobalElement(2, 2), vm.getGlobalElement(2, 3)});
  }

  @Test
  void arrayReplaceAtWritesFromAnIndex() {
    // The JS VM throws on this opcode; ours follows arrayReplace's shape. g2 = array(4); g2.replaceAt(1, 7, 8)
    PbAsm a = new PbAsm().num(4).op(ARRAY, 1, 0).num(1).num(7).num(8).op(ARRAY_REPLACE_AT, 4, 0).store(2).op(END);
    PbVm vm = a.vm();
    assertEquals(0, vm.getGlobalElement(2, 0));
    assertEquals(7, vm.getGlobalElement(2, 1));
    assertEquals(8, vm.getGlobalElement(2, 2));
    assertEquals(0, vm.getGlobalElement(2, 3));
  }

  // ── functions ───────────────────────────────────────────────────────────────────

  /** main: g1 = @f; end.   f(x) { return x * 2 } */
  private static PbAsm doubler() {
    PbAsm a = new PbAsm();
    int ph = a.placeholder();
    a.store(1).op(END);
    a.patch(ph, a.here());
    a.op(SINIT, 0, 1 << 8).op(SLOAD, 0, -1).num(2).op(MUL, 2, 0).op(RETURN, 1, 0).op(RETURN0);
    return a;
  }

  @Test
  void callSlotPassesArgsAndReturns() {
    PbVm vm = doubler().vm();
    assertTrue(vm.isFunctionSlot(1));
    assertFalse(vm.isFunctionSlot(0));
    assertEquals(1, vm.functionArity(1));
    assertEquals(8.5, vm.callSlot(1, 4.25));
    assertEquals(0, vm.callSlot(1));               // a missing argument reads as 0
    assertEquals(6, vm.callSlot(1, 3, 99, 98));    // extra arguments are not pushed
    assertThrows(PbVmError.class, () -> vm.callSlot(0));
  }

  @Test
  void localsAndGcallBetweenFunctions() {
    // f(x) { var t = x + 1; return g(t) }   g = doubler in slot 1, f in slot 2
    PbAsm a = new PbAsm();
    int pg = a.placeholder();
    a.store(1);
    int pf = a.placeholder();
    a.store(2).op(END);
    a.patch(pg, a.here());
    a.op(SINIT, 0, 1 << 8).op(SLOAD, 0, -1).num(2).op(MUL, 2, 0).op(RETURN, 1, 0).op(RETURN0);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 1 << 8 | 1).op(SLOAD, 0, -1).num(1).op(ADD, 2, 0).op(SSTORE, 1, 2).op(POP, 1, 0);
    a.op(SLOAD, 0, 2).op(GCALL, 1, 1).op(RETURN, 1, 0).op(RETURN0);
    assertEquals(9, a.vm().callSlot(2, 3.5));
  }

  @Test
  void runawayRecursionFaultsAndLeavesTheMachineClean() {
    // f() { return f() }, plus the doubler to prove the VM still works afterwards
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1);
    int pg = a.placeholder();
    a.store(2).op(END);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 0).op(GCALL, 0, 1).op(RETURN, 1, 0).op(RETURN0);
    a.patch(pg, a.here());
    a.op(SINIT, 0, 1 << 8).op(SLOAD, 0, -1).num(2).op(MUL, 2, 0).op(RETURN, 1, 0).op(RETURN0);
    PbVm vm = a.vm();
    assertThrows(PbVmError.class, () -> vm.callSlot(1));
    assertEquals(4, vm.callSlot(2, 2));
  }

  @Test
  void budgetStopsAnInfiniteLoop() {
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1).op(END);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 0);
    int loop = a.here();
    a.op(JMP, 0, loop);
    PbVm vm = a.vm();
    vm.setBudget(10_000);
    PbVmError e = assertThrows(PbVmError.class, () -> vm.callSlot(1));
    assertTrue(e.isBudget());
    assertEquals(0, vm.budgetLeft());
  }

  @Test
  void garbageArraysAreCollected() {
    // f() { array(8); return0 } — called far more often than the collector's threshold
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1);
    a.num(4).op(ARRAY, 1, 0).store(2).op(END);     // one array that must survive
    a.patch(pf, a.here());
    a.op(SINIT, 0, 0).num(8).op(ARRAY, 1, 0).op(POP, 1, 0).op(RETURN0);
    PbVm vm = a.vm();
    vm.setBudget(Long.MAX_VALUE);
    for (int i = 0; i < 50_000; i++) vm.call(1, 0, 0, 0, 0, 0);
    assertTrue(vm.heapArrays() < 10_000, "heap grew to " + vm.heapArrays());
    assertEquals(4, vm.arrayGlobalLength(2));
    vm.setGlobalElement(2, 3, 1.5);
    assertEquals(1.5, vm.getGlobalElement(2, 3));
  }

  @Test
  void arrayMutateCallsBackIntoTheVm() {
    // g2 = [1,2,3]; g2.mutate(doubler)
    PbAsm a = new PbAsm();
    int pf = a.placeholder();
    a.store(1);
    a.num(3).op(ARRAY, 1, 0).num(1).num(2).num(3).op(ARRAY_REPLACE, 4, 0).store(2);
    a.op(GLOAD, 0, 2).op(GLOAD, 0, 1).op(ARRAY_MUTATE, 2, 0).op(POP, 1, 0).op(END);
    a.patch(pf, a.here());
    a.op(SINIT, 0, 1 << 8).op(SLOAD, 0, -1).num(2).op(MUL, 2, 0).op(RETURN, 1, 0).op(RETURN0);
    PbVm vm = a.vm();
    assertEquals(2, vm.getGlobalElement(2, 0));
    assertEquals(6, vm.getGlobalElement(2, 2));
  }

  @Test
  void xcallsBridgeToTheApi() {
    // g1 = triangle(0.25); g2 = wave(0.25); hsv(0, 1, 1)
    PbAsm a = new PbAsm();
    a.num(0.25).op(XCALL, 1, PbApi.X_TRIANGLE).store(1);
    a.num(0.25).op(XCALL, 1, PbApi.X_WAVE).store(2);
    a.num(0).num(1).num(1).op(XCALL, 3, PbApi.X_HSV).op(POP, 1, 0).op(END);
    PbApi api = new PbApi();
    PbVm vm = new PbVm(a.program(), api, 10);
    assertEquals(0.5, vm.getGlobal(1));
    assertEquals(1.0, vm.getGlobal(2));
    assertEquals(1.0, api.pixelR);
    assertEquals(0.0, api.pixelG);
    assertEquals(0.0, api.pixelB);
  }

  @Test
  void mulberry32MatchesTheNodeGenerator() {
    java.util.function.DoubleSupplier r = PbRandom.mulberry32(1);
    assertEquals(0.6270739405881613, r.getAsDouble());
    assertEquals(0.002735721180215478, r.getAsDouble());
    assertEquals(0.5274470399599522, r.getAsDouble());
  }

  @Test
  void malformedBytecodeIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> PbProgram.parse(new byte[] {1, 2, 3}));
    assertThrows(IllegalArgumentException.class, () -> PbProgram.parse(new byte[] {8, 0, 0, 0, 0, 0, 0, 0}));
  }
}
