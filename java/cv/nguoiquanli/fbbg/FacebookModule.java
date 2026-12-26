// SPDX-License-Identifier: GPL-3.0-only
package cv.nguoiquanli.fbbg;

import android.app.*;
import android.content.*;
import android.content.pm.ApplicationInfo;
import android.os.*;
import android.widget.Toast;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FacebookModule extends XposedModule {
  static final String TAG = "FBBgPlayback";
  final AtomicBoolean started = new AtomicBoolean();
  final List<XposedInterface.HookHandle> handles = new ArrayList<>();
  final Set<String> reported = Collections.synchronizedSet(new HashSet<>());
  final Handler main = new Handler(Looper.getMainLooper());
  ClassLoader loader;
  Context app;
  String process, packageName;
  Playback playback;

  interface Interceptor {
    Object intercept(Call c) throws Throwable;
  }

  static final class Call {
    final XposedInterface.Chain chain;
    boolean proceeded;
    Object result;
    Throwable nativeError;

    Call(XposedInterface.Chain c) {
      chain = c;
    }

    Object receiver() {
      return chain.getThisObject();
    }

    Object arg(int i) {
      return chain.getArg(i);
    }

    Object proceed() throws Throwable {
      return proceed(null);
    }

    Object proceed(Object[] args) throws Throwable {
      if (proceeded) throw new IllegalStateException("Double proceed");
      proceeded = true;
      try {
        return result = args == null ? chain.proceed() : chain.proceed(args);
      } catch (Throwable t) {
        nativeError = t;
        throw t;
      }
    }
  }

  void hookSafe(Executable m, Interceptor interceptor) {
    m.setAccessible(true);
    handles.add(
        hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(
                chain -> {
                  Call c = new Call(chain);
                  try {
                    return interceptor.intercept(c);
                  } catch (Throwable t) {
                    if (c.nativeError != null) throw c.nativeError;
                    failureOnce("hook_" + m.getName(), "Hook " + m.getName() + ": " + reason(t));
                    return c.proceeded ? c.result : c.proceed();
                  }
                }));
  }

  // Report actual failures; normal playback and policy transitions stay silent.
  final LinkedHashSet<String> failures = new LinkedHashSet<>();
  Toast currentToast;
  final Runnable showFailures =
      () -> {
        if (app == null || failures.isEmpty()) return;
        String message = String.join("; ", failures);
        failures.clear();
        if (currentToast != null) currentToast.cancel();
        currentToast = Toast.makeText(app, message, Toast.LENGTH_LONG);
        currentToast.show();
      };

  private volatile RunLog runLog;

  void trace(String message) {
    if (!BuildConfig.DIAGNOSTICS) return;
    android.util.Log.i(TAG, message);
    RunLog current = runLog;
    if (current != null) current.write(message);
  }

  void failureOnce(String key, String message) {
    if (BuildConfig.DIAGNOSTICS && reported.add(key))
      main.post(
          () -> {
            trace("Error: " + key + " (" + message + ")");
            failures.add(message);
            main.removeCallbacks(showFailures);
            main.postDelayed(showFailures, 100);
          });
  }

  static String reason(Throwable t) {
    while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
    String message = t.getMessage();
    return t.getClass().getSimpleName()
        + (message == null ? "" : ": " + message.substring(0, Math.min(160, message.length())));
  }

  @Override
  public void onModuleLoaded(ModuleLoadedParam p) {
    process = p.getProcessName();
  }

  @Override
  public void onPackageReady(PackageReadyParam p) {
    if (!p.isFirstPackage() || Build.VERSION.SDK_INT < 30) return;
    ApplicationInfo candidate = p.getApplicationInfo();
    if (process != null && !process.equals(candidate.processName)) return;
    packageName = p.getPackageName();
    if (!packageName.equals("com.facebook.katana") && !packageName.equals("com.facebook.morphe"))
      return;
    loader = p.getClassLoader();
    ApplicationInfo info = p.getApplicationInfo();
    try {
      Method attach = Application.class.getDeclaredMethod("attach", Context.class);
      final XposedInterface.HookHandle[] boot = new XposedInterface.HookHandle[1];
      boot[0] =
          hook(attach)
              .intercept(
                  chain -> {
                    Object result = chain.proceed();
                    if (chain.getThisObject() instanceof Application
                        && packageName.equals(
                            ((Application) chain.getThisObject()).getPackageName())
                        && started.compareAndSet(false, true)) {
                      app = (Application) chain.getThisObject();
                      if (boot[0] != null) boot[0].unhook();
                      resolve(info);
                    }
                    return result;
                  });
      Class<?> at = Class.forName("android.app.ActivityThread");
      Method current = at.getDeclaredMethod("currentApplication");
      current.setAccessible(true);
      Object existing = current.invoke(null);
      if (existing instanceof Application
          && packageName.equals(((Application) existing).getPackageName())
          && started.compareAndSet(false, true)) {
        app = (Application) existing;
        boot[0].unhook();
        resolve(info);
      }
    } catch (Throwable t) {
      failureOnce("bootstrap", "Không khởi tạo module: " + reason(t));
    }
  }

  void resolve(ApplicationInfo info) {
    if (BuildConfig.DIAGNOSTICS) {
      runLog = new RunLog(app);
      trace("Module " + BuildConfig.VERSION_NAME + " attached to " + info.processName);
    }
    new Thread(
            () -> {
              try {
                if (BuildConfig.DIAGNOSTICS) try {
                  android.app.ActivityManager manager =
                      app.getSystemService(android.app.ActivityManager.class);
                  for (android.app.ApplicationExitInfo exit :
                      manager.getHistoricalProcessExitReasons(packageName, 0, 8)) {
                    if (!info.processName.equals(exit.getProcessName())) continue;
                    trace(
                        "Previous process exit reason="
                            + exit.getReason()
                            + " timestamp="
                            + exit.getTimestamp());
                    break;
                  }
                } catch (RuntimeException ignored) {
                }
                Properties bundled = bundledPlan(info.sourceDir);
                if (bundled != null) {
                  main.post(() -> install(bundled));
                  return;
                }
                ArrayList<String> paths = new ArrayList<>();
                paths.add(info.sourceDir);
                if (info.splitSourceDirs != null) Collections.addAll(paths, info.splitSourceDirs);
                StringBuilder stamp = new StringBuilder(Resolver.REV);
                for (String path : paths) {
                  File f = new File(path);
                  stamp
                      .append('|')
                      .append(path)
                      .append(':')
                      .append(f.length())
                      .append(':')
                      .append(f.lastModified());
                }
                String identity = stamp.toString();
                File cache = new File(app.getCodeCacheDir(), "fbbg-resolver.properties");
                Properties plan = new Properties();
                if (cache.isFile())
                  try (InputStream in = new FileInputStream(cache)) {
                    plan.load(in);
                  } catch (Exception ignored) {
                    plan.clear();
                  }
                if (!identity.equals(plan.getProperty("apkIdentity"))
                    || !Resolver.REV.equals(plan.getProperty("revision"))) {
                  plan = Resolver.resolve(paths.toArray(new String[0]));
                  plan.setProperty("apkIdentity", identity);
                  File tmp = new File(cache.getPath() + ".tmp");
                  try (OutputStream out = new FileOutputStream(tmp)) {
                    plan.store(out, "Facebook Background Playback structural cache");
                  }
                  if (!tmp.renameTo(cache)) tmp.delete();
                }
                Properties resolved = plan;
                main.post(() -> install(resolved));
              } catch (Throwable t) {
                failureOnce("resolver", "Không bật phát nền: " + reason(t));
              }
            },
            "FBBg-resolver")
        .start();
  }

  Properties bundledPlan(String base) throws IOException {
    try (java.util.zip.ZipFile module =
            new java.util.zip.ZipFile(getModuleApplicationInfo().sourceDir);
        java.util.zip.ZipFile facebook = new java.util.zip.ZipFile(base)) {
      Properties plan = new Properties();
      try (InputStream in =
          module.getInputStream(module.getEntry("assets/facebook589.properties"))) {
        plan.load(in);
      }
      int count = 0;
      for (java.util.zip.ZipEntry entry : Collections.list(facebook.entries())) {
        if (!entry.getName().matches("classes(?:[0-9]+)?\\.dex")) continue;
        if (!Long.toString(entry.getCrc()).equals(plan.getProperty("crc." + entry.getName())))
          return null;
        count++;
      }
      long expected =
          plan.stringPropertyNames().stream().filter(name -> name.startsWith("crc.")).count();
      return count == expected ? plan : null;
    }
  }

  interface Setup {
    void run() throws Exception;
  }

  void optional(String name, Setup setup) {
    int before = handles.size();
    try {
      setup.run();
    } catch (Exception e) {
      while (handles.size() > before) handles.remove(handles.size() - 1).unhook();
      failureOnce(name + "_unsupported", name + ": " + reason(e));
    }
  }

  // Bind the step to the layout being rendered, never to a preloaded or previous player.
  private void installSeekStep(Reflect r) throws Exception {
    Field model = r.field("seekModel");
    Method duration = r.method("seekDuration");
    ThreadLocal<Object> layout = new ThreadLocal<>();
    hookSafe(r.method("seekLayout"), call -> {
      Object previous = layout.get();
      layout.set(call.receiver());
      try {
        return call.proceed();
      } finally {
        if (previous == null) layout.remove();
        else layout.set(previous);
      }
    });
    hookSafe(r.method("seekBuilder"), call -> {
      Object owner = layout.get();
      if (owner == null || !Integer.valueOf(5000).equals(call.arg(4))) return call.proceed();
      Object video = model.get(owner);
      Integer ms = video == null ? null : (Integer) duration.invoke(null, video);
      if (ms == null || ms < 30000) return call.proceed();
      Object[] args = call.chain.getArgs().toArray();
      args[4] = 10000;
      trace("Correcting viewer seek step to 10s, duration=" + ms);
      return call.proceed(args);
    });
  }

  void install(Properties plan) {
    int before = handles.size();
    try {
      Reflect r = new Reflect(loader, plan);
      playback = new Playback(this, r, app);
      playback.install(r);
      if ("resolved".equals(plan.getProperty("seekStep.status")))
        optional("seek_step", () -> installSeekStep(r));
      if ("resolved".equals(plan.getProperty("reelsSurface.status")))
        optional("reels_surface", () -> playback.next.installSurface(r));
      optional("notification", () -> playback.bridge = new MediaBridge(this, playback, r));

      if ("resolved".equals(plan.getProperty("metadata.status")))
        optional("metadata", () -> playback.metadata = new Metadata(this, r));
      if ("resolved".equals(plan.getProperty("quality.status")))
        optional("quality", () -> playback.quality = new Quality(this, playback, r));
      if ("resolved".equals(plan.getProperty("saver.status")))
        optional("data_saver", () -> playback.saver = new DataSaver(this, playback, r));
      for (String role : Arrays.asList("origin", "metadata", "quality", "saver", "controls"))
        if (!"resolved".equals(plan.getProperty(role + ".status")))
          failureOnce(role, role + ": " + plan.getProperty(role + ".status", "unresolved"));
      trace("Hooks ready, Reels surface " + plan.getProperty("reelsSurface.status", "unresolved"));
      playback.ready = true;
      playback.startMonitoring();

    } catch (Throwable t) {
      while (handles.size() > before) handles.remove(handles.size() - 1).unhook();
      if (playback != null) playback.rollback();
      failureOnce("install_rollback", "Đã hoàn tác hook: " + reason(t));
    }
  }
}
