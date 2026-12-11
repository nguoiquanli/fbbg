package com.nguoiquanli.fbbg;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.SystemClock;
import android.view.*;
import java.util.Objects;

/** Capture a single poster from the selected player's surface after it settles. */
final class VideoFrame {
  private final Handler main;
  private String id;
  private Bitmap frame;
  private long next;
  private int attempts;

  VideoFrame(Handler main) {
    this.main = main;
  }

  Bitmap get(String active, View root) {
    if (!Objects.equals(id, active)) {
      id = active;
      frame = null;
      attempts = 0;
      next = SystemClock.elapsedRealtime() + 800;
    }
    if (frame != null
        || root == null
        || !root.isShown()
        || attempts >= 3
        || SystemClock.elapsedRealtime() < next) return frame;
    next = SystemClock.elapsedRealtime() + 2500;
    View surface = find(root, 0);
    if (surface == null) return null;
    attempts++;
    int width = surface.getWidth(), height = surface.getHeight();
    if (width < 8 || height < 8) return null;
    float scale = Math.min(1f, 512f / Math.max(width, height));
    int w = Math.max(1, Math.round(width * scale)), h = Math.max(1, Math.round(height * scale));
    try {
      if (surface instanceof TextureView) frame = ((TextureView) surface).getBitmap(w, h);
      else {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        PixelCopy.request(
            (SurfaceView) surface,
            out,
            status -> {
              if (status == PixelCopy.SUCCESS && Objects.equals(active, id)) frame = out;
            },
            main);
      }
    } catch (IllegalArgumentException | IllegalStateException ignored) {
    }
    return frame;
  }

  private static View find(View v, int depth) {
    if (depth > 10 || !v.isShown()) return null;
    if (v instanceof TextureView || v instanceof SurfaceView) return v;
    if (v instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) v;
      for (int i = 0; i < group.getChildCount(); i++) {
        View child = find(group.getChildAt(i), depth + 1);
        if (child != null) return child;
      }
    }
    return null;
  }
}
