package org.imtp.server.idwork;

import lombok.extern.slf4j.Slf4j;
import org.imtp.common.idwork.SnowflakeIdWorker;
import org.imtp.server.utils.SpringUtil;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
public class IdGen {

    private static volatile SnowflakeIdWorker snowflakeIdWorker = null;
    private static final Lock lock = new ReentrantLock();

    public static Long genId() {
        if (snowflakeIdWorker == null) {
            lock.lock();
            try {
                if (snowflakeIdWorker == null) {
                    snowflakeIdWorker = SpringUtil.getBean("snowflakeIdWorker", SnowflakeIdWorker.class);
                }
            } catch (NoSuchBeanDefinitionException e) {
                log.error("ID生成异常", e);
                throw e;
            } finally {
                lock.unlock();
            }
        }
        return snowflakeIdWorker.nextId();
    }
}
