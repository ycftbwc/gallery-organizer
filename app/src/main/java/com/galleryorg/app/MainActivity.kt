package com.galleryorg.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.galleryorg.app.ui.GalleryOrganizerScreen
import com.galleryorg.app.ui.GalleryOrganizerTheme
import com.galleryorg.app.ui.OrganizerViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GalleryOrganizerTheme {
                val vm: OrganizerViewModel = viewModel()
                GalleryOrganizerScreen(
                    viewModel = vm,
                    onExitApp = { finishAffinity() }
                )
            }
        }
    }
}
