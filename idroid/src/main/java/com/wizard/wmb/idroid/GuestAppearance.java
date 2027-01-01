// SPDX-License-Identifier: GPL-3.0-or-later

package com.wizard.wmb.idroid;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * iOS 当前生效的明暗外观，直接读取 guest 写入的偏好 plist。
 *
 * <p>iOS 的浅色/深色切换会更新 {@code .GlobalPreferences.plist} 的
 * {@code AppleInterfaceStyle}（深色为 {@code Dark}，浅色无此键）以及
 * {@code com.apple.uikitservices.userInterfaceStyleMode.plist} 的
 * {@code UserInterfaceStyleMode}（0=自动，1=浅色，2=深色；自动模式另写
 * {@code MostRecentAutomaticMode}）。这里只读这两份真实状态文件，不再从窗口像素猜测主题。
 *
 * <p>每次读取都重新读取文件内容，不用 mtime/size 做缓存：guest 的 1↔2 切换长度完全相同，
 * 且偏好写入经常是原子替换，秒级时间戳可能不变化；任何基于 stat 的缓存都可能永久停在旧值。
 */
final class GuestAppearance {
    private static final String PREFERENCES = "root/private/var/mobile/Library/Preferences/";
    private static final String GLOBAL_PREFERENCES = ".GlobalPreferences.plist";
    private static final String MANAGED_PREFERENCES =
            "root/private/var/Managed Preferences/mobile/.GlobalPreferences.plist";
    private static final String STYLE_MODE = "com.apple.uikitservices.userInterfaceStyleMode.plist";

    /** 一份偏好文件的解析结果。present=false 表示文件缺失或内容暂时不完整。 */
    private static final class Snapshot {
        boolean present;
        Boolean explicit; // .GlobalPreferences: AppleInterfaceStyle（Dark=true / Light=false）
        Integer mode;     // UserInterfaceStyleMode: 0 自动，1 浅色，2 深色
        Boolean auto;     // MostRecentAutomaticMode: 1 浅色，2 深色
        long stamp = Long.MIN_VALUE;
    }

    private GuestAppearance() { }

    /** true = 深色，false = 浅色，null = 还没有可读的有效记录。 */
    static Boolean read(Context c) {
        if (c == null) return null;
        return readDirectory(Kernel.home(c));
    }

    /** 从 guest 根目录读取当前外观；单测可直接指向临时目录。 */
    static Boolean readDirectory(File home) {
        if (home == null) return null;
        Snapshot global = readFile(new File(home, PREFERENCES + GLOBAL_PREFERENCES), true);
        Snapshot managed = readFile(new File(home, MANAGED_PREFERENCES), true);
        Snapshot style = readFile(new File(home, PREFERENCES + STYLE_MODE), false);
        return resolve(global, managed, style);
    }

    private static Snapshot readFile(File file, boolean globalPreferences) {
        if (!file.isFile() || !file.canRead()) return null;
        long stamp = file.lastModified();
        byte[] data = readBytes(file);
        if (data == null || data.length == 0) return null;
        Snapshot s = globalPreferences ? globalSnapshot(data) : styleSnapshot(data);
        if (s == null) return null;
        s.stamp = stamp;
        return s;
    }

    private static Snapshot globalSnapshot(byte[] data) {
        if (!hasTopLevelDict(data)) return null;
        Snapshot s = new Snapshot();
        s.present = true;
        Object style = lookup(data, "AppleInterfaceStyle");
        if (style instanceof String) {
            String text = (String) style;
            if ("Dark".equalsIgnoreCase(text)) s.explicit = Boolean.TRUE;
            else if ("Light".equalsIgnoreCase(text)) s.explicit = Boolean.FALSE;
        } else if (style instanceof Boolean) {
            s.explicit = (Boolean) style;
        }
        return s;
    }

    private static Snapshot styleSnapshot(byte[] data) {
        if (!hasTopLevelDict(data)) return null;
        Snapshot s = new Snapshot();
        s.present = true;
        Integer mode = intValue(lookup(data, "UserInterfaceStyleMode"));
        if (mode != null && mode >= 0 && mode <= 2) s.mode = mode;
        s.auto = styleValue(lookup(data, "MostRecentAutomaticMode"));
        return s;
    }

    /**
     * 汇总两份偏好的优先级，处理自动模式、键缺失以及两份文件短暂不同步：
     * <ul>
     *   <li>手动模式（UserInterfaceStyleMode 1/2）是用户在 iOS 设置里的明确选择，优先于可能尚未刷新完的
     *       AppleInterfaceStyle；只有更新的显式 AppleInterfaceStyle 写入（如控制中心/系统切换）才覆盖它。</li>
     *   <li>自动模式（0）下 AppleInterfaceStyle 是当前实际生效的外观，MostRecentAutomaticMode 作为补充，
     *       两者冲突时取时间更新的一个。</li>
     *   <li>没有模式文件时用全局偏好的显式键/无键浅色判断，绝不把“暂时读不到文件”当成深色。</li>
     * </ul>
     */
    private static Boolean resolve(Snapshot global, Snapshot managed, Snapshot style) {
        boolean gValid = global != null && global.present;
        Boolean gExplicit = gValid ? global.explicit : null;
        long gStamp = global != null ? global.stamp : Long.MIN_VALUE;

        if (style != null && style.present) {
            if (style.mode != null && (style.mode == 1 || style.mode == 2)) {
                boolean styleDark = style.mode == 2;
                if (gValid && gExplicit != null && gExplicit.booleanValue() != styleDark
                        && gStamp > style.stamp) {
                    return gExplicit;
                }
                return styleDark ? Boolean.TRUE : Boolean.FALSE;
            }
            if (style.mode != null && style.mode == 0) {
                Boolean auto = style.auto;
                if (gValid) {
                    if (gExplicit != null) {
                        if (auto != null && !auto.equals(gExplicit) && style.stamp > gStamp) return auto;
                        return gExplicit;
                    }
                    // 全局偏好没有 AppleInterfaceStyle：iOS 浅色；但自动模式的深色记录更新时以它为准。
                    if (Boolean.TRUE.equals(auto) && style.stamp >= gStamp) return Boolean.TRUE;
                    return Boolean.FALSE;
                }
                if (auto != null) return auto;
            }
            if (style.auto != null && !gValid) return style.auto;
        }

        if (gValid) {
            if (gExplicit != null) return gExplicit;
            if (style != null && style.present && style.auto != null && style.stamp > gStamp) {
                return style.auto;
            }
            return Boolean.FALSE;
        }
        if (style != null && style.present && style.auto != null) return style.auto;
        if (managed != null && managed.present && managed.explicit != null) return managed.explicit;
        return null;
    }

    private static Integer intValue(Object value) {
        if (value instanceof Number) return ((Number) value).intValue();
        if (value instanceof String) {
            try { return Integer.parseInt(((String) value).trim()); }
            catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    private static Boolean styleValue(Object value) {
        Integer v = intValue(value);
        if (v == null) return null;
        if (v == 2) return Boolean.TRUE;
        if (v == 1) return Boolean.FALSE;
        return null;
    }

    private static boolean hasTopLevelDict(byte[] data) {
        if (data.length >= 8 && data[0] == 'b' && data[1] == 'p' && data[2] == 'l'
                && data[3] == 'i' && data[4] == 's' && data[5] == 't' && data[6] == '0'
                && data[7] == '0') {
            return binaryTopLevelDict(data);
        }
        String xml = new String(data, StandardCharsets.ISO_8859_1);
        return xml.contains("<dict") && xml.contains("</dict>") && xml.contains("</plist>");
    }

    /** 校验 bplist00 trailer、偏移表与顶层对象标记，避免读到写了一半的文件却当成“空字典=浅色”。 */
    private static boolean binaryTopLevelDict(byte[] data) {
        int trailer = data.length - 32;
        if (trailer < 8) return false;
        int offsetSize = data[trailer + 6] & 0xff;
        int refSize = data[trailer + 7] & 0xff;
        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8) return false;
        long objects = unsigned(data, trailer + 8, 8);
        long top = unsigned(data, trailer + 16, 8);
        long table = unsigned(data, trailer + 24, 8);
        if (objects < 1 || top < 0 || top >= objects || table < 8 || table > trailer) return false;
        if (objects > (trailer - table) / offsetSize) return false;
        long start = position(data, table, offsetSize, top);
        return start >= 8 && ((data[(int) start] & 0xf0) == 0xd0);
    }

    private static byte[] readBytes(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            if (file.length() > 8L * 1024 * 1024) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, (int) file.length()));
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (out.size() + n > 8L * 1024 * 1024) return null;
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    /** Top-level value of one key from either an XML or a binary (bplist00) property list. */
    static Object lookup(byte[] data, String wanted) {
        if (data == null || data.length < 8 || wanted == null) return null;
        if (data[0] == 'b' && data[1] == 'p' && data[2] == 'l' && data[3] == 'i'
                && data[4] == 's' && data[5] == 't' && data[6] == '0' && data[7] == '0') {
            return binaryLookup(data, wanted);
        }
        return xmlLookup(data, wanted);
    }

    private static Object xmlLookup(byte[] data, String wanted) {
        String xml = new String(data, StandardCharsets.UTF_8);
        String key = "<key>" + wanted + "</key>";
        int at = xml.indexOf(key);
        if (at < 0) return null;
        int start = at + key.length();
        while (start < xml.length() && Character.isWhitespace(xml.charAt(start))) start++;
        if (xml.startsWith("<string>", start)) {
            int end = xml.indexOf("</string>", start);
            return end < 0 ? null : unescape(xml.substring(start + 8, end));
        }
        if (xml.startsWith("<integer>", start)) {
            int end = xml.indexOf("</integer>", start);
            if (end < 0) return null;
            try { return Long.parseLong(xml.substring(start + 9, end).trim()); }
            catch (NumberFormatException e) { return null; }
        }
        if (xml.startsWith("<true/>", start)) return Boolean.TRUE;
        if (xml.startsWith("<false/>", start)) return Boolean.FALSE;
        return null;
    }

    private static String unescape(String value) {
        return value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
    }

    private static Object binaryLookup(byte[] data, String wanted) {
        int trailer = data.length - 32;
        if (trailer < 8) return null;
        int offsetSize = data[trailer + 6] & 0xff;
        int refSize = data[trailer + 7] & 0xff;
        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8) return null;
        long objects = unsigned(data, trailer + 8, 8);
        long top = unsigned(data, trailer + 16, 8);
        long table = unsigned(data, trailer + 24, 8);
        if (objects < 1 || top < 0 || top >= objects || table < 8 || table > trailer) return null;
        if (objects > (trailer - table) / offsetSize) return null;
        long start = position(data, table, offsetSize, top);
        if (start < 0) return null;
        int[] next = new int[1];
        long count = length(data, data[(int) start] & 0xff, (int) start + 1, next);
        int marker = data[(int) start] & 0xff;
        if ((marker & 0xf0) != 0xd0 || count < 0 || next[0] < 0 || next[0] > table
                || count > (table - next[0]) / refSize / 2) return null;
        int keys = next[0];
        int values = keys + (int) count * refSize;
        for (int i = 0; i < count; i++) {
            long keyRef = unsigned(data, keys + i * refSize, refSize);
            if (keyRef < 0 || keyRef >= objects) continue;
            long keyAt = position(data, table, offsetSize, keyRef);
            if (keyAt < 0) continue;
            String key = string(data, table, keyAt);
            if (!wanted.equals(key)) continue;
            long valueRef = unsigned(data, values + i * refSize, refSize);
            if (valueRef < 0 || valueRef >= objects) return null;
            long valueAt = position(data, table, offsetSize, valueRef);
            return valueAt < 0 ? null : value(data, table, valueAt);
        }
        return null;
    }

    private static Object value(byte[] data, long table, long at) {
        int marker = data[(int) at] & 0xff;
        int type = marker & 0xf0;
        if (type == 0x50 || type == 0x60) return string(data, table, at);
        if (type == 0x10 || type == 0x11 || type == 0x12 || type == 0x13) {
            int bytes = 1 << (marker & 0x0f);
            if (at + 1 + bytes > table) return null;
            return unsigned(data, (int) at + 1, bytes);
        }
        if (marker == 0x08) return Boolean.FALSE;
        if (marker == 0x09) return Boolean.TRUE;
        return null;
    }

    private static String string(byte[] data, long table, long at) {
        int marker = data[(int) at] & 0xff;
        int type = marker & 0xf0;
        if (type != 0x50 && type != 0x60) return null;
        int[] next = new int[1];
        long count = length(data, marker, (int) at + 1, next);
        if (count < 0 || next[0] < 0 || next[0] > table) return null;
        long avail = table - next[0];
        if (type == 0x60 ? count > avail / 2 : count > avail) return null;
        int bytes = (int) (type == 0x60 ? count * 2 : count);
        return new String(data, next[0], bytes,
                type == 0x60 ? StandardCharsets.UTF_16BE : StandardCharsets.US_ASCII);
    }

    private static long length(byte[] data, int marker, int at, int[] next) {
        int n = marker & 0x0f;
        if (n != 0x0f) {
            next[0] = at;
            return n;
        }
        if (at < 0 || at >= data.length) return -1;
        int extended = data[at] & 0xff;
        int power = extended & 0x0f;
        if ((extended & 0xf0) != 0x10 || power > 3) return -1;
        int width = 1 << power;
        if (at + 1 + width > data.length) return -1;
        long count = unsigned(data, at + 1, width);
        next[0] = at + 1 + width;
        return count;
    }

    private static long position(byte[] data, long table, int offsetSize, long ref) {
        if (ref < 0) return -1;
        long at = table + ref * offsetSize;
        if (at < 0 || at + offsetSize > data.length) return -1;
        long pos = unsigned(data, (int) at, offsetSize);
        return pos >= 8 && pos < table ? pos : -1;
    }

    private static long unsigned(byte[] data, int at, int count) {
        if (at < 0 || count < 1 || count > 8 || at + count > data.length) return -1;
        long value = 0;
        for (int i = 0; i < count; i++) value = (value << 8) | (data[at + i] & 0xffL);
        return value;
    }
}
