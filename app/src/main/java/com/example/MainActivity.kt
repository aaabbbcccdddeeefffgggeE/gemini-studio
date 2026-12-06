package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.StudioApp
import com.example.ui.StudioViewModel
import com.example.ui.theme.StudioDockTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val studioViewModel: StudioViewModel = viewModel()
            val uiState by studioViewModel.uiState.collectAsStateWithLifecycle()

            StudioDockTheme(themeMode = uiState.preferences.themeMode) {
                StudioApp(viewModel = studioViewModel)
            }
        }
    }
}
