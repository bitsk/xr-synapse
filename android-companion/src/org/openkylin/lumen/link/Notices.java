// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;
import android.app.Notification;
import android.service.notification.*;

public final class Notices extends NotificationListenerService {
  static volatile Notices current;
  @Override
  public void onListenerConnected() {
    current = this;
  }
  @Override
  public void onListenerDisconnected() {
    if (current == this)
      current = null;
  }
  void chooseOtp(Home home, Link link) {
    if (!link.awaitingOtp())
      return;
    java.util.ArrayList<String> labels = new java.util.ArrayList<>(),
                                keys = new java.util.ArrayList<>();
    for (StatusBarNotification n : getActiveNotifications()) {
      if (n.getNotification().visibility == Notification.VISIBILITY_SECRET || n.isOngoing())
        continue;
      labels.add(n.getPackageName());
      keys.add(n.getKey());
    }
    if (!labels.isEmpty())
      new android.app.AlertDialog.Builder(home)
          .setTitle("选择本次发送验证码的通知")
          .setItems(labels.toArray(new String[0]),
              (dialog, index) -> {
                if (!link.awaitingOtp())
                  return;
                for (StatusBarNotification n :
                    getActiveNotifications(new String[] {keys.get(index)})) {
                  CharSequence value =
                      n.getNotification().extras.getCharSequence(Notification.EXTRA_TEXT);
                  if (value == null || value.length() > 512
                      || n.getNotification().visibility == Notification.VISIBILITY_SECRET)
                    continue;
                  java.util.regex.Matcher match =
                      java.util.regex.Pattern.compile("(?<![0-9])[0-9]{4,8}(?![0-9])")
                          .matcher(value);
                  if (match.find())
                    link.shareOtp(match.group());
                }
              })
          .setNegativeButton("取消", null)
          .show();
  }
  @Override
  public void onNotificationPosted(StatusBarNotification sbn) {
    Link link = Link.current;
    if (link == null || !link.connected()
        || (sbn.getPackageName().equals(getPackageName()) && !"link-check".equals(sbn.getTag()))
        || sbn.isOngoing())
      return;
    Notification n = sbn.getNotification();
    // Honor the publisher's visibility and Android's sensitive-notification redaction.
    CharSequence title = n.visibility == Notification.VISIBILITY_PUBLIC
        ? n.extras.getCharSequence(Notification.EXTRA_TITLE)
        : null;
    link.notice(sbn.getPackageName(), title == null ? "新通知" : title.toString());
  }
}
