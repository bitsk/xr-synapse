// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;
import android.view.Surface;
interface IDisplays {
    int create(String launcherPackage, in Surface encoder) = 1;
    void release(int ownedDisplayId) = 2;
    void destroy() = 16777114;
}
