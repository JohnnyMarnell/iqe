package org.iqe.pb;

/**
 * A fault inside the VM (bad call target, runaway loop, stack overflow…). Carries no stack trace:
 * a pattern that faults on every pixel must not cost a stack walk per pixel.
 */
public final class PbVmError extends RuntimeException {
  private static final long serialVersionUID = 1L;

  static final PbVmError BUDGET = new PbVmError("instruction budget exceeded — infinite loop?");
  static final PbVmError DEPTH = new PbVmError("call stack overflow (depth limit)");
  static final PbVmError STACK_FAULT = new PbVmError("stack or code address out of range");

  public PbVmError(String message) {
    super(message, null, false, false);
  }

  static PbVmError notEntry(int addr) {
    return new PbVmError("call target @" + addr + " is not a function entry");
  }

  /** True for the runaway-loop fault, after which the engine stops running the pattern. */
  public boolean isBudget() {
    return this == BUDGET;
  }
}
