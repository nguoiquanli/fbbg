// SPDX-License-Identifier: GPL-3.0-only
package com.nguoiquanli.fbbg;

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
}
