// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.DocumentsContract;

final class Launchers {
  private static Intent directory() {
    return new Intent(Intent.ACTION_VIEW).setDataAndType(
        DocumentsContract.buildRootUri("com.android.externalstorage.documents", "primary"),
        DocumentsContract.Root.MIME_TYPE_ITEM);
  }

  static ResolveInfo files(PackageManager pm) {
    int flags = PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY;
    ResolveInfo target = pm.resolveActivity(directory(), flags);
    if (target == null || target.activityInfo == null || !target.activityInfo.exported)
      return null;
    // A resolver/chooser is not a file manager.
    for (ResolveInfo match : pm.queryIntentActivities(directory(), flags))
      if (target.activityInfo.packageName.equals(match.activityInfo.packageName)
          && target.activityInfo.name.equals(match.activityInfo.name)) return target;
    return null;
  }

  static Intent forPackage(PackageManager pm, String pkg) {
    Intent launcher = pm.getLaunchIntentForPackage(pkg);
    if (launcher != null) return launcher;
    ResolveInfo manager = files(pm);
    if (manager == null || !pkg.equals(manager.activityInfo.packageName)) return null;
    return directory().setComponent(new ComponentName(pkg, manager.activityInfo.name));
  }
}
