// SPDX-License-Identifier: GPL-3.0-only
package cv.nguoiquanli.fbbg;

import android.content.*;
import android.net.Uri;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.*;

final class RunLog {
  private final Context context;
  private final Executor writer =
      new ThreadPoolExecutor(
          1,
          1,
          0,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(256),
          run -> {
            Thread thread = new Thread(run, "FBBg-log");
            thread.setDaemon(true);
            return thread;
          },
          new ThreadPoolExecutor.DiscardOldestPolicy());
  private final SimpleDateFormat timestamps =
      new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT);
  private Uri file;
  private boolean reportedError;

  RunLog(Context context) {
    this.context = context;
  }

  void write(String message) {
    long now = System.currentTimeMillis();
    writer.execute(() -> append(now, message));
  }

  private void append(long now, String message) {
    ContentResolver resolver = context.getContentResolver();
    try {
      if (file == null) {
        ContentValues values = new ContentValues();
        String time =
            new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date(now));
        values.put(
            MediaStore.MediaColumns.DISPLAY_NAME, "fbbg-" + time + "-" + Process.myPid() + ".txt");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(
            MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/fbbg/");
        file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (file == null) throw new IOException("MediaStore did not create a log");
      }
      // Close each write so already recorded events survive a force-stop or crash.
      try (OutputStream out = resolver.openOutputStream(file, "wa")) {
        if (out == null) throw new IOException("MediaStore did not open the log");
        out.write(
            (timestamps.format(new Date(now))
                    + " "
                    + message.replace('\n', ' ').replace('\r', ' ')
                    + "\n")
                .getBytes(StandardCharsets.UTF_8));
      }
    } catch (IOException | RuntimeException e) {
      if (!reportedError) {
        reportedError = true;
        Log.w(FacebookModule.TAG, "Cannot write Download/fbbg log", e);
      }
    }
  }

  // Debug-only export, separate from the text log so a slow split APK cannot stall logging.
  static void exportSeek(FacebookModule mod, Context context, String source, int[] ids,
      android.graphics.Bitmap left, android.graphics.Bitmap right, Runnable failed) {
    new Thread(() -> {
      ContentResolver resolver = context.getContentResolver();
      Uri pending = null;
      try {
        String name = "fbbg-seek-" + System.currentTimeMillis() + "-" + source + ".zip";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/fbbg/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        pending = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (pending == null) throw new IOException("Cannot create seek archive");
        StringBuilder meta = new StringBuilder("package=").append(context.getPackageName())
            .append("\nversion=").append(context.getPackageManager()
                .getPackageInfo(context.getPackageName(), 0).versionName)
            .append("\ndensityDpi=").append(context.getResources().getDisplayMetrics().densityDpi)
            .append("\nsource=").append(source).append('\n');
        try (OutputStream stream = resolver.openOutputStream(pending, "w")) {
          if (stream == null) throw new IOException("Cannot open seek archive");
          try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(stream)) {
            if (left != null && right != null) {
              png(zip, "dynamic/SKIP_BACKWARD_5.png", left);
              png(zip, "dynamic/SKIP_FORWARD_5.png", right);
              meta.append("dynamicSize=").append(left.getWidth()).append("x")
                  .append(left.getHeight()).append('\n');
            }
            String[] names = {"SKIP_BACKWARD_5", "SKIP_FORWARD_5", "SKIP_BACKWARD_10", "SKIP_FORWARD_10"};
            for (int i = 0; i < ids.length; i++)
              archiveIcon(context, zip, names[i], ids[i], meta);
            zip.putNextEntry(new java.util.zip.ZipEntry("resources.txt"));
            zip.write(meta.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
          }
        }
        values.clear();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        if (resolver.update(pending, values, null, null) != 1) throw new IOException("Cannot publish ZIP");
        pending = null;
        mod.trace("Seek archive ready: Download/fbbg/" + name);
      } catch (Exception e) {
        mod.trace("Seek archive failed: " + FacebookModule.reason(e));
        if (pending != null) try {
          resolver.delete(pending, null, null);
        } catch (RuntimeException ignored) {}
        mod.main.post(failed);
      }
    }, "FBBg-seek-export").start();
  }

  private static void png(java.util.zip.ZipOutputStream zip, String name,
      android.graphics.Bitmap bitmap) throws IOException {
    zip.putNextEntry(new java.util.zip.ZipEntry(name));
    if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, zip))
      throw new IOException("PNG encoding failed");
    zip.closeEntry();
  }

  private static void archiveIcon(Context context, java.util.zip.ZipOutputStream zip,
      String name, int id, StringBuilder meta) throws IOException {
    android.content.res.Resources res = context.getResources();
    meta.append(name).append("=0x").append(Integer.toHexString(id));
    try {
      android.util.TypedValue value = new android.util.TypedValue();
      res.getValue(id, value, true);
      meta.append(" ").append(res.getResourceName(id)).append(" ").append(value.string);
      byte[] raw;
      try (InputStream in = res.openRawResource(id);
          ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) != -1; ) {
          if (bytes.size() + n > 2097152) throw new IOException("Oversized icon");
          bytes.write(buf, 0, n);
        }
        raw = bytes.toByteArray();
      } catch (IOException | RuntimeException e) {
        meta.append(" raw unavailable");
        raw = null;
      }
      if (raw != null) {
        String ext = raw.length >= 12 && raw[8] == 'W' && raw[9] == 'E' && raw[10] == 'B'
            && raw[11] == 'P' ? ".webp" : raw.length >= 4 && raw[0] == (byte) 137
            && raw[1] == 'P' && raw[2] == 'N' && raw[3] == 'G' ? ".png" : ".bin";
        zip.putNextEntry(new java.util.zip.ZipEntry("original/" + name + ext));
        zip.write(raw);
        zip.closeEntry();
      }
      android.graphics.drawable.Drawable icon = context.getDrawable(id);
      if (icon != null) {
        int px = Math.max(1, Math.min(256, Math.round(24 * res.getDisplayMetrics().density)));
        android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(
            px, px, android.graphics.Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, px, px);
        icon.draw(new android.graphics.Canvas(image));
        png(zip, "session/" + name + ".png", image);
      }
    } catch (RuntimeException e) {
      meta.append(" render unavailable: ").append(e.getClass().getSimpleName());
    }
    meta.append('\n');
  }
}
