package me.rerere.rikkahub.data.skills

/**
 * 安装技能前校验 SKILL.md。
 *
 * 技能目录名直接取 frontmatter 的 name，之后读取、编辑、删除都靠两者一致来定位目录，
 * 所以 name 必须能原样当作目录名，并且 [SkillManager] 能把这个技能列出来。
 */
object SkillValidator {
    const val MAX_NAME_LENGTH = 64
    private val multiHyphenRegex = Regex("-{2,}")

    /** 通过时返回技能名，失败时为 [SkillValidationException] */
    fun validate(content: String): Result<String> = runCatching {
        val frontmatter = SkillFrontmatterParser.parse(content)
        val name = frontmatter["name"]?.takeIf { it.isNotBlank() }
            ?: throw SkillValidationException(SkillValidationError.MissingName)
        validateNameStrict(name)
        ensure(!frontmatter.resolveDescription().isNullOrBlank(), SkillValidationError.MissingDescription)
        name
    }

    /**
     * 将外部技能包（Claude / Codex / OpenMinis / Hermes）的目录名、仓库名或非规范 name
     * 规范化为可安全用作技能目录名的 slug；无法生成有效目录名时返回 null。
     */
    fun normalizeSlug(raw: String): String? {
        val trimmed = raw.trim().trim('/', '\\')
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null

        val sanitized = buildString(trimmed.length) {
            for (ch in trimmed) {
                when {
                    ch == '/' || ch == '\\' || ch == ':' || ch == '*' ||
                        ch == '?' || ch == '"' || ch == '<' || ch == '>' ||
                        ch == '|' || ch.isISOControl() -> append('-')
                    else -> append(ch)
                }
            }
        }
            .replace(multiHyphenRegex, "-")
            .trim()
            .trimStart('.')
            .trim('-', ' ')
            .take(MAX_NAME_LENGTH)
            .trimEnd('-', ' ', '.')

        if (sanitized.isEmpty() || sanitized == "." || sanitized == "..") return null
        if (sanitized.startsWith('.')) return null
        if (sanitized.any { it == '/' || it == '\\' || it.isISOControl() }) return null
        return sanitized
    }

    /**
     * 校验并规范化外部导入的技能包 `SKILL.md`（用于 `.zip` / 本地文件夹 / SAF / GitHub 导入）：
     * - 支持嵌套 `metadata:` 描述及四流派 frontmatter；
     * - 当 `SKILL.md` 省略 `name`（仅依赖目录 slug）或 `name` 含命名空间（如 `owner/skill`）时，
     *   规范化为安全目录 slug 并同步写回 `SKILL.md` 顶层 frontmatter，保持目录名与 `name` 一致；
     * - 若原本顶层 `name` 与 `description` 已合法，则原样保留原文件内容不重排。
     */
    fun validateOrNormalizePackage(
        content: String,
        fallbackFolderSlug: String? = null,
    ): Result<NormalizedSkillDocument> = runCatching {
        val normalizedInput = content.removePrefix("\uFEFF")
        val frontmatter = SkillFrontmatterParser.parse(normalizedInput)
        val rawMap = frontmatter.toMap()

        // 明确拒绝非字符串的顶层 name（如数字 `name: 123`）
        val rawTopName = rawMap["name"]
        if (rawTopName != null && rawTopName !is String) {
            throw SkillValidationException(SkillValidationError.MissingName)
        }

        val description = frontmatter.resolveDescription()
            ?: throw SkillValidationException(SkillValidationError.MissingDescription)

        val declaredName = frontmatter.resolveName()
        val resolvedName = when {
            declaredName != null && isStrictValidName(declaredName) -> declaredName
            declaredName != null -> normalizeSlug(declaredName)
                ?: run {
                    // 触发具体错误枚举，保留精确诊断原因
                    validateNameStrict(declaredName)
                    declaredName
                }
            !fallbackFolderSlug.isNullOrBlank() -> normalizeSlug(fallbackFolderSlug)
                ?: throw SkillValidationException(SkillValidationError.NameHasInvalidChars)
            else -> throw SkillValidationException(SkillValidationError.MissingName)
        }

        val needsFrontmatterSync = frontmatter["name"] != resolvedName ||
            frontmatter["description"].isNullOrBlank()

        val finalContent = if (!needsFrontmatterSync) {
            normalizedInput
        } else {
            val updatedMap = LinkedHashMap<String, Any?>()
            updatedMap["name"] = resolvedName
            updatedMap["description"] = description
            for ((k, v) in rawMap) {
                if (k != "name" && k != "description") {
                    updatedMap[k] = v
                }
            }
            val body = SkillFrontmatterParser.extractBody(normalizedInput)
            SkillFrontmatterParser.compose(updatedMap, body)
        }

        NormalizedSkillDocument(
            name = resolvedName,
            description = description,
            content = finalContent,
            frontmatter = if (needsFrontmatterSync) SkillFrontmatterParser.parse(finalContent) else frontmatter,
        )
    }

    internal fun isStrictValidName(name: String): Boolean =
        name.isNotBlank() &&
            name == name.trim() &&
            name.length <= MAX_NAME_LENGTH &&
            !name.startsWith('.') &&
            name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun validateNameStrict(name: String) {
        // 安装时若 trim 后作为目录名，读回来的 name 仍带空白，两者就对不上了
        ensure(name == name.trim(), SkillValidationError.NameHasSurroundingWhitespace)
        ensure(name.length <= MAX_NAME_LENGTH, SkillValidationError.NameTooLong)
        // 以 . 开头的目录会被当作隐藏目录跳过，装上也看不到
        ensure(!name.startsWith('.'), SkillValidationError.NameStartsWithDot)
        ensure(name.none { it == '/' || it == '\\' || it.isISOControl() }, SkillValidationError.NameHasInvalidChars)
    }

    private fun ensure(condition: Boolean, error: SkillValidationError) {
        if (!condition) throw SkillValidationException(error)
    }
}

data class NormalizedSkillDocument(
    val name: String,
    val description: String,
    val content: String,
    val frontmatter: SkillFrontmatter,
)

enum class SkillValidationError {
    MissingName,
    NameHasSurroundingWhitespace,
    NameTooLong,
    NameStartsWithDot,
    NameHasInvalidChars,
    MissingDescription,
}

/** 界面按 [error] 显示本地化文案 */
class SkillValidationException(val error: SkillValidationError) : IllegalArgumentException(error.name)
