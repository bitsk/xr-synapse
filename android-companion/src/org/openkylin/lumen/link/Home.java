// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.*;
import android.content.*;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.provider.Settings;
import android.widget.*;
import java.util.*;
import org.json.*;

public final class Home extends Activity {
  private LinearLayout body;
  private TextView status;
  private EditText code;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Runnable refresh = new Runnable() {
    public void run() {
      status.setText(Link.status());
      ui.postDelayed(this, 750);
    }
  };
  private void button(String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setAllCaps(false);
    b.setOnClickListener(v -> action.run());
    body.addView(b);
  }
  private void service(String action) {
    startForegroundService(new Intent(this, Link.class).setAction(action));
  }
  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    ScrollView scroll = new ScrollView(this);
    body = new LinearLayout(this);
    body.setOrientation(LinearLayout.VERTICAL);
    int pad = (int) (20 * getResources().getDisplayMetrics().density);
    body.setPadding(pad, pad, pad, pad);
    scroll.addView(body);
    setContentView(scroll);
    TextView title = new TextView(this);
    title.setText("灵犀手机互联");
    title.setTextSize(26);
    body.addView(title);
    status = new TextView(this);
    body.addView(status);
    button("查找局域网头显", () -> service("discover"));
    button("选择要配对的头显", () -> {
      Link l = Link.current;
      if (l == null)
        return;
      String[] names = l.devices();
      if (names.length == 0) {
        service("discover");
        return;
      }
      new AlertDialog.Builder(this)
          .setTitle("附近头显")
          .setItems(names, (d, i) -> l.pair(names[i]))
          .show();
    });
    code = new EditText(this);
    code.setHint("头显显示的六位配对码");
    code.setSingleLine();
    code.setInputType(18);
    body.addView(code);
    button("核对配对码", () -> {
      Link l = Link.current;
      if (l != null)
        l.confirm(code.getText().toString());
      code.setText("");
    });
    button("连接已配对头显", () -> service("connect"));
    button("开始共享屏幕", () -> {
      if (Link.current == null || !Link.current.connected()) {
        toast("请先连接头显");
        return;
      }
      MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
      startActivityForResult(m.createScreenCaptureIntent(), 10);
    });
    button("打开头显请求的应用", () -> {
      Link l = Link.current;
      if (l != null)
        l.launchRequested(this);
    });
    button("允许投屏控制", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
    button("选择共享通知权限",
        () -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
    button("允许显示连接和测试通知", () -> {
      if (Build.VERSION.SDK_INT >= 33
          && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0)
        requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 15);
    });
    button("发送本机测试通知", () -> {
      if (Link.current == null || !Link.current.connected()) {
        toast("请先连接头显");
        return;
      }
      getSystemService(NotificationManager.class)
          .notify("link-check", 2,
              new Notification.Builder(this, "connection")
                  .setSmallIcon(android.R.drawable.ic_dialog_info)
                  .setContentTitle("手机互联通知测试")
                  .setVisibility(Notification.VISIBILITY_PUBLIC)
                  .setAutoCancel(true)
                  .build());
    });
    button("响应头显验证码请求", () -> {
      Link l = Link.current;
      Notices n = Notices.current;
      if (l != null && n != null)
        n.chooseOtp(this, l);
    });
    button("选择文件发送到头显", () -> {
      Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                     .setType("*/*")
                     .addCategory(Intent.CATEGORY_OPENABLE);
      startActivityForResult(i, 11);
    });
    button("向头显提供剪贴板文本", () -> {
      if (!hasWindowFocus())
        return;
      ClipboardManager c = getSystemService(ClipboardManager.class);
      ClipData data = c.getPrimaryClip();
      if (data == null || data.getItemCount() == 0)
        return;
      CharSequence text = data.getItemAt(0).getText();
      Link l = Link.current;
      if (l != null && text != null)
        l.offerText(text.toString());
    });
    button("接收已批准的剪贴板文本", () -> {
      Link l = Link.current;
      if (l != null && hasWindowFocus())
        l.takeClipboard(this);
    });
    button("停止连接与投屏", () -> stopService(new Intent(this, Link.class)));
    button("解除本机配对", () -> {
      Link l = Link.current;
      if (l != null)
        l.forget();
      else
        getSharedPreferences("link", 0).edit().clear().commit();
      toast("配对已清除");
    });

  }
  private void toast(String s) {
    Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
  }
  @Override
  protected void onResume() {
    super.onResume();
    ui.post(refresh);
  }
  @Override
  protected void onPause() {
    ui.removeCallbacks(refresh);
    super.onPause();
  }
  @Override
  protected void onActivityResult(int req, int result, Intent data) {
    super.onActivityResult(req, result, data);
    if (result != RESULT_OK || data == null)
      return;
    if (req == 10)
      startForegroundService(
          new Intent(this, Link.class).setAction("project").putExtra("grant", data));
    if (req == 11 && data.getData() != null && Link.current != null)
      Link.current.offerFile(data.getData());
  }
}
