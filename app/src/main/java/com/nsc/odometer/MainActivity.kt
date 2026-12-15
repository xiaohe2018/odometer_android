package com.nsc.odometer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.nsc.odometer.ui.SpeedRoute
import com.nsc.odometer.ui.theme.OdometerTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OdometerTheme {
                SpeedRoute()
            }
        }
    }
}
