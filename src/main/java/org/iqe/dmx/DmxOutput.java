package org.iqe.dmx;

import heronarts.lx.LX;
import heronarts.lx.output.LXOutput;
import heronarts.lx.structure.LXFixture;
import org.iqe.LOG;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Art-Net out for every {@link DmxFixture} in the model: one ArtDmx packet
 * per (host, port, universe) per frame, carrying all the fixtures patched on
 * it. Registered once by the plugin (`lx.addOutput`), so it follows the
 * engine's output enable and brightness like the pixel outputs do.
 */
public final class DmxOutput extends LXOutput {

  private static final byte[] HEADER = { 'A', 'r', 't', '-', 'N', 'e', 't', 0, 0x00, 0x50, 0, 14 };
  private static volatile boolean addressesStale = false;

  private static final class Universe {
    final String host;
    final int port;
    final int number;
    final byte[] packet = new byte[18 + 512];
    final byte[] data = new byte[512];
    InetSocketAddress to;
    boolean unresolved;
    int length;
    int sequence = 1;
    long sent;

    Universe(String host, int port, int number) {
      this.host = host;
      this.port = port;
      this.number = number;
      System.arraycopy(HEADER, 0, this.packet, 0, HEADER.length);
    }
  }

  /**
   * `IQE_DMX_TARGET=host:port` (or -Diqe.dmx.target=) sends every DmxFixture
   * there instead of to the host and port saved on each one: a rehearsal
   * emulator on another port, tonight's engine on another machine — without
   * editing forty fixtures or the project file.
   */
  private static final String TARGET_HOST;
  private static final int TARGET_PORT;

  static {
    String target = System.getProperty("iqe.dmx.target", System.getenv("IQE_DMX_TARGET"));
    String h = null;
    int p = 0;
    if (target != null && !target.isBlank()) {
      int colon = target.lastIndexOf(':');
      h = colon > 0 ? target.substring(0, colon) : target;
      p = colon > 0 ? Integer.parseInt(target.substring(colon + 1).trim()) : 0;
      LOG.info("DMX output: IQE_DMX_TARGET sends every DMX fixture to {}", target);
    }
    TARGET_HOST = h;
    TARGET_PORT = p;
  }

  private final Map<String, Universe> universes = new HashMap<>();
  private DatagramSocket socket;
  private long frames;
  private String lastError;

  public DmxOutput(LX lx) {
    super(lx, "DMX");
  }

  static void invalidateAddresses() {
    addressesStale = true;
  }

  /** Packets sent, for a status line. */
  public long framesSent() {
    return this.frames;
  }

  /** Universes in use right now, as "host:port/universe (n channels, fixtures)". */
  public List<String> describe() {
    List<String> out = new ArrayList<>();
    synchronized (this.universes) {
      for (Universe u : this.universes.values()) {
        out.add(u.host + ":" + u.port + "/" + u.number + " (" + u.length + " ch, " + u.sent + " sent)");
      }
    }
    return out;
  }

  @Override
  protected void onSend(int[] colors, GammaTable glut, double brightness) {
    synchronized (this.universes) {
      if (addressesStale) {
        addressesStale = false;
        this.universes.clear();
      }
      for (Universe u : this.universes.values()) {
        u.length = 0;
      }
      collect(this.lx.structure.fixtures, colors, brightness);
      for (Universe u : this.universes.values()) {
        if (u.length > 0) {
          send(u);
        }
      }
    }
  }

  private void collect(List<LXFixture> fixtures, int[] colors, double brightness) {
    for (LXFixture fixture : fixtures) {
      if (fixture instanceof DmxFixture) {
        DmxFixture dmx = (DmxFixture) fixture;
        if (!dmx.enabled.isOn() || dmx.getProfile() == null) {
          continue;
        }
        Universe u = universeFor(
          TARGET_HOST != null ? TARGET_HOST : dmx.host.getString(),
          TARGET_PORT > 0 ? TARGET_PORT : dmx.port.getValuei(),
          dmx.universe.getValuei());
        int end = dmx.write(colors, brightness * dmx.brightness.getValue(), u.data);
        u.length = Math.max(u.length, end);
      }
    }
  }

  private Universe universeFor(String host, int port, int number) {
    String key = host + ":" + port + "/" + number;
    Universe u = this.universes.get(key);
    if (u == null) {
      u = new Universe(host, port, number);
      try {
        u.to = new InetSocketAddress(InetAddress.getByName(host), port);
      } catch (UnknownHostException x) {
        u.unresolved = true;
        LOG.error("DMX output: unknown host {} — universe {} is not being sent", host, number);
      }
      this.universes.put(key, u);
    }
    return u;
  }

  private void send(Universe u) {
    if (u.unresolved) {
      return;
    }
    int length = Math.max(2, (u.length + 1) & ~1); // ArtDmx data length is even
    byte[] p = u.packet;
    p[12] = (byte) u.sequence;
    u.sequence = u.sequence >= 255 ? 1 : u.sequence + 1;
    p[13] = 0;
    p[14] = (byte) (u.number & 0xff);
    p[15] = (byte) ((u.number >> 8) & 0x7f);
    p[16] = (byte) (length >> 8);
    p[17] = (byte) (length & 0xff);
    System.arraycopy(u.data, 0, p, 18, length);
    try {
      if (this.socket == null) {
        this.socket = new DatagramSocket();
      }
      this.socket.send(new DatagramPacket(p, 18 + length, u.to));
      ++u.sent;
      ++this.frames;
      this.lastError = null;
    } catch (IOException x) {
      String message = String.valueOf(x.getMessage());
      if (!message.equals(this.lastError)) {
        this.lastError = message;
        LOG.error("DMX output to {}:{} failed: {}", u.host, u.port, message);
      }
    }
  }

  @Override
  public void dispose() {
    if (this.socket != null) {
      this.socket.close();
    }
    super.dispose();
  }
}
