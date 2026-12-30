package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity

/**
 * The name of a folder or volume, in every dialog that makes one. It's also the name of its directory, and that is all
 * that limits it: no slash, what fits in [MAX_BYTES], and nothing else at that path. Any other character goes, as on iOS.
 */
internal object ContainerName {

    /** The longest name Android's storage takes. A letter takes 1 to 4 bytes in UTF-8. */
    private const val MAX_BYTES = 255

    /**
     * What a dialog suggests from [source], an archive's name or a book's title. Either can be the name of the audio
     * file ("Book.m4b.zip" as a Mac names it, a title tag "01.mp3"): the extension isn't part of the book's name.
     */
    fun suggested(source: String): String =
        of(if (ImportArchiveUtils.isAudioFile(source)) ImportArchiveUtils.stripExtension(source) else source)

    /**
     * The name [text] makes: a slash becomes a dash ("11/22/63"), and what doesn't fit is left out. For the text a field
     * holds, never to change it while it's typed: letters typed fast get lost.
     */
    fun of(text: String): String {
        val name = text.trim().replace('/', '-')
        var bytes = 0
        var end = 0
        // Counted here: when Android's encoder runs out of room, it has already read one letter too many
        while (end < name.length) {
            val letter = name.codePointAt(end)
            bytes += when {
                letter < 0x80 -> 1
                letter < 0x800 -> 2
                letter < 0x10000 -> 3
                else -> 4
            }
            if (bytes > MAX_BYTES) break
            end += Character.charCount(letter)
        }
        return name.take(end).trimEnd()
    }

    /** Whether [name] can be used among [siblings], the items it would be next to. */
    fun isFree(name: String, siblings: List<LibraryItemEntity>): Boolean =
        siblings.none { it.relativePath?.substringAfterLast('/').equals(name, ignoreCase = true) }

    /** Not blank, and not only dots: those are paths of their own ("..", the parent). */
    fun isName(name: String): Boolean = name.any { it != '.' && !it.isWhitespace() }
}
