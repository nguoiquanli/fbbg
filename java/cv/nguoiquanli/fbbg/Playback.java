// SPDX-License-Identifier: GPL-3.0-only
package cv.nguoiquanli.fbbg;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.*;
import android.graphics.Rect;
import android.media.AudioManager;
import android.os.*;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;

final class Playback {
  final FacebookModule mod;
  final Context context;
  final Handler main = new Handler(Looper.getMainLooper());
  final Method play, pause, playing, params, position, seek, speed;
  final Field videoId, durationField;
  final Object reason, exitReason;
  final ReelNext next = new ReelNext(this);
  final Map<Object, Candidate> candidates = Collections.synchronizedMap(new WeakHashMap<>());
  final ThreadLocal<Boolean> reading = new ThreadLocal<>();
  private Activity resumedActivity;
  private long hiddenSince;
  final Set<Activity> started = Collections.newSetFromMap(new WeakHashMap<>());
  volatile Object player;
  volatile String id;
  volatile boolean ready, background, userPaused;
  volatile long leavingUntil;
  Object departingPlayer;
  String departingId;
  float departingRate;
  boolean recoverPause;
  final ThreadLocal<Boolean> dispatchingLifecyclePause = new ThreadLocal<>();
  volatile long backgroundSince;
  private volatile boolean touchInProgress;
  private final ReelGesture gesture = new ReelGesture(this);
  private volatile long touchSettlesAt;
  Method speedSetter;

  void snapshotDeparture() {
    if (!isPlaying() || userPaused) return;
    departingPlayer = player;
    departingId = id;
    departingRate = speed();
    recoverPause = false;
    leavingUntil = SystemClock.elapsedRealtime() + 1500;
  }

  long missingSince;
  private String releasedMedia;
  private long rebindUntil;
  private Object rebindAttempt;

  private void clearRebind() {
    releasedMedia = null;
    rebindUntil = 0;
    rebindAttempt = null;
  }

  private boolean recoverReleasedPlayer() {
    if (releasedMedia == null) return false;
    if (!background || SystemClock.elapsedRealtime() >= rebindUntil) {
      mod.trace("Background player rebind expired");
      clearRebind();
      if (player == null) endHandoff.run();
      return false;
    }
    for (Object candidate : new ArrayList<>(candidates.keySet())) {
      if (!releasedMedia.equals(identity(candidate))) continue;
      if (Boolean.TRUE.equals(invoke(playing, candidate))) {
        String media = releasedMedia;
        clearRebind();
        select(candidate, media);
        mod.trace("Background player rebound to the same video");
        return false;
      }
      View bound = boundView(candidate);
      if (rebindAttempt == null && bound != null && bound.isAttachedToWindow()) {
        rebindAttempt = candidate;
        invoke(play, candidate, reason);
        mod.trace("Requested play after background player rebind");
      }
    }
    return true;
  }

  boolean scanQueued;
  Metadata metadata;
  Quality quality;
  DataSaver saver;
  MediaBridge bridge;
  Application.ActivityLifecycleCallbacks callbacks;
  BroadcastReceiver noisy;

  static final class Candidate {
    WeakReference<View> view;
    String origin;
    long lastPlay;
  }

  Playback(FacebookModule mod, Reflect r, Context context) throws Exception {
    this.mod = mod;
    this.context = context;
    play = r.method("play");
    pause = r.method("pause");
    playing = r.method("playing");
    params = r.method("params");
    videoId = r.field("videoId");
    durationField = r.field("durationField");
    position = optional(r, "position");
    seek = optional(r, "seek");
    speed = optional(r, "speed");
    reason =
        Arrays.stream(play.getParameterTypes()[0].getEnumConstants())
            .filter(value -> ((Enum<?>) value).name().equals("BY_USER"))
            .findFirst()
            .get();
    // Leaving a surface is not a manual pause. Facebook can carry BY_USER to the next item.
    exitReason =
        Arrays.<Object>stream(pause.getParameterTypes()[0].getEnumConstants())
            .filter(value -> ((Enum<?>) value).name().equals("BY_AUTOPLAY"))
            .findFirst()
            .orElse(reason);
  }

  private static Method optional(Reflect r, String role) throws Exception {
    return r.plan.containsKey(role) ? r.method(role) : null;
  }

  private Candidate candidate(Object object) {
    Candidate c = candidates.get(object);
    if (c == null) {
      c = new Candidate();
      candidates.put(object, c);
    }
    return c;
  }

  void install(Reflect r) throws Exception {
    speedSetter = optional(r, "speedSetter");
    if (r.plan.containsKey("originSetter")) {
      Field name = r.field("originName");
      mod.hookSafe(
          r.method("originSetter"),
          call -> {
            Object target = call.receiver(), origin = call.arg(0);
            Object result = call.proceed();
            String value = origin == null ? null : Reflect.string(name.get(origin));
            main.post(() -> candidate(target).origin = value);
            return result;
          });
    }
    mod.hookSafe(
        r.method("bind"),
        call -> {
          Object target = call.arg(2), view = call.arg(0);
          Object result = call.proceed();
          if (view instanceof View && target != null)
            main.post(
                () -> {
                  candidate(target).view = new WeakReference<>((View) view);
                  queueScan();
                });
          return result;
        });
    for (Method getter : new Method[] {params, playing})
      mod.hookSafe(
          getter,
          call -> {
            Object target = call.receiver(), result = call.proceed();
            if (!Boolean.TRUE.equals(reading.get()) && !candidates.containsKey(target))
              main.post(
                  () -> {
                    candidate(target);
                    queueScan();
                  });
            return result;
          });
    mod.hookSafe(
        play,
        call -> {
          Object target = call.receiver();
          if (ready && !background && Looper.myLooper() == Looper.getMainLooper()
              && resumedActivity != null && behindViewer(target, frontViewer())) {
            mod.trace("Blocked play behind foreground viewer");
            return null;
          }
          if (ready && next.blocksOldPlay(target)) {
            mod.trace("Ignored autoplay from the outgoing Reel");
            return null;
          }
          forgetPause(target);
          checkHeldPause(target);
          if (ready) gesture.beforePlay(target);
          Object result = call.proceed();
          main.post(
              () -> {
                if (ready && Boolean.TRUE.equals(invoke(playing, target))) {
                  if (!background && resumedActivity != null && behindViewer(target, frontViewer())) {
                    pauseLeavingPlayer(target, "behind foreground viewer");
                    queueScan();
                    return;
                  }
                  checkHeldPause(target);
                  gesture.beforePlay(target);
                }
                candidate(target).lastPlay = SystemClock.elapsedRealtime();
                if (target == player) userPaused = false;
                queueScan();
              });
          return result;
        });
    mod.hookSafe(
        pause,
        call -> {
          Object target = call.receiver();
          String cause = ((Enum<?>) call.arg(0)).name();
          if (ready
              && target == player
              && !userPaused
              && !Boolean.TRUE.equals(reading.get())
              && (background || SystemClock.elapsedRealtime() < leavingUntil)
              && (lifecyclePause(cause)
                  || (cause.equals("BY_AUTOPLAY")
                      && target == departingPlayer
                      && Boolean.TRUE.equals(dispatchingLifecyclePause.get()))
                  || (Boolean.TRUE.equals(dispatchingLifecyclePause.get())
                      && cause.equals("BY_USER")
                      && target == departingPlayer))
              && Objects.equals(id, identity(target))) return null;
          String pausedId = target == player ? id : null;
          boolean autoPause = pausedId != null && cause.equals("BY_AUTOPLAY")
              && !background && !userPaused && !Boolean.TRUE.equals(reading.get());
          if (!autoPause) forgetPause(target);
          boolean sheetPause = pausedId != null && !background && !userPaused
              && !Boolean.TRUE.equals(reading.get())
              && (cause.equals("BY_DIALOG") || cause.equals("BY_DIALOG_WITH_SNAPSHOT")
                  || cause.equals("BY_NEWSFEED_OCCLUSION") || cause.equals("BY_FLYOUT"))
              && isPlaying();
          if (BuildConfig.DIAGNOSTICS && pausedId != null && !background)
            mod.trace("Foreground pause " + cause + ", internal=" + Boolean.TRUE.equals(reading.get()));
          boolean departed =
              target == departingPlayer && SystemClock.elapsedRealtime() < leavingUntil;
          if (target == player && !background && gesture.isCurrent(target)) {
            if (!Boolean.TRUE.equals(reading.get())) gesture.recordPause(cause, target);
            if (!Boolean.TRUE.equals(reading.get()) && gesture.keepPlaying(cause, call.arg(0)))
              return null;
          }
          if (cause.equals("BY_AUTOPLAY") && !Boolean.TRUE.equals(reading.get())
              && protectIncoming(target, call.arg(0))) return null;
          if (autoPause && holdAutoplay(target, pausedId, call.arg(0))) return null;
          Object result = call.proceed();
          if (Boolean.TRUE.equals(reading.get())) return result;
          main.post(
              () -> {
                if (cause.equals("BY_PAUSE_ALL_PLAYERS")) {
                  clearFeed();
                  gesture.clear();
                  heldPause.set(null);
                }
                if (autoPause) armAutoplay(target, pausedId);
                else if (target == player) autoId = null;
                if (cause.equals("BY_MANUAL_CLICK_PAUSE") || cause.equals("BY_AUDIO_FOCUS_LOSS_PAUSE")
                    || (cause.equals("BY_USER") && (target == player || swipeId != null)))
                  clearFeed();
                if (sheetPause && target == player && pausedId.equals(id) && !background
                    && !userPaused && (feedSurface() || cause.equals("BY_FLYOUT"))) {
                  mod.trace("Tracking viewer menu pause " + cause);
                  sheetId = pausedId;
                  sheetUntil = SystemClock.elapsedRealtime() + 120000;
                }
                if (departed
                    && target == departingPlayer
                    && (cause.equals("BY_AUTOPLAY") || lifecyclePause(cause))) {
                  recoverPause = true;
                  if (background) resumeDeparture();
                }
                if (target == player
                    && pausedId != null
                    && pausedId.equals(id)
                    && (cause.equals("BY_USER") || cause.equals("BY_MANUAL_CLICK_PAUSE"))) {
                  clearFeed();
                  userPaused = true;
                  transition();
                }
                queueScan();
              });
          return result;
        });
    mod.hookSafe(
        r.method("release"),
        call -> {
          Object target = call.receiver();
          forgetPause(target);
          String releaseReason = BuildConfig.DIAGNOSTICS ? String.valueOf(call.arg(0)) : null;
          String releasedId = target == player ? id : null;
          if (BuildConfig.DIAGNOSTICS && releasedId != null && background) {
            long age = backgroundSince == 0 ? -1 : SystemClock.elapsedRealtime() - backgroundSince;
            mod.trace("Background release after " + age + " ms, reason=" + releaseReason);
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            for (int i = 2; i < Math.min(stack.length, 10); i++)
              mod.trace(
                  "Release frame " + stack[i].getClassName() + "." + stack[i].getMethodName());
          }
          boolean recover =
              background
                  && !userPaused
                  && releasedId != null
                  && Boolean.TRUE.equals(invoke(playing, target));
          Object result = call.proceed();
          main.post(
              () -> {
                candidates.remove(target);
                if (target == player) {
                  mod.trace(
                      "Active player released ("
                          + releaseReason
                          + "), background="
                          + background
                          + ", skip pending="
                          + next.pending());
                  if (!next.pending()) {
                    select(null, null);
                    if (recover && background) {
                      releasedMedia = releasedId;
                      rebindUntil = SystemClock.elapsedRealtime() + 6500;
                      mod.trace("Waiting for background player rebind");
                    }
                  }
                }
                queueScan();
              });
          return result;
        });
    mod.hookSafe(
        Instrumentation.class.getDeclaredMethod("callActivityOnUserLeaving", Activity.class),
        call -> {
          if (ready) snapshotDeparture();
          return call.proceed();
        });
    mod.hookSafe(
        Instrumentation.class.getDeclaredMethod("callActivityOnPause", Activity.class),
        call -> {
          PowerManager power = context.getSystemService(PowerManager.class);
          if (ready && power != null && !power.isInteractive()) {
            snapshotDeparture();
            setBackground(true);
          }
          dispatchingLifecyclePause.set(true);
          try {
            return call.proceed();
          } finally {
            dispatchingLifecyclePause.remove();
          }
        });
    mod.hookSafe(
        Activity.class.getMethod("dispatchTouchEvent", MotionEvent.class),
        call -> {
          int action = ((MotionEvent) call.arg(0)).getActionMasked();
          feedTouch((MotionEvent) call.arg(0));
          gesture.onTouch((MotionEvent) call.arg(0));
          next.observeTouch((MotionEvent) call.arg(0));
          if (action == MotionEvent.ACTION_DOWN) {
            touchInProgress = true;
          }
          if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touchInProgress = false;
            touchSettlesAt = SystemClock.elapsedRealtime() + 180;
            queueScan();
          }
          return call.proceed();
        });
    mod.hookSafe(
        android.app.Dialog.class.getMethod("dismiss"),
        call -> {
          Object result = call.proceed();
          main.post(() -> {
            if (autoId != null && !background) {
              autoCovered = true;
              autoAfter = SystemClock.elapsedRealtime() + 180;
              queueScan();
            }
            if (sheetId != null && !background) {
              obscured = true;
              queueScan();
            }
          });
          return result;
        });
    callbacks =
        new Application.ActivityLifecycleCallbacks() {
          public void onActivityCreated(Activity a, Bundle b) {}

          public void onActivityStarted(Activity a) {
            started.add(a);
            foreground();
          }

          public void onActivityResumed(Activity a) {
            resumedActivity = a;
            started.add(a);
            foreground();
            queueScan();
          }

          public void onActivityPaused(Activity a) {
            if (resumedActivity == a) resumedActivity = null;
            touchInProgress = false;
            touchSettlesAt = 0;
            clearFeed();
            viewer.clear();
            next.cancelForegroundMove();
            gesture.clear();
          }

          public void onActivityStopped(Activity a) {
            started.remove(a);
            if (started.isEmpty() && !a.isChangingConfigurations())
              main.postDelayed(confirmLeave, 120);
          }

          public void onActivityDestroyed(Activity a) {
            if (resumedActivity == a) resumedActivity = null;
            started.remove(a);
          }

          public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        };
    ((Application) context).registerActivityLifecycleCallbacks(callbacks);
    noisy =
        new BroadcastReceiver() {
          public void onReceive(Context c, Intent i) {
            if (ready && isPlaying()) control(false);
          }
        };
    IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
    if (Build.VERSION.SDK_INT >= 33)
      context.registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED);
    else context.registerReceiver(noisy, filter);
  }

  static boolean lifecyclePause(String name) {
    switch (name) {
      case "BY_ANDROID":
      case "BY_NEWSFEED_ONPAUSE":
      case "BY_SHORT_FORM_VIDEO_ONPAUSE":
      case "BY_VIDEO_HOME_PAUSE":
      case "BY_SURFACE_ON_STOP":
      case "BY_PLAYER_ACTIVITY_MANAGER":
      case "BY_BACKGROUND_PLAY":
        return true;
      default:
        return false;
    }
  }

  final Runnable confirmLeave =
      () -> {
        if (ready && started.isEmpty()) setBackground(true);
      };

  void resumeDeparture() {
    if (!background
        || userPaused
        || player == null
        || departingPlayer != player
        || !Objects.equals(id, departingId)
        || !syncIdentity()) return;
    if (recoverPause && !isPlaying()) {
      recoverPause = false;
      mod.trace("Resumed playback after a departure pause");
      invoke(play, player, reason);
    }
    if (departingRate > 1f && Math.abs(speed() - departingRate) > 0.05f)
      invoke(speedSetter, player, departingRate);
    if (isPlaying()) departingPlayer = null;
  }

  void foreground() {
    if (next.pending()) {
      next.cancel();
      mod.trace("Foreground resumed during Reels handoff");
      queueScan();
    }
    departingPlayer = null;
    recoverPause = false;
    main.removeCallbacks(confirmLeave);
    leavingUntil = 0;
    setBackground(false);
  }

  void setBackground(boolean value) {
    if (value != background) {
      clearFeed();
      heldPause.set(null);
      background = value;
      backgroundSince = value ? SystemClock.elapsedRealtime() : 0;
      mod.trace("Background=" + value);
      if (value) resumeDeparture();
      transition();
    }
  }

  boolean applyBackgroundQuality() {
    return background
        && backgroundSince != 0
        && SystemClock.elapsedRealtime() - backgroundSince >= 1800
        && !next.pending();
  }

  void transition() {
    if (saver != null) saver.transition();
    if (quality != null) quality.transition();
  }

  void queueScan() {
    if (ready && !scanQueued) {
      scanQueued = true;
      main.postDelayed(
          () -> {
            scanQueued = false;
            if (ready) scan();
          },
          80);
    }
  }

  boolean foregroundGesture() {
    return !background && (touchInProgress || SystemClock.elapsedRealtime() < touchSettlesAt);
  }

  private boolean foregroundSettled() {
    return !background
        && resumedActivity != null
        && !foregroundGesture()
        && SystemClock.elapsedRealtime() >= leavingUntil;
  }

  private View boundView(Object player) {
    Candidate binding = candidates.get(player);
    return binding == null || binding.view == null ? null : binding.view.get();
  }

  private boolean otherActivity(View view) {
    Activity owner = activityOf(view);
    return resumedActivity != null && owner != null && resumedActivity != owner;
  }

  // A sheet can cover the entire video without removing it from the viewport.
  // Exclude covered views from selection, but require actual departure to stop the player.
  private boolean inViewport(View view, Rect bounds) {
    return view != null
        && view.isAttachedToWindow()
        && view.isShown()
        && view.getWindowVisibility() == View.VISIBLE
        && !otherActivity(view)
        && view.getGlobalVisibleRect(bounds);
  }

  private long visibleArea(View view, Rect bounds) {
    if (!inViewport(view, bounds)) return 0;
    if (foregroundSettled() && coveredByOpaqueSibling(view, bounds)) return 0;
    return (long) bounds.width() * bounds.height();
  }

  // A feed row can stay attached and report a visible rectangle under the viewer.
  // Require a full-page pager, not an arbitrary ancestor RecyclerView.
  private boolean viewerVisible(ViewGroup list) {
    Rect area = new Rect(), window = new Rect();
    if (!inViewport(list, area) || !list.hasWindowFocus()
        || !list.getRootView().getGlobalVisibleRect(window)) return false;
    return area.width() >= window.width() * 0.85 && area.height() >= window.height() * 0.7
        && area.contains(window.centerX(), window.centerY())
        && !coveredByOpaqueSibling(list, area);
  }

  // Compare branches at their common parent, including elevated fragment containers.
  private static boolean above(View front, View back) {
    if (front.getRootView() != back.getRootView()) return front.hasWindowFocus() && !back.hasWindowFocus();
    for (View a = front; a.getParent() instanceof ViewGroup; ) {
      ViewGroup parent = (ViewGroup) a.getParent();
      for (View b = back; b.getParent() instanceof ViewGroup; b = (View) b.getParent()) {
        if (b.getParent() != parent) continue;
        if (a == b) return false;
        return a.getZ() == b.getZ() ? parent.indexOfChild(a) > parent.indexOfChild(b)
            : a.getZ() > b.getZ();
      }
      a = parent;
    }
    return false;
  }

  private WeakReference<ViewGroup> viewer = new WeakReference<>(null);

  private ViewGroup frontViewer() {
    ViewGroup front = viewer.get();
    if (front != null && !viewerVisible(front)) front = null;
    for (Object target : new ArrayList<>(candidates.keySet())) {
      ViewGroup list = next.gesturePager(target);
      if (list == null || list == front || !viewerVisible(list)) continue;
      View page = ReelNext.pageIn(candidates.get(target), list);
      if (!ReelGesture.centered(list, page) || page.getHeight() < list.getHeight() * 0.9) continue;
      if (front == null || above(list, front)) front = list;
    }
    ViewGroup previous = viewer.get();
    if (front == null && previous != null && previous.isShown()
        && !previous.hasWindowFocus()) return null;
    if (front != viewer.get()) {
      viewer = new WeakReference<>(front);
      mod.trace("Foreground viewer=" + (front == null ? "none" : System.identityHashCode(front)));
    }
    return front;
  }

  private boolean behindViewer(Object target, ViewGroup front) {
    View view = boundView(target);
    return front != null && view != null && view.isAttachedToWindow()
        && ReelNext.pageIn(candidates.get(target), front) == null
        && (otherActivity(view) || above(front, view));
  }

  boolean canResumeViewer(Object target, ViewGroup list) {
    if (list == null || !foregroundSettled() || list != frontViewer() || userPaused
        || next.pending() || list.isLayoutRequested()
        || !ReelGesture.centered(list, ReelNext.pageIn(candidates.get(target), list))) return false;
    View v = boundView(target);
    if (v == null || !v.hasWindowFocus() || visibleArea(v, new Rect()) <= 0) return false;
    for (Object other : new ArrayList<>(candidates.keySet()))
      if (other != target && Boolean.TRUE.equals(invoke(playing, other))) return false;
    return true;
  }

  private boolean coveredByOpaqueSibling(View view, Rect videoBounds) {
    Rect cover = new Rect();
    for (View branch = view; branch.getParent() instanceof ViewGroup; ) {
      ViewGroup parent = (ViewGroup) branch.getParent();
      int index = parent.indexOfChild(branch);
      for (int i = index + 1; i < parent.getChildCount(); i++) {
        View sibling = parent.getChildAt(i);
        if (sibling.isShown()
            && sibling.getAlpha() == 1f
            && sibling.isOpaque()
            && sibling.getZ() >= branch.getZ()
            && sibling.getGlobalVisibleRect(cover)
            && cover.contains(videoBounds)) return true;
      }
      branch = parent;
    }
    return false;
  }

  private void pausePreviousSurface(Object incoming) {
    Object outgoing = player;
    if (outgoing == null || outgoing == incoming) return;
    View oldView = boundView(outgoing), newView = boundView(incoming);
    if (oldView == null || newView == null || visibleArea(newView, new Rect()) == 0) return;
    if (!differentViewer(outgoing, incoming, oldView, newView)) return;
    pauseLeavingPlayer(outgoing, "another viewer started");
  }

  private boolean differentViewer(Object outgoing, Object incoming, View oldView, View newView) {
    if (oldView == newView) return false;
    ViewGroup oldPager = next.gesturePager(outgoing);
    if (oldPager != null && oldPager == next.gesturePager(incoming))
      return visibleArea(oldView, new Rect()) == 0
          && ReelGesture.centered(oldPager, ReelNext.pageIn(candidates.get(incoming), oldPager));
    return oldView.getRootView() != newView.getRootView() || visibleArea(oldView, new Rect()) == 0;
  }

  private boolean pauseLeavingPlayer(Object old, String why) {
    if (!Boolean.TRUE.equals(invoke(playing, old))) return true;
    invoke(pause, old, exitReason);
    boolean stopped = !Boolean.TRUE.equals(invoke(playing, old));
    mod.trace("Foreground player exit " + why + ", stopped=" + stopped);
    return stopped;
  }

  // All recovery state belongs to the UI thread. Never infer a swipe from a pause alone.
  private String sheetId, swipeId, lastPlayingId;
  private long lastPlayingAt;

  private boolean feedSurface() {
    if (!next.showNavigation()) return true;
    View v = boundView(player);
    ViewGroup pager = next.gesturePager(player);
    return v != null && pager != null && v.getHeight() > 0
        && v.getHeight() < pager.getHeight() * 0.8;
  }
  private long sheetUntil, swipeUntil;
  private boolean obscured;
  private float feedX, feedY;
  private boolean reverseOnly;
  private String settledMedia;
  private int settledTop;
  private WeakReference<View> settledPage = new WeakReference<>(null);
  private WeakReference<ViewGroup> swipeList = new WeakReference<>(null);

  // Hold only the native autoplay decision. A genuine handoff must still stop the old audio.
  private static final class HeldPause {
    final Object target, cause;
    final String media;

    HeldPause(Object target, String media, Object cause) {
      this.target = target;
      this.media = media;
      this.cause = cause;
    }
  }

  private final java.util.concurrent.atomic.AtomicReference<HeldPause> heldPause =
      new java.util.concurrent.atomic.AtomicReference<>();

  private void forgetPause(Object target) {
    HeldPause held = heldPause.get();
    if (held != null && held.target == target) heldPause.compareAndSet(held, null);
  }

  private boolean onCurrentPage(Object target) {
    ViewGroup list = next.gesturePager(target);
    View view = boundView(target);
    Rect bounds = new Rect();
    if (!inViewport(view, bounds)) return false;
    if (list == null) return false;
    boolean covered = target == player && viewer.get() == list && !view.hasWindowFocus();
    if (!covered && list != frontViewer()) return false;
    View page = ReelNext.pageIn(candidates.get(target), list);
    return ReelGesture.centered(list, page)
        && (long) bounds.width() * bounds.height() * 2 >= (long) view.getWidth() * view.getHeight();
  }

  private boolean holdAutoplay(Object target, String media, Object cause) {
    if (!ready || background || userPaused || target != player || next.pending()
        || SystemClock.elapsedRealtime() < leavingUntil || touchInProgress) return false;
    boolean ui = Looper.myLooper() == Looper.getMainLooper();
    if (ui && (resumedActivity == null || !onCurrentPage(target) || !syncIdentity())) return false;
    HeldPause held = new HeldPause(target, media, cause);
    heldPause.set(held);
    // Never traverse Android views on a player thread.
    if (!main.post(() -> {
      if (heldPause.get() != held) return;
      checkHeldPause(null);
      if (heldPause.get() == held) {
        autoId = null;
        mod.trace("Prevented autoplay pause on current page");
        queueScan();
      }
    })) {
      heldPause.compareAndSet(held, null);
      return false;
    }
    return true;
  }

  private void checkHeldPause(Object incoming) {
    HeldPause held = heldPause.get();
    if (held == null || Looper.myLooper() != Looper.getMainLooper()) return;
    if (!ready || background || userPaused || !held.media.equals(identity(held.target))) {
      heldPause.compareAndSet(held, null);
      return;
    }
    if (held.target == player && (resumedActivity == null || SystemClock.elapsedRealtime() < leavingUntil))
      return;
    if (held.target != player && (incoming == null || incoming == held.target)
        && swipeId != null && SystemClock.elapsedRealtime() < swipeUntil
        && onCurrentPage(held.target)) return;
    if (held.target == player && onCurrentPage(held.target)
        && (incoming == null || incoming == held.target || !onCurrentPage(incoming))) return;
    if (heldPause.compareAndSet(held, null) && Boolean.TRUE.equals(invoke(playing, held.target))) {
      mod.trace("Released autoplay pause on page exit");
      invoke(pause, held.target, held.cause);
    }
  }

  // Facebook can send BY_AUTOPLAY after the incoming page has already won selection.
  // Follow the actual view, including feed viewers that report a Reels origin.
  private String autoId;
  private long autoAfter, autoUntil, lastRetry;
  private boolean autoCovered;

  private void armAutoplay(Object target, String media) {
    long now = SystemClock.elapsedRealtime();
    if (target != player || !media.equals(id) || background || userPaused
        || next.pending() || now < leavingUntil || (lastRetry != 0 && now - lastRetry < 1800)) return;
    autoId = media;
    autoAfter = now + 300;
    autoUntil = now + 2600;
    autoCovered = false;
    main.postDelayed(this::queueScan, 250);
    mod.trace("Watching external autoplay pause");
  }

  private boolean recoverAutoplay(long now, boolean active) {
    if (autoId == null) return false;
    if (now > autoUntil || userPaused || !autoId.equals(id) || !syncIdentity()
        || (active && now >= autoAfter)) {
      autoId = null;
      return false;
    }
    View view = boundView(player);
    if (view == null || !view.isAttachedToWindow() || otherActivity(view)) return false;
    Rect bounds = new Rect();
    if (!view.hasWindowFocus() || (inViewport(view, bounds) && coveredByOpaqueSibling(view, bounds))) {
      if (!autoCovered) autoUntil = now + 120000;
      autoCovered = true;
      autoAfter = now + 180;
      return true;
    }
    if (now < autoAfter) {
      queueScan();
      return true;
    }
    ViewGroup list = next.gesturePager(player);
    if (list != null) {
      View page = ReelNext.pageIn(candidates.get(player), list);
      if (!ReelGesture.centered(list, page) || list.isLayoutRequested()
          || Math.abs(page.getY()) > list.getHeight() * 0.08) return true;
    } else return false;
    long area = visibleArea(view, bounds);
    if (area <= 0 || area < (long) view.getWidth() * view.getHeight() / 2
        || !Boolean.FALSE.equals(invoke(playing, player))
        || (duration() > 0 && position() >= duration() - 350)) return true;
    if (!canResumeViewer(player, list)) return false;
    clearFeed();
    lastRetry = now;
    mod.trace("Retrying visible player after external autoplay pause");
    invoke(play, player, reason);
    queueScan();
    return true;
  }

  private void clearFeed() {
    autoId = null;
    lastPlayingId = sheetId = swipeId = null;
    obscured = false;
    swipeUntil = 0;
    swipeList.clear();
  }

  private void feedTouch(MotionEvent event) {
    if (background || !ready) return;
    int action = event.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      swipeId = null;
      swipeUntil = 0;
      settledPage.clear();
      settledMedia = null;
      if (player == null || userPaused || next.pending() || !syncIdentity()) return;
      boolean menu = id.equals(sheetId) && SystemClock.elapsedRealtime() < sheetUntil;
      if (!isPlaying() && !menu && !id.equals(autoId)) return;
      reverseOnly = !menu && !feedSurface();
      ViewGroup list = next.gesturePager(player);
      if (list == null || list != frontViewer()
          || !ReelGesture.centered(list, ReelNext.pageIn(candidates.get(player), list))) return;
      swipeList = new WeakReference<>(list);
      swipeId = id;
      feedX = event.getRawX();
      feedY = event.getRawY();
    } else if (action == MotionEvent.ACTION_CANCEL) {
      swipeId = null;
    } else if (action == MotionEvent.ACTION_UP && swipeId != null) {
      float dy = Math.abs(event.getRawY() - feedY);
      if ((!reverseOnly || event.getRawY() > feedY) && dy > Math.abs(event.getRawX() - feedX)
          && dy > 2 * android.view.ViewConfiguration.get(context).getScaledTouchSlop())
        swipeUntil = SystemClock.elapsedRealtime() + 2200;
      else swipeId = null;
    }
  }

  // The native pause can arrive before scan() selects the incoming player.
  // Never suppress the outgoing pause or inspect views on a decoder thread.
  private boolean protectIncoming(Object target, Object autoReason) {
    if (Looper.myLooper() != Looper.getMainLooper() || !ready || background || userPaused
        || target == player || heldPause.get() != null || touchInProgress || resumedActivity == null || next.pending() || swipeId == null
        || SystemClock.elapsedRealtime() >= swipeUntil || SystemClock.elapsedRealtime() < leavingUntil)
      return false;
    ViewGroup list = swipeList.get();
    View view = boundView(target);
    if (list == null || list.isLayoutRequested() || view == null || !view.hasWindowFocus()) return false;
    View page = ReelNext.pageIn(candidates.get(target), list);
    if (!ReelGesture.centered(list, page) || page.getHeight() < 0.9 * list.getHeight()
        || Math.abs(page.getY() - list.getPaddingTop()) > list.getHeight() * 0.08
        || visibleArea(view, new Rect()) * 2 < (long) view.getWidth() * view.getHeight()) return false;
    String media = identity(target);
    if (media == null || media.isEmpty() || media.equals(swipeId)
        || !Boolean.TRUE.equals(invoke(playing, target))) return false;
    for (Object other : new ArrayList<>(candidates.keySet()))
      if (other != target && Boolean.TRUE.equals(invoke(playing, other))) return false;

    if (!onCurrentPage(target)) return false;
    if (!heldPause.compareAndSet(null, new HeldPause(target, media, autoReason))) return false;
    mod.trace("Held incoming autoplay pause after viewer swipe");
    queueScan();
    return true;
  }

  private void recoverFeed(long now) {
    if (userPaused || background || next.pending() || resumedActivity == null) return;
    boolean swipe = swipeId != null && now < swipeUntil;
    boolean sheet = sheetId != null && obscured && now < sheetUntil;
    if (!swipe && !sheet) return;
    ViewGroup list = swipe ? swipeList.get() : next.gesturePager(player);
    if (list == null || list != frontViewer()) return;
    Object best = null;
    long largest = 0;
    Rect bounds = new Rect();
    for (Object target : new ArrayList<>(candidates.keySet())) {
      View view = boundView(target);
      if (view == null || !view.hasWindowFocus()) continue;
      long area = visibleArea(view, bounds);
      if (area <= largest || area < (long) view.getWidth() * view.getHeight() / 2) continue;
      String media = identity(target);
      if (media == null || media.isEmpty()) continue;
      boolean same = sheet && sheetId.equals(media) && target == player;
      // During a swipe even the original page must win the viewport again.
      if (swipe) {
        if (list == null || list.isLayoutRequested()) return;
        View page = ReelNext.pageIn(candidates.get(target), list);
        if (!ReelGesture.centered(list, page)) continue;
        if (page.getHeight() >= 0.9 * list.getHeight()
            && Math.abs(page.getY() - list.getPaddingTop()) > list.getHeight() * 0.08) continue;
        if (swipeId.equals(media) && !same) continue;
      } else if (!same) continue;
      if (!Boolean.FALSE.equals(invoke(playing, target))) continue;
      best = target;
      largest = area;
    }
    if (best == null) {
      settledPage.clear();
      return;
    }
    String media = identity(best);
    if (media == null) return;
    if (swipe) {
      View page = ReelNext.pageIn(candidates.get(best), list);
      if (page == null) return;
      int top = Math.round(page.getY());
      if (page != settledPage.get() || !media.equals(settledMedia) || Math.abs(top - settledTop) > 2) {
        settledMedia = media;
        settledPage = new WeakReference<>(page);
        settledTop = top;
        queueScan();
        return;
      }
    }
    if (!canResumeViewer(best, list)) return;
    long length = durationOf(best);
    Object offset = invoke(position, best);
    if (length > 0 && offset instanceof Number && ((Number) offset).longValue() >= length - 350) {
      clearFeed();
      return;
    }
    if (!media.equals(identity(best)) || !Boolean.FALSE.equals(invoke(playing, best))) return;
    mod.trace("Feed recovery after " + (Objects.equals(sheetId, media) ? "sheet" : "swipe")
        + " player=" + System.identityHashCode(best) + " pager=" + System.identityHashCode(list));
    clearFeed();
    invoke(play, best, reason);
    queueScan();
  }

  void scan() {
    checkHeldPause(null);
    if (foregroundGesture()) {
      if (!touchInProgress) queueScan();
      return;
    }
    if (next.pending()) {
      try {
        next.checkHandoff();
      } catch (RuntimeException e) {
        next.finishTimeout();
        mod.trace("Reels layout failed: " + e.getClass().getSimpleName());
      }
      if (next.pending()) queueScan();
      return;
    }
    if (recoverReleasedPlayer()) return;
    Object best = null;
    String bestId = null;
    long bestArea = -1, newest = -1;
    Rect bounds = new Rect();
    boolean checkForeground = foregroundSettled();
    if (checkForeground && player != null) {
      View currentView = boundView(player);
      long now = SystemClock.elapsedRealtime();
      if (currentView != null && !otherActivity(currentView) && currentView.isAttachedToWindow()
          && (!currentView.hasWindowFocus()
              || (inViewport(currentView, bounds) && coveredByOpaqueSibling(currentView, bounds)))
          && !userPaused && (sheetId != null || feedSurface()) && (sheetId != null || isPlaying()
              || (now - lastPlayingAt < 900 && Objects.equals(lastPlayingId, id)))) {
        if (sheetId == null) {
          sheetId = id;
          sheetUntil = now + 120000;
        }
        obscured = true;
      }
      if (currentView != null
          && !otherActivity(currentView)
          && currentView.isAttachedToWindow()
          && !currentView.hasWindowFocus()) {
        if (autoId != null) recoverAutoplay(now, false);
        hiddenSince = 0;
        if (bridge != null && syncIdentity()) publish();
        return;
      } else if (currentView != null && !inViewport(currentView, bounds)) {
        if (hiddenSince == 0) hiddenSince = now;
        if ((otherActivity(currentView) || now - hiddenSince >= 450)
            && pauseLeavingPlayer(player, "viewer left the foreground")) select(null, null);
      } else {
        hiddenSince = 0;
      }
    }
    ViewGroup front = checkForeground ? frontViewer() : null;
    Candidate active = candidates.get(player);
    View activeView = boundView(player);
    boolean bestNewSurface = false;
    for (Map.Entry<Object, Candidate> entry : new ArrayList<>(candidates.entrySet())) {
      Object target = entry.getKey();
      Candidate c = entry.getValue();
      if (target == null) continue;
      View bound = c.view == null ? null : c.view.get();
      if (target != player && bound != null && !bound.isAttachedToWindow()) continue;
      if (!Boolean.TRUE.equals(invoke(playing, target))) continue;
      if (behindViewer(target, front)) {
        pauseLeavingPlayer(target, "behind foreground viewer");
        continue;
      }
      String media = identity(target);
      if (media == null || media.isEmpty()) continue;
      long area = background ? 0 : visibleArea(bound, bounds);
      if (checkForeground && area == 0) continue;
      // Keep the active session on a partially dragged page until another page is clearly dominant.
      if (target == player && area > 0) area += area / 5;
      boolean newSurface =
          checkForeground
              && area > 0
              && target != player
              && active != null
              && activeView != null
              && c.lastPlay > active.lastPlay
              && differentViewer(player, target, activeView, bound);
      if (best == null
          || (newSurface && !bestNewSurface)
          || (newSurface == bestNewSurface
              && (area > bestArea
                  || (area == bestArea
                      && (c.lastPlay > newest || (c.lastPlay == newest && player == target)))))) {
        best = target;
        bestId = media;
        bestArea = area;
        newest = c.lastPlay;
        bestNewSurface = newSurface;
      }
    }
    if (checkForeground) {
      long now = SystemClock.elapsedRealtime();
      if (now >= sheetUntil) {
        sheetId = null;
        obscured = false;
      }
      if (best != null) {
        lastPlayingId = bestId;
        lastPlayingAt = now;
        if (obscured || !Objects.equals(sheetId, bestId)) {
          sheetId = null;
          obscured = false;
        }
      }
      // A watch on the outgoing player lasts longer than the entire swipe window.
      // Never let it block the newly centered page, in either direction.
      boolean moved = false;
      ViewGroup swipePager = swipeList.get();
      if (swipeId != null && now < swipeUntil && swipePager != null) {
        moved = !swipeId.equals(id)
            || !ReelGesture.centered(swipePager, ReelNext.pageIn(candidates.get(player), swipePager));
      }
      boolean watching = !moved && recoverAutoplay(now, best != null);
      if (best == null) {
        if (!watching && !isPlaying()) recoverFeed(now);
      }
      if (swipeId != null && now < swipeUntil) queueScan();
      else if (swipeId != null && swipeUntil != 0) {
        swipeId = null;
        swipeList.clear();
        settledPage.clear();
      }
    }
    if (best != null) {
      if (checkForeground && bestArea > 0) pausePreviousSurface(best);
      select(best, bestId);
      missingSince = 0;
    } else if (player != null) {
      String current = identity(player);
      Candidate c = candidates.get(player);
      View view = c == null || c.view == null ? null : c.view.get();
      if (id.equals(current) && (userPaused || background || view != null && view.isShown()))
        missingSince = 0;
      else if (missingSince == 0) missingSince = SystemClock.elapsedRealtime();
      else if (SystemClock.elapsedRealtime() - missingSince > 2000) select(null, null);
    }
    if (player != null && syncIdentity()) {
      if (metadata != null) metadata.refresh(player, id);
      if (bridge != null) {
        bridge.ensure();
        publish();
      }
    }
  }

  final Runnable endHandoff =
      () -> {
        if (player == null && bridge != null && !next.pending() && releasedMedia == null)
          bridge.stop();
      };

  void select(Object target, String media) {
    if (target != null && target != player) checkHeldPause(target);
    if (BuildConfig.DIAGNOSTICS && target != null && target != player && !background
        && Looper.myLooper() == Looper.getMainLooper())
      mod.trace("Select player=" + System.identityHashCode(target)
          + " pager=" + System.identityHashCode(next.gesturePager(target)));
    next.selectedInForeground(target, media);
    if (player == target && Objects.equals(id, media)) return;
    mod.trace(
        target == null ? "Cleared active player" : "Selected player, background=" + background);
    autoId = null;
    lastRetry = 0;
    id = media;
    player = target;
    userPaused = false;
    missingSince = 0;
    hiddenSince = 0;
    if (background) transition();
    main.removeCallbacks(endHandoff);
    if (player == null && bridge != null) {
      bridge.handoff();
      main.postDelayed(endHandoff, 1200);
    }
  }

  final Runnable monitor =
      new Runnable() {
        public void run() {
          if (!ready) return;
          try {
            scan();
            if (saver != null) saver.refresh();
            if (quality != null) quality.refresh();
          } catch (RuntimeException e) {
            mod.failureOnce("monitor", FacebookModule.reason(e));
          } finally {
            if (ready) main.postDelayed(this, background ? 1000 : 500);
          }
        }
      };

  void startMonitoring() {
    main.post(monitor);
  }

  void rollback() {
    ready = false;
    main.removeCallbacks(monitor);
    main.removeCallbacks(endHandoff);
    main.removeCallbacks(confirmLeave);
    if (callbacks != null) ((Application) context).unregisterActivityLifecycleCallbacks(callbacks);
    if (noisy != null)
      try {
        context.unregisterReceiver(noisy);
      } catch (IllegalArgumentException ignored) {
      }
    if (bridge != null) bridge.stop();
  }

  Object invoke(Method method, Object target, Object... args) {
    if (method == null || target == null) return null;
    Boolean prior = reading.get();
    reading.set(true);
    try {
      return method.invoke(target, args);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      return null;
    } finally {
      if (prior == null) reading.remove();
      else reading.set(prior);
    }
  }

  String identity(Object p) {
    Object value = invoke(params, p);
    try {
      return value == null ? null : Reflect.string(videoId.get(value));
    } catch (IllegalAccessException e) {
      return null;
    }
  }

  boolean syncIdentity() {
    return id != null && id.equals(identity(player));
  }

  boolean isPlaying() {
    return Boolean.TRUE.equals(invoke(playing, player));
  }

  void control(boolean start) {
    if (!start && releasedMedia != null) {
      clearRebind();
      endHandoff.run();
    }
    if (!syncIdentity()) return;
    next.cancel();
    gesture.clear();
    clearFeed();
    userPaused = !start;
    mod.trace(start ? "Media control play" : "Media control pause");
    invoke(start ? play : pause, player, reason);
    transition();
    publish();
  }

  void seekTo(long target) {
    long duration = duration();
    if (seek != null && syncIdentity() && duration > 0) {
      invoke(
          seek,
          player,
          reason,
          (int) Math.max(0, Math.min(Math.min(duration, Integer.MAX_VALUE), target)));
      publish();
    }
  }

  void skipNext() {
    next.move(true);
  }

  void skipPrevious() {
    next.move(false);
  }

  long position() {
    Object n = invoke(position, player);
    return n instanceof Number ? ((Number) n).longValue() : 0;
  }

  float speed() {
    Object n = invoke(speed, player);
    return n instanceof Number ? ((Number) n).floatValue() : 1f;
  }

  long duration() {
    return durationOf(player);
  }

  private long durationOf(Object target) {
    Object value = invoke(params, target);
    try {
      return value == null ? 0 : durationField.getInt(value);
    } catch (IllegalAccessException e) {
      return 0;
    }
  }

  Activity activityOf(View v) {
    Context c = v == null ? null : v.getContext();
    while (c instanceof ContextWrapper) {
      if (c instanceof Activity) return (Activity) c;
      Context base = ((ContextWrapper) c).getBaseContext();
      if (c == base) break;
      c = base;
    }
    return null;
  }

  void publish() {
    if (bridge != null) bridge.update();
  }
}
