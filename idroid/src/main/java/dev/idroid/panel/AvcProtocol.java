// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;

/** JNI 符号锚点：对应 libidroidpanel.so 的 Java_dev_idroid_panel_AvcProtocol_packNative。 */
public final class AvcProtocol {
    public static native boolean packNative(ByteBuffer dst, int offset, ByteBuffer y, int yRow,
                                            ByteBuffer u, int uRow, ByteBuffer v, int vRow,
                                            int width, int height, boolean tenBit, boolean fullRange);

    private AvcProtocol() {}
}
