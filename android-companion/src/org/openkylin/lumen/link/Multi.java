// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.util.SparseArray;
import java.nio.ByteBuffer;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/** The main thread owns the display table. Each encoder writes only its own stream. */
final class Multi implements ServiceConnection {
  final Link link;
  final Handler main = new Handler(Looper.getMainLooper());
  final Shizuku.UserServiceArgs args;
  final SparseArray<Screen> screens = new SparseArray<>();
  private volatile IDisplays service;
  private boolean binding;
  volatile String stage = "idle";
  private static final int REQUEST=27;
  private final Shizuku.OnBinderReceivedListener available = this::bind;
  private final Shizuku.OnBinderDeadListener died = this::lost;
  private final Shizuku.OnRequestPermissionResultListener grant = (request,result) -> {
    if (request==REQUEST && result==PackageManager.PERMISSION_GRANTED) bind();
  };
  static final class Screen {
    final String pkg;
    final Wire peer;
    final int stream;
    Avc codec;
    int display=-1;
    volatile boolean active;
    Screen(String pkg,Wire peer,int stream) { this.pkg=pkg; this.peer=peer; this.stream=stream; }
  }
  Multi(Link link) {
    this.link=link;
    args=new Shizuku.UserServiceArgs(new ComponentName(link,Displays.class)).processNameSuffix("display")
        .version(4).daemon(false).debuggable(false);
    Shizuku.addRequestPermissionResultListener(grant,main);
    Shizuku.addBinderDeadListener(died,main);
    Shizuku.addBinderReceivedListenerSticky(available,main);
  }
  boolean ready() { return service!=null; }
  boolean enabled() { return link.getSharedPreferences("link",0).getBoolean("multi",false); }
  void enable(boolean on) {
    link.getSharedPreferences("link",0).edit().putBoolean("multi",on).apply();
    if (!on) { unbind(); return; }
    try {
      if (!Shizuku.pingBinder() || Shizuku.getUid()!=2000) {
        link.feedback("请先在手机上以无线调试启动 Shizuku");
        return;
      }
      if (Shizuku.checkSelfPermission()!=PackageManager.PERMISSION_GRANTED)
        Shizuku.requestPermission(REQUEST);
      else bind();
    } catch (RuntimeException ex) { link.feedback("多窗授权暂不可用"); }
  }
  void bind() {
    try {
      if (binding || !enabled() || !Shizuku.pingBinder() || Shizuku.getUid()!=2000 ||
          Shizuku.checkSelfPermission()!=PackageManager.PERMISSION_GRANTED) return;
      binding=true;
      Shizuku.bindUserService(args,this);
    } catch (RuntimeException ex) { lost(); }
  }
  @Override public void onServiceConnected(ComponentName name,IBinder binder) {
    if (!binding || !enabled()) return;
    service=IDisplays.Stub.asInterface(binder);
    link.modeChanged();
  }
  @Override public void onServiceDisconnected(ComponentName name) { lost(); }
  private void lost() {
    service=null;
    binding=false;
    clear();
    link.modeChanged();
  }
  private void unbind() {
    clear();
    if (binding) {
      try { Shizuku.unbindUserService(args,this,true); } catch (RuntimeException ignored) {}
    }
    lost();
  }
  void open(Wire peer,int stream,String pkg) {
    if (!link.owns(peer)) return;
    if (service==null || stream<=0 || screens.size()>=2 || screens.get(stream)!=null
        || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
      link.signal(peer,Wire.msg("op","virtual_closed","stream",stream));
      return;
    }
    Screen screen=new Screen(pkg,peer,stream);
    screens.put(stream,screen);
    try {
      PackageManager pm=link.getPackageManager();
      Intent launch=Launchers.forPackage(pm,pkg);
      if (launch==null || launch.getComponent()==null || !pkg.equals(launch.getComponent().getPackageName())
          || !launch.resolveActivityInfo(pm,0).exported) throw new IllegalArgumentException("No exported activity");
      stage="encoder";
      screen.codec=new Avc(Displays.WIDTH,Displays.HEIGHT,new Avc.Output() {
        public void frame(byte[] bytes,boolean config) throws Exception {
          if (!screen.active || !link.owns(peer)) return;
          peer.send(3, ByteBuffer.allocate(4+bytes.length).putInt(stream).put(bytes).array());
        }
        public void failed() { main.post(() -> close(screen)); }
      });
      stage="allocate";
      screen.display=service.create(pkg,screen.codec.surface);
      if (screen.display<=0) throw new IllegalStateException("Display unavailable");
      stage="window";
      waitForWindow(screen,0);
    } catch (Exception denied) { stage += "-" + denied.getClass().getSimpleName(); close(screen); }
  }
  private void waitForWindow(Screen s,int attempt) {
    if (screens.get(s.stream)!=s) return;
    if (!link.owns(s.peer) || attempt>=30) { close(s); return; }
    // The system may refuse a launch or reuse an app task. Confirm display ownership before streaming.
    if (Touch.active==null || Touch.active.window(s.display,s.pkg)==null) {
      main.postDelayed(() -> waitForWindow(s,attempt+1),180);
      return;
    }
    link.signal(s.peer,Wire.msg("op","virtual_opened","stream",s.stream,"package",s.pkg),() -> {
      if (screens.get(s.stream)!=s || !link.owns(s.peer)) return;
      stage="streaming";
      s.active=true;
      s.codec.start();
    });
  }
  void input(Wire owner,int stream,JSONObject event) {
    Screen s=screens.get(stream);
    if (s!=null && s.peer==owner && link.owns(owner) && s.active && Touch.active!=null && event!=null)
      Touch.active.inputDisplay(s.display,s.pkg,event);
  }
  void close(Wire owner,int stream) {
    Screen s=screens.get(stream);
    if (s!=null && s.peer==owner) close(s);
  }
  private void close(Screen s) {
    if (screens.get(s.stream)!=s) return;
    screens.remove(s.stream);
    s.active=false;
    try { if (s.display>0 && service!=null) service.release(s.display); } catch (Exception ignored) {}
    if (s.codec!=null) s.codec.close();
    link.signal(s.peer,Wire.msg("op","virtual_closed","stream",s.stream));
  }
  void clear() { while (screens.size()>0) close(screens.valueAt(0)); }
  void destroy() {
    Shizuku.removeBinderReceivedListener(available);
    Shizuku.removeBinderDeadListener(died);
    Shizuku.removeRequestPermissionResultListener(grant);
    unbind();
  }
}
