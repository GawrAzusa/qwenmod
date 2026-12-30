package me.rerere.rikkahub.data.skills

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Representer

object SkillFrontmatterParser {
    private val frontmatterStartRegex = Regex("^---[ \\t]*\\r?\\n")
    private val frontmatterEndRegex = Regex("""\r?\n---[ \t]*(?:\r?\n|$)""")

    fun parse(content: String): SkillFrontmatter {
        val normalized = content.removePrefix("\uFEFF")
        val startMatch = frontmatterStartRegex.find(normalized) ?: return SkillFrontmatter.Empty
        val endRange = findFrontmatterEndRange(normalized, startMatch.range.last + 1)
            ?: return SkillFrontmatter.Empty
        val yamlContent = normalized.substring(startMatch.range.last + 1, endRange.first).trim()
        if (yamlContent.isEmpty()) return SkillFrontmatter.Empty

        return runCatching {
            val values = createYaml().load<Any?>(yamlContent) as? Map<*, *>
                ?: return SkillFrontmatter.Empty
            SkillFrontmatter(
                values.entries.mapNotNull { (key, value) ->
                    (key as? String)?.let { it to normalizeYamlValue(value) }
                }.toMap()
            )
        }.getOrDefault(SkillFrontmatter.Empty)
    }

    fun extractBody(content: String): String {
        val normalized = content.removePrefix("\uFEFF")
        val startMatch = frontmatterStartRegex.find(normalized) ?: return normalized
        val endRange = findFrontmatterEndRange(normalized, startMatch.range.last + 1) ?: return normalized
        return normalized.substring(endRange.last + 1).trimStart('\r', '\n')
    }

    /** 把 [values] 写成 frontmatter 接在 [body] 前面，[parse] 和 [extractBody] 能原样读回来 */
    fun compose(values: Map<String, Any?>, body: String): String = buildString {
        append("---\n")
        append(createDumper().dump(values))
        append("---\n")
        val text = body.trimStart('\r', '\n').trimEnd()
        if (text.isNotEmpty()) {
            append('\n')
            append(text)
            append('\n')
        }
    }

    private fun findFrontmatterEndRange(content: String, searchFrom: Int): IntRange? {
        // Handle empty frontmatter `---\n---\n` where closing delimiter starts right at searchFrom
        if (content.startsWith("---", startIndex = searchFrom)) {
            val afterDashes = searchFrom + 3
            var cursor = afterDashes
            while (cursor < content.length && (content[cursor] == ' ' || content[cursor] == '\t')) {
                cursor++
            }
            if (cursor == content.length) return searchFrom until cursor
            if (content[cursor] == '\n') return searchFrom..cursor
            if (content[cursor] == '\r' && cursor + 1 < content.length && content[cursor + 1] == '\n') {
                return searchFrom..(cursor + 1)
            }
        }
        return frontmatterEndRegex.find(content, startIndex = (searchFrom - 1).coerceAtLeast(3))?.range
    }

    private fun normalizeYamlValue(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.mapNotNull { (k, v) ->
            (k as? String)?.let { it to normalizeYamlValue(v) }
        }.toMap(LinkedHashMap())
        is List<*> -> value.map { normalizeYamlValue(it) }
        else -> value
    }

    private fun createYaml(): Yaml {
        val options = LoaderOptions().apply {
            isAllowDuplicateKeys = false
            maxAliasesForCollections = 50
            nestingDepthLimit = 50
            codePointLimit = 1_000_000
        }
        return Yaml(SafeConstructor(options))
    }

    private fun createDumper(): Yaml {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            // 一个值占一行：长句子折行后，按行替换文本的工具就对不上了
            splitLines = false
        }
        // 列表写成 [a, b]，和模型按格式约定写出来的一样
        val representer = object : Representer(options) {
            override fun representSequence(
                tag: Tag,
                sequence: Iterable<*>,
                flowStyle: DumperOptions.FlowStyle,
            ): Node = super.representSequence(tag, sequence, DumperOptions.FlowStyle.FLOW)
        }
        return Yaml(representer, options)
    }
}

class SkillFrontmatter internal constructor(
    private val values: Map<String, Any?>,
) {
    operator fun get(key: String): String? = values[key] as? String

    fun toMap(): Map<String, Any?> = values

    fun getList(key: String): List<String> =
        (values[key] as? List<*>).orEmpty().mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }

    fun getMap(key: String): Map<String, Any?> =
        (values[key] as? Map<*, *>)?.entries
            ?.mapNotNull { (k, v) -> (k as? String)?.let { it to v } }
            ?.toMap()
            .orEmpty()

    val metadata: Map<String, Any?>
        get() = getMap("metadata")

    val hermesMetadata: Map<String, Any?>
        get() = (metadata["hermes"] as? Map<*, *>)?.entries
            ?.mapNotNull { (k, v) -> (k as? String)?.let { it to v } }
            ?.toMap()
            .orEmpty()

    val openMinisMetadata: Map<String, Any?>
        get() = ((metadata["openminis"] ?: metadata["minis"]) as? Map<*, *>)?.entries
            ?.mapNotNull { (k, v) -> (k as? String)?.let { it to v } }
            ?.toMap()
            .orEmpty()

    /** Multi-flavor name lookup (top-level `name`, falling back to `metadata.name`). */
    fun resolveName(): String? =
        this["name"]?.takeIf { it.isNotBlank() }
            ?: (metadata["name"] as? String)?.takeIf { it.isNotBlank() }

    /** Multi-flavor description lookup (top-level `description`, falling back to `metadata.description`). */
    fun resolveDescription(): String? =
        this["description"]?.takeIf { it.isNotBlank() }
            ?: (metadata["description"] as? String)?.takeIf { it.isNotBlank() }

    fun resolveCompatibility(): String? =
        this["compatibility"]?.takeIf { it.isNotBlank() }
            ?: (metadata["compatibility"] as? String)?.takeIf { it.isNotBlank() }

    fun resolveVersion(): String? =
        scalarString(values["version"])
            ?: scalarString(metadata["version"])
            ?: scalarString(hermesMetadata["version"])
            ?: scalarString(openMinisMetadata["version"])

    fun resolveAuthor(): String? =
        scalarString(values["author"])
            ?: scalarString(metadata["author"])
            ?: scalarString(hermesMetadata["author"])
            ?: scalarString(openMinisMetadata["author"])

    fun resolveLicense(): String? =
        scalarString(values["license"])
            ?: scalarString(metadata["license"])
            ?: scalarString(hermesMetadata["license"])

    fun resolveCategory(): String? =
        scalarString(values["category"])
            ?: scalarString(metadata["category"])
            ?: scalarString(hermesMetadata["category"])
            ?: scalarString(openMinisMetadata["category"])

    /**
     * Resolves tool dependencies across Claude (`allowed-tools` / `allowed_tools`),
     * Codex / RikkaHub (`tools`), and nested `metadata` blocks (both YAML lists and strings).
     */
    fun resolveAllowedTools(): List<String> {
        val rawCandidates = listOf(
            values["allowed-tools"],
            values["allowed_tools"],
            values["tools"],
            metadata["allowed-tools"],
            metadata["allowed_tools"],
            metadata["tools"],
        )
        val firstDefined = rawCandidates.firstOrNull { it != null } ?: return emptyList()
        return parseTokenList(firstDefined, splitOnSpace = true)
    }

    /**
     * Resolves tags across OpenMinis (`tags`), Codex (`metadata.tags`), and Hermes (`metadata.hermes.tags`).
     */
    fun resolveTags(): List<String> {
        val merged = LinkedHashSet<String>()
        listOf(
            values["tags"],
            metadata["tags"],
            hermesMetadata["tags"],
            openMinisMetadata["tags"],
        ).forEach { candidate ->
            if (candidate != null) {
                merged.addAll(parseTokenList(candidate, splitOnSpace = false))
            }
        }
        return merged.toList()
    }

    private fun scalarString(raw: Any?): String? = when (raw) {
        is String -> raw.trim().takeIf { it.isNotEmpty() }
        is Number, is Boolean -> raw.toString()
        else -> null
    }

    private fun parseTokenList(raw: Any?, splitOnSpace: Boolean): List<String> = when (raw) {
        is List<*> -> raw.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        is String -> {
            val delimiters = if (splitOnSpace) {
                charArrayOf(',', ' ', '\n', '\r', '\t')
            } else {
                charArrayOf(',', '\n', '\r')
            }
            raw.split(*delimiters)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }
        else -> emptyList()
    }

    companion object {
        internal val Empty = SkillFrontmatter(emptyMap())
    }
}
