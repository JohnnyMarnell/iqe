package org.iqe.pb;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A few lines of assembler for hand-built test programs. */
final class PbAsm {
  static final int END = 0, RETURN = 1, RETURN0 = 2, JMP = 3, SINIT = 4, GLOAD = 5, SLOAD = 6, GINC = 7, GSTORE = 11,
      SSTORE = 12, JMPZ = 13, CALL = 17, GCALL = 19, POP = 20, ARRAY = 21, ALOAD = 25, ADD = 26, SUB = 27, MUL = 28,
      DIV = 29, REM = 30, AND = 31, SHL = 34, SHR = 35, LT = 37, ASTORE = 42, FLOOR = 44, CEIL = 45, SQRT = 56,
      RANDOM = 61, XCALL = 62, ROUND = 63, MOD = 66, FRAC = 67, TRUNC = 68, ARRAY_LENGTH = 69, ARRAY_MUTATE = 72,
      ARRAY_SUM = 74, ARRAY_SORT = 75, ARRAY_REPLACE_AT = 77, ARRAY_REPLACE = 78, MIX = 79;

  final List<Integer> words = new ArrayList<>();
  final Map<String, Integer> exports = new LinkedHashMap<>();

  int here() {
    return words.size();
  }

  /** An instruction word. */
  PbAsm op(int opcode, int arity, int inline) {
    words.add((inline & 0xffff) << 16 | (arity & 0xff) << 8 | (opcode & 0x7f) << 1 | 1);
    return this;
  }

  PbAsm op(int opcode) {
    return op(opcode, 0, 0);
  }

  /** A number payload (bit 0 cleared, as the compiler emits). */
  PbAsm num(double v) {
    words.add(((int) Math.floor(v * 65536)) & ~1);
    return this;
  }

  /** A raw payload word. */
  PbAsm raw(int w) {
    words.add(w & ~1);
    return this;
  }

  /** A function-address payload; patch with {@link #patch}. */
  int placeholder() {
    words.add(0);
    return words.size() - 1;
  }

  void patch(int at, int addr) {
    words.set(at, addr << 1);
  }

  void patchJump(int at, int target) {
    words.set(at, (words.get(at) & 0xffff) | target << 16);
  }

  /** {@code value; gstore slot; pop} — the statement form of a global assignment. */
  PbAsm store(int slot) {
    return op(GSTORE, 1, slot).op(POP, 1, 0);
  }

  PbAsm export(String name, int slot) {
    exports.put(name, slot);
    return this;
  }

  byte[] bin() {
    ByteArrayOutputStream ex = new ByteArrayOutputStream();
    for (Map.Entry<String, Integer> e : exports.entrySet()) {
      ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(e.getValue());
      ex.writeBytes(b.array());
      ex.writeBytes(e.getKey().getBytes(StandardCharsets.ISO_8859_1));
      ex.write(0);
    }
    ByteBuffer out = ByteBuffer.allocate(8 + words.size() * 4 + ex.size()).order(ByteOrder.LITTLE_ENDIAN);
    out.putInt(words.size() * 4).putInt(ex.size());
    for (int w : words) out.putInt(w);
    out.put(ex.toByteArray());
    return out.array();
  }

  PbProgram program() {
    return PbProgram.parse(bin());
  }

  PbVm vm() {
    return new PbVm(program(), new PbApi(), 100);
  }
}
