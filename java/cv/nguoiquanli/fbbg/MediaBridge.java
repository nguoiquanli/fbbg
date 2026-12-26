// SPDX-License-Identifier: GPL-3.0-only
package cv.nguoiquanli.fbbg;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import java.lang.ref.WeakReference;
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
  final String action = "cv.nguoiquanli.fbbg." + UUID.randomUUID();
  final FacebookModule mod;
  final Playback playback;
  final Context context;
  final Class<?> serviceClass;
  Service service;
  MediaSession session;
  boolean requested;
  Service nativeOwner;
  long requestedAt, retryAt;
  String lastMetadata = "", lastNotification = "", sessionTarget = "";
  final Reflect plan;
  final Bitmap fallbackCover;
  final Artwork artwork =
      new Artwork(
          () -> {
            lastMetadata = "";
            update();
          });
  final Handler main = new Handler(Looper.getMainLooper());

  MediaBridge(FacebookModule mod, Playback p, Reflect r) throws Exception {
    this.mod = mod;
    fallbackCover = makeCover();
    plan = r;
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
              && nativeOwner == null
              && (requested || available() || intent.getStringExtra("command") == null)) {
            service = (Service) c.receiver();
            nativeOwner = null;
            String command = intent.getStringExtra("command");
            if (command != null) {
              switch (command) {
                case "toggle":
                  playback.control(!playback.isPlaying());
                  break;
                case "back":
                  playback.seekTo(playback.position() - seekSeconds() * 1000L);
                  break;
                case "next":
                  playback.seekTo(playback.position() + seekSeconds() * 1000L);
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
          nativeOwner = (Service) c.receiver();
          requested = false;
          Object result = c.proceed();
          retryAt = SystemClock.elapsedRealtime() + 1000;
          return result;
        });
    mod.hookSafe(
        inherited(serviceClass, "onDestroy"),
        c -> {
          if (!serviceClass.isInstance(c.receiver())) return c.proceed();
          boolean owned = service == c.receiver();
          boolean nativeEnded = nativeOwner == c.receiver();
          Object result = c.proceed();
          if (owned || nativeEnded) {
            mod.trace("Media service destroyed, owned=" + owned);
            if (owned) dispose(false);
            if (nativeEnded) nativeOwner = null;
            requested = false;
            retryAt = SystemClock.elapsedRealtime() + 1000;
            if (playback.background && !playback.userPaused) main.postDelayed(this::ensure, 1100);
          }
          return result;
        });
    installDynamicIcons();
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
    if (nativeOwner != null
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

  private static final class SeekIcons {
    final int back, forward;

    SeekIcons(int back, int forward) {
      this.back = back;
      this.forward = forward;
    }
  }

  private static final SeekIcons DEFAULT_SEEK =
      new SeekIcons(android.R.drawable.ic_media_rew, android.R.drawable.ic_media_ff);
  private SeekIcons shortSeek = DEFAULT_SEEK, longSeek = DEFAULT_SEEK;

  private SeekIcons icons(int seconds) {
    return seconds == 5 ? shortSeek : longSeek;
  }

  private Object icon(Class<?> type, String name) throws NoSuchFieldException {
    if (type.isEnum())
      for (Object value : type.getEnumConstants())
        if (name.equals(((Enum<?>) value).name())) return value;
    throw new NoSuchFieldException(name);
  }

  private Method resourceMethod(Object factory, Class<?> type, Object style, Object size)
      throws Exception {
    if (plan.plan.containsKey("iconResource")) return plan.method("iconResource");
    for (Method method : factory.getClass().getDeclaredMethods()) {
      if (!method.getName().equals("getResourceId") || method.getReturnType() != int.class)
        continue;
      Class<?>[] args = method.getParameterTypes();
      if (args.length == 4 && args[0] == Context.class && args[1].isAssignableFrom(type)
          && args[2].isInstance(style) && args[3].isInstance(size)) {
        method.setAccessible(true);
        return method;
      }
    }
    throw new NoSuchMethodException("getResourceId");
  }

  private SeekIcons checkedIcons(int back, int forward) {
    if (back == 0 || forward == 0 || back == forward) return null;
    if (context.getDrawable(back) == null || context.getDrawable(forward) == null) return null;
    return new SeekIcons(back, forward);
  }

  private SeekIcons resolvePair(int seconds, Object factory, Method resource, Class<?> type,
      Object style, Object size) {
    try {
      int back = (Integer) resource.invoke(factory, context,
          icon(type, "SKIP_BACKWARD_" + seconds), style, size);
      int forward = (Integer) resource.invoke(factory, context,
          icon(type, "SKIP_FORWARD_" + seconds), style, size);
      mod.trace("Seek factory " + seconds + "s raw=" + Integer.toHexString(back)
          + "/" + Integer.toHexString(forward));
      SeekIcons pair = checkedIcons(back, forward);
      if (pair != null) {
        mod.trace("Facebook seek " + seconds + "s: " + Integer.toHexString(back)
            + "/" + Integer.toHexString(forward));
        return pair;
      }
    } catch (Exception | LinkageError e) {
      mod.trace("Facebook seek " + seconds + "s unavailable: " + e.getClass().getSimpleName());
    }
    return viewerIcons(seconds);
  }

  private android.graphics.drawable.Icon backFive, forwardFive;

  // Observe the first real Facebook icon request. Do not retain an Activity or a user session.
  private Method dynamicLoader;
  private Class<?> glyphType;
  private volatile WeakReference<Object> provider = new WeakReference<>(null);
  private volatile WeakReference<Object> user = new WeakReference<>(null);
  private volatile Class<?> sizeType, styleType;
  private long nextIconAttempt;
  private FiveRequest pendingFive;

  private void installDynamicIcons() {
    try {
      if (plan.plan.containsKey("dynamicIconLoader")) {
        dynamicLoader = plan.method("dynamicIconLoader");
        glyphType = Class.forName(plan.plan.getProperty("dynamicIconType"), false, plan.loader);
      } else if (plan.plan.containsKey("iconResource")) {
        // The bundled v589 plan predates dynamic icon discovery.
        Method resource = plan.method("iconResource");
        Class<?>[] r = resource.getParameterTypes();
        glyphType = plan.field("iconBack").getDeclaringClass();
        for (Method m : resource.getDeclaringClass().getDeclaredMethods()) {
          Class<?>[] a = m.getParameterTypes();
          if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == Drawable.class
              && a.length == 5 && a[0] == Context.class
              && a[1].getName().equals("com.facebook.auth.usersession.FbUserSession")
              && a[2] == r[1] && a[3] == r[3] && a[4] == r[2]) {
            dynamicLoader = m;
            break;
          }
        }
      }
      if (dynamicLoader == null) {
        mod.trace("Dynamic seek unavailable: " + plan.plan.getProperty("dynamicIcons.status"));
        return;
      }
      mod.hookSafe(dynamicLoader, call -> {
        Object result = call.proceed();
        if (provider.get() != null && user.get() != null) return result;
        if (!glyphType.isInstance(call.arg(2)) || call.arg(1) == null
            || !(call.arg(3) instanceof Enum<?>) || !(call.arg(4) instanceof Enum<?>)) return result;
        sizeType = ((Enum<?>) call.arg(3)).getDeclaringClass();
        styleType = ((Enum<?>) call.arg(4)).getDeclaringClass();
        user = new WeakReference<>(call.arg(1));
        provider = new WeakReference<>(call.receiver());
        main.post(this::requestFive);
        return result;
      });
      mod.trace("Dynamic seek hook installed on " + dynamicLoader.getDeclaringClass().getName());
    } catch (Exception | LinkageError e) {
      mod.trace("Dynamic seek hook failed: " + FacebookModule.reason(e));
    }
  }

  // One archive per capture quality per process. A delayed provider may upgrade a
  // session-only archive to a complete one. No video frames or metadata are exported.
  private int exportedSeek;
  private boolean scheduledSeek;
  private void exportSeek(int level, Bitmap left, Bitmap right) {
    if (!BuildConfig.DIAGNOSTICS || exportedSeek >= level) return;
    int previous = exportedSeek;
    try {
      Bitmap a = left == null ? null : left.copy(Bitmap.Config.ARGB_8888, false);
      Bitmap b = right == null ? null : right.copy(Bitmap.Config.ARGB_8888, false);
      if (level > 1 && (a == null || b == null)) return;
      int[] ids = {shortSeek.back, shortSeek.forward, longSeek.back, longSeek.forward};
      exportedSeek = level;
      RunLog.exportSeek(mod, context, level == 3 ? "dynamic" : level == 2 ? "candidate" : "session",
          ids, a, b, () -> {
            if (exportedSeek == level) exportedSeek = previous;
            scheduledSeek = false;
          });
    } catch (RuntimeException e) {
      exportedSeek = previous;
      mod.trace("Seek capture failed: " + FacebookModule.reason(e));
    }
  }

  private void requestFive() {
    if (session == null || service == null || pendingFive != null || backFive != null
        || (seekSeconds() != 5 && !(BuildConfig.DIAGNOSTICS && exportedSeek < 3))
        || SystemClock.elapsedRealtime() < nextIconAttempt) return;
    Object factory = provider.get(), account = user.get();
    if (factory == null || account == null) return;
    nextIconAttempt = SystemClock.elapsedRealtime() + 30000;
    try {
      Object size = icon(sizeType, "SIZE_24"), style = icon(styleType, "FILLED");
      Object left = icon(glyphType, "SKIP_BACKWARD_5"), right = icon(glyphType, "SKIP_FORWARD_5");
      // Some builds expose an ordinary resource ID as well as a network drawable.
      try {
        Method resource = resourceMethod(factory, glyphType, style, size);
        int a = (Integer) resource.invoke(factory, context, left, style, size);
        int b = (Integer) resource.invoke(factory, context, right, style, size);
        mod.trace("Dynamic 5s resource IDs " + Integer.toHexString(a) + "/" + Integer.toHexString(b));
        if (a != longSeek.back && b != longSeek.forward && checkedIcons(a, b) != null
            && portableArrow(a) && portableArrow(b)) {
          shortSeek = new SeekIcons(a, b);
          if (BuildConfig.DIAGNOSTICS) exportSeek(1, null, null);
          lastNotification = "";
          return;
        }
      } catch (Exception | LinkageError ignored) {
        // A drawable can still be loaded without a resource ID.
      }
      Drawable back = (Drawable) dynamicLoader.invoke(factory, context, account, left, size, style);
      Drawable forward = (Drawable) dynamicLoader.invoke(factory, context, account, right, size, style);
      if (back == null || forward == null || back == forward)
        throw new IllegalStateException("Missing 5s drawable pair");
      pendingFive = new FiveRequest(back, forward);
      mod.trace("Dynamic 5s requested: " + back.getClass().getName());
      main.post(pendingFive);
    } catch (Exception | LinkageError e) {
      mod.trace("Dynamic 5s request failed: " + FacebookModule.reason(e));
    }
  }

  // Drawing once starts Facebook's network drawable. Wait for both directions before publishing.
  private final class FiveRequest implements Drawable.Callback, Runnable {
    final Drawable[] pair;
    final int px = Math.max(1, Math.min(192, Math.round(24 * context.getResources().getDisplayMetrics().density)));
    final Bitmap[] images = new Bitmap[2];
    final long deadline = SystemClock.uptimeMillis() + 12000;
    final int[] pixels = new int[px * px];

    FiveRequest(Drawable back, Drawable forward) {
      pair = new Drawable[] {back, forward};
    }

    public void invalidateDrawable(Drawable who) {
      main.removeCallbacks(this);
      main.postDelayed(this, 50);
    }

    public void scheduleDrawable(Drawable who, Runnable what, long when) {
      main.postAtTime(what, this, when);
    }

    public void unscheduleDrawable(Drawable who, Runnable what) {
      main.removeCallbacks(what, this);
    }

    void close() {
      main.removeCallbacks(this);
      main.removeCallbacksAndMessages(this);
      for (Drawable d : pair) if (d.getCallback() == this) d.setCallback(null);
      if (pendingFive == this) pendingFive = null;
    }

    boolean render(int i) {
      Drawable d = pair[i];
      if (images[i] == null) {
        images[i] = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        if (d.getCallback() == null) d.setCallback(this);
      }
      Bitmap bitmap = images[i];
      bitmap.eraseColor(0);
      android.graphics.Rect old = d.copyBounds();
      try {
        d.setBounds(0, 0, px, px);
        d.draw(new android.graphics.Canvas(bitmap));
      } finally {
        d.setBounds(old);
      }
      bitmap.getPixels(pixels, 0, px, 0, 0, px, px);
      int ink = 0;
      for (int pixel : pixels) if ((pixel >>> 24) > 32) ink++;
      return ink > pixels.length / 100 && ink < pixels.length * 9 / 10;
    }

    private boolean hasCenterInk(Bitmap bitmap) {
      int ink = 0;
      for (int y = px * 3 / 8; y < px * 5 / 8; y++)
        for (int x = px * 3 / 8; x < px * 5 / 8; x++)
          if ((bitmap.getPixel(x, y) >>> 24) > 32) ink++;
      return ink >= Math.max(1, px * px / 500);
    }

    public void run() {
      if (pendingFive != this) return;
      if (session == null || service == null || SystemClock.uptimeMillis() >= deadline) {
        mod.trace("Dynamic 5s timed out");
        close();
        return;
      }
      try {
        boolean left = render(0), right = render(1);
        if (!left || !right || images[0].sameAs(images[1])) {
          main.removeCallbacks(this);
          main.postDelayed(this, 350);
          return;
        }
        if (!hasCenterInk(images[0]) || !hasCenterInk(images[1])) {
          if (BuildConfig.DIAGNOSTICS) exportSeek(2, images[0], images[1]);
          main.removeCallbacks(this);
          main.postDelayed(this, 350);
          return;
        }
        if (BuildConfig.DIAGNOSTICS) exportSeek(3, images[0], images[1]);
        mod.trace("5s pair has visible center marks");
        close();
        android.graphics.drawable.Icon back = android.graphics.drawable.Icon.createWithBitmap(images[0]);
        forwardFive = android.graphics.drawable.Icon.createWithBitmap(images[1]);
        backFive = back;
        mod.trace("Dynamic 5s bitmap pair ready for notification");
        publishFiveImages(images[0], images[1]);
        lastNotification = "";
        if (seekSeconds() == 5) update();
      } catch (RuntimeException | LinkageError e) {
        close();
        mod.trace("Dynamic 5s render failed: " + FacebookModule.reason(e));
      }
    }
  }

  // Legacy controllers require a nonzero drawable ID. Media3 also understands the
  // semantic skip interval and an optional content URI supplied by the host app.
  private static final String BUTTON_EXTRA = "androidx.media3.session.EXTRAS_KEY_COMMAND_BUTTON_";
  private static final int SKIP_BACK_5 = 57435, SKIP_FORWARD_5 = 57432;
  private android.net.Uri[] fiveUris;

  private PlaybackState.CustomAction fiveAction(boolean back) {
    Bundle extras = new Bundle();
    extras.putInt(BUTTON_EXTRA + "ICON_COMPAT", back ? SKIP_BACK_5 : SKIP_FORWARD_5);
    if (fiveUris != null)
      extras.putString(BUTTON_EXTRA + "ICON_URI_COMPAT", fiveUris[back ? 0 : 1].toString());
    return new PlaybackState.CustomAction.Builder(back ? "fbbg.back.5" : "fbbg.forward.5",
        back ? "−5 giây" : "+5 giây", back ? shortSeek.back : shortSeek.forward)
        .setExtras(extras).build();
  }

  private void publishFiveImages(Bitmap left, Bitmap right) {
    final MediaSession owner = session;
    final String pkg = context.getPackageName();
    final String authority = pkg + ".hatch.files";
    new Thread(() -> {
      android.net.Uri[] pair = new android.net.Uri[2];
      try {
        android.content.pm.ProviderInfo info =
            context.getPackageManager().resolveContentProvider(authority, 0);
        if (info == null || !pkg.equals(info.packageName) || info.exported
            || !info.grantUriPermissions || info.applicationInfo.uid != android.os.Process.myUid())
          throw new IllegalStateException("Host file provider unavailable");
        // Both supported APKs declare this exact cache-path on their AndroidX FileProvider.
        java.io.File dir = new java.io.File(context.getCacheDir(), "hatch_media/fbbg");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("No icon cache");
        for (int i = 0; i < 2; i++) {
          String name = i == 0 ? "back5.png" : "forward5.png";
          java.io.File file = new java.io.File(dir, name);
          android.util.AtomicFile atomic = new android.util.AtomicFile(file);
          java.io.FileOutputStream stream = atomic.startWrite();
          try {
            if (!(i == 0 ? left : right).compress(Bitmap.CompressFormat.PNG, 100, stream))
              throw new java.io.IOException("Icon encoding failed");
            atomic.finishWrite(stream);
          } catch (Exception e) {
            atomic.failWrite(stream);
            throw e;
          }
          android.net.Uri uri = new android.net.Uri.Builder().scheme("content").authority(authority)
              .appendPath("hatch_media").appendPath("fbbg").appendPath(name).build();
          try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (fd == null || fd.getStatSize() != file.length() || file.length() == 0)
              throw new java.io.IOException("Icon URI unavailable");
          }
          pair[i] = uri;
        }
        main.post(() -> {
          if (session != owner || service == null) return;
          try {
            for (android.net.Uri uri : pair)
              context.grantUriPermission("com.android.systemui", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            fiveUris = pair;
            mod.trace("5s Media3 icon URIs verified and granted");
            if (seekSeconds() == 5) update();
          } catch (RuntimeException e) {
            revokeFive(pair);
            mod.trace("5s Media3 grant failed: " + FacebookModule.reason(e));
          }
        });
      } catch (Exception e) {
        mod.trace("5s Media3 icons unavailable: " + FacebookModule.reason(e));
      }
    }, "FBBg-SeekIcons").start();
  }

  private void revokeFive(android.net.Uri[] pair) {
    if (pair == null) return;
    for (android.net.Uri uri : pair) {
      try {
        context.revokeUriPermission("com.android.systemui", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
      } catch (RuntimeException ignored) {
      }
    }
    fiveUris = null;
  }

  private android.graphics.drawable.Icon notificationSeek(int seconds, boolean back) {
    if (seconds == 5 && backFive != null && forwardFive != null)
      return back ? backFive : forwardFive;
    int id = back ? icons(seconds).back : icons(seconds).forward;
    return android.graphics.drawable.Icon.createWithResource(
        (id >>> 24) == 1 ? "android" : context.getPackageName(), id);
  }

  // Split APKs use drawable, drawable.2 and drawable.4. A renamed app may retain
  // the original package in its compiled resource table.
  private SeekIcons namedPair(String left, String right, String type) {
    android.content.res.Resources res = context.getResources();
    for (String pkg : new String[] {context.getPackageName(), "com.facebook.katana"}) {
      try {
        int back = res.getIdentifier(left, type, pkg);
        int forward = res.getIdentifier(right, type, pkg);
        SeekIcons result = checkedIcons(back, forward);
        if (result != null) {
          mod.trace("Seek resources " + res.getResourceName(back) + " / " + res.getResourceName(forward));
          return result;
        }
      } catch (RuntimeException ignored) {
        // A configuration split can be absent.
      }
    }
    return null;
  }

  private SeekIcons numberedPair(int seconds) {
    SeekIcons pair = namedPair("__static_fb_ic_refresh_left_" + seconds + "_filled_24",
        "__static_fb_ic_refresh_right_" + seconds + "_filled_24", "drawable");
    if (pair != null) return pair;
    return namedPair("facebook_media_ui_refresh_left_" + seconds + "_default_24",
        "facebook_media_ui_refresh_right_" + seconds + "_default_24", "drawable.4");
  }

  void loadIcons() {
    if (service == null) return;
    longSeek = numberedPair(10);
    shortSeek = numberedPair(5);
    mod.trace("Seek resolver: " + plan.plan.getProperty("seekIcons.status",
        plan.plan.containsKey("iconFactory") ? "bundled" : "unavailable"));
    try {
      if (plan.plan.containsKey("iconFactory")) {
        Object factory =
            plan.method("iconFactory").invoke(null, plan.field("iconProvider").get(service));
        // The CRC-matched v589 plan already records the 10-second enum field.
        Class<?> type = plan.plan.containsKey("seekIconType")
            ? Class.forName(plan.plan.getProperty("seekIconType"), false, plan.loader)
            : plan.field("iconBack").getDeclaringClass();
        Object size = plan.field("iconSize").get(null), style = plan.field("iconStyle").get(null);
        Method resource = resourceMethod(factory, type, style, size);
        if (longSeek == null) longSeek = resolvePair(10, factory, resource, type, style, size);
        if (shortSeek == null) shortSeek = resolvePair(5, factory, resource, type, style, size);
      }
    } catch (Exception | LinkageError e) {
      mod.trace("Seek icon provider unavailable: " + e.getClass().getSimpleName());
    }
    if (longSeek == null) longSeek = viewerIcons(10);
    if (shortSeek == null) shortSeek = viewerIcons(5);
    if (shortSeek != DEFAULT_SEEK
        && (shortSeek.back == longSeek.back || shortSeek.forward == longSeek.forward))
      shortSeek = shortArrows();
    mod.trace("Session seek IDs 10s=" + Integer.toHexString(longSeek.back) + "/"
        + Integer.toHexString(longSeek.forward) + " 5s=" + Integer.toHexString(shortSeek.back)
        + "/" + Integer.toHexString(shortSeek.forward));
  }

  // SystemUI loads session resource IDs outside Facebook. AppRedrawableDrawable
  // XML can inflate inside Facebook yet fail for just one direction in SystemUI.
  private boolean portableArrow(int id) {
    android.util.TypedValue value = new android.util.TypedValue();
    try {
      context.getResources().getValue(id, value, true);
      if (value.string == null) return false;
      String path = value.string.toString();
      return path.endsWith(".png") || path.endsWith(".webp");
    } catch (android.content.res.Resources.NotFoundException e) {
      return false;
    }
  }

  private SeekIcons shortArrows() {
    for (String suffix : new String[] {"outline_24", "filled_20", "outline_20"}) {
      SeekIcons pair = namedPair("fb_ic_refresh_left_" + suffix,
          "fb_ic_refresh_right_" + suffix, "drawable.2");
      if (pair != null && portableArrow(pair.back) && portableArrow(pair.forward)
          && (longSeek == null || (pair.back != longSeek.back && pair.forward != longSeek.forward))) {
        mod.trace("5s session arrow pair " + suffix);
        return pair;
      }
    }
    mod.trace("No portable Facebook 5s arrow pair");
    return DEFAULT_SEEK;
  }

  private SeekIcons viewerIcons(int seconds) {
    String[][] pairs = {
      {"fb_ic_skip_backward_" + seconds + "_24", "fb_ic_skip_forward_" + seconds + "_24"},
      {"ic_replay_" + seconds, "ic_forward_" + seconds},
      {"ic_rewind_" + seconds, "ic_forward_" + seconds}
    };
    for (String[] pair : pairs) {
      SeekIcons result = namedPair(pair[0], pair[1], "drawable");
      if (result != null) return result;
    }
    if (seconds == 5) return shortArrows();
    SeekIcons arrows = namedPair("fb_ic_refresh_left_filled_24", "fb_ic_refresh_right_filled_24", "drawable.2");
    if (arrows != null) return arrows;
    mod.trace("Using Android seek icons for " + seconds + "s");
    return DEFAULT_SEEK;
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
              playback.seekTo(playback.position() - seekSeconds() * 1000L);
            }

            public void onFastForward() {
              playback.seekTo(playback.position() + seekSeconds() * 1000L);
            }

            public void onSkipToPrevious() {
              playback.skipPrevious();
            }

            public void onSkipToNext() {
              playback.skipNext();
            }

            public void onCustomAction(String action, Bundle extras) {
              if ("fbbg.back".equals(action) || "fbbg.back.5".equals(action)) onRewind();
              else if ("fbbg.forward".equals(action) || "fbbg.forward.5".equals(action)) onFastForward();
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
    if (session == null) return;
    PlaybackState old = session.getController().getPlaybackState();
    PlaybackState.Builder state =
        old == null ? new PlaybackState.Builder() : new PlaybackState.Builder(old);
    session.setPlaybackState(
        state
            .setState(PlaybackState.STATE_BUFFERING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0)
            .build());
  }

  private int seekSeconds() {
    long duration = playback.duration();
    return duration > 0 && duration < 30_000 ? 5 : 10;
  }

  void update() {
    if (session == null) return;
    if (!playback.syncIdentity()) return;
    int seconds = seekSeconds();
    if (BuildConfig.DIAGNOSTICS && !scheduledSeek) {
      scheduledSeek = true;
      main.postDelayed(() -> exportSeek(1, null, null), 15000);
    }
    if (seconds == 5 || (BuildConfig.DIAGNOSTICS && exportedSeek < 3)) requestFive();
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
      if (seconds == 5) {
        state.addCustomAction(fiveAction(true));
        state.addCustomAction(fiveAction(false));
      } else {
        state.addCustomAction("fbbg.back", "−10 giây", longSeek.back);
        state.addCustomAction("fbbg.forward", "+10 giây", longSeek.forward);
      }
    }
    if (playback.next.showNavigation()) {
      state.addCustomAction("fbbg.previous", previousLabel(), android.R.drawable.ic_media_previous);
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
    Bitmap actualArt =
        artwork.get(
            playback.id,
            source == null ? null : source.artUrl,
            source == null ? -1 : source.artArea,
            source == null ? -1 : source.artGetter);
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
    String notificationKey =
        lastMetadata
            + "|"
            + playing
            + "|"
            + playback.next.showNavigation()
            + "|"
            + playback.next.previousAvailable();
    if (service != null && !notificationKey.equals(lastNotification)) {
      lastNotification = notificationKey;
      ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE))
          .notify(NOTIFICATION, notification());
    }
  }

  private String previousLabel() {
    return playback.next.previousAvailable() ? "Video trước" : "Không còn video trước";
  }

  private android.graphics.drawable.Icon smallIcon;

  // SystemUI tints the alpha mask. Leave the letter transparent.
  private android.graphics.drawable.Icon facebookIcon() {
    if (smallIcon == null) {
      Bitmap mask = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
      android.graphics.Canvas canvas = new android.graphics.Canvas(mask);
      android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
      paint.setColor(0xffffffff);
      android.graphics.Path path = new android.graphics.Path();
      android.graphics.Path circle = new android.graphics.Path();
      circle.addCircle(48, 48, 47, android.graphics.Path.Direction.CW);
      path.moveTo(40, 95);
      path.lineTo(40, 59);
      path.lineTo(28, 59);
      path.lineTo(28, 45);
      path.lineTo(40, 45);
      path.lineTo(40, 35);
      path.cubicTo(40, 19, 50, 13, 69, 17);
      path.lineTo(69, 29);
      path.cubicTo(58, 28, 56, 30, 56, 37);
      path.lineTo(56, 45);
      path.lineTo(69, 45);
      path.lineTo(67, 59);
      path.lineTo(56, 59);
      path.lineTo(56, 95);
      path.close();
      path.offset(0, 2);
      circle.op(path, android.graphics.Path.Op.DIFFERENCE);
      canvas.drawPath(circle, paint);
      smallIcon = android.graphics.drawable.Icon.createWithBitmap(mask);
    }
    return smallIcon;
  }

  Notification notification() {
    int seconds = seekSeconds();
    MediaMetadata meta = session == null ? null : session.getController().getMetadata();
    Notification.Builder b =
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(facebookIcon())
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
      boolean hasNavigation = playback.next.showNavigation();
      if (hasNavigation)
        b.addAction(
            new Notification.Action.Builder(
                    android.R.drawable.ic_media_previous, previousLabel(), command("previous", 6))
                .build());
      if (playback.seek != null)
        b.addAction(
            new Notification.Action.Builder(notificationSeek(seconds, true), "−" + seconds + " giây", command("back", 1)).build());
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
            new Notification.Action.Builder(notificationSeek(seconds, false), "+" + seconds + " giây", command("next", 3)).build());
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
    if (old != null && nativeOwner == null) old.stopSelf();
  }

  void dispose(boolean remove) {
    revokeFive(fiveUris);
    backFive = forwardFive = null;
    nextIconAttempt = 0;
    if (pendingFive != null) {
      pendingFive.close();
    }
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
    try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(mod.getModuleApplicationInfo().sourceDir);
        java.io.InputStream in = apk.getInputStream(apk.getEntry("assets/default-cover.png"))) {
      return android.graphics.BitmapFactory.decodeStream(in);
    } catch (java.io.IOException | RuntimeException ignored) {
      return null;
    }
  }
}
