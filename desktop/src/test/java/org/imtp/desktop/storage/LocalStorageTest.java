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

            // 5. 验证三游标独立维护与空洞防漏：syncedSeq=100 先收到 102 ACK 时绝不越级推进 localSeq，重启重载仍能触发补拉 101
            SessionModel gapSession = new SessionModel();
            gapSession.setId(2001L);
            gapSession.setUserId(testUid);
            gapSession.setReceiverUserId(3003L);
            gapSession.setConversationId("S:3003_999999");
            gapSession.setDeliveryMethod(DeliveryMethod.SINGLE);
            gapSession.setName("短笛");
            gapSession.setLocalSeq(100L);
            gapSession.setServerMaxSeq(100L);
            gapSession.setReadSeq(100L);

            MessageItemModel m100 = new MessageItemModel();
            m100.setId(60100L);
            m100.setSessionId(2001L);
            m100.setSeq(100L);
            m100.setSenderId(3003L);
            m100.setReceiverId(testUid);
            m100.setType(MessageType.TEXT);
            m100.setDeliveryMethod(DeliveryMethod.SINGLE);
            m100.setContent("msg-100");
            m100.setTimestamp(1734000100000L);
            m100.setStatus(MessageStatus.DELIVERED);

            MessageItemModel m102 = new MessageItemModel();
            m102.setId(60102L);
            m102.setSessionId(2001L);
            m102.setSeq(102L);
            m102.setSenderId(testUid);
            m102.setReceiverId(3003L);
            m102.setSelf(true);
            m102.setType(MessageType.TEXT);
            m102.setDeliveryMethod(DeliveryMethod.SINGLE);
            m102.setContent("msg-102-ack-first");
            m102.setTimestamp(1734000102000L);
            m102.setStatus(MessageStatus.DELIVERED);

            // 收到 102 时存在空洞（101 未到）：localSeq 必须保持 100，serverMaxSeq 推进到 102
            Assert.assertFalse(gapSession.advanceLocalSeqContinuous(102L));
            Assert.assertEquals(100L, gapSession.getLocalSeq());
            Assert.assertEquals(102L, gapSession.getServerMaxSeq());
            Assert.assertEquals(100L, gapSession.getReadSeq());
            Assert.assertTrue(gapSession.hasSeqGap());
            Assert.assertTrue(gapSession.needsOfflineSync());

            db.upsertSessionAsync(gapSession);
            db.upsertMessagesAsync(List.of(m100, m102), gapSession.getConversationId());

            // 模拟重启后从 SQLite 重新加载：即便 messages 表已有 102，localSeq 仍保持 100、serverMaxSeq=102，必触发补洞
            SessionModel reloadedGap = db.loadSessions().join().stream()
                    .filter(s -> Long.valueOf(2001L).equals(s.getId()))
                    .findFirst()
                    .orElseThrow();
            Assert.assertEquals(100L, reloadedGap.getLocalSeq());
            Assert.assertEquals(102L, reloadedGap.getServerMaxSeq());
            Assert.assertTrue(reloadedGap.hasSeqGap());
            Assert.assertTrue(reloadedGap.needsOfflineSync());

            // 补回迟到的 101 后，沿着内存链自动连续推进 localSeq 到 102
            MessageItemModel m101 = new MessageItemModel();
            m101.setId(60101L);
            m101.setSessionId(2001L);
            m101.setSeq(101L);
            reloadedGap.getMessages().addAll(List.of(m100, m101, m102));
            Assert.assertTrue(reloadedGap.advanceLocalSeqContinuous(101L));
            reloadedGap.reconcileContiguousLocalSeq();
            Assert.assertEquals(102L, reloadedGap.getLocalSeq());
            Assert.assertFalse(reloadedGap.hasSeqGap());

            // 6. 验证实时消息与分页补拉分离：存在大空洞(102 -> 260)时，第 1 页(103..200)仅推进到 200，绝不因内存中已有 260 而跳过 201..259
            MessageItemModel m260 = new MessageItemModel();
            m260.setId(60260L);
            m260.setSessionId(2001L);
            m260.setSeq(260L);
            reloadedGap.getMessages().add(m260);
            Assert.assertFalse(reloadedGap.advanceLocalSeqContinuous(260L));
            Assert.assertEquals(102L, reloadedGap.getLocalSeq());
            Assert.assertEquals(260L, reloadedGap.getServerMaxSeq());

            // 模拟分页补拉第 1 页返回 103..200：只按本页权威最大 seq=200 推进
            reloadedGap.advanceLocalSeq(200L);
            reloadedGap.reconcileContiguousLocalSeq();
            Assert.assertEquals(200L, reloadedGap.getLocalSeq());
            Assert.assertTrue(reloadedGap.hasSeqGap());

            // 模拟分页补拉第 2 页返回 201..260：推进到 260 并闭合空洞
            reloadedGap.advanceLocalSeq(260L);
            reloadedGap.reconcileContiguousLocalSeq();
            Assert.assertEquals(260L, reloadedGap.getLocalSeq());
            Assert.assertFalse(reloadedGap.hasSeqGap());

            // 7. 验证 syncedSeq == 0 初始化边界：
            // 7a. 真正新会话首条消息 seq=1 天然满足 1 == 0 + 1 -> 正常推进到 1
            SessionModel brandNew = new SessionModel();
            brandNew.setId(3001L);
            Assert.assertTrue(brandNew.advanceLocalSeqContinuous(1L));
            Assert.assertEquals(1L, brandNew.getLocalSeq());
            Assert.assertFalse(brandNew.hasSeqGap());

            // 7b. 新设备/清库后(syncedSeq=0)首次收到老会话实时消息 seq=501 -> 保持 localSeq=0，绝不跳过首屏历史，重启重载后依然触发同步
            SessionModel freshDeviceSession = new SessionModel();
            freshDeviceSession.setId(3002L);
            freshDeviceSession.setUserId(testUid);
            freshDeviceSession.setReceiverUserId(4004L);
            freshDeviceSession.setConversationId("S:4004_999999");
            freshDeviceSession.setDeliveryMethod(DeliveryMethod.SINGLE);
            freshDeviceSession.setName("悟饭");
            Assert.assertFalse(freshDeviceSession.advanceLocalSeqContinuous(501L));
            Assert.assertEquals(0L, freshDeviceSession.getLocalSeq());
            Assert.assertEquals(501L, freshDeviceSession.getServerMaxSeq());
            Assert.assertTrue(freshDeviceSession.hasSeqGap());
            Assert.assertTrue(freshDeviceSession.needsOfflineSync());

            MessageItemModel m501 = new MessageItemModel();
            m501.setId(70501L);
            m501.setSessionId(3002L);
            m501.setSeq(501L);
            m501.setSenderId(4004L);
            m501.setReceiverId(testUid);
            m501.setType(MessageType.TEXT);
            m501.setDeliveryMethod(DeliveryMethod.SINGLE);
            m501.setContent("first-realtime-on-fresh-device");
            m501.setTimestamp(1734000501000L);
            m501.setStatus(MessageStatus.DELIVERED);
            db.upsertSessionAsync(freshDeviceSession);
            db.upsertMessageAsync(m501, freshDeviceSession.getConversationId());

            SessionModel reloadedFresh = db.loadSessions().join().stream()
                    .filter(s -> Long.valueOf(3002L).equals(s.getId()))
                    .findFirst()
                    .orElseThrow();
            Assert.assertEquals(0L, reloadedFresh.getLocalSeq());
            Assert.assertEquals(501L, reloadedFresh.getServerMaxSeq());
            Assert.assertTrue(reloadedFresh.hasSeqGap());
            Assert.assertTrue(reloadedFresh.needsOfflineSync());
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
