package com.reportstudio.ask;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Java 问数引擎的灰度分桶：按 conversationId 稳定计算 0-99 桶位。
 *
 * <p>灰度期间只让新会话进入 Java 引擎（历史上下文解释不与 Python 混用），
 * 已有会话继续留在原引擎；同一会话的后续请求不会在两个引擎间跳变。</p>
 */
public final class AskEngineCanary {
    private AskEngineCanary() {
    }

    public static boolean inCanary(String conversationId, List<?> history, int percent) {
        if (percent <= 0 || conversationId == null || conversationId.isBlank()) {
            return false;
        }
        if (percent >= 100) {
            return true;
        }
        if (history != null && !history.isEmpty()) {
            return false;
        }
        return bucket(conversationId) < percent;
    }

    public static int bucket(String conversationId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(conversationId.getBytes(StandardCharsets.UTF_8));
            int value = ((digest[0] & 0xff) << 24)
                    | ((digest[1] & 0xff) << 16)
                    | ((digest[2] & 0xff) << 8)
                    | (digest[3] & 0xff);
            return Math.floorMod(value, 100);
        } catch (NoSuchAlgorithmException ex) {
            return Math.floorMod(conversationId.hashCode(), 100);
        }
    }
}
