package com.nguoiquanli.fbbg;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;

/** Uses the pager's own accessibility scroll action for notification commands. */
final class ReelNext {
  private final Playback playback;

  ReelNext(Playback playback) {
    this.playback = playback;
  }

  private ViewGroup pager() {
    Playback.Candidate c = playback.candidates.get(playback.player);
    if (c == null
        || c.view == null
        || c.origin == null
        || !c.origin.startsWith("fb_shorts_")
        || c.origin.endsWith("_feed_unit")
        || c.origin.contains("preview")) return null;
    View child = c.view.get();
    for (View at = child; at != null; ) {
      if (at instanceof ViewGroup
          && at.getHeight() > 0
          && child != null
          && child.getHeight() >= at.getHeight() * 0.9
          && (at.canScrollVertically(1) || at.canScrollVertically(-1))) {
        for (Class<?> type = at.getClass(); type != null; type = type.getSuperclass()) {
          if (type.getName().equals("androidx.recyclerview.widget.RecyclerView"))
            return (ViewGroup) at;
        }
      }
      child = at;
      ViewParent parent = at.getParent();
      at = parent instanceof View ? (View) parent : null;
    }
    return null;
  }

  boolean available() {
    return pager() != null;
  }

  void move(boolean forward) {
    ViewGroup pager = pager();
    if (pager != null && pager.canScrollVertically(forward ? 1 : -1)) {
      boolean handled =
          pager.performAccessibilityAction(
              forward
                  ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                  : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
              null);
      if (!handled)
        try {
          pager
              .getClass()
              .getMethod("smoothScrollBy", int.class, int.class)
              .invoke(pager, 0, (forward ? 1 : -1) * pager.getHeight());
        } catch (ReflectiveOperationException ignored) {
        }
    }
  }
}
