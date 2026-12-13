package org.imtp.desktop.storage;

import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.desktop.enums.MessageStatus;
import org.imtp.desktop.store.MessageItemModel;
import org.imtp.desktop.store.SessionModel;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 验证跨平台目录解析与嵌入式 SQLite（WAL / 会话 / 消息 / 检索 / 草稿）完整闭环
 */
public class LocalStorageTest {

    @Test
    public void testSqliteRoundTripInIsolatedTempDir() throws Exception {
        Path tempDir = Files.createTempDirectory("oxygen-sqlite-test-");
        String prevCustomDataDir = AppSettingsStore.get().getCustomDataDir();
        LocalDatabase db = LocalDatabase.getInstance();
        try {
            AppSettingsStore.update(s -> s.setCustomDataDir(tempDir.toAbsolutePath().toString()));

            long testUid = 999999L;
            db.openForUser(testUid).join();
            Assert.assertNotNull(db.getActiveDbPath());
            Assert.assertTrue(Files.exists(db.getActiveDbPath()));

            // 1. 会话读写
            SessionModel session = new SessionModel();
            session.setId(1001L);
            session.setUserId(testUid);
            session.setReceiverUserId(2002L);
            session.setConversationId("S:2002_999999");
            session.setDeliveryMethod(DeliveryMethod.SINGLE);
            session.setName("贝吉塔");
            session.setLastMsgType(MessageType.TEXT);
            session.setLastMsgContent("赛亚人的骄傲");
            session.setLastMsgTime(1734000000000L);
            session.setLocalSeq(12L);
            session.setReadSeq(10L);
            session.refreshPreview();

            db.upsertSessionAsync(session);
            // 本地尚无任何落盘消息时，loadSessions 应自动将 localSeq 校准为 0，确保触发离线拉取，同时保留 readSeq
            List<SessionModel> loadedSessions = db.loadSessions().join();
            Assert.assertEquals(1, loadedSessions.size());
            Assert.assertEquals("贝吉塔", loadedSessions.get(0).getName());
            Assert.assertEquals(0L, loadedSessions.get(0).getLocalSeq());
            Assert.assertEquals(10L, loadedSessions.get(0).getReadSeq());
            loadedSessions.get(0).advanceServerMaxSeq(12L);
            Assert.assertTrue(loadedSessions.get(0).needsOfflineSync());

            // 2. 消息读写、按 (session_id, seq) 去重、本地向上分页与检索
            MessageItemModel olderMsg = new MessageItemModel();
            olderMsg.setId(50000L);
            olderMsg.setSessionId(1001L);
            olderMsg.setSeq(11L);
            olderMsg.setSenderId(2002L);
            olderMsg.setReceiverId(testUid);
            olderMsg.setName("贝吉塔");
            olderMsg.setSelf(false);
            olderMsg.setType(MessageType.TEXT);
            olderMsg.setDeliveryMethod(DeliveryMethod.SINGLE);
            olderMsg.setContent("更早的一条本地历史消息");
            olderMsg.setTimestamp(1733999990000L);
            olderMsg.setStatus(MessageStatus.DELIVERED);

            MessageItemModel msg = new MessageItemModel();
            msg.setId(50001L);
            msg.setSessionId(1001L);
            msg.setSeq(12L);
            msg.setSenderId(2002L);
            msg.setReceiverId(testUid);
            msg.setName("贝吉塔");
            msg.setSelf(false);
            msg.setType(MessageType.TEXT);
            msg.setDeliveryMethod(DeliveryMethod.SINGLE);
            msg.setContent("Oxygen 嵌入式 SQLite 本地持久化验证");
            msg.setTimestamp(1734000000000L);
            msg.setStatus(MessageStatus.DELIVERED);

            // 模拟同一 seq 不同 id（box.id vs msg.id）写入应自动去重不翻倍
            MessageItemModel dupSeqMsg = new MessageItemModel();
            dupSeqMsg.setId(950001L);
            dupSeqMsg.setSessionId(1001L);
            dupSeqMsg.setSeq(12L);
            dupSeqMsg.setSenderId(2002L);
            dupSeqMsg.setReceiverId(testUid);
            dupSeqMsg.setName("贝吉塔");
            dupSeqMsg.setSelf(false);
            dupSeqMsg.setType(MessageType.TEXT);
            dupSeqMsg.setDeliveryMethod(DeliveryMethod.SINGLE);
            dupSeqMsg.setContent("Oxygen 嵌入式 SQLite 本地持久化验证");
            dupSeqMsg.setTimestamp(1734000000000L);
            dupSeqMsg.setStatus(MessageStatus.DELIVERED);

            db.upsertMessagesAsync(List.of(olderMsg, msg), session.getConversationId());
            db.upsertMessageAsync(dupSeqMsg, session.getConversationId());

            // 落盘真实消息后，loadSessions 应从 messages 表精确校准 localSeq=12 与 localMsgCount=2
            List<SessionModel> calibratedSessions = db.loadSessions().join();
            Assert.assertEquals(12L, calibratedSessions.get(0).getLocalSeq());
            Assert.assertEquals(2, calibratedSessions.get(0).getLocalMsgCount());
            Assert.assertEquals(1734000000000L, calibratedSessions.get(0).getLocalLastMsgTime());

            List<MessageItemModel> recent = db.loadRecentMessages(1001L, 1).join();
            Assert.assertEquals(1, recent.size());
            Assert.assertEquals(12L, recent.get(0).getSeq());

            // 向上分页从本地 SQLite 命中更早消息（同时验证按 seq 游标查询与上下文窗口查询）
            List<MessageItemModel> olderBySeq = db.loadOlderMessagesBySeq(1001L, 12L, 20).join();
            Assert.assertEquals(1, olderBySeq.size());
            Assert.assertEquals(11L, olderBySeq.get(0).getSeq());
            Assert.assertEquals("更早的一条本地历史消息", olderBySeq.get(0).getContent());

            LocalDatabase.LocalAroundResult around = db.loadMessagesAroundSeq(1001L, 11L, 5, 5).join();
            Assert.assertTrue(around.targetExists());
            Assert.assertEquals(2, around.messages().size());
            Assert.assertEquals(11L, around.messages().get(0).getSeq());
            Assert.assertEquals(12L, around.messages().get(1).getSeq());

            List<MessageItemModel> newerBySeq = db.loadNewerMessagesBySeq(1001L, 11L, 10).join();
            Assert.assertEquals(1, newerBySeq.size());
            Assert.assertEquals(12L, newerBySeq.get(0).getSeq());

            List<MessageItemModel> olderPage = db.loadOlderMessages(
                    1001L, recent.get(0).getTimestamp(), recent.get(0).getId(), 20).join();
            Assert.assertEquals(1, olderPage.size());
            Assert.assertEquals("更早的一条本地历史消息", olderPage.get(0).getContent());

            List<MessageItemModel> hits = db.searchLocalMessages(1001L, "SQLite", 10).join();
            Assert.assertEquals(1, hits.size());

            // 3. 草稿读写
            db.saveDraftAsync(1001L, "未发送草稿内容");
            Assert.assertEquals("未发送草稿内容", db.loadDraft(1001L).join());

            // 4. 按 (session_id, id, seq) 删除后，最新消息回退为 olderMsg
            db.deleteMessageAsync(1001L, 50001L, 12L);
            MessageItemModel latestAfterDel = db.loadLatestMessage(1001L).join();
            Assert.assertNotNull(latestAfterDel);
            Assert.assertEquals(Long.valueOf(50000L), latestAfterDel.getId());
        } finally {
            db.close().join();
            AppSettingsStore.update(s -> s.setCustomDataDir(prevCustomDataDir != null ? prevCustomDataDir : ""));
            try (var walk = Files.walk(tempDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }
}
