package eu.clearrec.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import eu.clearrec.app.ui.theme.ClearRecTheme
import eu.clearrec.app.ui.theme.LocalClearColors

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            ClearRecTheme {
                Box(Modifier.fillMaxSize().background(LocalClearColors.current.page).safeDrawingPadding())
            }
        }
    }
}
