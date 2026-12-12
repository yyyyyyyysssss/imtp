package org.imtp.desktop.util;

import java.nio.charset.Charset;
import java.text.Collator;
import java.util.Locale;

/**
 * 零外部依赖通讯录 A-Z 首字母提取与中英文混合排序工具：
 * - 英文字母直接取大写 A-Z
 * - 常用汉字依据 GB2312/GBK 一级汉字拼音码表精确映射首字母 A-Z
 * - 数字与符号归入 "#" 分组并排在末尾
 */
public final class PinyinIndexUtil {

    private static final Charset GBK = Charset.forName("GBK");
    private static final Collator ZH_COLLATOR = Collator.getInstance(Locale.CHINA);

    private static final int[] GBK_BOUNDS = {
            45217, 45253, 45761, 46318, 46826, 47010, 47297, 47614,
            48119, 49062, 49324, 49896, 50371, 50614, 50622, 50906,
            51387, 51446, 52218, 52698, 52980, 53689, 54481, 55290
    };

    private static final char[] GBK_LETTERS = {
            'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H',
            'J', 'K', 'L', 'M', 'N', 'O', 'P', 'Q',
            'R', 'S', 'T', 'W', 'X', 'Y', 'Z'
    };

    public static final String[] ALPHABET_INDEX = {
            "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
            "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "#"
    };

    private PinyinIndexUtil() {
    }

    public static String initialLetter(String text) {
        if (text == null) {
            return "#";
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return "#";
        }
        char ch = trimmed.charAt(0);
        if (ch >= 'a' && ch <= 'z') {
            return String.valueOf((char) (ch - 32));
        }
        if (ch >= 'A' && ch <= 'Z') {
            return String.valueOf(ch);
        }
        if (ch >= 0x4E00 && ch <= 0x9FA5) {
            byte[] bytes = String.valueOf(ch).getBytes(GBK);
            if (bytes.length == 2) {
                int code = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
                if (code >= GBK_BOUNDS[0] && code < GBK_BOUNDS[GBK_BOUNDS.length - 1]) {
                    for (int i = 0; i < GBK_LETTERS.length; i++) {
                        if (code >= GBK_BOUNDS[i] && code < GBK_BOUNDS[i + 1]) {
                            return String.valueOf(GBK_LETTERS[i]);
                        }
                    }
                }
            }
        }
        return "#";
    }

    public static int compareDisplayNames(String a, String b) {
        String sa = a == null ? "" : a.trim();
        String sb = b == null ? "" : b.trim();
        String la = initialLetter(sa);
        String lb = initialLetter(sb);
        if (!la.equals(lb)) {
            if ("#".equals(la)) return 1;
            if ("#".equals(lb)) return -1;
            return la.compareTo(lb);
        }
        return ZH_COLLATOR.compare(sa, sb);
    }
}
