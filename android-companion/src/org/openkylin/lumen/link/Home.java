// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import java.util.*;

public final class Home extends Activity {
  private LinearLayout page;
  private String last = "";
  private boolean dark, expanded, manualDisconnect;
  private long scanAt;
  private AlertDialog pairing;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Runnable refresh = new Runnable() {
    public void run() {
      Link l = Link.current;
      boolean paired = getSharedPreferences("link", 0).contains("head");
      if (!paired && (l == null || !l.pairing()) && SystemClock.elapsedRealtime() >= scanAt) {
        scanAt = SystemClock.elapsedRealtime() + 7000;
        service("discover");
      }
      String[] devices = l == null ? new String[0] : l.devices();
      boolean online = l != null && l.connected(), casting = l != null && l.projecting();
      boolean notice = Notices.current != null, touch = Touch.active != null;
      boolean overlay = Settings.canDrawOverlays(Home.this);
      String key = Arrays.toString(devices) + paired + online + casting + notice + touch + overlay
          + expanded + manualDisconnect + (l!=null && l.multi.ready()) + (l!=null && l.multi.enabled()) + Link.status();
      if (!key.equals(last)) {
        last = key;
        page.removeAllViews();
        if (paired) connected(l, online, casting, notice, touch, overlay);
        else nearby(devices);
      }
      ui.postDelayed(this, 500);
    }
  };
  private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
  private int color(int day, int night) { return dark ? night : day; }
  private int ink() { return color(0xff172e41, 0xffe5f1fb); }
  private int muted() { return color(0xff456174, 0xffb9cbd9); }
  private int blue() { return color(0xff155e9d, 0xff9ad0ff); }
  private GradientDrawable shape(int fill, int radius) {
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(fill);
    bg.setCornerRadius(dp(radius));
    return bg;
  }
  private LinearLayout column() {
    LinearLayout col = new LinearLayout(this);
    col.setOrientation(LinearLayout.VERTICAL);
    return col;
  }
  private LinearLayout card() {
    LinearLayout section = column();
    section.setPadding(dp(20), dp(18), dp(20), dp(18));
    section.setBackground(shape(color(0xffffffff, 0xff1d2c38), 20));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.topMargin = dp(14);
    page.addView(section, lp);
    return section;
  }
  private TextView label(LinearLayout parent, String text, int size, int tint, boolean bold) {
    TextView v = new TextView(this);
    v.setText(text);
    v.setTextSize(size);
    v.setTextColor(tint);
    if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
    parent.addView(v);
    return v;
  }
  private Button action(LinearLayout parent, String name, boolean primary, Runnable click) {
    Button b = new Button(this);
    b.setText(name);
    b.setAllCaps(false);
    b.setMinHeight(dp(52));
    b.setTextSize(16);
    b.setTextColor(primary ? 0xffffffff : blue());
    b.setBackground(shape(primary ? 0xff155e9d : color(0xffe6f2fc, 0xff283f51), 14));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.topMargin = dp(10);
    parent.addView(b, lp);
    b.setOnClickListener(v -> click.run());
    return b;
  }
  private void nearby(String[] names) {
    label(page, "Lumen Link", 32, ink(), true);
    label(page, "同一 Wi-Fi 下的头显", 16, muted(), false);
    if (names.length == 0)
      label(card(), "正在寻找附近头显…", 18, muted(), false);
    for (String name : names) {
      LinearLayout host = card();
      action(host, name, false, () -> pair(name));
    }
    if (Link.status().contains("配对") || Link.status().contains("批准"))
      label(page, Link.status(), 15, muted(), false);
  }
  private void pair(String name) {
    Link l = Link.current;
    if (l == null || !l.pair(name)) return;
    EditText digits = new EditText(this);
    digits.setSingleLine();
    digits.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    digits.setFilters(new InputFilter[] {new InputFilter.LengthFilter(6)});
    digits.setGravity(Gravity.CENTER);
    digits.setLetterSpacing(.35f);
    digits.setTextSize(30);
    digits.setHint("○○○○○○");
    digits.setContentDescription("头显上的六位配对码");
    digits.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    pairing = new AlertDialog.Builder(this).setTitle(name).setMessage("输入头显上显示的六位配对码")
        .setNeutralButton("扫码", null).setView(digits).setNegativeButton("取消", (d,w) -> l.cancelPair()).create();
    pairing.setOnCancelListener(d -> l.cancelPair());
    digits.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
      public void onTextChanged(CharSequence s,int start,int before,int count) {}
      public void afterTextChanged(Editable text) {
        if (text.toString().matches("[0-9]{6}")) {
          l.confirm(text.toString());
          pairing.dismiss();
        }
      }
    });
    pairing.show();
    pairing.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
        startActivityForResult(new Intent(this,Scan.class), 12));
    digits.requestFocus();
    pairing.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
  }
  private void connected(Link l, boolean online, boolean casting, boolean notice, boolean touch, boolean overlay) {
    label(page, "Lumen Link", 32, ink(), true);
    LinearLayout host = card();
    LinearLayout row = new LinearLayout(this);
    row.setGravity(Gravity.CENTER_VERTICAL);
    host.addView(row);
    TextView title = label(row, getSharedPreferences("link", 0).getString("name", "我的头显"), 23, ink(), true);
    title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    Button more = new Button(this);
    more.setText("⋮");
    more.setTextSize(22);
    more.setTextColor(ink());
    more.setBackgroundColor(0);
    more.setContentDescription("连接选项");
    row.addView(more,dp(48),dp(48));
    more.setOnClickListener(v -> {
      PopupMenu menu = new PopupMenu(this, v);
      menu.getMenu().add(online ? "断开" : "重新连接");
      menu.getMenu().add("解除配对");
      menu.setOnMenuItemClickListener(item -> {
        if (item.getTitle().equals("解除配对")) {
          new AlertDialog.Builder(this).setMessage("解除与此头显的配对？")
              .setNegativeButton("取消", null).setPositiveButton("解除配对", (d,w) -> {
                if (l != null) l.forget(); else getSharedPreferences("link", 0).edit().clear().apply();
                manualDisconnect = false;
              }).show();
        } else if (online) {
          getSharedPreferences("link",0).edit().putBoolean("disconnected",true).apply();
          manualDisconnect = true;
          stopService(new Intent(this, Link.class));
        } else {
          getSharedPreferences("link",0).edit().remove("disconnected").apply();
          manualDisconnect = false;
          service("connect");
        }
        return true;
      });
      menu.show();
    });
    TextView badge = label(host, (online ? "● 在线" : "○ 离线") + (l!=null && l.multi.ready() ? "   ·   多窗虚拟屏" : "   ·   标准单屏"), 14,
        online ? color(0xff116647,0xff8ce0bc) : muted(), true);
    badge.setPadding(dp(10), dp(5), dp(10), dp(5));
    badge.setBackground(shape(color(0xffe7f4ee,0xff243b34), 20));
    badge.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
    action(host, casting ? "停止投屏" : "投屏到头显", true, () -> {
      if (casting) service("end_project");
      else startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(),10);
    }).setEnabled(online);
    LinearLayout share = card();
    label(share, "快捷互传", 20, ink(), true);
    LinearLayout tiles = new LinearLayout(this);
    share.addView(tiles);
    Button file = action(tiles, "↑  发送文件", false, () ->
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
          .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 11));
    Button clip = action(tiles, "▤  发送剪贴板", false, () -> {
      if (l == null || !hasWindowFocus()) return;
      ClipData data = getSystemService(ClipboardManager.class).getPrimaryClip();
      if (data != null && data.getItemCount() > 0 && data.getItemAt(0).getText() != null)
        l.offerText(data.getItemAt(0).getText().toString());
    });
    for (Button b : new Button[]{file,clip}) {
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,-2,1);
      lp.setMargins(0, dp(12), b == file ? dp(8) : 0, 0);
      b.setLayoutParams(lp);
      b.setEnabled(online);
    }
    LinearLayout permissions = card();
    boolean ready = notice && touch && overlay;
    TextView heading = label(permissions, ready ? "全部就绪 ✓" : "权限与增强", 20, ready ? blue() : ink(), true);
    heading.setOnClickListener(v -> { expanded = !expanded; last = ""; });
    if (ready && !expanded) return;
    action(permissions,(notice ? "✓  " : "")+"通知同步",false,
        () -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
    action(permissions,(touch ? "✓  " : "")+"触控无障碍",false,
        () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
    action(permissions,(overlay ? "✓  " : "")+"悬浮与后台拉起",false,
        () -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:"+getPackageName()))));
    if (l!=null) {
      action(permissions, (l.multi.ready() ? "✓  " : "") + "多窗独立虚拟屏", false, () -> {
        if (l.multi.ready()) { l.multi.enable(false); return; }
        new AlertDialog.Builder(this).setTitle("多窗独立虚拟屏")
            .setMessage("在手机上通过无线调试启动 Shizuku，再允许 Lumen Link 创建应用显示。")
            .setPositiveButton("启用", (d,w) -> l.multi.enable(true)).setNegativeButton("取消", null).show();
      });
    }
  }
  private void service(String action) {
    startForegroundService(new Intent(this,Link.class).setAction(action));
  }
  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    ScrollView scroll = new ScrollView(this);
    page = column();
    page.setPadding(dp(20),dp(24),dp(20),dp(24));
    scroll.setOnApplyWindowInsetsListener((v,insets) -> {
      android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
      v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
      return insets;
    });
    scroll.addView(page);
    setContentView(scroll);
    manualDisconnect = getSharedPreferences("link",0).getBoolean("disconnected", false);
  }
  @Override public void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    out.putBoolean("disconnected",manualDisconnect);
  }
  @Override protected void onResume() {
    super.onResume();
    if (getSharedPreferences("link",0).contains("head") && !manualDisconnect) service("connect");
    ui.post(refresh);
  }
  @Override public void onWindowFocusChanged(boolean focus) {
    super.onWindowFocusChanged(focus);
    Link l=Link.current;
    if (focus && l != null) {
      l.takeClipboard(this);
      if ("otp".equals(getIntent().getAction()) && Notices.current != null) {
        getIntent().setAction(null);
        Notices.current.chooseOtp(this,l);
      }
    }
  }
  @Override protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (hasWindowFocus()) onWindowFocusChanged(true);
  }
  @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
  @Override protected void onActivityResult(int req,int result,Intent data) {
    super.onActivityResult(req,result,data);
    if (result != RESULT_OK || data == null) return;
    if (req == 12 && pairing != null && pairing.isShowing() && Link.current != null) {
      String value = data.getStringExtra("digits");
      if (value != null && value.matches("[0-9]{6}")) {
        Link.current.confirm(value);
        pairing.dismiss();
      }
    }
    if (req == 10) startForegroundService(new Intent(this,Link.class).setAction("project").putExtra("grant",data));
    if (req == 11 && Link.current != null) {
      ClipData clips = data.getClipData();
      if (clips == null && data.getData()!=null) Link.current.offerFile(data.getData());
      else if (clips != null && clips.getItemCount() <= Link.MAX_BATCH)
        for (int i=0; i<clips.getItemCount(); i++) Link.current.offerFile(clips.getItemAt(i).getUri());
      else Toast.makeText(this,"一次最多发送 " + Link.MAX_BATCH + " 个文件",Toast.LENGTH_SHORT).show();
    }
  }
}
