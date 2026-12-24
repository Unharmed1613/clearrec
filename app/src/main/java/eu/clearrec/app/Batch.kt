package eu.clearrec.app

import android.util.Log
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException

private const val TAG = "Batch"

/** What was done with several items, and what to tell of the others. */
internal class Batch<T>(val done: List<T>, val failure: Notice.SomeFailed?)

/**
 * One after the other. Trouble with one item does not keep the others, unless it is certain to
 * come again. A single one just fails.
 */
internal suspend fun <S, T> inTurn(items: List<S>, action: suspend (S) -> T): Batch<T> {
    val done = mutableListOf<T>()
    var error: StorageError? = null
    for (item in items) {
        try {
            done += action(item)
        } catch (e: StorageException) {
            if (items.size == 1) throw e
            Log.w(TAG, "Not changed, one of several", e)
            error = e.error
            if (error == StorageError.STORAGE_FULL || error == StorageError.LOCATION_GONE) break
        }
    }
    return Batch(done, error?.let { Notice.SomeFailed(items.size - done.size, items.size, it) })
}
