// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;

/** JNI 符号锚点：对应 libidroidpanel.so 的 Java_dev_idroid_panel_VideoFrames_*。 */
public final class VideoFrames {
    public static native ByteBuffer map(int fd, int length);

    public static native void unmap(ByteBuffer data);

    public static native boolean reduce(ByteBuffer dst, ByteBuffer y, ByteBuffer u, ByteBuffer v,
                                        int width, int height);

    private VideoFrames() {}
}
