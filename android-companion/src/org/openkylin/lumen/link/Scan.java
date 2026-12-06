// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Toast;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.util.List;

/** Frames stay in this activity. Return only the six digits expected by the active SAS. */
@SuppressWarnings("deprecation")
public final class Scan extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {
  private Camera camera;
  private SurfaceHolder holder;
  private boolean resumed;
  private final QRCodeReader reader = new QRCodeReader();
  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    SurfaceView preview = new SurfaceView(this);
    preview.getHolder().addCallback(this);
    setContentView(preview);
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
  }
  @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] result) {
    super.onRequestPermissionsResult(request,permissions,result);
    if (result.length == 1 && result[0] == PackageManager.PERMISSION_GRANTED) start();
    else finish();
  }
  @Override public void surfaceCreated(SurfaceHolder surface) { holder=surface; start(); }
  @Override public void surfaceChanged(SurfaceHolder h,int format,int w,int height) {}
  @Override public void surfaceDestroyed(SurfaceHolder h) { holder=null; close(); }
  @Override protected void onResume() { super.onResume(); resumed=true; start(); }
  @Override protected void onPause() { resumed=false; close(); super.onPause(); }
  private void start() {
    if (!resumed || holder==null || camera!=null || isFinishing() ||
        checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) return;
    try {
      camera=Camera.open();
      Camera.Parameters params=camera.getParameters();
      List<String> modes=params.getSupportedFocusModes();
      if (modes!=null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
        params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
      camera.setParameters(params);
      camera.setDisplayOrientation(90);
      camera.setPreviewDisplay(holder);
      camera.startPreview();
      camera.setOneShotPreviewCallback(this);
    } catch (RuntimeException | IOException ex) {
      close();
      Toast.makeText(this,"相机暂不可用，请输入配对码",Toast.LENGTH_SHORT).show();
      finish();
    }
  }
  private void close() {
    if (camera!=null) {
      camera.setPreviewCallback(null);
      camera.release();
      camera=null;
    }
  }
  @Override public void onPreviewFrame(byte[] yuv,Camera source) {
    if (source!=camera || isFinishing()) return;
    Camera.Size size=source.getParameters().getPreviewSize();
    if (yuv!=null && yuv.length>=size.width*size.height) {
      try {
        LuminanceSource luma=new PlanarYUVLuminanceSource(yuv,size.width,size.height,0,0,size.width,size.height,false);
        String text=reader.decode(new BinaryBitmap(new HybridBinarizer(luma))).getText();
        if (text.matches("[0-9]{6}")) {
          setResult(RESULT_OK,new Intent().putExtra("digits",text));
          finish();
          return;
        }
      } catch (ReaderException ignored) {
        // Keep scanning while the two displays come into focus.
      } finally { reader.reset(); }
    }
    if (camera==source) source.setOneShotPreviewCallback(this);
  }
}
