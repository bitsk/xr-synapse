// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.LinkedHashSet;

/** The share sheet grants access only to content chosen in another application. */
public final class Share extends Activity {
  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    Intent intent = getIntent();
    LinkedHashSet<Uri> files = new LinkedHashSet<>();
    try {
      if (Intent.ACTION_SEND.equals(intent.getAction())) {
        files.add(intent.getParcelableExtra(Intent.EXTRA_STREAM));
      } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
        ArrayList<Uri> selection = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
        if (selection != null && selection.size() <= Link.MAX_BATCH)
          files.addAll(selection);
      }
      if (files.stream().anyMatch(u -> u == null || !"content".equals(u.getScheme())))
        files.clear();
    } catch (RuntimeException badIntent) {
      files.clear();
    }
    Link link = Link.current;
    AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("发送到头显")
        .setOnDismissListener(d -> finish());
    if (link == null || !link.connected()) {
      dialog.setMessage("请先在 Lumen Link 中连接头显。").setPositiveButton("好", null);
    } else if (files.isEmpty()) {
      dialog.setMessage("请选择 1 至 " + Link.MAX_BATCH + " 个文件。").setPositiveButton("好", null);
    } else {
      dialog.setMessage("向 " + link.headName() + " 发送 " + files.size() + " 个文件？")
          .setNegativeButton("取消", null)
          .setPositiveButton("发送", (d, w) -> {
            // Hold URI grants until the service finishes reading, even after this Activity exits.
            for (Uri file : files) {
              Intent forward = new Intent(this, Link.class).setAction("share").setData(file)
                  .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
              startService(forward);
            }
          });
    }
    dialog.show();
  }
}
