package io.github.mthli.appine

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

class PortholeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WorkspaceJobService.resumeKeepRunning(this)
        setContent {
            PortholeTheme {
                val viewModel: PortholeViewModel = viewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()
                PortholeApp(state, viewModel)
            }
        }
    }
}
