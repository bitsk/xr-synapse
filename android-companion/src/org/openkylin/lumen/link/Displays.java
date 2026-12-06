// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Process;
import android.view.Display;
import android.view.Surface;
import java.util.HashMap;

/** A non-daemon Shizuku UserService. Only launches exported launcher activities on
 * non-secure displays owned here. No networking, arbitrary intents or command interface. */
public final class Displays extends IDisplays.Stub {
  static final String CLIENT = "org.openkylin.lumen.link";
  static final int WIDTH=576, HEIGHT=1024, DPI=224;
  final Context shell;
  final int clientUid;
  final HashMap<Integer,VirtualDisplay> owned = new HashMap<>();
  public Displays(Context context) throws Exception {
    if (Process.myUid()!=2000) throw new SecurityException("Wireless debugging permission required");
    shell=context.createPackageContext("com.android.shell",0);
    clientUid=shell.getPackageManager().getPackageUid(CLIENT,0);
  }
  private void checkCaller() {
    if (Binder.getCallingUid()!=clientUid) throw new SecurityException("Unrecognized client");
  }
  @Override public synchronized int create(String pkg, Surface encoder) {
    checkCaller();
    long token=Binder.clearCallingIdentity();
    VirtualDisplay virtual=null;
    try {
      if (encoder==null || !encoder.isValid() || owned.size()>=2 || pkg==null
          || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") || pkg.equals(CLIENT)
          || shell.getSystemService(KeyguardManager.class).isKeyguardLocked()) return -1;
      Intent launch=shell.getPackageManager().getLaunchIntentForPackage(pkg);
      if (launch==null || launch.getComponent()==null || !pkg.equals(launch.getComponent().getPackageName())
          || !launch.resolveActivityInfo(shell.getPackageManager(),0).exported) return -1;
      virtual=shell.getSystemService(DisplayManager.class).createVirtualDisplay("Lumen Link",WIDTH,HEIGHT,DPI,
          encoder,DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
          | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | DisplayManager.VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL);
      if (virtual==null) return -1;
      int id=virtual.getDisplay().getDisplayId();
      launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
      if (id<=Display.DEFAULT_DISPLAY || !shell.getSystemService(ActivityManager.class).isActivityStartAllowedOnDisplay(shell,id,launch)) return -1;
      ActivityOptions options=ActivityOptions.makeBasic().setLaunchDisplayId(id);
      shell.startActivity(launch,options.toBundle());
      owned.put(id,virtual);
      virtual=null;
      return id;
    } finally {
      if (virtual!=null) virtual.release();
      if (encoder!=null) encoder.release();
      Binder.restoreCallingIdentity(token);
    }
  }
  @Override public synchronized void release(int id) {
    checkCaller();
    VirtualDisplay display=owned.remove(id);
    if (display!=null) display.release();
  }
  @Override public synchronized void destroy() {
    int uid=Binder.getCallingUid();
    if (uid!=clientUid && uid!=Process.myUid()) throw new SecurityException();
    for (VirtualDisplay display : owned.values()) display.release();
    owned.clear();
    System.exit(0);
  }
}
