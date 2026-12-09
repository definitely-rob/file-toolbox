package local.filetoolbox

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import local.filetoolbox.ui.AppScreen
import local.filetoolbox.ui.AppViewModel
import local.filetoolbox.ui.ToolboxTheme

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ToolboxTheme {
                AppScreen(model)
            }
        }
    }
}
