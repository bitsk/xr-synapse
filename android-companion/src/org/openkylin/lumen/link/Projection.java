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
  private MediaCodec codec;
  private VirtualDisplay display;
  private Surface surface;
  private Thread pump;
  private volatile boolean alive = true;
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
      MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
      f.setInteger(
          MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
      f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
      f.setInteger(MediaFormat.KEY_BIT_RATE, 6000000);
      f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
      f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
      f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
      f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
      for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
        if (ci.isEncoder() && ci.isHardwareAccelerated()
            && java.util.Arrays.asList(ci.getSupportedTypes()).contains("video/avc")
            && ci.getCapabilitiesForType("video/avc")
                   .getVideoCapabilities()
                   .isSizeSupported(w, h)) {
          codec = MediaCodec.createByCodecName(ci.getName());
          break;
        }
      }
      if (codec == null)
        throw new IOException("hardware AVC encoder unavailable");
      codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      surface = codec.createInputSurface();
      codec.start();
      display = projection.createVirtualDisplay("Lumen Link", w, h,
          link.getResources().getDisplayMetrics().densityDpi,
          DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
      if (display == null)
        throw new IOException("virtual display unavailable");
      pump = new Thread(this::encode, "Lumen AVC");
      pump.start();
    } catch (Exception e) {
      close();
      throw e;
    }
  }
  private void encode() {
    try {
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      while (alive) {
        int i = codec.dequeueOutputBuffer(info, 100000);
        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          MediaFormat f = codec.getOutputFormat();
          for (String key : new String[] {"csd-0", "csd-1"}) {
            ByteBuffer b = f.getByteBuffer(key);
            if (b != null) {
              byte[] bytes = new byte[b.remaining()];
              b.get(bytes);
              service.video(bytes, true);
            }
          }
        } else if (i >= 0) {
          try {
            ByteBuffer b = codec.getOutputBuffer(i);
            if (b != null && info.size > 0 && info.size <= 1048576) {
              b.position(info.offset);
              b.limit(info.offset + info.size);
              byte[] bytes = new byte[info.size];
              b.get(bytes);
              service.video(bytes, (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0);
            }
          } finally {
            codec.releaseOutputBuffer(i, false);
          }
        }
      }
    } catch (Exception ignored) {
      if (alive)
        service.endProjection(this);
    }
  }
  void keyframe() {
    if (alive) {
      Bundle b = new Bundle();
      b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
      codec.setParameters(b);
    }
  }
  public void close() {
    alive = false;
    if (pump != null && pump != Thread.currentThread())
      try {
        pump.join(350);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    if (display != null)
      display.release();
    if (codec != null) {
      try {
        codec.stop();
      } catch (IllegalStateException ignored) {
      }
      codec.release();
    }
    if (surface != null)
      surface.release();
    projection.stop();
  }
}
