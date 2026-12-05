package org.iqe.dmx;

import heronarts.lx.LX;
import heronarts.lx.LXCategory;
import heronarts.lx.model.LXPoint;
import heronarts.lx.parameter.BooleanParameter;
import heronarts.lx.parameter.BoundedParameter;
import heronarts.lx.parameter.DiscreteParameter;
import heronarts.lx.parameter.LXParameter;
import heronarts.lx.parameter.StringParameter;
import heronarts.lx.structure.LXFixture;
import heronarts.lx.transform.LXMatrix;
import org.iqe.LOG;

import java.util.List;

/**
 * Any conventional DMX fixture — a par, a bar, a moving head, a matrix panel,
 * a dimmer-only effect — described by a {@link DmxProfile} rather than by a
 * Java class per model.
 *
 * It is one LX point (or one per matrix cell), so every pattern, effect and
 * blend in the mixer reaches it like any pixel. What goes on the wire is the
 * profile's whole channel block: colour, a master dimmer (16-bit where the
 * type has a fine channel), pan and tilt from {@link Movers}, and every other
 * channel at its safe value. This class makes no output of its own —
 * {@link DmxOutput} gathers every DmxFixture into ONE packet per universe,
 * since a universe packet that carries one fixture zeroes all the others.
 */
@LXCategory("DMX")
public class DmxFixture extends LXFixture {

  public final StringParameter profile =
    new StringParameter("Profile", "")
    .setDescription("DMX profile name: Fixtures/dmx/<name>.json");

  public final StringParameter host =
    new StringParameter("Host", "127.0.0.1")
    .setDescription("Art-Net destination. For a venue with a safety engine this is the engine's ingress, never the node itself");

  public final DiscreteParameter port =
    new DiscreteParameter("Port", 6454, 1, 65536)
    .setDescription("Art-Net UDP port");

  public final DiscreteParameter universe =
    new DiscreteParameter("Universe", 0, 0, 32768)
    .setDescription("Art-Net universe (Port-Address)");

  public final DiscreteParameter address =
    new DiscreteParameter("Address", 1, 1, 513)
    .setDescription("DMX start address, 1-based, as patched on the fixture");

  public final BoundedParameter cellSpacing =
    new BoundedParameter("Cell Spacing", 6, 0, 1000)
    .setDescription("Distance between the cells of a matrix fixture");

  public final BooleanParameter invertPan =
    new BooleanParameter("Invert Pan", false)
    .setDescription("Mirror this head's pan (heads hung facing each other)");

  public final BooleanParameter invertTilt =
    new BooleanParameter("Invert Tilt", false)
    .setDescription("Mirror this head's tilt");

  private DmxProfile loaded;
  private String loadedName;
  private String profileError;

  public DmxFixture(LX lx) {
    super(lx, "DMX");
    addMetricsParameter("profile", this.profile);
    addGeometryParameter("cellSpacing", this.cellSpacing);
    addParameter("host", this.host);
    addParameter("port", this.port);
    addParameter("universe", this.universe);
    addParameter("address", this.address);
    addParameter("invertPan", this.invertPan);
    addParameter("invertTilt", this.invertTilt);
  }

  /** The profile, or null (with {@link #getProfileError()} set) when it cannot be loaded. */
  public DmxProfile getProfile() {
    if (this.profile == null) {
      return null; // called from the superclass constructor, before our fields exist
    }
    String name = this.profile.getString();
    if (name == null || name.isEmpty()) {
      return null;
    }
    if (!name.equals(this.loadedName)) {
      this.loadedName = name;
      this.profileError = null;
      try {
        this.loaded = DmxProfile.load(name);
      } catch (RuntimeException x) {
        this.loaded = null;
        this.profileError = x.getMessage();
        LOG.error("DMX fixture {}: {}", getLabel(), x.getMessage());
      }
    }
    return this.loaded;
  }

  public String getProfileError() {
    return this.profileError;
  }

  @Override
  public void onParameterChanged(LXParameter p) {
    super.onParameterChanged(p);
    if (p == this.host || p == this.port) {
      DmxOutput.invalidateAddresses();
    }
  }

  @Override
  protected void buildOutputs() {
    // None: DmxOutput sends for every DmxFixture at once.
  }

  @Override
  protected int size() {
    DmxProfile p = getProfile();
    return p == null ? 1 : p.numCells;
  }

  @Override
  protected void computePointGeometry(LXMatrix matrix, List<LXPoint> points) {
    DmxProfile p = getProfile();
    int n = points.size();
    if (n == 1 || p == null) {
      for (LXPoint point : points) {
        point.set(matrix);
      }
      return;
    }
    // A matrix: cells left to right, top row first, centred on the fixture.
    int cols = Math.max(1, Math.min(p.cellColumns, n));
    int rows = (n + cols - 1) / cols;
    float s = this.cellSpacing.getValuef();
    float x0 = matrix.m14, y0 = matrix.m24, z0 = matrix.m34;
    for (int i = 0; i < n; ++i) {
      float cx = ((i % cols) - (cols - 1) / 2f) * s;
      float cz = ((i / cols) - (rows - 1) / 2f) * s;
      points.get(i).set(
        x0 + matrix.m11 * cx + matrix.m13 * cz,
        y0 + matrix.m21 * cx + matrix.m23 * cz,
        z0 + matrix.m31 * cx + matrix.m33 * cz);
    }
  }

  @Override
  public String[] getDefaultTags() {
    DmxProfile p = getProfile();
    if (p == null) {
      return new String[] { "dmx" };
    }
    return p.isMover() ? new String[] { "dmx", "mover" } : new String[] { "dmx" };
  }

  // ------------------------------------------------------------------ the wire

  /**
   * This fixture's channel block for one frame.
   *
   * @param colors the engine's frame
   * @param brightness the output's master brightness, 0..1
   * @param out a universe buffer; this fixture starts at address-1
   * @return the index one past the last byte written, or 0 if nothing was
   */
  int write(int[] colors, double brightness, byte[] out) {
    DmxProfile p = getProfile();
    if (p == null || this.points.isEmpty()) {
      return 0;
    }
    int base = this.address.getValuei() - 1;
    if (base + p.numChannels > out.length) {
      return 0; // patched off the end of the universe: write nothing rather than half a fixture
    }
    p.writeSafe(out, base);

    int n = this.points.size();
    int maxLevel = 0;
    // The master dimmer carries the brightest channel; colour channels carry
    // the hue at full scale. A dim pixel then uses the dimmer's resolution
    // (16-bit where there is one) instead of three small 8-bit numbers.
    for (int i = 0; i < n; ++i) {
      int c = colors[this.points.get(i).index];
      maxLevel = Math.max(maxLevel, Math.max((c >> 16) & 0xff, Math.max((c >> 8) & 0xff, c & 0xff)));
    }
    double level = (maxLevel / 255.0) * brightness;
    boolean hasDimmer = p.dimmer >= 0;
    double colorScale = hasDimmer ? (maxLevel == 0 ? 0 : 255.0 / maxLevel) : brightness;

    if (p.cells.length > 0) {
      for (int i = 0; i < p.cells.length && i < n; ++i) {
        int c = colors[this.points.get(i).index];
        int[] at = p.cells[i];
        put(out, base, at[0], ((c >> 16) & 0xff) * colorScale, p);
        put(out, base, at[1], ((c >> 8) & 0xff) * colorScale, p);
        put(out, base, at[2], (c & 0xff) * colorScale, p);
      }
    } else if (p.red >= 0) {
      int c = colors[this.points.get(0).index];
      put(out, base, p.red, ((c >> 16) & 0xff) * colorScale, p);
      put(out, base, p.green, ((c >> 8) & 0xff) * colorScale, p);
      put(out, base, p.blue, (c & 0xff) * colorScale, p);
    }

    if (hasDimmer) {
      if (p.dimmerFine >= 0) {
        int wide = (int) Math.round(Math.max(0, Math.min(1, level)) * 65535);
        out[base + p.dimmer] = (byte) (wide >> 8);
        out[base + p.dimmerFine] = (byte) (wide & 0xff);
      } else {
        put(out, base, p.dimmer, level * 255, p);
      }
    }

    if (p.isMover()) {
      Movers.Aim aim = Movers.aimFor(this);
      double pan = this.invertPan.isOn() ? 1 - aim.pan : aim.pan;
      double tilt = this.invertTilt.isOn() ? 1 - aim.tilt : aim.tilt;
      put16(out, base, p.pan, p.panFine, pan);
      put16(out, base, p.tilt, p.tiltFine, tilt);
      if (p.zoom >= 0 && aim.zoom >= 0) {
        put(out, base, p.zoom, aim.zoom * 255, p);
      }
    }
    return base + p.numChannels;
  }

  private static void put(byte[] out, int base, int offset0, double value, DmxProfile p) {
    if (offset0 < 0) {
      return;
    }
    int v = (int) Math.round(value);
    int max = p.maxOf(offset0);
    out[base + offset0] = (byte) (v < 0 ? 0 : Math.min(v, max));
  }

  private static void put16(byte[] out, int base, int coarse, int fine, double norm) {
    double v = norm < 0 ? 0 : Math.min(norm, 1);
    if (fine >= 0) {
      int wide = (int) Math.round(v * 65535);
      out[base + coarse] = (byte) (wide >> 8);
      out[base + fine] = (byte) (wide & 0xff);
    } else {
      out[base + coarse] = (byte) Math.round(v * 255);
    }
  }
}
