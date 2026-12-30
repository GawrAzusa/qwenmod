package me.rerere.rikkahub.data.skills

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class SkillSourceKind {
    MANUAL,
    ZIP,
    LOCAL_DIR,
    SAF_TREE,
    GITHUB,
}

@Serializable
data class SkillSource(
    val kind: SkillSourceKind,
    val location: String? = null,
    val githubOwner: String? = null,
    val githubRepo: String? = null,
    val githubRef: String? = null,
    val githubSubPath: String? = null,
    val archiveUrl: String? = null,
    val importedAtEpochMs: Long = System.currentTimeMillis(),
    val updatedAtEpochMs: Long = importedAtEpochMs,
) {
    val canUpdate: Boolean
        get() = when (kind) {
            SkillSourceKind.GITHUB ->
                (!githubOwner.isNullOrBlank() && !githubRepo.isNullOrBlank()) || !archiveUrl.isNullOrBlank()
            SkillSourceKind.LOCAL_DIR -> !location.isNullOrBlank()
            SkillSourceKind.SAF_TREE -> !location.isNullOrBlank()
            SkillSourceKind.ZIP, SkillSourceKind.MANUAL -> false
        }

    fun displayLabel(): String = when (kind) {
        SkillSourceKind.GITHUB -> {
            if (!githubOwner.isNullOrBlank() && !githubRepo.isNullOrBlank()) {
                val sub = githubSubPath?.takeIf { it.isNotBlank() }?.let { "/$it" }.orEmpty()
                "GitHub · $githubOwner/$githubRepo$sub"
            } else {
                "GitHub · ${archiveUrl ?: location.orEmpty()}"
            }
        }
        SkillSourceKind.LOCAL_DIR -> "本地目录"
        SkillSourceKind.SAF_TREE -> "本地文件夹"
        SkillSourceKind.ZIP -> "ZIP 技能包"
        SkillSourceKind.MANUAL -> "本地创建"
    }

    fun toJsonBytes(): ByteArray = json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)

    companion object {
        const val SOURCE_FILE_NAME = ".skill-source.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        fun readFrom(skillDir: File): SkillSource? {
            val file = SkillPaths.resolveSkillFile(skillDir, SOURCE_FILE_NAME) ?: return null
            if (!file.isFile) return null
            if (file.length() > 64 * 1024) return null
            return runCatching {
                json.decodeFromString(serializer(), file.readText(Charsets.UTF_8))
            }.getOrNull()
        }
    }
}
