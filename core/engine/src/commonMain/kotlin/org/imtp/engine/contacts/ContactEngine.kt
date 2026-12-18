package org.imtp.engine.contacts

import kotlinx.coroutines.flow.Flow
import org.imtp.engine.ContactProfile
import org.imtp.engine.ContactService
import org.imtp.engine.GroupProfile
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.util.PinyinIndex

class ContactEngine(
    private val repository: ChatRepository,
    private val apiClient: ImtpApiClient,
    private val currentUserIdProvider: () -> Long,
) : ContactService {

    override fun observeFriends(): Flow<List<ContactProfile>> = repository.observeFriends()

    override fun observeGroups(): Flow<List<GroupProfile>> = repository.observeGroups()

    override suspend fun syncContacts() {
        val userId = currentUserIdProvider()
        val remoteFriends = apiClient.fetchUserFriends(userId)
        val friendProfiles = remoteFriends.mapNotNull { f ->
            val id = f.id ?: return@mapNotNull null
            val display = f.note?.takeIf { it.isNotBlank() } ?: f.nickname?.takeIf { it.isNotBlank() } ?: f.account
            val pinyin = f.notePinyin?.takeIf { it.isNotBlank() } ?: PinyinIndex.initialsKey(display)
            ContactProfile(
                userId = id,
                username = f.account,
                nickname = f.nickname,
                nicknamePinyin = pinyin,
                remark = f.note,
                avatar = f.avatar,
                relationType = "FRIEND",
                initialLetter = PinyinIndex.initialLetter(display),
            )
        }.sortedWith { a, b ->
            val da = a.remark ?: a.nickname ?: a.username
            val db = b.remark ?: b.nickname ?: b.username
            PinyinIndex.compareDisplayNames(da, db)
        }
        repository.replaceFriends(friendProfiles)

        val remoteGroups = apiClient.fetchUserGroups(userId)
        val groupProfiles = remoteGroups.mapNotNull { g ->
            val gid = g.id ?: return@mapNotNull null
            GroupProfile(
                groupId = gid,
                name = g.groupName.orEmpty(),
                note = g.note,
                avatar = g.avatar,
                memberCount = g.groupUserInfos.size,
                members = g.groupUserInfos,
            )
        }
        repository.replaceGroups(groupProfiles)
    }

    override suspend fun searchContacts(keywordOrPinyin: String): List<ContactProfile> {
        val query = keywordOrPinyin.trim()
        val all = repository.getAllContacts()
        if (query.isEmpty()) return all
        return all.filter { c ->
            PinyinIndex.matches(c.remark, query) ||
                PinyinIndex.matches(c.nickname, query) ||
                PinyinIndex.matches(c.username, query) ||
                (c.nicknamePinyin?.contains(query, ignoreCase = true) == true)
        }.sortedWith { a, b ->
            val da = a.remark ?: a.nickname ?: a.username
            val db = b.remark ?: b.nickname ?: b.username
            PinyinIndex.compareDisplayNames(da, db)
        }
    }
}
