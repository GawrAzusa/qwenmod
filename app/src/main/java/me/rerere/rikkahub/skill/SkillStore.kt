package me.rerere.rikkahub.skill

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 录制好的技能持久化（SharedPreferences JSON，简单可靠、无需数据库迁移）。 */
object SkillStore {
    private const val PREFS = "skill_store"
    private const val KEY = "skills_json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun load(context: Context): List<Skill> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<Skill>>(raw) }.getOrDefault(emptyList())
    }

    @Synchronized
    fun save(context: Context, skills: List<Skill>) {
        prefs(context).edit().putString(KEY, json.encodeToString(skills)).apply()
    }

    @Synchronized
    fun add(context: Context, skill: Skill) {
        val list = load(context).filterNot { it.id == skill.id || it.name == skill.name } + skill
        save(context, list)
    }

    @Synchronized
    fun delete(context: Context, key: String): Boolean {
        val list = load(context)
        val next = list.filterNot { it.id == key || it.name == key }
        if (next.size == list.size) return false
        save(context, next)
        return true
    }

    fun find(context: Context, key: String): Skill? =
        load(context).firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }

    @Synchronized
    fun recordReplayResult(context: Context, id: String, completed: Boolean) {
        val next = load(context).map {
            if (it.id == id) it.copy(
                useCount = it.useCount + 1,
                successCount = it.successCount + if (completed) 1 else 0,
            ) else it
        }
        save(context, next)
    }
}