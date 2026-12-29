package me.rerere.tts.controller

private const val FIRST_CHUNK_MIN_LENGTH = 6

/** Split at clause boundaries; the first synthesis request has a shorter target than prefetches. */
class TextChunker(
    private val maxChunkLength: Int = 150
) {
    fun split(text: String): List<TtsChunk> {
        if (text.isBlank()) return emptyList()
        val chunks = mutableListOf<TtsChunk>()
        val pending = StringBuilder()
        fun flush() {
            if (pending.isEmpty()) return
            chunks += TtsChunk(index = chunks.size, text = pending.toString())
            pending.clear()
        }

        for (paragraph in text.split("\n\n")) {
            for (part in paragraph.splitToSequence(boundary)) {
                val clause = part.trim()
                if (clause.isEmpty()) continue
                if (pending.length + clause.length > maxChunkLength) flush()
                pending.append(clause)
                if (chunks.isEmpty() && pending.length >= FIRST_CHUNK_MIN_LENGTH) flush()
            }
            flush()
        }
        return chunks
    }

    private companion object {
        // A comma or period between digits belongs to the number, even at the length limit.
        val boundary = Regex("""(?<=[。！？，、：；.!?:;,\n])(?!(?<=\d[.,])\d)""")
    }
}

data class TtsChunk(
    val id: java.util.UUID = java.util.UUID.randomUUID(),
    val index: Int,
    val text: String
)
