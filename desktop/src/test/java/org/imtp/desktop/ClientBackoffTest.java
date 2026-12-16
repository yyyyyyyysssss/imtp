package org.imtp.desktop;

import org.junit.Assert;
import org.junit.Test;

/**
 * 验证客户端指数退避 + ±25% 随机抖动重连算法
 */
public class ClientBackoffTest {

    @Test
    public void testExponentialBackoffStepsAndCap() {
        // randomFactor=0.5 对应 jitter=1.0（基准值）
        Assert.assertEquals(1000L, Client.computeBackoffDelayMs(0, 0.5));
        Assert.assertEquals(2000L, Client.computeBackoffDelayMs(1, 0.5));
        Assert.assertEquals(4000L, Client.computeBackoffDelayMs(2, 0.5));
        Assert.assertEquals(8000L, Client.computeBackoffDelayMs(3, 0.5));
        Assert.assertEquals(16000L, Client.computeBackoffDelayMs(4, 0.5));
        Assert.assertEquals(30000L, Client.computeBackoffDelayMs(5, 0.5));
        // 超过最大阶梯后封顶 30s
        Assert.assertEquals(30000L, Client.computeBackoffDelayMs(10, 0.5));
    }

    @Test
    public void testJitterBounds() {
        // randomFactor=0.0 -> 0.75x; randomFactor=1.0 -> 1.25x
        Assert.assertEquals(750L, Client.computeBackoffDelayMs(0, 0.0));
        Assert.assertEquals(1250L, Client.computeBackoffDelayMs(0, 1.0));
        Assert.assertEquals(22500L, Client.computeBackoffDelayMs(5, 0.0));
        Assert.assertEquals(37500L, Client.computeBackoffDelayMs(5, 1.0));
        // 负数 attempt 安全钳制到第 0 阶
        Assert.assertEquals(1000L, Client.computeBackoffDelayMs(-3, 0.5));
    }
}
