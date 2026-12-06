// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Resume a previously enabled, enrolled connection after the OS replaces this APK. */
public final class AfterUpdate extends BroadcastReceiver {
  @Override public void onReceive(Context context, Intent intent) {
    if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
    SharedPreferences prefs = context.getSharedPreferences("link", 0);
    if (prefs.contains("head") && !prefs.getBoolean("disconnected", false))
      context.startForegroundService(new Intent(context, Link.class).setAction("connect"));
  }
}
