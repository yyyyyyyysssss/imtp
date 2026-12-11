package org.imtp.common.utils;

import org.imtp.common.enums.DeliveryMethod;

/**
 * 逻辑会话 ID 生成工具：
 * - 单聊：S:<minUid>_<maxUid>（双方共享同一时间线）
 * - 群聊：G:<groupId>
 */
public final class ConversationIdUtil {

    private ConversationIdUtil() {
    }

    public static String single(long userA, long userB) {
        long min = Math.min(userA, userB);
        long max = Math.max(userA, userB);
        return "S:" + min + "_" + max;
    }

    public static String group(long groupId) {
        return "G:" + groupId;
    }

    public static String of(long sender, long receiver, boolean isGroup) {
        return isGroup ? group(receiver) : single(sender, receiver);
    }

    public static String of(long sender, long receiver, DeliveryMethod deliveryMethod) {
        return DeliveryMethod.GROUP.equals(deliveryMethod) ? group(receiver) : single(sender, receiver);
    }
}
