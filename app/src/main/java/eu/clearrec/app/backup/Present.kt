package eu.clearrec.app.backup

import eu.clearrec.app.core.uniqueName

/** A recording as a backup or a storage location lists it. */
internal data class Item(val path: BackupPath, val size: Long)

private val NUMBER = Regex(""" \((\d+)\)$""")

/**
 * Which of [wanted], by index, are in [there]: same folder, name and size, or with a number behind the
 * name, because another recording had it. Otherwise every further attempt would add a copy. Each file
 * stands for only one recording, or one would be missing without anybody noticing.
 */
internal fun presentIn(there: List<Item>, wanted: List<Item>): Set<Int> {
    val folders = there.groupBy { folded(it.path.folder.toString()) }
        .mapValues { (_, items) -> items.mapTo(mutableListOf()) { folded(it.path.name) to it.size } }
    val names = folders.mapValues { (_, files) -> files.mapTo(mutableSetOf()) { it.first } }
    val found = mutableSetOf<Int>()
    fun find(isMatch: (name: String, item: Item, folder: String) -> Boolean) {
        for ((index, item) in wanted.withIndex()) {
            if (index in found) continue
            val folder = folded(item.path.folder.toString())
            val files = folders[folder] ?: continue
            val match = files.indexOfFirst { (name, size) -> size == item.size && isMatch(name, item, folder) }
            if (match < 0) continue
            files.removeAt(match)
            found += index
        }
    }
    find { name, item, _ -> name == folded(item.path.name) }
    // Without another one of its name, it would not have got a number.
    find { name, item, folder -> isNumbered(name, item.path.name) && folded(item.path.name) in names.getValue(folder) }
    return found
}

/** [name] is folded. */
private fun isNumbered(name: String, wanted: String): Boolean {
    val number = NUMBER.find(name) ?: return false
    // Long names are shortened to make room for the number.
    val shortened = uniqueName(wanted, setOf(wanted)).replace(NUMBER, "")
    return folded(shortened) == name.removeRange(number.range)
}
