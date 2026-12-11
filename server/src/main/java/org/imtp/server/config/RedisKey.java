package org.imtp.server.config;

public interface RedisKey {

    String USER_ONLINE = "user:online:";
    String CONV_SEQ = "im:seq:";
    String CONV_SEQ_LOCK = "im:seq:lock:";
    String MSG_DEDUP = "im:dedup:";
}
