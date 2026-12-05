package org.iqe.dmx;

import heronarts.glx.ui.UI;
import heronarts.glx.ui.UI2dComponent;
import heronarts.glx.ui.vg.VGraphics;
import heronarts.glx.GLX;
import heronarts.lx.model.LXPoint;
import heronarts.lx.structure.LXFixture;

import java.util.ArrayList;
import java.util.List;

/**
 * A plan view of the DMX rig, drawn in the LX window: every {@link DmxFixture}
 * where it hangs, in the colour the mixer is giving it right now, with each
 * moving head's beam pointing where {@link Movers} has aimed it.
 *
 * LX's own preview is a 3D point cloud — built for thousands of pixels, and
 * forty lights in it are forty specks. A lighting plot is the picture people
 * actually read a room from. (It is also plain 2D drawing, so it works where
 * the 3D preview does not: a machine with no GPU, under a software renderer.)
 *
 * x runs across the room, z from the front (bottom) to the back (top), the
 * way the venue's own plot and emulator draw it.
 */
public class UIRoomView extends UI2dComponent {

  private final GLX lx;
  private final List<DmxFixture> fixtures = new ArrayList<>();
  private Object lastModel;
  private float xMin, xMax, zMin, zMax;

  public UIRoomView(GLX lx, float x, float y, float w, float h) {
    super(x, y, w, h);
    this.lx = lx;
    setDescription("Plan view of the DMX fixtures: colour from the mixer, beams from the Movers effect");
    // The colours change every frame; so must the drawing: RoomViewLayer's
    // UI-thread task calls redraw() each loop.
  }

  /** True once the model holds at least one DMX fixture worth drawing. */
  public boolean hasFixtures() {
    refresh();
    return !this.fixtures.isEmpty();
  }

  private void refresh() {
    Object model = this.lx.getModel();
    if (model == this.lastModel) {
      return;
    }
    this.lastModel = model;
    this.fixtures.clear();
    this.xMin = this.zMin = Float.MAX_VALUE;
    this.xMax = this.zMax = -Float.MAX_VALUE;
    for (LXFixture f : this.lx.structure.fixtures) {
      if (f instanceof DmxFixture && ((DmxFixture) f).getProfile() != null) {
        this.fixtures.add((DmxFixture) f);
        for (LXPoint p : f.points) {
          this.xMin = Math.min(this.xMin, p.x);
          this.xMax = Math.max(this.xMax, p.x);
          this.zMin = Math.min(this.zMin, p.z);
          this.zMax = Math.max(this.zMax, p.z);
        }
      }
    }
  }

  @Override
  protected void onDraw(UI ui, VGraphics vg) {
    refresh();
    float w = getWidth(), h = getHeight();
    vg.beginPath();
    vg.fillColor(0xff0b0b10);
    vg.rect(0, 0, w, h);
    vg.fill();
    if (this.fixtures.isEmpty()) {
      return;
    }
    // The UI thread's own copy of the engine's last frame: what the preview draws.
    int[] colors = this.lx.uiFrame.getColors();
    if (colors == null) {
      return;
    }
    float margin = 46;
    float spanX = Math.max(1, this.xMax - this.xMin), spanZ = Math.max(1, this.zMax - this.zMin);
    float scale = Math.min((w - 2 * margin) / spanX, (h - 2 * margin) / spanZ);
    float ox = (w - spanX * scale) / 2, oz = (h - spanZ * scale) / 2;
    float unit = Math.max(6, scale * 4.2f); // a spot's glow, in pixels

    // The room.
    vg.beginPath();
    vg.strokeColor(0xff26262e);
    vg.strokeWidth(1);
    vg.rect(ox - unit, oz - unit, spanX * scale + 2 * unit, spanZ * scale + 2 * unit);
    vg.stroke();

    // Beams first, so the heads sit on top of them.
    for (DmxFixture f : this.fixtures) {
      DmxProfile p = f.getProfile();
      if (!p.isMover() || f.points.isEmpty()) {
        continue;
      }
      LXPoint pt = f.points.get(0);
      if (pt.index >= colors.length) {
        continue;
      }
      int c = colors[pt.index];
      if ((c & 0xffffff) == 0) {
        continue;
      }
      Movers.Aim aim = Movers.aimFor(f);
      double pan = f.invertPan.isOn() ? 1 - aim.pan : aim.pan;
      double tilt = f.invertTilt.isOn() ? 1 - aim.tilt : aim.tilt;
      // Seen from above: pan is the bearing, tilt how far the beam lands
      // from under the head (straight down at centre).
      double bearing = Math.toRadians((pan - 0.5) * p.panRangeDeg);
      double reach = (14 + 70 * Math.abs(Math.sin(Math.toRadians((tilt - 0.5) * p.tiltRangeDeg)))) * scale;
      float x0 = ox + (pt.x - this.xMin) * scale, y0 = oz + (this.zMax - pt.z) * scale;
      float x1 = x0 + (float) (Math.sin(bearing) * reach), y1 = y0 - (float) (Math.cos(bearing) * reach);
      float nx = (float) Math.cos(bearing), ny = (float) Math.sin(bearing);
      float spread = unit * 0.9f;
      vg.beginPath();
      vg.moveTo(x0, y0);
      vg.lineTo(x1 + nx * spread, y1 + ny * spread);
      vg.lineTo(x1 - nx * spread, y1 - ny * spread);
      vg.closePath();
      vg.fillColor((c & 0xffffff) | 0x38000000);
      vg.fill();
      vg.beginPath();
      vg.fillColor((c & 0xffffff) | 0x70000000);
      vg.circle(x1, y1, spread);
      vg.fill();
    }

    for (DmxFixture f : this.fixtures) {
      DmxProfile p = f.getProfile();
      int n = f.points.size();
      for (int i = 0; i < n; ++i) {
        LXPoint pt = f.points.get(i);
        if (pt.index >= colors.length) {
          continue;
        }
        int c = colors[pt.index] & 0xffffff;
        float x = ox + (pt.x - this.xMin) * scale, y = oz + (this.zMax - pt.z) * scale;
        float r = n > 1 ? unit * 0.45f : (p.isMover() ? unit * 0.55f : unit);
        if (c != 0) {
          // A soft glow, then the light itself.
          vg.beginPath();
          vg.fillColor(c | 0x30000000);
          vg.circle(x, y, r * 1.7f);
          vg.fill();
          vg.beginPath();
          vg.fillColor(c | 0x80000000);
          vg.circle(x, y, r * 1.25f);
          vg.fill();
        }
        vg.beginPath();
        vg.fillColor(c | 0xff000000);
        if (n > 1) {
          vg.rect(x - r, y - r, 2 * r, 2 * r);
        } else {
          vg.circle(x, y, r * 0.8f);
        }
        vg.fill();
        vg.beginPath();
        vg.strokeColor(0xff3a3a44);
        vg.strokeWidth(1);
        if (n > 1) {
          vg.rect(x - r, y - r, 2 * r, 2 * r);
        } else {
          vg.circle(x, y, r * 0.8f);
        }
        vg.stroke();
      }
      if (!f.points.isEmpty()) {
        LXPoint pt = f.points.get(0);
        vg.beginPath();
        vg.fillColor(0xff8a8a96);
        vg.fontSize(9);
        vg.text(ox + (pt.x - this.xMin) * scale + unit * 0.9f, oz + (this.zMax - pt.z) * scale - unit * 0.7f, f.getLabel());
        vg.fill();
      }
    }

    drawAudio(vg, w, h);

    vg.beginPath();
    vg.fillColor(0xff6a6a76);
    vg.fontSize(10);
    vg.text(8, 14, "DMX room view · " + this.fixtures.size() + " fixtures · front at the bottom");
    vg.fill();
  }

  /** LX's own audio input, as its meter has it: the bands every audio-reactive thing here reads. */
  private void drawAudio(VGraphics vg, float w, float h) {
    heronarts.lx.audio.LXAudioEngine audio = this.lx.engine.audio;
    float bw = 7, gap = 2, top = h - 44, tall = 30;
    int n = audio.meter.numBands;
    float x0 = w - 12 - n * (bw + gap);
    boolean on = audio.enabled.isOn();
    for (int i = 0; i < n; ++i) {
      float level = on ? (float) audio.meter.getBand(i) : 0;
      vg.beginPath();
      vg.fillColor(0xff1c1c24);
      vg.rect(x0 + i * (bw + gap), top, bw, tall);
      vg.fill();
      if (level > 0) {
        vg.beginPath();
        vg.fillColor(0xff58c08a);
        vg.rect(x0 + i * (bw + gap), top + tall * (1 - level), bw, tall * level);
        vg.fill();
      }
    }
    Object device = audio.input.device.getObject();
    vg.beginPath();
    vg.fillColor(0xff6a6a76);
    vg.fontSize(9);
    vg.text(x0, top - 5, on ? "LX audio in: " + device : "LX audio input is off");
    vg.fill();
  }
}
