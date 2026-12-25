package eu.clearrec.app.cloud

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.MainActivity

/** Where the browser returns to after signing in. Shows nothing and brings the app back to the front. */
class CloudSignInActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.data?.let { (application as ClearRecApp).backups.onSignInAnswer(it) }
        startActivity(
            Intent(this, MainActivity::class.java)
                // Without the first, it would open once more in the task of this activity.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
