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

/** One hardware codec and one output surface per display. */
final class Avc implements AutoCloseable {
  interface Output {
    void frame(byte[] bytes, boolean config) throws Exception;
    void failed();
  }
  final Output output;
  Surface surface;
  MediaCodec codec;
  Thread pump;
  volatile boolean alive=true;
  Avc(int w,int h,Output output) throws Exception {
    this.output=output;
    try {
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
    } catch(Exception e) {close(); throw e;}
  }
  void start() {
    pump=new Thread(this::encode,"Lumen AVC");
    pump.start();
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
              output.frame(bytes, true);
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
              output.frame(bytes, (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0);
            }
          } finally {
            codec.releaseOutputBuffer(i, false);
          }
        }
      }
    } catch (Exception ignored) {
      if (alive)
        output.failed();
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
    if (codec != null) {
      try {
        codec.stop();
      } catch (IllegalStateException ignored) {
      }
      codec.release();
    }
    if (surface != null)
      surface.release();
  }
}
