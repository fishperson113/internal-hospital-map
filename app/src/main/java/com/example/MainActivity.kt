package com.example

import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.di.ViewModelFactory
import com.example.hospital.presentation.viewmodel.HospitalMapViewModel
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private val hospitalMapViewModel: HospitalMapViewModel by viewModels {
        val app = application as MapApplication
        ViewModelFactory(app.container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        MapSyncWorker.schedule(applicationContext)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val maps = (application as MapApplication).container.hospitalMapDataSource
                while (isActive) {
                    maps.refresh()
                    delay(60_000L)
                }
            }
        }
        // Render latest indoor navigation with polygon floors & isometric 3D view
        setContent {
            MyApplicationTheme {
                com.example.hospital.presentation.ui.HospitalMapScreen(viewModel = hospitalMapViewModel)
            }
        }
    }
}

