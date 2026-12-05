package org.iqe.dmx;

import heronarts.glx.ui.UI2dContext;
import heronarts.lx.studio.LXStudio;

/**
 * Puts {@link UIRoomView} over LX's 3D preview whenever the model has DMX
 * fixtures, and takes it away when it has none (the IQE ceiling is pixels:
 * the point cloud is the right picture for it).
 *
 * `IQE_ROOM_VIEW=off` keeps the 3D preview; `=on` forces the plan view;
 * unset (auto) shows it when there are DMX fixtures.
 */
public final class RoomViewLayer {

  private RoomViewLayer() {}

  public static void install(LXStudio lx, LXStudio.UI ui) {
    final String mode = System.getProperty("iqe.room.view", System.getenv().getOrDefault("IQE_ROOM_VIEW", "auto")).toLowerCase();
    if (mode.equals("off")) {
      return;
    }
    final UI2dContext layer = new UI2dContext(ui, ui.preview.getX(), ui.preview.getY(), ui.preview.getWidth(), ui.preview.getHeight());
    final UIRoomView view = new UIRoomView(lx, 0, 0, layer.getWidth(), layer.getHeight());
    view.addToContainer(layer);
    layer.setVisible(false);
    ui.addLayer(layer);
    // On the UI thread: the engine's thread must never move or show a layer.
    org.iqe.UiPump.add(deltaMs -> {
      // Follow the preview pane (window resizes, panes collapsing) and the model.
      float x = ui.preview.getX(), y = ui.preview.getY(), w = ui.preview.getWidth(), h = ui.preview.getHeight();
      if (x != layer.getX() || y != layer.getY() || w != layer.getWidth() || h != layer.getHeight()) {
        layer.setPosition(x, y);
        layer.setSize(w, h);
        view.setSize(w, h);
      }
      boolean show = mode.equals("on") || view.hasFixtures();
      if (show != layer.isVisible()) {
        layer.setVisible(show);
      }
      if (show) {
        view.redraw();
      }
    });
  }
}
