package com.example.purerfscanner

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.purerfscanner.ui.PureRfScreen
import com.example.purerfscanner.ui.PureRfTheme
import com.example.purerfscanner.ui.PureRfViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: PureRfViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PureRfTheme {
                PureRfScreen(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppForeground()
    }

    override fun onPause() {
        if (!isChangingConfigurations && !isFinishing) {
            viewModel.onAppPausing()
        }
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.onAppBackground()
        }
        super.onStop()
    }
}
