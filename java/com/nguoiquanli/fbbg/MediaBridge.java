package com.nguoiquanli.fbbg;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.Bitmap;
import android.media.*;
import android.media.session.*;
import android.os.*;
import java.lang.reflect.*;
import java.util.UUID;

/**
 * Uses Facebook's declared non-exported mediaPlayback service. No manifest patch or external IPC.
 */
final class MediaBridge {
  static final String CHANNEL = "lsposed_fb_media_v1";
  static final int NOTIFICATION = 90431;
  final String action = "com.nguoiquanli.fbbg." + UUID.randomUUID();
  final FacebookModule mod;
  final Playback playback;
  final Context context;
  final Class<?> serviceClass;
  Service service;
  MediaSession session;
  boolean requested, nativeOwner;
  long requestedAt, retryAt;
  String lastMetadata = "", lastNotification = "", sessionTarget = "";
  final Reflect plan;
  NativeCover coverLoader;
  int rewindIcon = android.R.drawable.ic_media_rew, forwardIcon = android.R.drawable.ic_media_ff;
  final Artwork artwork =
      new Artwork(
          () -> {
            lastMetadata = "";
            update();
          });
  final Handler main = new Handler(Looper.getMainLooper());

  MediaBridge(FacebookModule mod, Playback p, Reflect r) throws Exception {
    this.mod = mod;
    plan = r;
    if (r.plan.containsKey("coverFetch")) {
      try {
        coverLoader = new NativeCover(r);
      } catch (Exception e) {
        mod.failureOnce("cover_loader", FacebookModule.reason(e));
      }
    }
    playback = p;
    context = p.context;
    serviceClass = Class.forName(Resolver.SERVICE, false, r.loader);
    ServiceInfo info =
        context.getPackageManager().getServiceInfo(new ComponentName(context, serviceClass), 0);
    if (info.exported
        || (info.getForegroundServiceType() & 2) == 0
        || !context.getApplicationInfo().processName.equals(info.processName))
      throw new IllegalStateException("Native media service manifest incompatible");
    mod.hookSafe(
        inherited(serviceClass, "onStartCommand", Intent.class, int.class, int.class),
        c -> {
          if (!serviceClass.isInstance(c.receiver())) return c.proceed();
          Intent intent = (Intent) c.arg(0);
          if (intent != null
              && action.equals(intent.getAction())
              && !nativeOwner
              && (requested || available() || intent.getStringExtra("command") == null)) {
            service = (Service) c.receiver();
            nativeOwner = false;
            String command = intent.getStringExtra("command");
            if (command != null) {
              switch (command) {
                case "toggle":
                  playback.control(!playback.isPlaying());
                  break;
                case "back":
                  playback.seekTo(playback.position() - 10000);
                  break;
                case "next":
                  playback.seekTo(playback.position() + 10000);
                  break;
                case "previous":
                  playback.skipPrevious();
                  break;
                case "skip":
                  playback.skipNext();
                  break;
                case "stop":
                  playback.control(false);
                  break;
              }
            }
            try {
              start();
              if (playback.player == null && command == null) main.post(playback.endHandoff);
              return Service.START_NOT_STICKY;
            } catch (Exception e) {
              dispose(false);
              requested = false;
              ((Service) c.receiver()).stopSelf();
              mod.failureOnce(
                  "foreground_service_error", "Thông báo phát: " + FacebookModule.reason(e));
              retryAt = SystemClock.elapsedRealtime() + 5000;
              return Service.START_NOT_STICKY;
            }
          }
          if (intent != null && action.equals(intent.getAction())) return Service.START_NOT_STICKY;
          dispose(true);
          nativeOwner = true;
          requested = false;
          Object result = c.proceed();
          retryAt = SystemClock.elapsedRealtime() + 1000;
          return result;
        });
    mod.hookSafe(
        inherited(serviceClass, "onDestroy"),
        c -> {
          if (serviceClass.isInstance(c.receiver())) {
            boolean owned = service == c.receiver();
            dispose(false);
            requested = false;
            nativeOwner = false;
            if (owned) retryAt = SystemClock.elapsedRealtime() + 1000;
          }
          return c.proceed();
        });
  }

  static Method inherited(Class<?> c, String n, Class<?>... p) throws Exception {
    for (; c != null; c = c.getSuperclass())
      try {
        Method m = c.getDeclaredMethod(n, p);
        m.setAccessible(true);
        return m;
      } catch (NoSuchMethodException ignored) {
      }
    throw new NoSuchMethodException(n);
  }

  boolean available() {
    return session != null && service != null;
  }

  void ensure() {
    if (nativeOwner
        || available()
        || requested
        || playback.player == null
        || SystemClock.elapsedRealtime() < retryAt) return;
    requested = true;
    requestedAt = SystemClock.elapsedRealtime();
    try {
      context.startForegroundService(
          new Intent().setComponent(new ComponentName(context, serviceClass)).setAction(action));
      main.postDelayed(
          () -> {
            if (requested && !available() && SystemClock.elapsedRealtime() - requestedAt >= 5000) {
              requested = false;
              retryAt = SystemClock.elapsedRealtime() + 5000;
              mod.failureOnce(
                  "service_timeout", "Không bật phát nền: dịch vụ thông báo không phản hồi");
            }
          },
          5500);
    } catch (RuntimeException e) {
      requested = false;
      retryAt = SystemClock.elapsedRealtime() + 5000;
      mod.failureOnce("service_start_blocked", "Không bật dịch vụ: " + FacebookModule.reason(e));
    }
  }

  void loadIcons() {
    if (!plan.plan.containsKey("iconResource") || service == null) return;
    try {
      Object factory =
          plan.method("iconFactory").invoke(null, plan.field("iconProvider").get(service));
      Method resource = plan.method("iconResource");
      Object size = plan.field("iconSize").get(null), style = plan.field("iconStyle").get(null);
      int back =
          (Integer)
              resource.invoke(factory, context, plan.field("iconBack").get(null), size, style);
      int forward =
          (Integer)
              resource.invoke(factory, context, plan.field("iconForward").get(null), size, style);
      if (back != 0
          && forward != 0
          && context.getDrawable(back) != null
          && context.getDrawable(forward) != null) {
        rewindIcon = back;
        forwardIcon = forward;
      }
    } catch (Exception e) {
      mod.failureOnce("seek_icons", "Biểu tượng tua: " + FacebookModule.reason(e));
    }
  }

  void start() {
    if (session == null) {
      loadIcons();
      NotificationManager nm =
          (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
      NotificationChannel c =
          new NotificationChannel(
              CHANNEL, "Facebook Background Playback", NotificationManager.IMPORTANCE_LOW);
      c.setShowBadge(false);
      nm.createNotificationChannel(c);
      session = new MediaSession(context, "Facebook Background Playback");
      session.setFlags(
          MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
      session.setCallback(
          new MediaSession.Callback() {
            public void onPlay() {
              playback.control(true);
            }

            public void onPause() {
              playback.control(false);
            }

            public void onStop() {
              playback.control(false);
            }

            public void onSeekTo(long t) {
              playback.seekTo(t);
            }

            public void onRewind() {
              playback.seekTo(playback.position() - 10000);
            }

            public void onFastForward() {
              playback.seekTo(playback.position() + 10000);
            }

            public void onSkipToPrevious() {
              playback.skipPrevious();
            }

            public void onSkipToNext() {
              playback.skipNext();
            }

            public void onCustomAction(String action, Bundle extras) {
              if ("fbbg.back".equals(action)) onRewind();
              else if ("fbbg.forward".equals(action)) onFastForward();
              else if ("fbbg.previous".equals(action)) playback.skipPrevious();
              else if ("fbbg.skip".equals(action)) playback.skipNext();
            }
          },
          main);
      session.setActive(true);
    }
    if (service == null || session == null) return;
    service.startForeground(NOTIFICATION, notification());
    android.util.Log.i(FacebookModule.TAG, "media session started");
    update();
  }

  void handoff() {
    if (session != null)
      session.setPlaybackState(
          new PlaybackState.Builder()
              .setState(PlaybackState.STATE_BUFFERING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0)
              .build());
  }

  void update() {
    if (session == null) return;
    if (!playback.syncIdentity()) return;
    boolean playing = playback.isPlaying();
    long actions =
        PlaybackState.ACTION_PLAY
            | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_STOP;
    if (playback.seek != null && playback.position != null)
      actions |=
          PlaybackState.ACTION_SEEK_TO
              | PlaybackState.ACTION_REWIND
              | PlaybackState.ACTION_FAST_FORWARD;
    PlaybackState.Builder state = new PlaybackState.Builder().setActions(actions);
    // Legacy SystemUI fills inner left/right, then outer left/right. Distinct
    // rewind and forward icons belong next to Play; video navigation stays outside.
    if (playback.seek != null && playback.position != null) {
      state.addCustomAction("fbbg.back", "−10 giây", rewindIcon);
      state.addCustomAction("fbbg.forward", "+10 giây", forwardIcon);
    }
    if (playback.next.available()) {
      state.addCustomAction("fbbg.previous", "Video trước", android.R.drawable.ic_media_previous);
      state.addCustomAction("fbbg.skip", "Video kế tiếp", android.R.drawable.ic_media_next);
    }
    session.setPlaybackState(
        state
            .setState(
                playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                playback.position(),
                playing ? playback.speed() : 0,
                SystemClock.elapsedRealtime())
            .build());
    Metadata.Item item = playback.metadata == null ? null : playback.metadata.get(playback.id);
    String title = item == null || item.title == null ? "Facebook video" : item.title,
        author = item == null || item.author == null ? "Facebook" : item.author;
    long duration = playback.duration();
    Metadata.Item source = playback.metadata == null ? null : playback.metadata.get(playback.id);
    Playback.Candidate candidate = playback.candidates.get(playback.player);
    android.view.View sourceView =
        candidate == null || candidate.view == null ? null : candidate.view.get();
    Activity owner = playback.activityOf(sourceView);
    if (owner != null && !owner.isFinishing() && !owner.isDestroyed()) {
      String target = owner.getClass().getName();
      if (!target.equals(sessionTarget)) {
        Intent launch =
            new Intent(context, owner.getClass())
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(
            PendingIntent.getActivity(
                context,
                7,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        sessionTarget = target;
        android.util.Log.i(FacebookModule.TAG, "session target=viewer");
      }
    }
    boolean nativeCover =
        playback.metadata != null && playback.id.equals(playback.metadata.coverMedia);
    String url = nativeCover ? playback.metadata.coverUrl : source == null ? null : source.artUrl;
    Bitmap actualArt =
        artwork.get(
            playback.id,
            url,
            source == null ? -1 : source.artArea,
            nativeCover ? 100 : source == null ? -1 : source.artGetter,
            nativeCover ? coverLoader : null,
            service,
            nativeCover ? playback.metadata.coverRequest : null,
            source == null ? null : source.artUrl);
    String signature =
        playback.id
            + "\n"
            + title
            + "\n"
            + author
            + "\n"
            + duration
            + "\n"
            + (actualArt == null ? "fallback" : System.identityHashCode(actualArt));
    if (!signature.equals(lastMetadata)) {
      lastMetadata = signature;
      MediaMetadata.Builder b =
          new MediaMetadata.Builder()
              .putString(MediaMetadata.METADATA_KEY_TITLE, title)
              .putString(MediaMetadata.METADATA_KEY_ARTIST, author);
      if (playback.id != null) b.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, playback.id);
      if (duration > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, duration);
      Bitmap picture = actualArt;
      if (picture != null)
        b.putBitmap(MediaMetadata.METADATA_KEY_ART, picture)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, picture);
      session.setMetadata(b.build());
    }
    String notificationKey = lastMetadata + "|" + playing + "|" + playback.next.available();
    if (service != null && !notificationKey.equals(lastNotification)) {
      lastNotification = notificationKey;
      ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE))
          .notify(NOTIFICATION, notification());
    }
  }

  Notification notification() {
    MediaMetadata meta = session == null ? null : session.getController().getMetadata();
    Notification.Builder b =
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(
                meta == null ? "Facebook video" : meta.getString(MediaMetadata.METADATA_KEY_TITLE))
            .setContentText(
                meta == null ? "Facebook" : meta.getString(MediaMetadata.METADATA_KEY_ARTIST))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(playback.isPlaying());
    Bitmap picture = meta == null ? null : meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
    if (picture != null) b.setLargeIcon(picture);
    b.setColor(0xff1877f2).setColorized(true);
    if (session != null) {
      boolean hasNavigation = playback.next.available();
      if (hasNavigation)
        b.addAction(
            new Notification.Action.Builder(
                    android.R.drawable.ic_media_previous, "Video trước", command("previous", 6))
                .build());
      if (playback.seek != null)
        b.addAction(
            new Notification.Action.Builder(rewindIcon, "−10 giây", command("back", 1)).build());
      b.addAction(
          new Notification.Action.Builder(
                  playback.isPlaying()
                      ? android.R.drawable.ic_media_pause
                      : android.R.drawable.ic_media_play,
                  playback.isPlaying() ? "Tạm dừng" : "Phát",
                  command("toggle", 2))
              .build());
      if (playback.seek != null)
        b.addAction(
            new Notification.Action.Builder(forwardIcon, "+10 giây", command("next", 3)).build());
      if (hasNavigation)
        b.addAction(
            new Notification.Action.Builder(
                    android.R.drawable.ic_media_next, "Video kế tiếp", command("skip", 5))
                .build());
      b.setStyle(
          new Notification.MediaStyle()
              .setMediaSession(session.getSessionToken())
              .setShowActionsInCompactView(
                  playback.seek != null
                      ? (hasNavigation ? new int[] {1, 2, 3} : new int[] {0, 1, 2})
                      : (hasNavigation ? new int[] {0, 1, 2} : new int[] {0})));
      PendingIntent activity = session.getController().getSessionActivity();
      if (activity != null) b.setContentIntent(activity);
    }
    return b.build();
  }

  PendingIntent command(String name, int code) {
    return PendingIntent.getService(
        context,
        code,
        new Intent()
            .setComponent(new ComponentName(context, serviceClass))
            .setAction(action)
            .putExtra("command", name),
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  void stop() {
    Service old = service;
    if (session != null) android.util.Log.i(FacebookModule.TAG, "media session stopped");
    dispose(true);
    requested = false;
    if (old != null && !nativeOwner) old.stopSelf();
  }

  void dispose(boolean remove) {
    artwork.reset();
    if (session != null) {
      session.setActive(false);
      session.release();
      session = null;
    }
    if (service != null && remove) service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
    service = null;
    lastMetadata = "";
    lastNotification = "";
    sessionTarget = "";
  }
}
