package me.rerere.rikkahub.data.files

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import org.junit.Assert.assertEquals
import org.junit.Test

private const val UPLOAD_URL = "file:///data/user/0/me.rerere.rikkahub/files/upload"

class SettingsFileReferencesTest {

    @Test
    fun `avatars backgrounds and preset message attachments are all referenced`() {
        val settings = Settings(
            displaySetting = DisplaySetting(userAvatar = Avatar.Image("$UPLOAD_URL/user.png")),
            assistants = listOf(
                Assistant(
                    avatar = Avatar.Image("$UPLOAD_URL/avatar.png"),
                    background = "$UPLOAD_URL/background.jpg",
                ),
                Assistant(
                    presetMessages = listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(
                                UIMessagePart.Text("看看这两个文件"),
                                UIMessagePart.Image(url = "$UPLOAD_URL/preset.png"),
                                UIMessagePart.Document(
                                    url = "$UPLOAD_URL/preset.pdf",
                                    fileName = "preset.pdf",
                                    mime = "application/pdf",
                                ),
                            ),
                        )
                    ),
                ),
            ),
        )

        assertEquals(
            setOf("user.png", "avatar.png", "background.jpg", "preset.png", "preset.pdf")
                .mapTo(HashSet()) { "$UPLOAD_URL/$it" },
            settings.referencedFileUrls(),
        )
    }

    @Test
    fun `remote addresses and plain text are not file references`() {
        val settings = Settings(
            assistants = listOf(
                Assistant(
                    name = "file manager",
                    avatar = Avatar.Image("https://example.com/avatar.png"),
                    background = "https://example.com/background.png",
                )
            ),
        )

        assertEquals(emptySet<String>(), settings.referencedFileUrls())
    }
}
