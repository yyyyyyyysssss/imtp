package org.imtp.engine.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path.Companion.toPath
import org.imtp.engine.ImtpSettings
import org.imtp.engine.SettingsService
import org.imtp.engine.platformFileSystem
import org.imtp.engine.storage.ChatRepository
import org.imtp.protocol.util.ProtocolJson

class SettingsEngine(
    private val repository: ChatRepository,
    initialSettings: ImtpSettings,
    private val dbFileNameProvider: () -> String,
) : SettingsService {

    private val json = ProtocolJson.instance
    private val mutex = Mutex()
    private val _settings = MutableStateFlow(initialSettings)

    override fun observeSettings(): StateFlow<ImtpSettings> = _settings.asStateFlow()

    suspend fun loadFromStorage() {
        val stored = repository.getSetting(SETTINGS_KEY) ?: return
        val parsed = runCatching { json.decodeFromString(ImtpSettings.serializer(), stored) }.getOrNull() ?: return
        mutex.withLock {
            _settings.value = parsed
        }
    }

    override suspend fun updateSettings(transform: (ImtpSettings) -> ImtpSettings): ImtpSettings {
        val updated = mutex.withLock {
            val next = transform(_settings.value)
            _settings.value = next
            next
        }
        repository.putSetting(SETTINGS_KEY, json.encodeToString(ImtpSettings.serializer(), updated))
        return updated
    }

    override suspend fun migrateDataDir(newDir: String) {
        val normalized = newDir.trimEnd('/', '\\')
        val targetDbPath = "$normalized/${dbFileNameProvider()}"
        repository.migrateDatabaseFile(targetDbPath)
        updateSettings { it.copy(dataDir = normalized) }
    }

    override suspend fun migrateCacheDir(newDir: String) {
        val normalized = newDir.trimEnd('/', '\\')
        val oldDir = _settings.value.cacheDir.trimEnd('/', '\\')
        if (oldDir != normalized) {
            val fs = platformFileSystem()
            val entries = repository.getAllMediaCacheLru()
            for (entry in entries) {
                val src = "$oldDir/${entry.localRelPath}".toPath()
                val dst = "$normalized/${entry.localRelPath}".toPath()
                if (fs.exists(src)) {
                    dst.parent?.let { fs.createDirectories(it) }
                    runCatching {
                        fs.copy(src, dst)
                        fs.delete(src)
                    }
                }
            }
        }
        updateSettings { it.copy(cacheDir = normalized) }
    }

    companion object {
        private const val SETTINGS_KEY = "imtp_app_settings"
    }
}
