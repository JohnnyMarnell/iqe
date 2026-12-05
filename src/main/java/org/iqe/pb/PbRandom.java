package org.iqe.pb;

import java.util.function.DoubleSupplier;

/** Seedable generators for {@code random()}, so runs can be reproduced (and diffed against Node). */
public final class PbRandom {
  private PbRandom() {}

  /**
   * mulberry32 — bit-identical to the generator staff-infection's tests install over
   * {@code Math.random}, so a seeded Java run and a seeded Node run draw the same sequence.
   */
  public static DoubleSupplier mulberry32(int seed) {
    return new DoubleSupplier() {
      private int a = seed;

      @Override
      public double getAsDouble() {
        a += 0x6D2B79F5;
        int t = a;
        t = (t ^ (t >>> 15)) * (t | 1);
        t ^= t + (t ^ (t >>> 7)) * (t | 61);
        return ((t ^ (t >>> 14)) & 0xffffffffL) / 4294967296.0;
      }
    };
  }
}
