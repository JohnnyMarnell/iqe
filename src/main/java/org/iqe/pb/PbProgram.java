package org.iqe.pb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A compiled Pixelblaze pattern: the instruction words and the export table.
 *
 * <pre>
 *   u32le opcodesLen   bytes of instruction words (multiple of 4)
 *   u32le exportSize   bytes of export table
 *   u32le words[opcodesLen / 4]
 *   exports: repeated { u32le globalSlot, NUL-terminated ASCII name }
 * </pre>
 *
 * Immutable; one program can back any number of {@link PbVm}s.
 */
public final class PbProgram {

  /** One entry of the export table: a name and the global slot it lives in. */
  public static final class Export {
    public final String name;
    public final int slot;

    Export(String name, int slot) {
      this.name = name;
      this.slot = slot;
    }

    @Override
    public String toString() {
      return name + "@" + slot;
    }
  }

  // Opcode numbers the loader itself needs (the full set lives in PbVm).
  static final int OP_SINIT = 4, OP_GLOAD = 5, OP_GINC = 7, OP_GDEC = 8, OP_GSTORE = 11, OP_GCALL = 19, OP_XCALL = 62;

  /** Instruction / payload words. Do not modify. */
  public final int[] words;
  public final List<Export> exports;
  /** Number of global slots the code or the export table can touch. */
  public final int globalCount;

  private PbProgram(int[] words, List<Export> exports) {
    this.words = words;
    this.exports = Collections.unmodifiableList(exports);
    int maxSlot = 0;
    for (int w : words) {
      if ((w & 1) == 0) continue;
      int op = (w >>> 1) & 0x7f;
      if (op == OP_GLOAD || op == OP_GSTORE || op == OP_GINC || op == OP_GDEC || op == OP_GCALL) {
        int inline = (w >>> 16) & 0xffff;
        if (inline > maxSlot) maxSlot = inline;
      }
    }
    for (Export e : exports) if (e.slot > maxSlot) maxSlot = e.slot;
    this.globalCount = maxSlot + 1;
  }

  public static PbProgram parse(byte[] bytes) {
    if (bytes.length < 8) throw new IllegalArgumentException("bytecode too short (" + bytes.length + " bytes)");
    ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    long opcodesLen = bb.getInt(0) & 0xffffffffL;
    long exportSize = bb.getInt(4) & 0xffffffffL;
    if (opcodesLen % 4 != 0) throw new IllegalArgumentException("opcodesLen " + opcodesLen + " is not a multiple of 4");
    if (8 + opcodesLen + exportSize > bytes.length) {
      throw new IllegalArgumentException(
          "bytecode header claims " + (8 + opcodesLen + exportSize) + " bytes, have " + bytes.length);
    }
    int n = (int) (opcodesLen / 4);
    int[] words = new int[n];
    for (int i = 0; i < n; i++) words[i] = bb.getInt(8 + i * 4);

    List<Export> exports = new ArrayList<>();
    int o = 8 + (int) opcodesLen;
    int end = o + (int) exportSize;
    while (o + 4 < end) {
      long address = bb.getInt(o) & 0xffffffffL;
      o += 4;
      StringBuilder name = new StringBuilder();
      while (o < end && bytes[o] != 0) name.append((char) (bytes[o++] & 0xff));
      o++;
      if (name.length() > 0) {
        if (address > 0xffff) throw new IllegalArgumentException("export " + name + " has slot " + address);
        exports.add(new Export(name.toString(), (int) address));
      }
    }
    return new PbProgram(words, exports);
  }

  public static PbProgram load(Path file) throws IOException {
    return parse(Files.readAllBytes(file));
  }

  public static PbProgram load(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    in.transferTo(out);
    return parse(out.toByteArray());
  }

  /** The export with this name, or null. */
  public Export export(String name) {
    for (Export e : exports) if (e.name.equals(name)) return e;
    return null;
  }

  /** True if the code contains {@code xcall n} anywhere. */
  public boolean usesXcall(int n) {
    for (int w : words) {
      if ((w & 1) != 0 && ((w >>> 1) & 0x7f) == OP_XCALL && ((w >>> 16) & 0xffff) == n) return true;
    }
    return false;
  }

  /** True if word {@code addr} is a function entry ({@code sinit}). */
  public boolean isFunctionEntry(int addr) {
    if (addr < 0 || addr >= words.length) return false;
    int w = words[addr];
    return (w & 1) != 0 && ((w >>> 1) & 0x7f) == OP_SINIT;
  }
}
