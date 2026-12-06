// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;
import android.accessibilityservice.*;
import android.app.KeyguardManager;
import android.graphics.*;
import android.os.Bundle;
import android.view.accessibility.*;
import org.json.JSONObject;

public final class Touch extends AccessibilityService {
  static volatile Touch active;
  private float startX, startY;
  private boolean pressed;
  @Override
  protected void onServiceConnected() {
    active = this;
  }
  @Override
  public void onDestroy() {
    if (active == this)
      active = null;
    super.onDestroy();
  }
  @Override
  public void onAccessibilityEvent(AccessibilityEvent event) {}
  @Override
  public void onInterrupt() {
    pressed = false;
  }
  void input(Link session, JSONObject msg) {
    AccessibilityNodeInfo root = getRootInActiveWindow();
    if (!session.controlling() || getSystemService(KeyguardManager.class).isKeyguardLocked()
        || root == null || !session.app.equals(String.valueOf(root.getPackageName()))) {
      pressed = false;
      return;
    }
    String op = msg.optString("op");
    if (op.equals("nav")) {
      int action;
      switch (msg.optString("action")) {
        case "back":
          action = GLOBAL_ACTION_BACK;
          break;
        case "home":
          action = GLOBAL_ACTION_HOME;
          break;
        case "recent":
          action = GLOBAL_ACTION_RECENTS;
          break;
        default:
          return;
      }
      performGlobalAction(action);
      pressed = false;
      return;
    }
    AccessibilityNodeInfo field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (op.equals("text") || op.equals("key")) {
      if (field == null || !field.isEditable() || field.isPassword() || !field.isFocused()
          || !session.app.equals(String.valueOf(field.getPackageName())))
        return;
      String old = field.getText() == null ? "" : field.getText().toString(),
             value = msg.optString("value", "");
      int a = field.getTextSelectionStart(), b = field.getTextSelectionEnd();
      if (a < 0 || b < 0 || a > old.length() || b > old.length())
        return;
      int lo = Math.min(a, b), hi = Math.max(a, b);
      if (op.equals("key")) {
        if (!msg.optBoolean("down"))
          return;
        int k = msg.optInt("code"), meta = msg.optInt("meta");
        if (k == 67) {
          if (lo == hi && lo > 0)
            lo = old.offsetByCodePoints(lo, -1);
          value = "";
        } else if (k == 21 || k == 22) {
          int pos = k == 21 ? (lo > 0 ? old.offsetByCodePoints(lo, -1) : 0)
                            : (hi < old.length() ? old.offsetByCodePoints(hi, 1) : hi);
          select(field, pos);
          return;
        } else if ((meta & 0x1002) == 0) {
          int c = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                      .get(k, meta);
          if (c <= 0 || !Character.isValidCodePoint(c) || Character.isISOControl(c))
            return;
          value = new String(Character.toChars(c));
        } else
          return;
      }
      if (value.length() > 4096 || old.length() > 65536)
        return;
      Bundle args = new Bundle();
      args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
          old.substring(0, lo) + value + old.substring(hi));
      if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        select(field, lo + value.length());
      return;
    }
    if (!op.equals("down") && !op.equals("up") && !op.equals("scroll"))
      return;
    Rect rect = new Rect();
    root.getBoundsInScreen(rect);
    int vw = msg.optInt("width"), vh = msg.optInt("height");
    int cw = session.captureWidth, ch = session.captureHeight;
    if (rect.isEmpty() || vw <= 0 || vh <= 0 || cw <= 0 || ch <= 0)
      return;
    float scale = Math.min((float) vw / cw, (float) vh / ch);
    float u = (msg.optInt("x") - (vw - cw * scale) / 2) / (scale * cw),
          v = (msg.optInt("y") - (vh - ch * scale) / 2) / (scale * ch);
    if (!(u >= 0 && u < 1 && v >= 0 && v < 1)) {
      pressed = false;
      return;
    }
    float x = rect.left + u * rect.width(), y = rect.top + v * rect.height();
    if (op.equals("down")) {
      startX = x;
      startY = y;
      pressed = true;
      return;
    }
    Path path = new Path();
    long duration = 75;
    if (op.equals("scroll")) {
      float end = Math.max(rect.top + 1,
          Math.min(rect.bottom - 1,
              y - Math.signum((float) msg.optDouble("scroll")) * rect.height() * .32f));
      path.moveTo(x, y);
      path.lineTo(x, end);
      duration = 240;
    } else {
      if (!pressed || !rect.contains((int) startX, (int) startY))
        return;
      pressed = false;
      path.moveTo(startX, startY);
      if (Math.hypot(x - startX, y - startY) > 5) {
        path.lineTo(x, y);
        duration = 250;
      }
    }
    dispatchGesture(new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                        .build(),
        null, null);
  }
  private void select(AccessibilityNodeInfo f, int pos) {
    Bundle args = new Bundle();
    args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos);
    args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos);
    f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
  }
}
