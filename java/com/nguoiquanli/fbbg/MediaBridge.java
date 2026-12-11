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
  final Bitmap fallbackCover = makeCover();
  String nativeArtId;
  Bitmap nativeArt;
  NativeCover coverLoader;
  int rewindIcon = android.R.drawable.ic_media_rew, forwardIcon = android.R.drawable.ic_media_ff;
  final Artwork artwork =
      new Artwork(
          () -> {
            lastMetadata = "";
            update();
          });
  final Handler main = new Handler(Looper.getMainLooper());

  final VideoFrame frames = new VideoFrame(main);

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
        MediaSession.class.getMethod("setMetadata", MediaMetadata.class),
        call -> {
          Object result = call.proceed();
          if (call.receiver() != session && call.arg(0) instanceof MediaMetadata) {
            MediaMetadata metadata = (MediaMetadata) call.arg(0);
            String id = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
            Bitmap art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (art == null) art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            final Bitmap cover = art;
            if (id != null && cover != null)
              main.post(
                  () -> {
                    nativeArtId = id;
                    nativeArt = cover;
                    if (id.equals(playback.id)) update();
                  });
          }
          return result;
        });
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
              if (command == null || session == null) start();
              else update();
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
          mod.trace("Native service took ownership");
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
            mod.trace("Media service destroyed, owned=" + owned);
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
              resource.invoke(factory, context, plan.field("iconBack").get(null), style, size);
      int forward =
          (Integer)
              resource.invoke(factory, context, plan.field("iconForward").get(null), style, size);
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
      c.enableVibration(false);
      c.setSound(null, null);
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
    mod.trace("media session started");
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
        mod.trace("session target=viewer");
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
    boolean feed =
        candidate != null
            && (candidate.origin == null || !candidate.origin.startsWith("fb_shorts_"));
    if (feed
        && (!nativeCover
            || actualArt == null
            || Math.max(actualArt.getWidth(), actualArt.getHeight()) < 480)) {
      Bitmap frame = frames.get(playback.id, playback.background ? null : sourceView);
      if (frame != null) actualArt = frame;
    }
    if (playback.id.equals(nativeArtId) && nativeArt != null && !nativeArt.isRecycled())
      actualArt = nativeArt;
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
      Bitmap picture = actualArt != null ? actualArt : fallbackCover;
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
    if (session != null) mod.trace("media session stopped");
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

  private Bitmap makeCover() {
    try {
      byte[] bytes =
          android.util.Base64.decode(
              "iVBORw0KGgoAAAANSUhEUgAAAgAAAAIACAYAAAD0eNT6AAAQAElEQVR4AezdD7BtV13Y8d9vn3tfiCGg0oojlTYCiW2swigpdZAynUJpgUgmFitoFQehFEFJYqFjW0utWiAJMLTSUkCKlGLaQhBQCh2QGdvikAyjQZSAMmRwFBFBTIC8e/de"
                  + "/ta+7ybvvfvvnP1n7fVb63vfPffPOXuv9ft9fvue/dv7/HnNQ/7hywIXDNgG2AbYBtgG2Abq2gYa4QMBBBBAAAEEKhMQoQGoruQkjAACCCCAAA0A2wACCCCAAALVCcSEOQMQFbgggAACCCBQmQANQGUFJ10EEEAAgdoF9vKnAdhz4CsCCCCA"
                  + "AAJVCdAAVFVukkUAAQQQqF1gP38agH0JviOAAAIIIFCRAA1ARcUmVQQQQACB2gXuzZ8G4F4LfkIAAQQQQKAaARqAakpNoggggAACtQucnT8NwNka/IwAAggggEAlAjQAlRSaNBFAAAEEahc4N38agHM9+A0BBBBAAIEqBGgAqigzSSKAAAII"
                  + "1C5wfv40AOeL8DsCCCCAAAIVCNAAVFBkUkQAAQQQqF3gYP40AAdNuAYBBBBAAIHiBWgAii8xCSKAAAII1C5wWP40AIepcB0CCCCAAAKFC9AAFF5g0kMAAQQQqF3g8PxpAA534VoEEEAAAQSKFqABKLq8JIcAAgggULvAUfnTABwlw/UIIIAA"
                  + "AggULEADUHBxSQ0BBBBAoHaBo/OnATjahlsQQAABBBAoVoAGoNjSkhgCCCCAQO0Cx+VPA3CcDrchgAACCCBQqAANQKGFJS0EEEAAgdoFjs+fBuB4H25FAAEEEECgSAEagCLLSlIIIIAAArULnJQ/DcBJQtyOAAIIIIBAgQI0AAUWlZQQQAAB"
                  + "BGoXODl/GoCTjVgCAQQQQACB4gRoAIorKQkhgAACCNQusE7+NADrKLEMAggggAAChQnQABRWUNJBAAEEEKhdYL38aQDWc2IpBBBAAAEEihKgASiqnCSDAAIIIFC7wLr50wCsK8VyCCCAAAIIFCRAA1BQMUkFAQQQQKB2gfXzpwFY34olEUAA"
                  + "AQQQKEaABqCYUpIIAggggEDtApvkTwOwiRbLIoAAAgggUIgADUAhhSQNBBBAAIHaBTbLnwZgMy+WRgABBBBAoAgBGoAiykgSCCCAAAK1C2yaPw3ApmIsjwACCCCAQAECNAAFFJEUEEAAAQRqF9g8fxqAzc1YAwEEEEAAAfcCNADuS0gCCCCA"
                  + "AAK1CwzJnwZgiBrrIIAAAggg4FyABsB5AQkfAQQQQKB2gWH50wAMc2MtBBBAAAEEXAvQALguH8EjgAACCNQuMDR/GoChcqyHAAIIIICAYwEaAMfFI3QEEEAAgdoFhudPAzDcjjURQAABBBBwK0AD4LZ0BI4AAgggULvAmPxpAMbosS4CCCCA"
                  + "AAJOBWgAnBaOsBFAAAEEahcYlz8NwDg/1kYAAQQQQMClAA2Ay7IRNAIIIIBA7QJj86cBGCvI+ggggAACCDgUoAFwWDRCRgABBBCoXWB8/jQA4w0ZAQEEEEAAAXcCNADuSkbACCCAAAK1C0yRPw3AFIqMgQACCCCAgDMBGgBnBSNcBBBAAIHa"
                  + "BabJnwZgGkdGQQABBBBAwJUADYCrchEsAggggEDtAlPlTwMwlSTjIIAAAggg4EiABsBRsQgVAQQQQKB2genypwGYzpKREEAAAQQQcCNAA+CmVASKAAIIIFC7wJT50wBMqclYCCCAAAIIOBGgAXBSKMJEAAEEEKhdYNr8aQCm9WQ0BBBAAAEE"
                  + "XAjQALgoE0EigAACCNQuMHX+NABTizIeAggggAACDgRoABwUiRARQAABBGoXmD5/GoDpTRkRAQQQQACB7AVoALIvEQEigAACCNQuMEf+NABzqDImAggggAACmQvQAGReIMJDAAEEEKhdYJ78aQDmcWVUBBBAAAEEshagAci6PASHAAIIIFC7"
                  + "wFz50wDMJcu4CCCAAAIIZCxAA5BxcQgNAQQQQKB2gfnypwGYz5aREUAAAQQQyFaABiDb0hAYAggggEDtAnPmTwMwpy5jI4AAAgggkKkADUCmhSEsBBBAAIHaBebNnwZgXl9GRwABBBBAIEsBGoAsy0JQCCCAAAK1C8ydPw3A3MKMjwACCCCA"
                  + "QIYCNAAZFoWQEEAAAQRqF5g/fxqA+Y2ZAQEEEEAAgewEaACyKwkBIYAAAgjULpAifxqAFMrMgQACCCCAQGYCNACZFYRwEEAAAQRqF0iTPw1AGmdmQQABBBBAICsBGoCsykEwCCCAAAK1C6TKnwYglTTzIIAAAgggkJEADUBGxSAUBBBAAIHa"
                  + "BdLlTwOQzpqZEEAAAQQQyEaABiCbUhAIAggggEDtAinzpwFIqc1cCCCAAAIIZCJAA5BJIQgDAQQQQKB2gbT50wCk9WY2BBBAAAEEshCgAciiDASBAAIIIFC7QOr8aQBSizMfAggggAACGQjQAGRQBEJAAAEEEKhdIH3+NADpzZkRAQQQQACB"
                  + "xQVoABYvAQEggAACCNQusET+NABLqDMnAggggAACCwvQACxcAKZHAAEEEKhdYJn8aQCWcWdWBBBAAAEEFhWgAViUn8kRQAABBGoXWCp/GoCl5JkXAQQQQACBBQVoABbEZ2oEEEAAgdoFlsufBmA5e2ZGAAEEEEBgMQEagMXomRgBBBBAoHaB"
                  + "JfOnAVhSn7kRQAABBBBYSIAGYCF4pkUAAQQQqF1g2fxpAJb1Z3YEEEAAAQQWEaABWISdSRFAAAEEahdYOn8agKUrwPwIIIAAAggsIEADsAA6UyKAAAII1C6wfP40AMvXgAgQQAABBBBILkADkJycCRFAAAEEahfIIX8agByqQAwIIIAAAggk"
                  + "FqABSAzOdAgggAACtQvkkT8NQB51IAoEEEAAAQSSCtAAJOVmMgQQQACB2gVyyZ8GIJdKEAcCCCCAAAIJBWgAEmIzFQIIIIBA7QL55E8DkE8tiAQBBBBAAIFkAjQAyaiZCAEEEECgdoGc8qcByKkaxIIAAggggEAiARqARNBMgwACCCBQu0Be"
                  + "+dMA5FUPokEAAQQQQCCJAA1AEmYmQQABBBCoXSC3/GkAcqsI8SCAAAIHBEIQlbB3dQgqYpcQfw92fbzaftf4o32369Wu2rvY77bs3rpx2WC32HW2jI1hn/F3sRX3vgsfNQnQANRUbXJFAIGsBfp9dv9FRJvGLipNsxLVJu7C4y0iomp7a7to"
                  + "/D1eL/Zhvwe553r7If5iF7te1Hb3+8v234ONEdeRve/WB9gPdkvTbIk2dq3NbddI/LCr4zcuowXyG8BKnV9QRIQAAgiULqC2Z1Xbr6+2LhCxn8U+Qrz0X2yf3HUSuiBd10qwPbjdNOtnnKLrdiV0e3NLvMJmjOHYNxELeLXatu/2eSZe4cO1"
                  + "AA2A6/IRPAIIeBCwfWfcf5657O094/412A6+3b3b9rgOsrCA23anj9V+7AOOeYmo/YtfhY9jBHK8iQYgx6oQEwII+BawPaNaBqqNqNpZejuMjjvNvYv9YreV8BnziR1BzCheVFUaXdlFxLIWPvIWaPIOj+gQQACB/AVsvyfxsvd4ve36bc8Y"
                  + "d4jBzqcH+zn/DKaJMObahVbsxEZ8+oGZqEQTEZXoI9V+5Jk4DUCedSEqBBBwIBCPcuMOLu7j46VL9Hi9A5o+xGAo0SSeJRDRvhnQuNdR4SMDgViKDMIgBAQQQCB/gXgU2zQqzWpL4kewndreDi7+xuU4gf1mwE6K9P3AanVKNO6BKmgGjnNZ"
                  + "8rbIv+T8zI0AAgjkL2A7qabf6at0dn67a3fzjznzCNv2tMRmQK2JarbvfSVE5mEXFR4NQFHlJBkEEJhKQOOj2Ha037/qPoh0ttOPR7FTjc84ewLRtNvZeyVEtI5nBVR178YivuabBA1AvrUhMgQQWELA9j394/p2ZBrsaD8Eu2KJOCqcM1rH"
                  + "swKxKejPuEA/61ZAAzArL4MjgIAnAVXb48Sj/a71FHaRscYzLnYSRmJJVNRtjjkHTgOQc3WIDQEEZhdQVbHPfp545Nn/wJdsBII1ZME6Ad1/OMZ+ziY454HQADgvIOEjgMDmAnGHvzpz7xd3+nEns/korJFSYP/hmFi7Jn7RlLMPnSvv9c78"
                  + "CeQdJNEhgAAC0wnYIaWotN10IzJSOoEQVLoQrILaX9LNXN5MNADl1ZSMEEDgMAEViQeO9lXiUb/w4Vog1rB/aMCKap9Z5pJ7UDQAuVeI+BBAYJyA7fibxu7qgtiOf9xQrJ2fQN8IWG1XzUrEai18rC1gfxVrL8uCCCCAgCOBIKutLdvri3Rd"
                  + "5yhuQh0i0MZXblgj0DTWCAwZYPJ18h+QBiD/GhEhAghsKKCqotpIu8s79m1I537xzhoBVZX+iYLCx3ECNADH6XAbAgj4ElCRRtRO9dujw8EOB31FT7QTCcSHBeITBRtrAicacuNhPKzQeAiSGBFAAIGTBFRV4kvEu/jlpIW5vQqBLr6toGWq"
                  + "NAKmcPCTBuCgCdcggIAjgbjfj0d68ajPUdiEmlAgWCPQNNYgJpvTx0Q0AD7qRJQIIHBAIEjc+ccz/ftHegcW4QoEzgh0Xeh/Us4G9A7xCw1AVOCCAAK+BOxgrtGVPdbvK2yiXV5g72zAvK8UWD7L9SKgAVjPiaUQQCATgXjUHx/m56g/k4I4"
                  + "DCO+UiCGXfujAjQAcSvgggACLgTi2dt4yt9FsASZvUB8VKD/b4cnjdTPYDQAfmpFpAhULWBn/SXwfj5VbwNzJN+1uxK3rb0vc8yQ75g0APnWhsgQQCAK9Of8+1f4xd+4IDC5QP/0wPil7wTGDe9pbRoAT9UiVgQqE1C1e2TO+VdW9QXTtSag"
                  + "pucF0AAsuK0xNQIIHCUQpFltS2DnfxQQ188kMO55ATMFNdOwNAAzwTIsAggMFbCdvzbStTtDB2A9BEYJxOcFNLYNjhrEwco0AA6KRIgIVCNg519VVTqO/Kspea6JdqETVXtMwLbHdWP0thwNgLeKES8ChQrE+9l4f8u+v9ACO0wrBBWNcfdf"
                  + "4g9lXWgAyqon2SDgU8D2/sEOtnjM32f5So46bpNqbYBtoiek6e9mGgB/NSNiBIoSsLP+InHvX1RWJFOSQGwC+k20sC6ABqCkrZRcEHAmoBof73cWNOHWK2BdgKoemr/HK2kAPFaNmBEoQcAe8I9HViWkQg71CMRtVrWMJoAGoJ7tlkwRyEag"
                  + "v/sM/ddsYiIQBNYVONgErLtmXsvRAORVD6JBoHiBeKcTis+SBEsXKKEJiH+LpdeJ/BBAICOBLqNYCAWBMQKxCRBVGTPGkuvSACypz9wIVCTACf+Kil1Tqv0TA30mTAPgs25EjYA7AU77uysZAa8lEBey9tY+40+eLjQAnqpFrAh4FLA7RlX7"
                  + "4jF2YkZgDYH4UIDHLZwGYI3isggCCAwXaEQl3kEOH4E1EchXYD8yeyRAmtVq/1cX3xsXURIkAgi4FGhWK/5jH5eVI+ghAl3bytbWqSGrLrIODcAi7EyKQg+ckQAAEABJREFUQPkCzSr+l75t+YmSYcUCB1Pf3T0tqj52rT6iPGjMNQggkLFA"
                  + "06h0LS/4y7hEa4cWH9tubE+xZQ3d6dO78jX3v49858MfJD/2tEfKr//Xfyq/8d+eIx++6bnyO2+/5pxLvC7eFpf5vsc9TC5/6NfJhdsqO3aU3KhKHDOOLQV+hGDbvoPkrKwF6pMSAggsJ2B37l0XlpufmQcJNLZHvv/FF8q/evZj5Za3PEdu"
                  + "f+e18vF3Xicff9d1cvs7rpPf/eVr5I73vkg+9OYflTf+zPfJ857+d+Tr/9J95QFffZFcfNGFsr3VnHOJ18Xb4jI//ePfLW9/5T+R226+Vj717hf2Y8cx49if6Me/Vj5m4//fNz5bXvTDj5G//LVfJad3Wtla5b0XlWM+VFTip2T8QQOQcXEI"
                  + "DQGPAirBY9hVxWw9mnzl7rvlA7/wLPnozS+QvZ3wNXLrW54rP3jld8hXX3yRxKP0uFwKmKZRWa0aeeADLpZnXn2F/P9f/Gdyx3teaE3HtX1sv/P2F8hH7XLZg+8nO7t2dC35f4QQbP9vTUDGodIAZFwcQkPAm0CjK7H7PW9hVxFva6feX/KC"
                  + "x8vHzxzZf/r//KQ86OvuJ6e2V9nnv721klN2edernyWf+t//vG8Kbn/HNfLIb/2rstzHyTPHJqBZ5etLA3ByDVkCAQTWEFA73ukCT/pbgyrdIkHkXf/hBySeav+knXq/+u99q6hquvlnnKlpGrnwglMzzjDN0PGVARbqNINNPAoNwMSgDIdA"
                  + "jQJxlxI49Z9F6eP+/YrLv8Eet7fT579ynVx2yQMl1ieL4AoKYpNUukwftaAB2KSKLIsAAocLxL3O4bdwbSKBlT2O/oZ/d3W/43/zS58mjf2eaGqmWUNA1U7HrLFcykVoAFJqMxcCBQo0zZY97p/fnVuB1IemFHf0r33xVfKxd1wrj37EJaLK"
                  + "8f6hUJNeuflgIag0mtcuN69ohA8EEPAkoKLSdbueQi4q1sd++4Mlvnzusd/xkKLyKjWZLrP3B6ABKHVLIy8E5hZQsUf9OfKfm/mw8Rs7yo/P5n/tv32qqFohDluI62YTGDNwX63+y5hRplmXBmAaR0ZBoDqBRvN9eVPJxXjhMx7Tv5GOaiZ7"
                  + "kZKxZ8gtWM+8arZnGHnzIWkANjdjDQSqF1CNp/55yV/KDSEe9d9uj/P/yPdckXJa5jogMP6Ktt3J4swNDcD4WjICAgggMKtAPNaPb80bn/A360QMXpUADUBV5SZZBMYLNCue9T9ecf0RTu/s9m/ks/4aLDmnwFRjB3ssoImd3VQDDhiHBmAA"
                  + "GqsgUK9AkK7lWf+p6v/gB95P7njPi1JNxzyJBfr/M8seTks87T3T0QDcQ8EPCCBwkoA23GWcZDTV7RdeEOR9r3/WVMMxziQC0w/SLPiEQP6ap68nIyJQpEA8Wxn6Q5Yi08sqqYsvOiW3vfUnsoqJYOYR6NrTstRJABqAeWrKqAgUJhDsToq7"
                  + "ixRFjTuDD9/0/BRTMceGAvMtvszf1jKzzqfIyAggMIOAaiP9u5jNMDZD3isQd/7xpX73XsNPNQiE0EmsfepcaQBSizMfAg4FQggOo/YXcnxbX9X4YIu/2MuPeO4M09edBmDumjI+As4FdOnXKjn3Wzf8n/jBR0nDkyzX5SpuudhkN4n/1mgA"
                  + "ituMSAiBaQV44t+0noeN1nVBnv3URx92E9dlIpAijP5EW8ITATQAKarKHAg4FeCINE3hPvGu69JMxCxZC8SzAKrpdsvpZsqaneAQQOAwga7rDrua6yYU+LtXXCKpT/1OGH4lQ6VLMyT8m6MBSFdXZkLAlUCzyuN/LHOFNiDY1/zU1QPWYpWS"
                  + "BRpNs2tOM0vJlSI3BEoUsMchu3anxMyyyumm65+WVTwEc7hA6mv3XnI7/ytvaABSV5b5EHAgsFrw7Ukd8EwSovVY8ohv/oZJxmKQ8gS0mX/3PP8M5dWFjBAoW8D2TF3Hf/gzd5Hf+LNXCy/5n1t5ivEXGmP+EwBCA7BQbZkWgVwFVFXis5Fz"
                  + "ja+UuP72t11SSirkMYNA/BvUmffQMw8/gwpDIoDAvAIJjjzmTSD/0b/3CX8z/yCJsBdY9Euw03EzBkADMCMuQyPgTyBw9J+gaD/93MclmIUpvAv0ZwFm7AFoALxvIcSPwIQCTbOacDSGOkqgSfAEr6Pm5vpNBJZfVnW+v0kagOXrSwQI5CFg"
                  + "Rxq88c/8pfjwTc+bfxJmKEag69rZcqEBmI2WgRHwJaBzP+PIF8ds0d73q07NNjYDTyuQy2hz/R9BNAC5VJg4EFhaIPC2v3OX4CunW1G1Uy1zT8T4RQnM9bxcGoCiNhOSQWC4QP8/kQ1fnTXXEOD0/xpI2SySTyD93+YMfSMNQD41JhIEFhPg"
                  + "ff/T0D/g/hemmYhZihPQ1fRPBqQBKG4zISEENhSwI4vAO/9tiLb54vElXc1cD+ZuHk6yNWLecbI/+fxd8kvv/m15xFNvlG98/L+Xb3zcmhdb9sGPf4k8/B/dKE/50dfIr/767XLbx+6IQ8rWDDvFfmARye57Gx+im/bBABqA7KpMQAikFYh3"
                  + "Avt30mlnrmu2h1/29cUnHLejnd1WnvlTb5W/9oSXysOedL1dbpCHPvF6edT3v1p+8lW/Kn9+VycXbG/JBafWvNiyp7ZXcueXOvnIJ78oz/u5X5arrrmpH/N9H/zd4k33E4y2MvHzR+Lf/v74fEcAgQoFdOs+FWadPuX/ceP3p5800YxdF+Qh"
                  + "/+ClcumTb5S//t0vl1+75fft6LyR/rHrRDFMO02eo+nEZ5BoAPKsM1EhkEyg3flKsrmqnqjAveGffOEuuezKG23Hf4NoE3f4056irnp7OSx5a7QOu3rodTQAQ+VYDwEEEFhTQFWlpHf/67quP7X/qKe/Wtr+sWkp6iPXZPoeUqeLjgZgOktG"
                  + "QsCdwNYpnpWeomi7Be0kP/eFL9kR/412ep+j/RTbzvlzNDrdbnu6kc6Pkt8RQCB7AU7/pynRM656ZJqJZp7lfR/6pPytp//8zLMsPXzm80/Yd9EAZF5rwkNgNgE7Ld0/s3i2CRh4X+BfPOO79n90+/2jv/dH8qx/87/cxl9K4F3/jp3TdAE0"
                  + "AKVsFeSBwIYCKtPciWw4bZWLb21N/yYuKSHjY89XPv9NKadcbC4PE+tEDwPQAHioNjEiMIOA6tYMozLk4QJ+m62487/syhsOT4trFxGgAViEnUkRKEeg493/khSzaVRUNclcc0zyc6/7NekmfvnZHHFOM6aPUUL/MMD4WDkDMN6QERDwJ+B3"
                  + "f+TOene3dRfzfsDxvMXr33bL/q98z0QgxNMyE8RCAzABIkMg4E1ARb2F7DbeeAbAa/Ave/37vYY+KG5PK6nG9mxcxDQA4/xYGwGfAhPcefhMPH3Uj374JeknnWjG//LWWycaiWGmFtBme/SQNACjCRkAAW8CduQQOAOQqmp//9GXpZpq0nni"
                  + "4/4TnWmeNK75BvM1cpjgOTw0AL5qTrQIjBdQ3rN9POL6I3zLN33N+gtntOSPvPhtGUVDKOcL9M3ZyD6eBuB8VX5HoHAB2/0XnmFe6X3LpQ/KK6A1o/nALb+/5pJlLOYzCzubNyJwGoAReKyKgEuBCR47dJk3Qa8tMNWzzNeekAUHCTQj/5Zp"
                  + "AAaxsxICjgWC35el+VQfeZ52iaQdv2/BMC6fa4WuGxU4DcAoPlZGwJ8AR3dpa+ZxX3rrRz6VFonZBgqMa+ZpAAaysxoCHgXisSgNQNrKjXuUNm2s+7M992fqegLgft7evof4ap74Rz0wcBqAgXCshoBHgXh/4TFuzzEHh2+j+5nPn/ZMXlXs"
                  + "I/b/QgNQ1aZCstULeDwc9V60MffQC+W+7fx/L9yMzfnSYfgfNQ2A89oTPgKbCOiK/wFwE69al20cNi211kp1+G58+Jq1apM3Ao4FQjfuSUOOU18kdFUVXWTmcZN2Dh+2GJqx9/VCM7yppwHwXn3iR2ADAY87ow3SY9GJBIafVJ4oAIZZWyC0"
                  + "w5+vQQOwNjMLIoAAAuUL1PUqkRLqObytpwEoof7kgMAaAnY22u7bObZbg4pFEHAlYC3AoD9sGgBXZSZYBEYIDLqLGDEfqyKQuUAp4Q3906YBKGULIA8EThKww4STFuF2BBDwKDCsBaAB8FhrYkYAAQQQGClQ0urDunsagJK2AXJB4HiBYfcS"
                  + "x4/JrQggsLCA/WHb5+ZB0ABsbsYaCLgU0BGvF3aZMEEjcIxAUTepDHoMgAagqK2AZBA4WiCEcf916NEjcwsCCCwp0DSnBk1PAzCIjZUQ8CegshI+EEAgCpR1CaHlIYCySko2CEwsoIPOEk4cBMMhgMDkAjpo/8//Bjh5IRgQgVwFAv8PQK6l"
                  + "Ia60AqXNNvThPR4CKG1LIB8EjhAII/7b0COG5GoEEMhCYNjZPRqALIpHEAgkEBh2H5EgMKZAIKVAgXMNbO5pAArcFkgJAQQQQKAegYH7f54DUM8mQqa1C3ACoPYtgPyjAJd7BTgDcK8FPyGAQEUCz/nHV8itv/T8WS+3vOV5ojrsGdpLlUJV"
                  + "ZzWZwvyb/srXLsVT1Lw0AEWVk2QQQGBdgQu2Grn/fU/Nflk3npyWS+EyZo7fu+NzA7lY7WwBGoCzNfgZgYIFtODcSK0ugdWKrXmKitMATKHIGAgggAACSQTarpNu4BNakgS4wCT2qM2gWWkABrGxEgIOBThoclg0Qj5foBm6tzt/oJJ+12Fv"
                  + "800DUNJGQC4IHCOgyp/7MTzc5ETgZ1/3gYGRstr5AtwjnC/C7wiUKkADUGplq8rrDTffWlW+6yU77DERGoD1dFkKAfcCXbvrPgcSQECG/df3UrKcig5KjwZgEBsrIeBPoFlt+QuaiBE4S6Drggx917uzhinuRx14do8GoLhNgYQQOEKga4ed"
                  + "JzxiOK5GILWA6rAjXZHUkaadr+12Bk1IAzCIjZUQ8CfQhcC9p7+yEfFZAu//0CfO+o0f9wVUdP/Hjb7TAGzExcII+BWwuwjOAPgtH5GbwItf/X77uvln6WuEMOxPmwag9C2D/BA4IzDsLuLMynxDIAOBP/jMFzKIIssQBv150wBkWUuCQmAG"
                  + "ATsFMMOoDIlAMgFthmzEycJbcKJB+3+hAViwZEyNQEoBtfsIVe5AU5oz13QCu23HKwCO5Bz2d00DcCQoNyBQlkDc/5eVEdnUJLC1Gra7Kt/I/rJl2LMAERU+EKhIoL+vqChfUi1G4Mde8o5icsklERqAXCpBHAgkENDVsP80JEFoTIHAsQLv"
                  + "/MDtx95++I3lX7s6ddHgJGkABtOxIgL+BLq29Rc0ESNgAhqfxGLf+TxXIOx++dwrNviNBmADLBZFAAEEEEgv0LbdoElrWCl0wx/XowGoYQshRwT2BTiK2pfguyMBVXZVR5Vr+O5feBngUahcjwACCCCQh8DN7/utAYHUscqYV/bSVtWxjZAl"
                  + "AnsCdrgw5g5jb1eYluYAABAASURBVBC+IpBW4GVv+H9pJ3Q028B3Ae4zpAHoGfiCQD0CTbNdT7JkWoTAZz9/58Z51LBCM/KhERqAGrYSckTgLIEu7J71Gz8ikL+A5h/iIhEGGffkSBqARcrGpAgsJxDGnDNcLmxmrlSg7YLYI1cbZl/H4mP/"
                  + "lGkA6thOyBIBBBBwKXD33Tsu4547aFU7L2KfY+ahARijx7oIeBTgcMpj1aqN+ZkvftvGuVexQvw7jpcRydIAjMBjVQS8CjTbp7yGTtyVCfzGbZ+uLOP10m1O3We9BY9ZigbgGBxuQqBUga49XWpq5FWYgG78DIDCAI5Ip9v5yhG3rH81DcD6"
                  + "ViyJQDkCI08dlgNBJjkL7PIWwEeWZ4qnRtIAHMnLDQgULGANQHwOUcEZkloBAs2AjbSAtE9MoX/un/0Nn7jgCQvQAJwAxM0IlCrQNDwPoNTalpLX627+YCmpTJqHat8CjB6TBmA0IQMg4FOg63gegM/K1RP1z//3WzdMto7Fu4meF0EDUMf2"
                  + "QpYIHBCY4AzigTG5AoEpBe780vgnuk0ZTw5jqU5z9B9zoQGIClwQqFHAOoCGe4AaK19szjUk1u/+7W93ilz5859CkTEQcCoQpL87cRo9YZcsEF8BEEpOcGBuU76VNw3AwCKwGgIlCISOu9gS6lhiDp/90y9umFYdi0/5F0sDUMc2Q5YIHCkw"
                  + "4UOKR86R4w2vfNMH5WFPvH7Wy6VPukGmPGJL4RjjndtlnfEf80OvTZGuqzmmPl9HA+Cq/ASLwPQCTbM1/aAORoxHUikuDigOhJjCZZ05DgR2zBU13KSr1aRp0gBMyslgCPgTaLtdf0ETMQIVCnRtO2nWNACTcjIYAg4F7FBMdeqTiw4dCNmx"
                  + "QPmhNzr97nr6EcuvAxkiUJwAu//iSkpCpQnMsLeeYcjS1MkHgfIFpnpnsfKlyDBHgRpi6mb4j5FoAGrYcsgRgZMEeBjgJCFuR2AxgWZre5a5aQBmYWVQBBwKBOsCHIZNyLULlJ9/aOd5oi4NQPnbDhkisJZAUBFV+yJ8IIBALgKqKsH+zREP"
                  + "DcAcqoyJgEcBOwGgq3lONXrkIGYfAsVHaQ3ATPt/oQEofushQQTWF+h2T6+/MEsigMDsAiF0s81BAzAbLQMj4FNgjtcb+5Qg6vwFyo5wtW1n5OzM3FxZ0gDMJcu4CDgVCDLfEYdTEsJGYBGBbndn1nlpAGblZXAE/AnEFwOo8mRAf5WrL+KS"
                  + "M250JfFvcc4caQDm1GVsBBBAAAEEBgh0Ydr3/T8sBBqAw1S4DoHKBcLchx6V+5L+FALljqGiSZKjAUjCzCQI+BNY8TCAv6IRcRkCafb/vAywjK2FLBCYXqCVIKqJ7ommD58RCxcoNb34JxdmfOnf2W6cAThbg58RQOBegRB/7L/EH7gggEAC"
                  + "AdXYdMfL/JPRAMxvzAwIuBWITwVQTXNn5BaJwBcQKHNKVZWuS9d00wCUuR2RFQLTCSQ6HTldwIyEgFMBTbfzj0I0AFGBCwIIHCkQREVVj7ydGxBILVDifKqNpO61aQBK3JLICYHJBcLkIzIgAgicJZB6729T0wAYAp8IIHC8wN5zAbi7OF6J"
                  + "W9MIlDdLs9qSJVps/qLL25bICIFZBPg/AmZhZVAEJLS7iyjQACzCzqQIOBSwQ5Sm4S7DYeWKCrm0ZPrH/hdKir/mheCZFgGPAp09TqnKEwI91o6Y8xNQVTv1v9z/vkkDkN82QUQI5CtgZwHyDY7IyhcoLMP49xQvC6VFA7AQPNMi4FUghCDx"
                  + "SUte4yduBHIQWG2dsqP/Bff+hkADYAh8IoDAZgLdQk9a2ixKli5NoJR8VFXa9vTi6dAALF4CAkDAp0DDUwF8Fo6o8xBY9uC/N6AB6Bn4ggACmwrEtyxvmtWmq7E8AgMFylgt/s3Eh9FyyIYGIIcqEAMCTgW6bpnXLzvlIuzKBVRVQmizUaAB"
                  + "yKYUBIKARwEVHgoQPhIIFDFFCNYA5JMJDUA+tSASBFwKxIcCVs22y9gJGoFUAs2qkQwe9j8nXRqAczj4BQEEhgi0YUdUeVbgEDvWWUfA9zIqKl3XZZcEDUB2JSEgBBwK2KGNndx0GDghIzC/QND+D2T+iTacgQZgQzAWRwCBIwTsPs4OdI64"
                  + "kasRGC7gfs34t5FhEjQAGRaFkBBwK2B3dM2Klwa6rR+BTyqQ+ztm0gBMWm4GQwCBrmtFVYFAYCIBn8PEv4Au83fMpAHwuW0RNQL5CthZgBDsS74REhkCswqoanbP+D8sYRqAw1S4DgEERgvw/gCjCRlARECYT4AGYD5bRkagaoH4/gB2IFS1"
                  + "AcnXJxC3eS9nwGgA6ts+yRiBZALxkYBmizcJSgZe3ES+Emps7x+3eS9R0wB4qRRxIuBUoNvdkdVqy2n0hI3AegJN00jnae9vadEAGAKfCCAwr0Db7ooqdzfzKpc3upeMVqttyfGd/k7y4y/yJCFuRwCBSQRC6EQ1vjhqkuEYBIEsBOJp/7bd"
                  + "ySKWTYOgAdhUjOURQGCwQHy7YFqAwXyVrZh/unFb7qyxzT/SwyOkATjchWsRQGAOgSAS7F6TEwFz4DJmSgEV7bdlse/i9IMGwGnhCBsBtwKxCbDgVdW+8onA4QI5X6sad/5nNuScAz0hNhqAE4C4GQEEZhDo7zvtywxDMyQCcwqo2s4/TlDA"
                  + "5ksDEAvJBQEE0gv0d6BBVDkTkB4/9xnzjE817vyDPY5llzxD3CgqGoCNuFgYAQSmFdi7Q6UFmFaV0aYXULVtNb7Ov4x9fw9EA9Az8AUBBBYTsDvU+MTApqENWKwGmU2cWzjxTX7iy1hzi2tsPDQAYwVZHwEExgtYE9B1QVarU+PHYgQEJhRY"
                  + "be2/yU95DSoNwIQbCkMhgMA4gbY9LQ1vGzwO0f3a+SQQ/x+Ldncnn4AmjoQGYGJQhkMAgXECXf+2wePGYG0Exgo09ph//H8sxo6T8/o0ADlXh9gQqFQgPteqvBOulRZzw7RzWNz2/dLFjTCHYGaMgQZgRlyGRgCB4QLBVo1NgGr8ar/wicDM"
                  + "Aqq2rdmlgn1/L0kD0DPwBQEEchSITUCwe2NdrXIMj5gmF1huwGa1krit2Zflgkg8Mw1AYnCmQwCBzQVC24o23F1tLsca6wg0zZZ0to2ts2xJy/AXVVI1yQWBggVC11kTYKdoC86x9tSWyF8bla7bXWLqxeekAVi8BASAAALrCoQuPiggospd"
                  + "l/AxSqBZ7T2stL9NjRrM6cr8FTktHGEjULNACHY2QDkbUNY2kC6buOnUeMr/fGEagPNF+B0BBFwIhPjkQOsB4p25i4AJcnEBO9vfx2CbTv+99i80ALVvAeSPgGOBeEceHxRomr3TuY5TqT70uQHU9v5nHkGaeyo349MAuCkVgSKAwKEC1gF0"
                  + "XStiZwMaTgcIH+cKNBp3c0ECe/9zYey3KGPf+EQAAQScC8RGID43gHs1h4WcJ2RVlc62CYndofBxvgB/KueL8DsCCDgWUDvSs/A5G2AI9X5qfM8I2wbi80TqVTg5cxqAk41YAgEEvAn0ZwOCqKpdvAVfX7xTZaxq9ZbYBHYiYapRyx2HBqDc"
                  + "2pIZAtULxCPA+ERB2yeIqlbvUSqAqtXWPvt6s+dfu8w0AGtTsSACCLgVsKPBYDsGXi2QYwWHx6Sqoo0d8Vtt4+fwkepckwagzrqTNQL1CVgT0HWtqGW+Wl0gqvEn+4VPdwKqKs2ZHX+Iz+632gofGwvQAGxMxgoIIOBZIO4r2vZuSyHIarVl"
                  + "3/lcUmDTuVfNtq0SpGPHbw7jPmkAxvmxNgIIOBWIzw1o293+TIBq5zSLesJWO+K3Yknb7UisXT2Zz5cpDcB8toyMAAIOBPonjgW7K7RHBFTsn51edhB2ISEen4aq1ePMIqE/4o/nb85cwbfRArbVjx6DARBAAAH/ArZvCWL/7PBSVaWxi/Cx"
                  + "iEATH5ox/745WySCOialAaijzmSJAAIbCMQdTxcbAWsI4isHVHWDtVl0XYGzl4vEqir2KZ09NMN5/rN15vmZBmAeV0ZFAIECBIKodF1r+6JO4rPOV1vxCWgFJJZRCqvVtimLGcdLPAOTUXCFh0IDUHiBSQ8BBKYQiI1AkHZ3R1T3jlJ1xd3n"
                  + "UFltVqJqa6tI2+7YeRb7mc/kAmzBycmZEAEEPAvEhwfs0QEJbSdiOzD7FM4MyIkf/ZF+xLJL6M+q2CrBLnwuJkADsBg9EyOAgHsB24HZp8QzAzGXeIfarOLRre3l4hUVX6JA02yJavzpzJF+xIoXEamYJpvU4/aaTTAEggACCHgWsHMC0rXx"
                  + "OQO2l4v7PTtVYJ/SxZeweU5sjdhVVbRpbIe/t7AJWN679th+/GnvOr7mJdDkFQ7RIIAAAoUI2H7PPuXSJ99wz+VvPOXlcteX7THveIPjNFVtZx8vZ+/wrdMJXWc7/HUSY5kcBGgAcqgCMSCAQPEC8SzA6Z1Wvu17XikPe9L1/eWhT7xevuuH"
                  + "/rO85d2/dc+O0/aj2VjYPr5/9YNqI/3R/ZnI9p4HEYQd/hkQp98ap3ETNgIIIOBaYH9H/4ef/XP5l696zz0NwaVP3msOLrUzB5df9Qr51//xvRIbh/1k2wkfTjh7rD/+0zvlRa94t1z+lFeIqPQf8URFbFxCsCP7eHTfXzv+CyPkIUADkEcd"
                  + "iAIBBBDoBWJjEC9xx3v36V1586/8psSHDuLZAjtzEL75yhtC/DleLn/Ky8O3f++rwmN/+DXhCc/5hXDVj79JDl5+Md4mcRk7+xDiOnHdeIljxTHjz9/5A/9J/ud7PyKnd1u553V5sQPoo+JLiQI0ACVWlZwQQKBIAWsMNF72k7t7p9U/u/Nu"
                  + "/fRnvqifuONzetvH/0gOXj4Tb5O4zF1f3tG4zv76cax42f89zXdmyUWABiCXShAHAggggAACCQVoABJiMxUCCCBQuwD55yNAA5BPLYgEAQQQQACBZAI0AMmomQgBBBCoXYD8cxKgAcipGsSCAAIIIIBAIgEagETQTIMAAgjULkD+eQnQAORV"
                  + "D6JBAAEEEEAgiQANQBJmJkEAAQRqFyD/3ARoAHKrCPEggAACCCCQQIAGIAEyUyCAAAK1C5B/fgI0APnVhIgQQAABBBCYXYAGYHZiJkAAAQRqFyD/HAVoAHKsCjEhgAACCCAwswANwMzADI8AAgjULkD+eQrQAORZF6JCAAEEEEBgVgEagFl5"
                  + "GRwBBBCoXYD8cxWgAci1MsSFAAIIIIDAjAI0ADPiMjQCCCBQuwD55ytAA5BvbYgMAQQQQACB2QRoAGajZWAEEECgdgHyz1mABiDn6hAbAggggAACMwnQAMwEy7AIIIBA7QLkn7cADUDe9SE6BBBAAAEEZhGgAZiFlUERQACB2gXIP3cBGoDc"
                  + "K0R8CCCAAAIIzCBAAzADKkMigAACtQuQf/4CNAD514gIEUAAAQQQmFyABmByUgZEAAEEahcgfw8CNAAeqkSMCCCAAAIG3GdeAAAFMElEQVQITCxAAzAxKMMhgAACtQuQvw8BGgAfdSJKBBBAAAEEJhWgAZiUk8EQQACB2gXI34sADYCXShEn"
                  + "AggggAACEwrQAEyIyVAIIIBA7QLk70eABsBPrYgUAQQQQACByQRoACajZCAEEECgdgHy9yRAA+CpWsSKAAIIIIDARAI0ABNBMgwCCCBQuwD5+xKgAfBVL6JFAAEEEEBgEgEagEkYGQQBBBCoXYD8vQnQAHirGPEigAACCCAwgQANwASIDIEA"
                  + "AgjULkD+/gRoAPzVjIgRQAABBBAYLUADMJqQARBAAIHaBcjfowANgMeqETMCCCCAAAIjBWgARgKyOgIIIFC7APn7FKAB8Fk3okYAAQQQQGCUAA3AKD5WRgABBGoXIH+vAjQAXitH3AgggAACCIwQoAEYgceqCCCAQO0C5O9XgAbAb+2IHAEE"
                  + "EEAAgcECNACD6VgRAQQQqF2A/D0L0AB4rh6xI4AAAgggMFCABmAgHKshgAACtQuQv28BGgDf9SN6BBBAAAEEBgnQAAxiYyUEEECgdgHy9y5AA+C9gsSPAAIIIIDAAAEagAForIIAAgjULkD+/gVoAPzXkAwQQAABBBDYWIAGYGMyVkAAAQRq"
                  + "FyD/EgRoAEqoIjkggAACCCCwoQANwIZgLI4AAgjULkD+ZQjQAJRRR7JAAAEEEEBgIwEagI24WBgBBBCoXYD8SxGgASilkuSBAAIIIIDABgI0ABtgsSgCCCBQuwD5lyNAA1BOLckEAQQQQACBtQVoANamYkEEEECgdgHyL0mABqCkapILAggg"
                  + "gAACawrQAKwJxWIIIIBA7QLkX5YADUBZ9SQbBBBAAAEE1hKgAViLiYUQQACB2gXIvzQBGoDSKko+CCCAAAIIrCFAA7AGEosggAACtQuQf3kCNADl1ZSMEEAAAQQQOFGABuBEIhZAAAEEahcg/xIFaABKrCo5IYAAAgggcIIADcAJQNyMAAII"
                  + "1C5A/mUK0ACUWVeyQgABBBBA4FgBGoBjebgRAQQQqF2A/EsVoAEotbLkhQACCCCAwDECNADH4HATAgggULsA+ZcrQANQbm3JDAEEEEAAgSMFaACOpOEGBBBAoHYB8i9ZgAag5OqSGwIIIIAAAkcI0AAcAcPVCCCAQO0C5F+2AA1A2fUlOwQQ"
                  + "QAABBA4VoAE4lIUrEUAAgdoFyL90ARqA0itMfggggAACCBwiQANwCApXIYAAArULkH/5AjQA5deYDBFAAAEEEDggQANwgIQrEEAAgdoFyL8GARqAGqpMjggggAACCJwnQANwHgi/IoAAArULkH8dAjQAddSZLBFAAAEEEDhHgAbgHA5+QQAB"
                  + "BGoXIP9aBGgAaqk0eSKAAAIIIHCWAA3AWRj8iAACCNQuQP71CNAA1FNrMkUAAQQQQOAeARqAeyj4AQEEEKhdgPxrEqABqKna5IoAAggggMAZARqAMxB8QwABBGoXIP+6BGgA6qo32SKAAAIIINAL0AD0DHxBAAEEahcg/9oEaABqqzj5IoAA"
                  + "AgggYAI0AIbAJwIIIFC7APnXJ0ADUF/NyRgBBBBAAAGhAWAjQAABBKoXAKBGARqAGqtOzggggAAC1QvQAFS/CQCAAAK1C5B/nQI0AHXWnawRQAABBCoXoAGofAMgfQQQqF2A/GsVoAGotfLkjQACCCBQtQANQNXlJ3kEEKhdgPzrFaABqLf2"
                  + "ZI4AAgggULEADUDFxSd1BBCoXYD8axagAai5+uSOAAIIIFCtAA1AtaUncQQQqF2A/OsW+AsAAAD//8MmIy0AAAAGSURBVAMA064FtZcZvjUAAAAASUVORK5CYII=",
              android.util.Base64.DEFAULT);
      return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    } catch (Throwable ignored) {
      return null;
    }
  }
}
