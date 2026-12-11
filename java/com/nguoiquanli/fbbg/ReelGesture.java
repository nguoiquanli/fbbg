package com.nguoiquanli.fbbg;

import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import java.lang.ref.WeakReference;

/** Resume once when a vertical drag returns to the same Reel and Facebook left it paused. */
final class ReelGesture {
  private final Playback playback;
  private volatile Object target;
  private String id;
  private WeakReference<ViewGroup> pager;
  private WeakReference<View> page;
  private float startX, startY;
  private int startTop;
  private boolean vertical;
  private float dragDistance;
  private boolean deferredAutoplay;
  private boolean touching;
  private long settleDeadline;
  private volatile boolean visibilityPause;
  private volatile boolean otherPause;
  private final Runnable settled = () -> settle();

  ReelGesture(Playback playback) {
    this.playback = playback;
  }

  boolean isCurrent(Object player) {
    return player != null && target == player;
  }

  void recordPause(String reason, Object player) {
    if (!isCurrent(player)) return;
    switch (reason) {
      case "BY_SHORT_FORM_VIDEO_INVISIBLE":
      case "BY_FB_SHORTS_TOFU_NOT_VISIBLE":
      case "BY_COLLECTIONS_REELS_NOT_VISIBLE":
      case "BY_AUTOPLAY":
      case "BY_USER_SWIPE":
        visibilityPause = true;
        break;
      default:
        otherPause = true;
    }
    playback.mod.trace("Reels gesture pause reason=" + reason);
  }

  boolean keepPlaying(String reason) {
    if (!reason.equals("BY_AUTOPLAY")
        || Looper.myLooper() != Looper.getMainLooper()
        || otherPause
        || (!touching && android.os.SystemClock.elapsedRealtime() >= settleDeadline)) return false;
    ViewGroup list = pager == null ? null : pager.get();
    View child = page == null ? null : page.get();
    if (list == null || child == null || !child.isShown() || child.getParent() != list)
      return false;
    int displaced = Math.abs(child.getTop() - startTop);
    if ((!vertical && displaced < 2)
        || displaced >= list.getHeight() / 3
        || dragDistance >= list.getHeight() / 3f) return false;
    deferredAutoplay = true;
    playback.mod.trace("Deferred autoplay pause while the same Reel occupies the page");
    return true;
  }

  void beforePlay(Object incoming) {
    if (!deferredAutoplay
        || incoming == target
        || playback.background
        || Looper.myLooper() != Looper.getMainLooper()) return;
    ViewGroup list = pager == null ? null : pager.get();
    View next = list == null ? null : ReelNext.pageIn(playback.candidates.get(incoming), list);
    if (next == null
        || next == page.get()
        || next.getTop() > list.getHeight() / 2
        || next.getBottom() <= list.getHeight() / 2
        || !id.equals(playback.identity(target))) return;
    Object outgoing = target;
    clear();
    playback.invoke(playback.pause, outgoing, playback.reason);
  }

  void onTouch(MotionEvent e) {
    if (Looper.myLooper() != Looper.getMainLooper() || playback.background) return;
    switch (e.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        clear();
        if (playback.userPaused || !playback.isPlaying() || !playback.syncIdentity()) return;
        ViewGroup list = playback.next.pager();
        View child =
            list == null ? null : ReelNext.pageIn(playback.candidates.get(playback.player), list);
        if (child == null || !child.isShown()) return;
        startX = e.getX();
        startY = e.getY();
        startTop = child.getTop();
        pager = new WeakReference<>(list);
        page = new WeakReference<>(child);
        id = playback.id;
        target = playback.player;
        touching = true;
        break;
      case MotionEvent.ACTION_MOVE:
        if (target == null) return;
        float dy = Math.abs(e.getY() - startY);
        dragDistance = Math.max(dragDistance, dy);
        vertical |=
            dy > ViewConfiguration.get(playback.context).getScaledTouchSlop()
                && dy > Math.abs(e.getX() - startX);
        break;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        touching = false;
        if ((vertical || deferredAutoplay) && target != null) {
          settleDeadline = android.os.SystemClock.elapsedRealtime() + 1500;
          playback.main.postDelayed(settled, 300);
        } else clear();
        break;
      case MotionEvent.ACTION_POINTER_DOWN:
        clear();
        break;
    }
  }

  void clear() {
    playback.main.removeCallbacks(settled);
    target = null;
    visibilityPause = false;
    otherPause = false;
    vertical = false;
    dragDistance = 0;
    touching = false;
    deferredAutoplay = false;
  }

  private void settle() {
    Object old = target;
    if (old == null
        || playback.background
        || playback.userPaused
        || otherPause
        || !visibilityPause) {
      clear();
      return;
    }
    ViewGroup list = pager == null ? null : pager.get();
    Object candidate = null;
    if (list != null && list.isShown()) {
      for (Object player : playback.candidates.keySet()) {
        View child = ReelNext.pageIn(playback.candidates.get(player), list);
        if (child == null
            || Math.abs(startTop - child.getTop()) > 16
            || child.getTop() > list.getHeight() / 2
            || child.getBottom() <= list.getHeight() / 2) continue;
        boolean playing = Boolean.TRUE.equals(playback.invoke(playback.playing, player));
        if (playing) {
          beforePlay(player);
          clear();
          return;
        }
        if (id.equals(playback.identity(player))) candidate = player;
      }
    }
    if (candidate == null && android.os.SystemClock.elapsedRealtime() < settleDeadline) {
      playback.main.postDelayed(settled, 180);
      return;
    }
    if (candidate == null && deferredAutoplay && list != null) {
      View originalPage = ReelNext.pageIn(playback.candidates.get(old), list);
      int center = list.getHeight() / 2;
      if (originalPage != null
          && (originalPage.getTop() > center || originalPage.getBottom() <= center)
          && id.equals(playback.identity(old)))
        playback.invoke(playback.pause, old, playback.reason);
    }
    boolean canResume =
        candidate != null
            && (candidate != playback.player
                || playback.duration() <= 0
                || playback.position() < playback.duration() - 350);
    playback.mod.trace("Reels drag settled, matching paused player=" + (candidate != null));
    old = candidate;
    clear();
    if (canResume) {
      playback.invoke(playback.play, old, playback.reason);
      playback.mod.trace("Resumed same Reel after canceled drag");
      playback.queueScan();
    }
  }
}
