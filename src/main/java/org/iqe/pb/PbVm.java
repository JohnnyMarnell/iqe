package org.iqe.pb;

/**
 * An interpreter for Pixelblaze VM bytecode — a port of staff-infection's
 * {@code src/emulator/js/pb-vm.js} (switch-dispatch stack machine, 16.16 fixed point).
 *
 * <h2>Values</h2>
 * Stack slots, globals and array elements are {@code long}s:
 * <ul>
 *   <li>a number is the sign-extended int32 16.16 word (so the high 32 bits are 0 or -1);
 *   <li>an array reference is {@code (id + 1) << 32} — the low word is 0, so every numeric
 *       opcode that sees an array by mistake reads 0 without a branch, and equality / truthiness
 *       on the whole long behave like JS reference equality.
 * </ul>
 * Arrays live in a handle table with a small mark-sweep collector (roots: globals + stack), so a
 * pattern that allocates per frame does not leak.
 *
 * <h2>Hot path</h2>
 * {@link #call} with primitive args allocates nothing: the stack is a preallocated {@code long[]},
 * frames are parallel {@code int[]}s, xcalls pass primitive doubles, and {@link PbVmError} carries
 * no stack trace.
 *
 * <p>Deviations from the JS VM are listed in docs/PIXELBLAZE-VM.md.
 */
public final class PbVm {

  public static final int ONE = 65536;
  private static final int INT_MAX = Integer.MAX_VALUE, INT_MIN = Integer.MIN_VALUE;
  private static final double INV_ONE = 1.0 / 65536.0;
  private static final long[] EMPTY = new long[0];

  /** Default per-budget-window instruction allowance (the JS VM's per-call figure). */
  public static final long DEFAULT_MAX_OPS = 50_000_000L;

  // ── fixed-point helpers (public: tests and the engine use them) ─────────────────

  /** double → 16.16, rounding half up and saturating; NaN → 0. */
  public static int toFixed(double f) {
    long v = Math.round(f * ONE);     // NaN → 0, ±Infinity → Long.MIN/MAX
    return v >= INT_MAX ? INT_MAX : v <= INT_MIN ? INT_MIN : (int) v;
  }

  public static double fromFixed(int x) {
    return x * INV_ONE;
  }

  /** floor(a*b / 65536), wrapped to int32 — in double precision where the JS VM loses bits. */
  public static int fmul(int a, int b) {
    long p = (long) a * b;
    if (((p + (1L << 53)) >>> 54) == 0) return (int) (p >> 16);
    // |a*b| >= 2^53: the JS VM's double product has already rounded; reproduce it.
    return (int) (long) Math.floor(((double) a * (double) b) * INV_ONE);
  }

  /** trunc(a*65536 / b), wrapped to int32; divide by zero yields 0. */
  public static int fdiv(int a, int b) {
    return b == 0 ? 0 : (int) (((long) a << 16) / b);
  }

  public static int ffloor(int a) {
    return a & -65536;
  }

  public static int fceil(int a) {
    return (a + 65535) & -65536;
  }

  public static int fround(int a) {
    return (a + 32768) & -65536;
  }

  public static int ftrunc(int a) {
    return a < 0 ? fceil(a) : ffloor(a);
  }

  // ── value encoding ──────────────────────────────────────────────────────────────

  static long ref(int id) {
    return ((long) (id + 1)) << 32;
  }

  static boolean isRef(long v) {
    return (v >> 32) > 0;
  }

  static int refId(long v) {
    return (int) (v >> 32) - 1;
  }

  // ── machine state ───────────────────────────────────────────────────────────────

  public final PbProgram program;
  public final PbApi api;
  private final int[] words;
  private final long[] globals;

  private static final int STACK_SIZE = 1 << 17;
  private static final int STACK_GUARD = 1024;
  private final long[] stack = new long[STACK_SIZE];
  private int sp, fp, pc, depth;

  private final int maxDepth;
  private final int[] frameFp, frameRet, frameBase;

  private long opsLeft = DEFAULT_MAX_OPS;

  private int pixelCount;

  // array heap
  private long[][] heap = new long[64][];
  private int heapSize;
  private int[] freeIds = new int[64];
  private int freeCount;
  private int allocSinceGc;
  private int gcThreshold = 4096;
  private boolean[] gcMark = new boolean[64];
  private int[] gcWork = new int[64];

  private double[] scratch = new double[64];

  public PbVm(PbProgram program, PbApi api, int pixelCount) {
    this(program, api, pixelCount, 2000);
  }

  /**
   * Builds the machine and runs the program's main (global initialisers); throws {@link PbVmError}
   * if main faults.
   */
  public PbVm(PbProgram program, PbApi api, int pixelCount, int maxDepth) {
    this.program = program;
    this.api = api;
    this.words = program.words;
    this.globals = new long[program.globalCount];
    this.maxDepth = maxDepth;
    this.frameFp = new int[maxDepth + 1];
    this.frameRet = new int[maxDepth + 1];
    this.frameBase = new int[maxDepth + 1];
    this.pixelCount = pixelCount;
    globals[0] = (long) (pixelCount * ONE);   // predefinedGlobals = ["pixelCount"]; int32 wrap as in JS
    pc = 0;
    try {
      run(true);
    } catch (ArrayIndexOutOfBoundsException e) {
      resetStack();
      throw new PbVmError("stack fault in main");
    } catch (PbVmError e) {
      resetStack();
      throw e;
    }
  }

  public void setPixelCount(int n) {
    pixelCount = n;
    globals[0] = (long) (n * ONE);
  }

  /** Instructions the VM may still execute before it throws; see {@link #setBudget}. */
  public long budgetLeft() {
    return opsLeft;
  }

  /** Allow {@code ops} more instructions (the engine sets this once per frame). */
  public void setBudget(long ops) {
    opsLeft = ops;
  }

  private void resetStack() {
    sp = 0;
    fp = 0;
    depth = 0;
  }

  // ── globals ─────────────────────────────────────────────────────────────────────

  public int globalCount() {
    return globals.length;
  }

  /** A global holds a function if its value, read as addr<<1, lands on {@code sinit}. */
  public boolean isFunctionSlot(int slot) {
    if (slot < 0 || slot >= globals.length) return false;
    long lv = globals[slot];
    if (isRef(lv)) return false;
    int v = (int) lv;
    if ((v & 1) != 0 || v <= 0) return false;
    return program.isFunctionEntry(v >>> 1);
  }

  /** Declared argument count of the function in {@code slot} (which must be a function slot). */
  public int functionArity(int slot) {
    return (words[((int) globals[slot]) >>> 1] >>> 24) & 0xff;
  }

  public boolean isArrayGlobal(int slot) {
    return slot >= 0 && slot < globals.length && isRef(globals[slot]);
  }

  /** Length of the array in {@code slot}, or -1 if the global is not an array. */
  public int arrayGlobalLength(int slot) {
    return isArrayGlobal(slot) ? heap[refId(globals[slot])].length : -1;
  }

  /** The raw 16.16 word in {@code slot} (0 for an array). */
  public int getGlobalRaw(int slot) {
    return (int) globals[slot];
  }

  /** The number in {@code slot} (0 for an array). */
  public double getGlobal(int slot) {
    return (int) globals[slot] * INV_ONE;
  }

  /** Element {@code i} of the array in {@code slot}; 0 if not an array, out of range, or itself an array. */
  public double getGlobalElement(int slot, int i) {
    if (!isArrayGlobal(slot)) return 0;
    long[] a = heap[refId(globals[slot])];
    return i >= 0 && i < a.length ? (int) a[i] * INV_ONE : 0;
  }

  public void setGlobal(int slot, double v) {
    globals[slot] = toFixed(v);
  }

  public void setGlobalRaw(int slot, int raw) {
    globals[slot] = raw;
  }

  /** Replace the global with a new array holding {@code values[0..n)}. */
  public void setGlobalArray(int slot, double[] values, int n) {
    int id = alloc(n);
    long[] a = heap[id];
    for (int i = 0; i < n; i++) a[i] = toFixed(values[i]);
    globals[slot] = ref(id);
  }

  /** One element of an array global; a no-op unless the slot holds an array and {@code i} is inside it. */
  public void setGlobalElement(int slot, int i, double v) {
    long g = globals[slot];
    if (!isRef(g)) return;
    long[] a = heap[refId(g)];
    if (i >= 0 && i < a.length) a[i] = toFixed(v);
  }

  // ── calling in ──────────────────────────────────────────────────────────────────

  /**
   * Call the function stored in global {@code slot} with up to four 16.16 arguments. Returns the
   * raw result word (0 if the function returned an array). Allocation-free.
   *
   * @throws PbVmError if the slot is not a function or the call faults; the machine is left clean.
   */
  public int call(int slot, int argc, int a0, int a1, int a2, int a3) {
    if (!isFunctionSlot(slot)) throw new PbVmError("global " + slot + " is not a function");
    try {
      return (int) callAddr(((int) globals[slot]) >>> 1, argc, a0, a1, a2, a3);
    } catch (ArrayIndexOutOfBoundsException e) {
      resetStack();
      throw PbVmError.STACK_FAULT;
    } catch (PbVmError e) {
      // Leave no half-unwound frames behind: the next call must start clean.
      resetStack();
      throw e;
    }
  }

  /** Convenience: call with double arguments, get a double back. */
  public double callSlot(int slot, double... args) {
    int n = args.length;
    return call(slot, Math.min(n, 4),
        n > 0 ? toFixed(args[0]) : 0, n > 1 ? toFixed(args[1]) : 0,
        n > 2 ? toFixed(args[2]) : 0, n > 3 ? toFixed(args[3]) : 0) * INV_ONE;
  }

  private int declaredArgs(int addr) {
    if (addr < 0 || addr >= words.length) throw PbVmError.notEntry(addr);
    int w = words[addr];
    if ((w & 1) == 0 || ((w >>> 1) & 0x7f) != 4) throw PbVmError.notEntry(addr);
    return (w >>> 24) & 0xff;
  }

  /** Push a frame for the function at {@code addr}; {@code argc} args are already on the stack. */
  private void enter(int addr, int argc, int retPc) {
    if (addr < 0 || addr >= words.length) throw PbVmError.notEntry(addr);
    final int w = words[addr];
    if ((w & 1) == 0 || ((w >>> 1) & 0x7f) != 4) throw PbVmError.notEntry(addr);
    if (depth >= maxDepth) throw PbVmError.DEPTH;
    final int declared = (w >>> 24) & 0xff;
    final int nlocals = (w >>> 16) & 0xff;
    final long[] stack = this.stack;
    int sp = this.sp;
    if (sp + declared + nlocals + STACK_GUARD > STACK_SIZE) throw PbVmError.STACK_FAULT;
    while (argc < declared) {
      stack[sp++] = 0;
      argc++;
    }
    frameFp[depth] = fp;
    frameRet[depth] = retPc;
    frameBase[depth] = sp - argc;
    depth++;
    fp = sp;
    final int top = sp + 2 + nlocals;       // two hardware bookkeeping slots, then locals
    while (sp < top) stack[sp++] = 0;
    this.sp = sp;
    pc = addr + 1;
  }

  /** Re-entrant: array callbacks call back into the VM from inside an op. */
  private long callAddr(int addr, int argc, long a0, long a1, long a2, long a3) {
    int n = Math.min(declaredArgs(addr), argc);
    if (n > 0) stack[sp++] = a0;
    if (n > 1) stack[sp++] = a1;
    if (n > 2) stack[sp++] = a2;
    if (n > 3) stack[sp++] = a3;
    int savedPc = pc;
    enter(addr, n, -1);
    run(false);
    pc = savedPc;
    return stack[--sp];
  }

  // ── array heap ──────────────────────────────────────────────────────────────────

  private int alloc(int n) {
    if (allocSinceGc >= gcThreshold) gc();
    allocSinceGc++;
    int id;
    if (freeCount > 0) {
      id = freeIds[--freeCount];
    } else {
      if (heapSize == heap.length) heap = java.util.Arrays.copyOf(heap, heapSize * 2);
      id = heapSize++;
    }
    heap[id] = n == 0 ? EMPTY : new long[n];
    return id;
  }

  /** Number of live-or-uncollected arrays (for tests). */
  public int heapArrays() {
    return heapSize - freeCount;
  }

  /** Mark from globals + the live stack, free the rest. Safe at any point where {@code this.sp} is current. */
  public void gc() {
    final int n = heapSize;
    if (gcMark.length < n) gcMark = new boolean[heap.length];
    final boolean[] mark = gcMark;
    java.util.Arrays.fill(mark, 0, n, false);
    int wn = 0;
    for (long g : globals) wn = gcVisit(g, wn);
    for (int i = 0; i < sp; i++) wn = gcVisit(stack[i], wn);
    while (wn > 0) {
      long[] a = heap[gcWork[--wn]];
      for (long v : a) wn = gcVisit(v, wn);
    }
    int live = 0;
    freeCount = 0;
    if (freeIds.length < n) freeIds = new int[heap.length];
    for (int id = n - 1; id >= 0; id--) {
      if (mark[id]) {
        live++;
      } else {
        heap[id] = null;
        freeIds[freeCount++] = id;
      }
    }
    allocSinceGc = 0;
    gcThreshold = Math.max(4096, live * 2);
  }

  private int gcVisit(long v, int wn) {
    if ((v >> 32) <= 0) return wn;
    int id = (int) (v >> 32) - 1;
    if (id >= heapSize || heap[id] == null || gcMark[id]) return wn;
    gcMark[id] = true;
    if (wn == gcWork.length) gcWork = java.util.Arrays.copyOf(gcWork, wn * 2);
    gcWork[wn++] = id;
    return wn;
  }

  private long[] arr(long v) {
    return heap[(int) (v >> 32) - 1];
  }

  // ── sorting (stable, like Array.prototype.sort) ─────────────────────────────────

  private void sortNumeric(long[] a) {
    int n = a.length;
    if (n < 2) return;
    long[] src = a.clone(), tmp = new long[n];
    mergeSort(src, tmp, 0, n, -1);
    System.arraycopy(src, 0, a, 0, n);
  }

  /**
   * Sort a snapshot with the VM comparator at {@code addr}, then write it back (V8 does the same).
   *
   * <p>Patterns pass comparators that are not real orderings (returning only -1 / 0, say), and then
   * the result depends on the exact sequence of comparisons. Below 64 elements this reproduces
   * V8's TimSort call for call — at that size it is one run: count-and-reverse the initial run,
   * then binary insertion. From 64 up it is a plain stable merge sort: identical to V8 for a
   * consistent comparator, not guaranteed for an inconsistent one.
   */
  private void sortBy(int id, int addr) {
    long[] a = heap[id];
    int n = a.length;
    if (n < 2) return;
    long[] src = a.clone();
    if (n < 64) {
      v8SmallSort(src, addr);
    } else {
      mergeSort(src, new long[n], 0, n, addr);
    }
    a = heap[id];
    System.arraycopy(src, 0, a, 0, Math.min(n, a.length));
  }

  /** V8 array-sort.tq for n &lt; 64: CountAndMakeRun, then BinaryInsertionSort over the rest. */
  private void v8SmallSort(long[] a, int addr) {
    final int n = a.length;
    int run = 2;
    final boolean descending = cmp(a[1], a[0], addr) < 0;
    long prev = a[1];
    for (int idx = 2; idx < n; idx++) {
      final long cur = a[idx];
      final int order = cmp(cur, prev, addr);
      if (descending ? order >= 0 : order < 0) break;
      prev = cur;
      run++;
    }
    if (descending) {
      for (int lo = 0, hi = run - 1; lo < hi; lo++, hi--) {
        final long t = a[lo];
        a[lo] = a[hi];
        a[hi] = t;
      }
    }
    for (int start = run; start < n; start++) {
      int left = 0, right = start;
      final long pivot = a[right];
      while (left < right) {
        final int mid = left + ((right - left) >> 1);
        if (cmp(pivot, a[mid], addr) < 0) right = mid;
        else left = mid + 1;
      }
      for (int p2 = start; p2 > left; p2--) a[p2] = a[p2 - 1];
      a[left] = pivot;
    }
  }

  private int cmp(long x, long y, int addr) {
    if (addr < 0) return Integer.compare((int) x, (int) y);
    return (int) callAddr(addr, 2, x, y, 0, 0);
  }

  private void mergeSort(long[] a, long[] tmp, int lo, int hi, int addr) {
    if (hi - lo < 2) return;
    if (hi - lo <= 8) {
      for (int i = lo + 1; i < hi; i++) {
        long v = a[i];
        int j = i - 1;
        while (j >= lo && cmp(a[j], v, addr) > 0) {
          a[j + 1] = a[j];
          j--;
        }
        a[j + 1] = v;
      }
      return;
    }
    int mid = (lo + hi) >>> 1;
    mergeSort(a, tmp, lo, mid, addr);
    mergeSort(a, tmp, mid, hi, addr);
    if (cmp(a[mid - 1], a[mid], addr) <= 0) return;
    System.arraycopy(a, lo, tmp, lo, hi - lo);
    int i = lo, j = mid, k = lo;
    while (i < mid && j < hi) a[k++] = cmp(tmp[j], tmp[i], addr) < 0 ? tmp[j++] : tmp[i++];
    while (i < mid) a[k++] = tmp[i++];
    while (j < hi) a[k++] = tmp[j++];
  }

  // ── xcall argument helpers ──────────────────────────────────────────────────────

  private static final int[] XARITY = {
    3, 1, 1, 2, 1, 1, 2, 2, 1, 3, 1, 3, 0, 0, 0, 0, 0, 0, 0, 0, 16, 2, 2, 1, 1, 1, 3, 3, 1, 1, 0, 0, 0, 1,
    4, 7, 6, 6, 1, 1, 3, 0, 0, 0, 0, 1, 0
  };

  private static double f(long v) {
    return (int) v * INV_ONE;
  }

  // ── the interpreter loop ────────────────────────────────────────────────────────

  private void run(boolean isMain) {
    final int[] words = this.words;
    final long[] stack = this.stack;
    final long[] globals = this.globals;
    final PbApi api = this.api;
    int pc = this.pc, sp = this.sp, fp = this.fp;
    long budget = opsLeft;

    for (;;) {
      // A pc outside the code faults as ArrayIndexOutOfBounds, which call() turns into a PbVmError.
      final int w = words[pc++];
      if (--budget < 0) {
        opsLeft = 0;
        throw PbVmError.BUDGET;
      }
      if ((w & 1) == 0) {
        stack[sp++] = w;
        continue;
      }
      final int inline = w >>> 16;
      int a, b, c, i, n;
      long lv, la, lb;

      switch ((w >>> 1) & 0x7f) {
        case 0:   // end
          if (isMain) {
            this.pc = pc; this.sp = sp; this.fp = fp;
            opsLeft = budget;
            return;
          }
          throw new PbVmError("`end` reached inside a function");
        case 1:   // return
        case 2: { // return0
          lv = ((w >>> 1) & 0x7f) == 1 ? stack[--sp] : 0;
          final int d = --depth;
          if (d < 0) {
            depth = 0;
            throw new PbVmError("return with no frame");
          }
          sp = frameBase[d];
          fp = frameFp[d];
          pc = frameRet[d];
          stack[sp++] = lv;
          if (pc == -1) {
            this.pc = pc; this.sp = sp; this.fp = fp;
            opsLeft = budget;
            return;
          }
          break;
        }
        case 3: pc = inline; break;                                           // jmp
        case 4: throw new PbVmError("sinit executed outside a call @" + (pc - 1));
        case 5: stack[sp++] = globals[inline]; break;                         // gload
        case 6: stack[sp++] = stack[fp + (short) inline]; break;              // sload
        case 7: globals[inline] = (int) globals[inline] + ONE; break;         // ginc
        case 8: globals[inline] = (int) globals[inline] - ONE; break;         // gdec
        case 9: i = fp + (short) inline; stack[i] = (int) stack[i] + ONE; break;    // sinc
        case 10: i = fp + (short) inline; stack[i] = (int) stack[i] - ONE; break;   // sdec
        case 11: globals[inline] = stack[sp - 1]; break;                      // gstore (peek)
        case 12: stack[fp + (short) inline] = stack[sp - 1]; break;           // sstore (peek)
        case 13: if (stack[--sp] == 0) pc = inline; break;                    // jmpz
        case 14: if (stack[sp - 1] == 0) pc = inline; break;                  // pjmpz
        case 15: if (stack[--sp] != 0) pc = inline; break;                    // jmpnz
        case 16: if (stack[sp - 1] != 0) pc = inline; break;                  // pjmpnz
        case 17:   // call — args first, then the function value on top
        case 18:   // scall
        case 19: { // gcall
          final int op = (w >>> 1) & 0x7f;
          int argc = (w >>> 8) & 0xff;
          if (op == 17) {
            lv = stack[--sp];
            argc--;
          } else if (op == 18) {
            lv = stack[fp + (short) inline];
          } else {
            lv = globals[inline];
          }
          // enter(), inlined: this is the hottest non-arithmetic path.
          final int addr = ((int) lv) >>> 1;
          if (addr >= words.length) throw PbVmError.notEntry(addr);
          final int ew = words[addr];
          if ((ew & 0xff) != 9) throw PbVmError.notEntry(addr);      // sinit<<1 | 1
          final int d = depth;
          if (d >= maxDepth) throw PbVmError.DEPTH;
          final int declared = ew >>> 24;
          if (sp + declared + ((ew >>> 16) & 0xff) + STACK_GUARD > STACK_SIZE) throw PbVmError.STACK_FAULT;
          while (argc < declared) {
            stack[sp++] = 0;
            argc++;
          }
          frameFp[d] = fp;
          frameRet[d] = pc;
          frameBase[d] = sp - argc;
          depth = d + 1;
          fp = sp;
          final int top = sp + 2 + ((ew >>> 16) & 0xff);
          while (sp < top) stack[sp++] = 0;
          pc = addr + 1;
          break;
        }
        case 20: sp--; break;                                                 // pop
        case 21: {  // array(size)
          n = (int) stack[--sp] >> 16;
          if (n < 0) n = 0;
          if (n > 1000000) throw new PbVmError("array(" + n + ") too large");
          this.sp = sp;
          stack[sp++] = ref(alloc(n));
          break;
        }
        case 22: stack[sp - 1] = stack[sp - 1] == 0 ? ONE : 0; break;         // !
        case 23: stack[sp - 1] = ~(int) stack[sp - 1]; break;                 // ~
        case 24: stack[sp - 1] = -(int) stack[sp - 1]; break;                 // -p
        case 25: {  // aload
          i = (int) stack[--sp] >> 16;
          la = stack[sp - 1];
          if (isRef(la)) {
            final long[] ar = arr(la);
            stack[sp - 1] = i >= 0 && i < ar.length ? ar[i] : 0;
          } else {
            stack[sp - 1] = 0;
          }
          break;
        }
        case 26: sp--; stack[sp - 1] = (int) stack[sp - 1] + (int) stack[sp]; break;
        case 27: sp--; stack[sp - 1] = (int) stack[sp - 1] - (int) stack[sp]; break;
        case 28: {
          sp--;
          final long p = (long) (int) stack[sp - 1] * (int) stack[sp];
          stack[sp - 1] = ((p + (1L << 53)) >>> 54) == 0 ? (int) (p >> 16) : fmul((int) stack[sp - 1], (int) stack[sp]);
          break;
        }
        case 29: sp--; stack[sp - 1] = fdiv((int) stack[sp - 1], (int) stack[sp]); break;
        case 30: sp--; b = (int) stack[sp]; stack[sp - 1] = b == 0 ? 0 : (int) stack[sp - 1] % b; break;
        case 31: sp--; stack[sp - 1] = (int) stack[sp - 1] & (int) stack[sp]; break;
        case 32: sp--; stack[sp - 1] = (int) stack[sp - 1] | (int) stack[sp]; break;
        case 33: sp--; stack[sp - 1] = (int) stack[sp - 1] ^ (int) stack[sp]; break;
        case 34: sp--; stack[sp - 1] = (int) stack[sp - 1] << ((int) stack[sp] >> 16); break;
        case 35: sp--; stack[sp - 1] = (int) stack[sp - 1] >> ((int) stack[sp] >> 16); break;
        case 36: sp--; stack[sp - 1] = (int) stack[sp - 1] > (int) stack[sp] ? ONE : 0; break;
        case 37: sp--; stack[sp - 1] = (int) stack[sp - 1] < (int) stack[sp] ? ONE : 0; break;
        case 38: sp--; stack[sp - 1] = (int) stack[sp - 1] >= (int) stack[sp] ? ONE : 0; break;
        case 39: sp--; stack[sp - 1] = (int) stack[sp - 1] <= (int) stack[sp] ? ONE : 0; break;
        case 40: sp--; stack[sp - 1] = stack[sp - 1] == stack[sp] ? ONE : 0; break;
        case 41: sp--; stack[sp - 1] = stack[sp - 1] != stack[sp] ? ONE : 0; break;
        case 42: {  // astore: value, arr, index pushed in that order; leaves value
          i = (int) stack[--sp] >> 16;
          la = stack[--sp];
          if (isRef(la)) {
            final long[] ar = arr(la);
            if (i >= 0 && i < ar.length) ar[i] = stack[sp - 1];
          }
          break;
        }
        case 43: lv = stack[sp - 1]; if ((int) lv < 0) stack[sp - 1] = -(int) lv; break;   // abs
        case 44: stack[sp - 1] = (int) stack[sp - 1] & -65536; break;                      // floor
        case 45: stack[sp - 1] = fceil((int) stack[sp - 1]); break;
        case 46: sp--; if ((int) stack[sp] <= (int) stack[sp - 1]) stack[sp - 1] = stack[sp]; break;  // min: a < b ? a : b
        case 47: sp--; if ((int) stack[sp] >= (int) stack[sp - 1]) stack[sp - 1] = stack[sp]; break;  // max: a > b ? a : b
        case 48: {  // clamp(a, lo, hi): a < lo ? lo : a > hi ? hi : a
          sp -= 2;
          a = (int) stack[sp - 1];
          if (a < (int) stack[sp]) stack[sp - 1] = stack[sp];
          else if (a > (int) stack[sp + 1]) stack[sp - 1] = stack[sp + 1];
          break;
        }
        case 49: stack[sp - 1] = toFixed(Math.sin(f(stack[sp - 1]))); break;
        case 50: stack[sp - 1] = toFixed(Math.cos(f(stack[sp - 1]))); break;
        case 51: stack[sp - 1] = toFixed(Math.tan(f(stack[sp - 1]))); break;
        case 52: stack[sp - 1] = toFixed(Math.asin(f(stack[sp - 1]))); break;
        case 53: stack[sp - 1] = toFixed(Math.acos(f(stack[sp - 1]))); break;
        case 54: stack[sp - 1] = toFixed(Math.atan(f(stack[sp - 1]))); break;
        case 55: sp--; stack[sp - 1] = toFixed(Math.atan2(f(stack[sp - 1]), f(stack[sp]))); break;
        case 56: a = (int) stack[sp - 1]; stack[sp - 1] = a <= 0 ? 0 : toFixed(Math.sqrt(a * INV_ONE)); break;
        case 57: stack[sp - 1] = toFixed(Math.exp(f(stack[sp - 1]))); break;
        case 58: a = (int) stack[sp - 1]; stack[sp - 1] = a <= 0 ? 0 : toFixed(Math.log(a * INV_ONE)); break;
        case 59: a = (int) stack[sp - 1]; stack[sp - 1] = a <= 0 ? 0 : toFixed(log2(a)); break;
        case 60: sp--; stack[sp - 1] = toFixed(jsPow(f(stack[sp - 1]), f(stack[sp]))); break;
        case 61: stack[sp - 1] = toFixed(api.random.getAsDouble() * f(stack[sp - 1])); break;   // random
        case 62: {  // xcall
          int arity = (w >>> 8) & 0xff;
          if (inline >= XARITY.length) throw new PbVmError("xcall #" + inline + " is not implemented");
          final int need = XARITY[inline];
          final int base = sp - arity;
          final int given = arity;
          while (arity < need) {   // a missing argument reads as 0
            stack[sp++] = 0;
            arity++;
          }
          double r = 0;
          switch (inline) {
            case PbApi.X_HSV:
            case PbApi.X_HSV24:
              api.hsv(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]));
              break;
            case PbApi.X_TIME: r = api.time(f(stack[base])); break;
            case PbApi.X_WAVE: r = PbApi.wave(f(stack[base])); break;
            case PbApi.X_SQUARE: r = PbApi.square(f(stack[base]), given < 2 ? 0.5 : f(stack[base + 1])); break;
            case PbApi.X_TRIANGLE: r = PbApi.triangle(f(stack[base])); break;
            case PbApi.X_RGB: api.rgb(f(stack[base]), f(stack[base + 1]), f(stack[base + 2])); break;
            case PbApi.X_CLOCK_YEAR: r = api.clockYear(); break;
            case PbApi.X_CLOCK_MONTH: r = api.clockMonth(); break;
            case PbApi.X_CLOCK_DAY: r = api.clockDay(); break;
            case PbApi.X_CLOCK_HOUR: r = api.clockHour(); break;
            case PbApi.X_CLOCK_MINUTE: r = api.clockMinute(); break;
            case PbApi.X_CLOCK_SECOND: r = api.clockSecond(); break;
            case PbApi.X_CLOCK_WEEKDAY: r = api.clockWeekday(); break;
            case PbApi.X_RESET_TRANSFORM: api.resetTransform(); break;
            case PbApi.X_TRANSFORM: {
              final double[] s = scratch;
              for (i = 0; i < 16; i++) s[i] = f(stack[base + i]);
              api.transform(s);
              break;
            }
            case PbApi.X_TRANSLATE: api.translate(f(stack[base]), f(stack[base + 1])); break;
            case PbApi.X_SCALE: api.scale(f(stack[base]), f(stack[base + 1])); break;
            case PbApi.X_ROTATE_X: api.rotateX(f(stack[base])); break;
            case PbApi.X_ROTATE_Y: api.rotateY(f(stack[base])); break;
            case PbApi.X_ROTATE_Z: api.rotate(f(stack[base])); break;
            case PbApi.X_TRANSLATE_3D: api.translate3D(f(stack[base]), f(stack[base + 1]), f(stack[base + 2])); break;
            case PbApi.X_SCALE_3D: api.scale3D(f(stack[base]), f(stack[base + 1]), f(stack[base + 2])); break;
            case PbApi.X_PAINT: api.paint(f(stack[base]), given < 2 ? 1 : f(stack[base + 1])); break;
            case PbApi.X_SET_PALETTE: {
              la = stack[base];
              if (isRef(la)) {
                final long[] ar = arr(la);
                if (scratch.length < ar.length) scratch = new double[ar.length];
                final double[] s = scratch;
                for (i = 0; i < ar.length; i++) s[i] = f(ar[i]);
                api.setPalette(s, ar.length);
              } else {
                api.setPalette(null, 0);
              }
              break;
            }
            case PbApi.X_PIXEL_MAP_DIMENSIONS: r = api.pixelMapDimensions(); break;
            case PbApi.X_HAS_2D_MAP: r = api.has2DMap(); break;
            case PbApi.X_HAS_3D_MAP: r = api.has3DMap(); break;
            case PbApi.X_MAP_PIXELS: {
              this.pc = pc; this.sp = sp; this.fp = fp; opsLeft = budget;
              mapPixels(((int) stack[base]) >>> 1);
              budget = opsLeft;
              break;
            }
            case PbApi.X_PERLIN:
              r = PbApi.perlin(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]), f(stack[base + 3]));
              break;
            case PbApi.X_PERLIN_RIDGE:
              r = PbApi.perlinRidge(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]), f(stack[base + 3]),
                  f(stack[base + 4]), f(stack[base + 5]), f(stack[base + 6]));
              break;
            case PbApi.X_PERLIN_FBM:
              r = PbApi.perlinFbm(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]), f(stack[base + 3]),
                  f(stack[base + 4]), f(stack[base + 5]));
              break;
            case PbApi.X_PERLIN_TURBULENCE:
              r = PbApi.perlinTurbulence(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]),
                  f(stack[base + 3]), f(stack[base + 4]), f(stack[base + 5]));
              break;
            case PbApi.X_PRNG_SEED: r = api.prngSeed(f(stack[base])); break;
            case PbApi.X_PRNG: r = api.prng(f(stack[base])); break;
            case PbApi.X_SET_PERLIN_WRAP:
              api.setPerlinWrap(f(stack[base]), f(stack[base + 1]), f(stack[base + 2]));
              break;
            case PbApi.X_NODE_ID: r = api.nodeId; break;
            default:
              // GPIO (analogRead, pinMode, digitalWrite, digitalRead, touchRead) and
              // sequencer / playlist calls: no-ops that return 0, as in the emulator.
              break;
          }
          sp = base;
          stack[sp++] = toFixed(r);
          break;
        }
        case 63: stack[sp - 1] = fround((int) stack[sp - 1]); break;
        case 64: sp--; stack[sp - 1] = toFixed(hypot2(f(stack[sp - 1]), f(stack[sp]))); break;
        case 65: sp -= 2; stack[sp - 1] = toFixed(hypot3(f(stack[sp - 1]), f(stack[sp]), f(stack[sp + 1]))); break;
        case 66: {  // mod (positive)
          sp--;
          b = (int) stack[sp];
          stack[sp - 1] = b == 0 ? 0 : (int) ((((int) stack[sp - 1] % b) + (long) b) % b);
          break;
        }
        case 67: a = (int) stack[sp - 1]; stack[sp - 1] = a - (a & -65536); break;   // frac
        case 68: stack[sp - 1] = ftrunc((int) stack[sp - 1]); break;
        case 69: la = stack[sp - 1]; stack[sp - 1] = isRef(la) ? (long) (arr(la).length * ONE) : 0; break;  // arrayLength
        case 70:    // arrayForEach(arr, fn)
        case 72: {  // arrayMutate(arr, fn)
          // Operands stay on the stack while callbacks run so the collector sees them.
          la = stack[sp - 2];
          if (isRef(la)) {
            final boolean mutate = ((w >>> 1) & 0x7f) == 72;
            final int addr = ((int) stack[sp - 1]) >>> 1;
            final int id = refId(la);
            this.pc = pc; this.sp = sp; this.fp = fp; opsLeft = budget;
            for (i = 0; i < heap[id].length; i++) {
              lv = callAddr(addr, 3, heap[id][i], (long) (i * ONE), la, 0);
              if (mutate && i < heap[id].length) heap[id][i] = lv;
            }
            budget = opsLeft;
          }
          sp -= 2;
          stack[sp++] = 0;
          break;
        }
        case 71: {  // arrayMapTo(src, dst, fn)
          la = stack[sp - 3];
          lb = stack[sp - 2];
          if (isRef(la) && isRef(lb)) {
            final int addr = ((int) stack[sp - 1]) >>> 1;
            final int sid = refId(la), did = refId(lb);
            this.pc = pc; this.sp = sp; this.fp = fp; opsLeft = budget;
            n = Math.min(heap[sid].length, heap[did].length);
            for (i = 0; i < n && i < heap[sid].length; i++) {
              lv = callAddr(addr, 3, heap[sid][i], (long) (i * ONE), la, 0);
              if (i < heap[did].length) heap[did][i] = lv;
            }
            budget = opsLeft;
          }
          sp -= 3;
          stack[sp++] = 0;
          break;
        }
        case 73: {  // arrayReduce(arr, fn, initial)
          lv = stack[sp - 1];
          la = stack[sp - 3];
          if (isRef(la)) {
            final int addr = ((int) stack[sp - 2]) >>> 1;
            final int id = refId(la);
            this.pc = pc; this.sp = sp; this.fp = fp; opsLeft = budget;
            for (i = 0; i < heap[id].length; i++) lv = callAddr(addr, 4, lv, heap[id][i], (long) (i * ONE), la);
            budget = opsLeft;
          }
          sp -= 3;
          stack[sp++] = lv;
          break;
        }
        case 74: {  // arraySum
          la = stack[sp - 1];
          a = 0;
          if (isRef(la)) for (long e : arr(la)) a += (int) e;
          stack[sp - 1] = a;
          break;
        }
        case 75:  // arraySort — the array stays as the result
          la = stack[sp - 1];
          if (isRef(la)) sortNumeric(arr(la));
          break;
        case 76: {  // arraySortBy(arr, comparator)
          la = stack[sp - 2];
          if (isRef(la)) {
            this.pc = pc; this.sp = sp; this.fp = fp; opsLeft = budget;
            sortBy(refId(la), ((int) stack[sp - 1]) >>> 1);
            budget = opsLeft;
          }
          sp--;
          break;
        }
        case 77: {
          // arrayReplaceAt(arr, index, v…): arity = 2 + count. The JS VM throws here ("no
          // reference bytecode yet"); this follows arrayReplace's shape — values and index
          // are popped, the array stays — with writes past the end dropped.
          n = ((w >>> 8) & 0xff) - 2;
          if (n < 0) n = 0;
          la = stack[sp - 2 - n];
          if (isRef(la)) {
            final long[] ar = arr(la);
            final int at = (int) stack[sp - 1 - n] >> 16;
            for (i = 0; i < n; i++) {
              if (at + i >= 0 && at + i < ar.length) ar[at + i] = stack[sp - n + i];
            }
          }
          sp -= n + 1;
          break;
        }
        case 78: {  // arrayReplace at=inline: arity = 1 (the array) + count. Pops count values, array stays
          n = ((w >>> 8) & 0xff) - 1;
          la = stack[sp - 1 - n];
          if (isRef(la) && n > 0) {
            final int id = refId(la);
            long[] ar = heap[id];
            if (inline + n > ar.length) ar = heap[id] = java.util.Arrays.copyOf(ar, inline + n);   // JS arrays grow
            System.arraycopy(stack, sp - n, ar, inline, n);
          }
          sp -= n;
          break;
        }
        case 79: {  // mix(a, b, t)
          sp -= 2;
          a = (int) stack[sp - 1];
          stack[sp - 1] = a + fmul((int) stack[sp] - a, (int) stack[sp + 1]);
          break;
        }
        case 80: {  // bezierQuadratic(t, p0, p1, p2)
          sp -= 3;
          final double t = f(stack[sp - 1]), p0 = f(stack[sp]), p1 = f(stack[sp + 1]), p2 = f(stack[sp + 2]);
          final double u = 1 - t;
          stack[sp - 1] = toFixed(u * u * p0 + 2 * u * t * p1 + t * t * p2);
          break;
        }
        case 81: {  // bezierCubic(t, p0, p1, p2, p3)
          sp -= 4;
          final double t = f(stack[sp - 1]), p0 = f(stack[sp]), p1 = f(stack[sp + 1]), p2 = f(stack[sp + 2]),
              p3 = f(stack[sp + 3]);
          final double u = 1 - t;
          stack[sp - 1] = toFixed(u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3);
          break;
        }
        case 82: {  // smoothstep(e0, e1, x)
          sp -= 2;
          final double e0 = f(stack[sp - 1]), e1 = f(stack[sp]), x = f(stack[sp + 1]);
          double t = e1 == e0 ? 0 : (x - e0) / (e1 - e0);
          t = t < 0 ? 0 : t > 1 ? 1 : t;
          stack[sp - 1] = toFixed(t * t * (3 - 2 * t));
          break;
        }
        default:
          throw new PbVmError("unknown opcode " + ((w >>> 1) & 0x7f) + " @" + (pc - 1));
      }
    }
  }

  /** {@code mapPixels(fn)}: fn(index, x, y, z) for every pixel, map coordinates after transforms. */
  private void mapPixels(int addr) {
    final double[][] map = api.pixelMap;
    if (map == null) {
      final int n = api.pixelCount;
      for (int i = 0; i < n; i++) {
        api.transformPoint(i / (double) n, 0, 0);
        callAddr(addr, 4, toFixed(i), toFixed(api.tx), toFixed(api.ty), toFixed(api.tz));
      }
      return;
    }
    for (int i = 0; i < map.length; i++) {
      final double[] p = map[i];
      api.transformPoint(coord(p, 0), coord(p, 1), coord(p, 2));
      callAddr(addr, 4, toFixed(i), toFixed(api.tx), toFixed(api.ty), toFixed(api.tz));
    }
  }

  /** JS {@code p[k] || 0}. */
  static double coord(double[] p, int k) {
    if (p == null || k >= p.length) return 0;
    double v = p[k];
    return v != v ? 0 : v;
  }

  // ── math that has to match V8 ───────────────────────────────────────────────────

  private static final double LN2 = Math.log(2);

  static double log2(int a) {
    if ((a & (a - 1)) == 0) return (31 - Integer.numberOfLeadingZeros(a)) - 16;   // exact for powers of two
    return Math.log(a * INV_ONE) / LN2;
  }

  /** Math.pow with the two cases where JS differs from Java: pow(±1, ±Infinity) and pow(1, NaN) are NaN. */
  static double jsPow(double x, double y) {
    return Math.pow(x, y);   // operands come from 16.16 words: never NaN or infinite
  }

  /** V8's Math.hypot: scale by the largest magnitude, Kahan-sum the squares. */
  static double hypot2(double a, double b) {
    a = Math.abs(a);
    b = Math.abs(b);
    final double max = Math.max(a, b);
    if (max == 0) return 0;
    double sum = 0, comp = 0;
    double n = a / max, summand = n * n - comp, prelim = sum + summand;
    comp = (prelim - sum) - summand;
    sum = prelim;
    n = b / max;
    summand = n * n - comp;
    prelim = sum + summand;
    sum = prelim;
    return Math.sqrt(sum) * max;
  }

  static double hypot3(double a, double b, double c) {
    a = Math.abs(a);
    b = Math.abs(b);
    c = Math.abs(c);
    final double max = Math.max(a, Math.max(b, c));
    if (max == 0) return 0;
    double sum = 0, comp = 0;
    double n = a / max, summand = n * n - comp, prelim = sum + summand;
    comp = (prelim - sum) - summand;
    sum = prelim;
    n = b / max;
    summand = n * n - comp;
    prelim = sum + summand;
    comp = (prelim - sum) - summand;
    sum = prelim;
    n = c / max;
    summand = n * n - comp;
    prelim = sum + summand;
    sum = prelim;
    return Math.sqrt(sum) * max;
  }
}
