package org.iqe.pattern.pixelblaze;

import heronarts.glx.ui.UI2dContainer;
import heronarts.glx.ui.component.UIButton;
import heronarts.glx.ui.component.UIColorPicker;
import heronarts.glx.ui.component.UIDropMenu;
import heronarts.glx.ui.component.UIItemList;
import heronarts.glx.ui.component.UIKnob;
import heronarts.glx.ui.component.UILabel;
import heronarts.glx.ui.component.UITextBox;
import heronarts.glx.ui.vg.VGraphics;
import heronarts.lx.LXLoopTask;
import heronarts.lx.parameter.LXParameterListener;
import heronarts.lx.studio.LXStudio.UI;
import heronarts.lx.studio.ui.device.UIDevice;
import heronarts.lx.studio.ui.device.UIDeviceControls;
import org.iqe.pb.PbCatalog;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Pixelblaze pattern's device panel: a library browser on the left —
 * search box, dimension and sound filters, the matching patterns most popular
 * first — and the loaded pattern's own controls on the right, each knob
 * wearing the name the pattern gave its slider.
 */
public class UIPixelblazeVm implements UIDeviceControls<PixelblazeVmPattern> {

  private static final int LIST_WIDTH = 190;
  private static final int ROW = 16;
  private static final int KNOB_W = 44;

  private LXParameterListener onLoaded;
  private LXParameterListener onList;
  private LXLoopTask pump;

  @Override
  public void buildDeviceControls(UI ui, UIDevice device, PixelblazeVmPattern pattern) {
    final float height = device.getContentHeight();
    final float rightX = LIST_WIDTH + 8;
    final float rightW = 4 * KNOB_W + 3 * 2 + 150;
    device.setContentWidth(rightX + rightW);

    // ---- the library ------------------------------------------------------
    new UITextBox(0, 0, LIST_WIDTH - 2 * (ROW + 2), ROW)
      .setParameter(pattern.search)
      .setEmptyValueAllowed(true)
      .setDescription("Search the Pixelblaze library: words, \"phrases\", AND OR NOT")
      .addToContainer(device);
    new UIButton(LIST_WIDTH - 2 * ROW - 2, 0, ROW, ROW)
      .setParameter(pattern.prev).setLabel("<").setMomentary(true)
      .setDescription("Previous pattern in the list")
      .addToContainer(device);
    new UIButton(LIST_WIDTH - ROW, 0, ROW, ROW)
      .setParameter(pattern.next).setLabel(">").setMomentary(true)
      .setDescription("Next pattern in the list")
      .addToContainer(device);

    new UIButton(0, ROW + 2, 40, ROW)
      .setParameter(pattern.dimension)
      .setDescription("Only patterns of this dimension (click to cycle)")
      .addToContainer(device);
    new UIButton(42, ROW + 2, 44, ROW)
      .setParameter(pattern.audioOnly).setLabel("Sound")
      .setDescription("Only patterns that react to sound")
      .addToContainer(device);
    final UILabel count = (UILabel) new UILabel(88, ROW + 2, LIST_WIDTH - 88, ROW)
      .setTextAlignment(VGraphics.Align.RIGHT, VGraphics.Align.MIDDLE)
      .addToContainer(device);

    final UIItemList.ScrollList list =
      new UIItemList.ScrollList(ui, 0, 2 * (ROW + 2), LIST_WIDTH, (int) (height - 2 * (ROW + 2)));
    list.setSingleClickActivate(true);
    list.setShowCheckboxes(false);
    list.setDescription("The Pixelblaze library, most popular first. Click to load.");
    list.addToContainer(device);

    final Runnable refill = () -> {
      List<PbCatalog.Entry> matches = pattern.matches();
      List<UIItemList.Item> items = new ArrayList<>(matches.size());
      int focus = -1;
      for (int i = 0; i < matches.size(); ++i) {
        final PbCatalog.Entry entry = matches.get(i);
        if (entry == pattern.getEntry()) {
          focus = i;
        }
        items.add(new UIItemList.Item() {
          @Override
          public String getLabel() {
            return entry.name + "  " + String.join("/", entry.dimensions) + (entry.reactsToAudio ? " ♪" : "");
          }

          @Override
          public boolean isActive() {
            return entry == pattern.getEntry();
          }

          @Override
          public void onActivate() {
            pattern.pattern.setValue(entry.name);
          }
        });
      }
      list.setItems(items);
      if (focus >= 0) {
        list.setFocusIndex(focus);
      }
      count.setLabel(matches.size() + " of " + pattern.getCatalog().size());
    };

    // ---- the loaded pattern -------------------------------------------------
    final UILabel title = (UILabel) new UILabel(rightX, 0, rightW, ROW)
      .setBackgroundColor(ui.theme.paneInsetColor)
      .setBorderRounding(4)
      .setTextAlignment(VGraphics.Align.CENTER, VGraphics.Align.MIDDLE)
      .addToContainer(device);
    final UILabel status = (UILabel) new UILabel(rightX, ROW + 2, rightW, ROW)
      .setTextAlignment(VGraphics.Align.LEFT, VGraphics.Align.MIDDLE)
      .addToContainer(device);

    final float knobY = 2 * (ROW + 2) + 2;
    final UIKnob[] knobs = new UIKnob[PixelblazeVmPattern.NUM_KNOBS];
    final UILabel[] knobLabels = new UILabel[PixelblazeVmPattern.NUM_KNOBS];
    for (int i = 0; i < knobs.length; ++i) {
      float kx = rightX + (i % 4) * (KNOB_W + 2), ky = knobY + (i / 4) * (UIKnob.HEIGHT + 4);
      // The knob's own label is its parameter's (K1…); the pattern's name
      // for it goes underneath instead, and changes with the pattern.
      knobs[i] = (UIKnob) new UIKnob(kx, ky, pattern.knobs[i]).setShowLabel(false).addToContainer(device);
      knobLabels[i] = (UILabel) new UILabel(kx - 1, ky + UIKnob.HEIGHT - 12, KNOB_W + 2, 12)
        .setTextAlignment(VGraphics.Align.CENTER, VGraphics.Align.MIDDLE)
        .addToContainer(device);
    }

    final float sideX = rightX + 4 * (KNOB_W + 2) + 6;
    final float sideW = rightW - (sideX - rightX);
    final float halfW = (sideW - 2) / 2;
    final UIButton[] toggles = new UIButton[PixelblazeVmPattern.NUM_TOGGLES];
    for (int i = 0; i < toggles.length; ++i) {
      toggles[i] = (UIButton) new UIButton(sideX + (i % 2) * (halfW + 2), knobY + (i / 2) * (ROW + 2), halfW, ROW)
        .setParameter(pattern.toggles[i])
        .addToContainer(device);
    }
    final UIButton[] triggers = new UIButton[PixelblazeVmPattern.NUM_TRIGGERS];
    for (int i = 0; i < triggers.length; ++i) {
      triggers[i] = (UIButton) new UIButton(sideX + i * (halfW + 2), knobY + 2 * (ROW + 2), halfW, ROW)
        .setParameter(pattern.triggers[i]).setMomentary(true)
        .addToContainer(device);
    }
    final UIColorPicker picker = (UIColorPicker) new UIColorPicker(sideX, knobY + 3 * (ROW + 2), ROW, ROW, pattern.color)
      .addToContainer(device);
    final UILabel pickerLabel = (UILabel) new UILabel(sideX + ROW + 4, knobY + 3 * (ROW + 2), sideW - ROW - 4, ROW)
      .setTextAlignment(VGraphics.Align.LEFT, VGraphics.Align.MIDDLE)
      .addToContainer(device);

    // Always there, whatever is loaded: its clock, its level, what it hears, its map.
    final float baseY = height - UIKnob.HEIGHT;
    new UIKnob(sideX, baseY, pattern.speed).addToContainer(device);
    new UIKnob(sideX + KNOB_W + 2, baseY, pattern.level).addToContainer(device);
    new UIKnob(sideX + 2 * (KNOB_W + 2), baseY, pattern.audioGain).addToContainer(device);
    new UIDropMenu(sideX, baseY - ROW - 4, sideW, ROW, pattern.mapMode)
      .setDescription("Which model axes are the pattern's x and y")
      .addToContainer(device);

    final Runnable relabel = () -> {
      PbCatalog.Entry entry = pattern.getEntry();
      title.setLabel(entry == null ? "(no pattern)" : entry.name);
      String problem = pattern.getStatus();
      if (problem != null && !problem.isEmpty()) {
        status.setLabel(problem);
      } else if (entry != null) {
        status.setLabel(entry.group + " · " + String.join("/", entry.dimensions) + (pattern.usesAudio() ? " · hears LX audio" : ""));
      } else {
        status.setLabel("");
      }
      for (int i = 0; i < knobs.length; ++i) {
        String label = pattern.knobLabel(i);
        knobLabels[i].setLabel(label == null ? "" : (label.length() > 9 ? label.substring(0, 9) : label));
        knobs[i].setEnabled(label != null);
        knobs[i].setDescription(label == null ? "This pattern has no control " + (i + 1) : "Pattern control: " + label);
      }
      for (int i = 0; i < toggles.length; ++i) {
        String label = pattern.toggleLabel(i);
        toggles[i].setLabel(label == null ? "-" : label);
        toggles[i].setEnabled(label != null);
      }
      for (int i = 0; i < triggers.length; ++i) {
        String label = pattern.triggerLabel(i);
        triggers[i].setLabel(label == null ? "-" : label);
        triggers[i].setEnabled(label != null);
      }
      String p = pattern.pickerLabel();
      picker.setEnabled(p != null);
      pickerLabel.setLabel(p == null ? "" : p);
      list.redraw();
    };

    // The pattern's parameters change on the engine's thread (auto-cycle, OSC,
    // MIDI); a list or a label may only be rebuilt on the UI's. So listeners
    // just raise a flag, and the UI pump does the work.
    final AtomicBoolean loadedDirty = new AtomicBoolean(true);
    final AtomicBoolean listDirty = new AtomicBoolean(true);
    this.onLoaded = p -> loadedDirty.set(true);
    this.onList = p -> listDirty.set(true);
    pattern.loaded.addListener(this.onLoaded);
    pattern.listChanged.addListener(this.onList);
    this.pump = deltaMs -> {
      if (listDirty.getAndSet(false)) {
        refill.run();
      }
      if (loadedDirty.getAndSet(false)) {
        relabel.run();
      }
    };
    org.iqe.UiPump.add(this.pump);
  }

  @Override
  public void disposeDeviceControls(UI ui, UIDevice device, PixelblazeVmPattern pattern) {
    if (this.onLoaded != null) {
      pattern.loaded.removeListener(this.onLoaded);
    }
    if (this.onList != null) {
      pattern.listChanged.removeListener(this.onList);
    }
    if (this.pump != null) {
      org.iqe.UiPump.remove(this.pump);
    }
  }
}
