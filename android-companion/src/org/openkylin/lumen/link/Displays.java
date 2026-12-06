// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Process;
import android.view.Display;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

/** A non-daemon Shizuku UserService. Allocates at most two non-secure, own-content-only displays. No networking, arbitrary intents or command interface. */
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
      if (encoder==null || !encoder.isValid() || owned.size()>=2 || shell.getSystemService(KeyguardManager.class).isKeyguardLocked()) return -1;
      if (pkg==null || pkg.equals(CLIENT) || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) return -1;
      Intent launch=Launchers.forPackage(shell.getPackageManager(),pkg);
      if (launch==null || launch.getComponent()==null || !pkg.equals(launch.getComponent().getPackageName())
          || !launch.resolveActivityInfo(shell.getPackageManager(),0).exported) return -1;
      virtual=shell.getSystemService(DisplayManager.class).createVirtualDisplay("Lumen Link",WIDTH,HEIGHT,DPI,
          encoder,DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
          | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
      if (virtual==null) return -1;
      int id=virtual.getDisplay().getDisplayId();
      if (id<=Display.DEFAULT_DISPLAY) return -1;
      // The authorized shell service uses its own Activity Manager entry point.
      // Only a locally resolved, exported activity and a display created above can be selected.
      ArrayList<String> args=new ArrayList<>(Arrays.asList("/system/bin/am","start","--user","current",
          "--display",Integer.toString(id),"-f",Integer.toString(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
          "-n",launch.getComponent().flattenToString()));
      if (launch.getAction()!=null) args.addAll(Arrays.asList("-a",launch.getAction()));
      if (launch.getCategories()!=null) for (String category : launch.getCategories())
        args.addAll(Arrays.asList("-c",category));
      if (launch.getData()!=null) args.addAll(Arrays.asList("-d",launch.getDataString()));
      if (launch.getType()!=null) args.addAll(Arrays.asList("-t",launch.getType()));
      java.lang.Process start=new ProcessBuilder(args).redirectOutput(new java.io.File("/dev/null"))
          .redirectError(new java.io.File("/dev/null")).start();
      try {
        if (!start.waitFor(4,TimeUnit.SECONDS) || start.exitValue()!=0) return -1;
      } finally { start.destroy(); }
      owned.put(id,virtual);
      virtual=null;
      return id;
    } catch (java.io.IOException unavailable) {
      return -1;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return -1;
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
