package eu.clearrec.app.storage

/** A folder below the storage location; empty for the location itself. */
data class FolderPath(val segments: List<String>) {
    constructor(vararg segments: String) : this(segments.toList())

    val isRoot: Boolean get() = segments.isEmpty()
    val name: String get() = segments.last()
    val parent: FolderPath get() = FolderPath(segments.dropLast(1))

    operator fun plus(name: String) = FolderPath(segments + name)

    /** Also true for [folder] itself. */
    fun isIn(folder: FolderPath): Boolean = segments.take(folder.segments.size) == folder.segments

    /** This path after [from] became [to]; null if it is neither [from] nor below it. */
    fun rebased(from: FolderPath, to: FolderPath): FolderPath? {
        if (!isIn(from)) return null
        return FolderPath(to.segments + segments.drop(from.segments.size))
    }

    /** Names never contain a slash, so [parse] reverses this. */
    override fun toString() = segments.joinToString("/")

    companion object {
        val ROOT = FolderPath(emptyList())

        fun parse(text: String) = FolderPath(text.split('/').filter { it.isNotEmpty() })
    }
}
