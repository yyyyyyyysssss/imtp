-- 增量迁移脚本：为 im_msg 补充客户端幂等 ID 字段与数据库级联合唯一索引
ALTER TABLE `im_msg`
    ADD COLUMN `client_msg_id` bigint NULL DEFAULT NULL COMMENT '客户端幂等消息ID(ackId)' AFTER `id`,
    ADD UNIQUE INDEX `uk_sender_client_msg` (`sender_user_id` ASC, `client_msg_id` ASC) USING BTREE;
