package com.nguoiquanli.fbbg;

import android.app.Service;
import android.graphics.Bitmap;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;

/** Reads the finished Fresco result while holding its CloseableReference. */
final class NativeCover {
  final Method pipeline, caller, fetch, finished, result, close, image, release;
  final Field bitmap;

  NativeCover(Reflect plan) throws Exception {
    pipeline = plan.method("coverPipeline");
    caller = plan.method("coverCaller");
    fetch = plan.method("coverFetch");
    finished = plan.method("coverFinished");
    result = plan.method("coverResult");
    close = plan.method("coverClose");
    image = plan.method("coverImage");
    release = plan.method("coverRelease");
    bitmap = plan.field("coverBitmap");
  }

  Bitmap load(Service service, Object request, BooleanSupplier current) throws Exception {
    Object source =
        fetch.invoke(
            pipeline.invoke(null), null, null, request, caller.invoke(null, service), null);
    if (source == null) return null;
    try {
      long deadline = SystemClock.elapsedRealtime() + 4500;
      while (!(Boolean) finished.invoke(source)) {
        if (!current.getAsBoolean() || SystemClock.elapsedRealtime() >= deadline) return null;
        Thread.sleep(80);
      }
      Object ref = result.invoke(source);
      if (ref == null) return null;
      try {
        Object decoded = image.invoke(ref);
        if (!bitmap.getDeclaringClass().isInstance(decoded)) return null;
        Bitmap src = (Bitmap) bitmap.get(decoded);
        if (src == null || src.isRecycled()) return null;
        float scale = Math.min(1f, 720f / Math.max(src.getWidth(), src.getHeight()));
        Bitmap small =
            Bitmap.createScaledBitmap(
                src,
                Math.max(1, Math.round(scale * src.getWidth())),
                Math.max(1, Math.round(scale * src.getHeight())),
                true);
        return small == src ? src.copy(Bitmap.Config.ARGB_8888, false) : small;
      } finally {
        release.invoke(ref);
      }
    } finally {
      close.invoke(source);
    }
  }
}
