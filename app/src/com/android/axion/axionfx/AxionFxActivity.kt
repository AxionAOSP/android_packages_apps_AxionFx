package com.android.axion.axionfx

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.android.axion.axionfx.service.AxionFxService
import com.android.axion.axionfx.ui.AxionFxScreen
import com.android.axion.axionfx.ui.AxionFxViewModel
import com.android.axion.axionfx.ui.theme.AxionFxTheme

class AxionFxActivity : ComponentActivity() {
    private var viewModel: AxionFxViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AxionFxService.start(this)

        val vm = AxionFxViewModel(AxionFxService.getPrefs(this))
        viewModel = vm

        enableEdgeToEdge()
        setContent {
            AxionFxTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    AxionFxScreen(viewModel = vm)
                }
            }
        }
    }

    override fun onDestroy() {
        viewModel?.dispose()
        viewModel = null
        super.onDestroy()
    }
}
