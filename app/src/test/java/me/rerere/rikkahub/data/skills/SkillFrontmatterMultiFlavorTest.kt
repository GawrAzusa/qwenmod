package me.rerere.rikkahub.data.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillFrontmatterMultiFlavorTest {
    @Test
    fun `parses Claude Code flavor with allowed-tools string`() {
        val md = """
            ---
            name: pdf-processor
            description: Extract and merge PDF files
            allowed-tools: Read, Bash(python3:*), Write
            license: MIT
            version: 1.2.0
            ---
            # Instructions
            Run scripts/extract.py
        """.trimIndent()

        val fm = SkillFrontmatterParser.parse(md)
        assertEquals("pdf-processor", fm.resolveName())
        assertEquals("Extract and merge PDF files", fm.resolveDescription())
        assertEquals(listOf("Read", "Bash(python3:*)", "Write"), fm.resolveAllowedTools())
        assertEquals("MIT", fm.resolveLicense())
        assertEquals("1.2.0", fm.resolveVersion())
    }

    @Test
    fun `parses Codex and Hermes nested metadata flavors`() {
        val md = """
            ---
            metadata:
              name: repo-auditor
              description: Audit codebases safely
              tools:
                - workspace_read_file
                - workspace_shell
              hermes:
                version: 2.0.1
                author: Nous
                category: devops
                tags:
                  - security
                  - audit
            ---
            Audit body
        """.trimIndent()

        val fm = SkillFrontmatterParser.parse(md)
        assertEquals("repo-auditor", fm.resolveName())
        assertEquals("Audit codebases safely", fm.resolveDescription())
        assertEquals(listOf("workspace_read_file", "workspace_shell"), fm.resolveAllowedTools())
        assertEquals("2.0.1", fm.resolveVersion())
        assertEquals("Nous", fm.resolveAuthor())
        assertEquals("devops", fm.resolveCategory())
        assertEquals(listOf("security", "audit"), fm.resolveTags())
    }

    @Test
    fun `validateOrNormalizePackage infers missing name from folder slug and normalizes namespaced name`() {
        val folderNamedMd = """
            ---
            description: OpenMinis Android automation helper
            tags: [android, minis]
            metadata:
              openminis:
                version: 0.9.0
            ---
            Step 1: inspect UI
        """.trimIndent()

        val doc1 = SkillValidator.validateOrNormalizePackage(
            content = "\uFEFF$folderNamedMd",
            fallbackFolderSlug = "android-ui-helper",
        ).getOrThrow()

        assertEquals("android-ui-helper", doc1.name)
        assertEquals("OpenMinis Android automation helper", doc1.description)
        assertEquals("android-ui-helper", SkillValidator.validate(doc1.content).getOrThrow())
        assertEquals(listOf("android", "minis"), doc1.frontmatter.resolveTags())
        assertEquals("0.9.0", doc1.frontmatter.resolveVersion())
        assertTrue(SkillFrontmatterParser.extractBody(doc1.content).contains("Step 1: inspect UI"))

        val namespacedMd = """
            ---
            name: org/custom:skill
            description: Namespaced external skill
            ---
            Hello world
        """.trimIndent()
        val doc2 = SkillValidator.validateOrNormalizePackage(namespacedMd).getOrThrow()
        assertEquals("org-custom-skill", doc2.name)
        assertEquals("org-custom-skill", SkillValidator.validate(doc2.content).getOrThrow())
    }
}
