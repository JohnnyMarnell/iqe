package org.iqe;

import heronarts.lx.LXLoopTask;
import heronarts.lx.studio.LXStudio;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Work that must happen on the UI thread, from code that hears about it on
 * the engine's.
 *
 * LX parameters change on the engine thread (auto-cycle, OSC, MIDI), but a
 * UI list or label may only be rebuilt on the UI thread. And a device panel
 * cannot register its own UI loop task: panels are built and disposed while
 * the UI is iterating its loop tasks, and adding one there is a
 * ConcurrentModificationException that takes the whole window down. So ONE
 * loop task is registered at start-up, and panels add their pollers to this
 * copy-on-write list instead.
 */
public final class UiPump {

  private static final List<LXLoopTask> TASKS = new CopyOnWriteArrayList<>();
  private static boolean installed = false;

  private UiPump() {}

  /** Once, from the plugin's onUIReady (outside any UI loop iteration). */
  public static synchronized void install(LXStudio.UI ui) {
    if (installed) {
      return;
    }
    installed = true;
    ui.addLoopTask(deltaMs -> {
      for (LXLoopTask task : TASKS) {
        try {
          task.loop(deltaMs);
        } catch (RuntimeException x) {
          LOG.error("UI task failed and was removed: {}", String.valueOf(x));
          TASKS.remove(task);
        }
      }
    });
  }

  public static void add(LXLoopTask task) {
    TASKS.add(task);
  }

  public static void remove(LXLoopTask task) {
    TASKS.remove(task);
  }
}
