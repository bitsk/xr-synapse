// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;
import android.app.*;
import android.content.*;
import android.graphics.Rect;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.view.*;
import java.io.IOException;
import java.nio.ByteBuffer;

final class Projection implements AutoCloseable {
  private final Link service;
  private final MediaProjection projection;
  private Avc encoder;
  private VirtualDisplay display;
  Projection(Link link, Intent grant) throws Exception {
    service = link;
    projection = link.getSystemService(MediaProjectionManager.class)
                     .getMediaProjection(Activity.RESULT_OK, grant);
    if (projection == null)
      throw new IOException("no projection");
    try {
      projection.registerCallback(new MediaProjection.Callback() {
        @Override
        public void onStop() {
          service.endProjection(Projection.this);
        }
        @Override
        public void onCapturedContentResize(int width, int height) {
          // Coordinate mapping follows the same aspect-preserving letterbox as MediaProjection.
          service.captureWidth = width;
          service.captureHeight = height;
        }
      }, new Handler(Looper.getMainLooper()));
      Rect bounds =
          link.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
      int sw = bounds.width(), sh = bounds.height();
      service.captureWidth = sw;
      service.captureHeight = sh;
      float scale = Math.min(1f, 1280f / Math.max(sw, sh));
      int w = Math.max(16, ((int) (sw * scale) / 16) * 16),
          h = Math.max(16, ((int) (sh * scale) / 16) * 16);
      encoder=new Avc(w,h,new Avc.Output() {
        public void frame(byte[] data,boolean config) throws Exception { service.video(data,config); }
        public void failed() { service.endProjection(Projection.this); }
      });
      display = projection.createVirtualDisplay("Lumen Link", w, h,
          link.getResources().getDisplayMetrics().densityDpi,
          DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.surface, null, null);
      if (display == null)
        throw new IOException("virtual display unavailable");
      encoder.start();
    } catch (Exception e) {
      close();
      throw e;
    }
  }
  void keyframe() { if (encoder!=null) encoder.keyframe(); }
  public void close() {
    if (display!=null) display.release();
    if (encoder!=null) encoder.close();
    projection.stop();
  }
}
