package eu.clearrec.app.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri

enum class ShareSize { ORIGINAL, SMALL }

/** For the menu of Android. [uris] has at least one. */
fun shareIntent(uris: List<Uri>, type: String): Intent {
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    }
    // Without it, the chooser does not pass the permission on.
    val clip = ClipData.newRawUri(null, uris.first())
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    intent.clipData = clip
    return intent.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
