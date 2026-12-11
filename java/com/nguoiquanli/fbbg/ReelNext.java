package com.nguoiquanli.fbbg;

import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;

/** Uses the pager's own accessibility scroll action for notification commands. */
final class ReelNext {
  private final Playback playback;

  ReelNext(Playback playback) {
    this.playback = playback;
  }

  ViewGroup pager() {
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
          && child.getHeight() >= at.getHeight() * 0.9) {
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
    ViewGroup current = pager();
    return current != null
        && current.isAttachedToWindow()
        && (current.canScrollVertically(1)
            || current.canScrollVertically(-1)
            || (playback.background && resumeSurface != null));
  }

  private final Deque<WeakReference<Object>> pausedSurfaces = new ArrayDeque<>();
  private Constructor<?> resumeSurface;
  private volatile ViewGroup pendingPager;
  private int direction;
  private boolean scrolled;
  private boolean returning;
  private long returnStartedAt;
  private long pageLayoutAt;
  private Object requestedPlayer;
  private String requestedId;
  private String previousId;
  private Object previousPlayer;
  private boolean continuePlaying;
  private long startedAt;

  void installSurface(Reflect r) throws Exception {
    Field holder = r.field("reelsSurfaceHeld");
    String owner = r.plan.getProperty("reelsSurfaceResume").split("\\|", 2)[0];
    Class<?> type = Class.forName(owner, false, r.loader);
    if (!Runnable.class.isAssignableFrom(type))
      throw new IllegalStateException("Invalid Reels resume action");
    Constructor<?> resume = type.getDeclaredConstructor(holder.getType());
    resume.setAccessible(true);
    playback.mod.hookSafe(
        r.method("reelsSurfacePause"),
        call -> {
          Object result = call.proceed();
          Object surface = holder.get(call.receiver());
          if (surface != null)
            synchronized (pausedSurfaces) {
              pausedSurfaces.removeIf(ref -> ref.get() == null || ref.get() == surface);
              if (pausedSurfaces.size() >= 12) pausedSurfaces.removeFirst();
              pausedSurfaces.addLast(new WeakReference<>(surface));
            }
          return result;
        });
    resumeSurface = resume;
  }

  private void resumePager(ViewGroup pager) throws ReflectiveOperationException {
    if (resumeSurface == null) return;
    Set<Object> trees = Collections.newSetFromMap(new IdentityHashMap<>());
    for (View view = pager; view != null; view = parent(view)) {
      Object tree = componentTree(view);
      if (tree != null) trees.add(tree);
    }
    List<WeakReference<Object>> snapshot;
    synchronized (pausedSurfaces) {
      snapshot = new ArrayList<>(pausedSurfaces);
    }
    for (WeakReference<Object> ref : snapshot) {
      Object surface = ref.get();
      if (surface == null || !trees.contains(componentTree(surface))) continue;
      ((Runnable) resumeSurface.newInstance(surface)).run();
      playback.mod.trace("Resumed the Reels rendering surface");
    }
  }

  private static Object componentTree(Object owner) throws IllegalAccessException {
    for (Class<?> type = owner.getClass();
        type != null && type != Object.class;
        type = type.getSuperclass())
      for (Field field : type.getDeclaredFields())
        if (!Modifier.isStatic(field.getModifiers())
            && field.getType().getName().equals("com.facebook.litho.ComponentTree")) {
          field.setAccessible(true);
          Object tree = field.get(owner);
          if (tree != null) return tree;
        }
    return null;
  }

  private static View parent(View view) {
    ViewParent parent = view.getParent();
    return parent instanceof View ? (View) parent : null;
  }

  boolean pending() {
    return pendingPager != null;
  }

  void cancel() {
    pendingPager = null;
    requestedPlayer = null;
    requestedId = null;
    previousPlayer = null;
    previousId = null;
  }

  void checkHandoff() {
    if (!pending() || !playback.background) return;
    long elapsed = SystemClock.elapsedRealtime() - startedAt;
    if (!pendingPager.isAttachedToWindow()
        || (returning && SystemClock.elapsedRealtime() - returnStartedAt >= 2200)) {
      finishTimeout();
      return;
    }
    if (!returning && elapsed >= (scrolled ? 5000 : 8000)) {
      playback.mod.trace(
          "Reels handoff timed out, scrolled="
              + scrolled
              + ", bound target="
              + (requestedPlayer != null));
      if (scrolled && pendingPager.canScrollVertically(-direction)) {
        returning = true;
        returnStartedAt = SystemClock.elapsedRealtime();
        requestedPlayer = null;
        requestedId = null;
        pendingPager.scrollBy(0, -direction * pendingPager.getHeight());
        playback.mod.trace("Reels returning to previous page");
      } else {
        finishTimeout();
      }
      return;
    }
    ViewGroup pager = pendingPager;
    if (elapsed >= 200 && pager.isLayoutRequested() && elapsed - pageLayoutAt >= 240) {
      pageLayoutAt = elapsed;
      layoutPager(pager);
      playback.mod.trace("Applied pending layout to background Reels pager");
    }
    if (!scrolled) {
      if (!pager.canScrollVertically(direction)) return;
      scrolled = true;
      pager.scrollBy(0, direction * pager.getHeight());
      return;
    }
    for (Map.Entry<Object, Playback.Candidate> entry :
        new ArrayList<>(playback.candidates.entrySet())) {
      View page = pageIn(entry.getValue(), pager);
      int center = pendingPager.getHeight() / 2;
      if (page == null || page.getTop() > center || page.getBottom() <= center) continue;
      Object target = entry.getKey();
      String id = playback.identity(target);
      if (id == null || id.equals(previousId) != returning) continue;
      boolean playing = Boolean.TRUE.equals(playback.invoke(playback.playing, target));
      if (!playing && continuePlaying) {
        if (elapsed >= 650 && (target != requestedPlayer || !id.equals(requestedId))) {
          requestedPlayer = target;
          requestedId = id;
          playback.invoke(playback.play, target, playback.reason);
          playback.mod.trace("Requested playback on the newly centered Reels page");
        }
        continue;
      }
      playback.select(target, id);
      if (!playing) playback.userPaused = true;
      playback.mod.trace(
          returning ? "Previous Reel restored" : "Reels handoff completed in " + elapsed + " ms");
      cancel();
      playback.publish();
      return;
    }
  }

  void finishTimeout() {
    boolean oldStillBound =
        playback.candidates.containsKey(previousPlayer) && playback.syncIdentity();
    cancel();
    if (oldStillBound) playback.publish();
    else playback.select(null, null);
    playback.queueScan();
  }

  static View pageIn(Playback.Candidate candidate, ViewGroup pager) {
    View page = candidate == null || candidate.view == null ? null : candidate.view.get();
    while (page != null && page.getParent() != pager) page = parent(page);
    return page;
  }

  private void layoutPager(ViewGroup pager) {
    if (!playback.background || !pager.isAttachedToWindow()) return;
    int width = pager.getWidth(), height = pager.getHeight();
    if (width <= 0 || height <= 0) return;
    pager.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
    pager.layout(pager.getLeft(), pager.getTop(), pager.getRight(), pager.getBottom());
  }

  void move(boolean forward) {
    if (pending()) return;
    ViewGroup pager = pager();
    playback.mod.trace(
        "Reels skip " + (forward ? "next" : "previous") + ", background=" + playback.background);
    if (pager == null || !pager.isAttachedToWindow() || !playback.syncIdentity()) {
      playback.mod.trace("Reels pager unavailable");
      return;
    }
    try {
      if (playback.background) {
        pendingPager = pager;
        previousPlayer = playback.player;
        previousId = playback.id;
        continuePlaying = !playback.userPaused;
        startedAt = SystemClock.elapsedRealtime();
        direction = forward ? 1 : -1;
        scrolled = false;
        returning = false;
        pageLayoutAt = -240;
        resumePager(pager);
        if (playback.bridge != null) playback.bridge.handoff();
        playback.queueScan();
        return;
      }
      int direction = forward ? 1 : -1;
      if (!pager.canScrollVertically(direction)) {
        cancel();
        return;
      }
      boolean handled =
          pager.performAccessibilityAction(
              forward
                  ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                  : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
              null);
      if (!handled)
        pager
            .getClass()
            .getMethod("smoothScrollBy", int.class, int.class)
            .invoke(pager, 0, direction * pager.getHeight());
      playback.queueScan();
    } catch (ReflectiveOperationException | RuntimeException e) {
      playback.mod.trace("Reels navigation error: " + e.getClass().getSimpleName());
      // The native surface may already have scheduled a player replacement.
      if (pending()) playback.queueScan();
    }
  }
}
