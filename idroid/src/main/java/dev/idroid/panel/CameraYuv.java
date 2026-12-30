// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;

/** JNI 符号锚点：对应 libidroidpanel.so 的 Java_dev_idroid_panel_CameraYuv_sameBytes。 */
public final class CameraYuv {
    public static native boolean sameBytes(ByteBuffer a, int first, ByteBuffer b, int second, int length);

    private CameraYuv() {}
}
