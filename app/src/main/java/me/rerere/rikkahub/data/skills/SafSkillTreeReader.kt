package me.rerere.rikkahub.data.skills

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

internal object SafSkillTreeReader {
    private val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    fun tryTakePersistableReadPermission(context: Context, treeUri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    fun readSafTree(context: Context, treeUri: Uri): Pair<String?, Sequence<SkillStreamEntry>> {
        val resolver = context.contentResolver
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: IllegalArgumentException) {
            throw SkillPackageFormatException("无效的文件夹授权 URI: $treeUri", e)
        }

        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val rootName = queryDisplayName(context, rootDocUri)

        val entries = mutableListOf<SkillStreamEntry>()
        fun traverse(parentDocId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)

                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idCol) ?: continue
                    val displayName = cursor.getString(nameCol)?.trim().orEmpty()
                    val mimeType = cursor.getString(mimeCol).orEmpty()
                    if (displayName.isEmpty()) continue
                    if (displayName == "." || displayName == ".." || '/' in displayName || '\\' in displayName) {
                        throw SkillPackageSecurityException("SAF 文件夹包含非法文件名: $displayName")
                    }

                    val relPath = if (prefix.isEmpty()) displayName else "$prefix/$displayName"
                    if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (displayName == "__MACOSX" || displayName == ".git") continue
                        traverse(docId, relPath)
                        if (entries.size > SkillPackageImporter.MAX_FILE_COUNT) {
                            throw SkillPackageQuotaException(
                                "文件夹内文件数量超过上限 (${SkillPackageImporter.MAX_FILE_COUNT})"
                            )
                        }
                    } else {
                        if (displayName == ".DS_Store" || displayName == "Thumbs.db") continue
                        if (SkillPaths.isInternalMetadataPath(relPath)) continue
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        entries += SkillStreamEntry(
                            relativePath = relPath,
                            isSymbolicLink = false,
                            openStream = {
                                resolver.openInputStream(docUri)
                                    ?: throw IOException("无法读取文件: $relPath")
                            },
                        )
                        if (entries.size > SkillPackageImporter.MAX_FILE_COUNT) {
                            throw SkillPackageQuotaException(
                                "文件夹内文件数量超过上限 (${SkillPackageImporter.MAX_FILE_COUNT})"
                            )
                        }
                    }
                }
            } ?: throw SkillPackageFormatException("无法访问所选文件夹，请重新授权目录读取权限")
        }

        traverse(rootDocId, "")
        return rootName to entries.asSequence()
    }

    private fun queryDisplayName(context: Context, docUri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }
}
