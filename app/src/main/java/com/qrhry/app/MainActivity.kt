package com.qrhry.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.qrhry.app.ui.GameScreen
import com.qrhry.app.ui.GameViewModel
import com.qrhry.app.ui.CatalogViewModel
import com.qrhry.app.ui.QRhryTheme

class MainActivity : AppCompatActivity() {
    private val gameViewModel: GameViewModel by viewModels()
    private val catalogViewModel: CatalogViewModel by viewModels()
    private val preferences by lazy { getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE) }
    private var isDarkMode by mutableStateOf(false)
    private var username by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isDarkMode = preferences.getBoolean(PREFERENCE_DARK_MODE, false)
        username = preferences.getString(PREFERENCE_USERNAME, "").orEmpty()
        setContent {
            QRhryTheme(darkTheme = isDarkMode) {
                val colors = MaterialTheme.colorScheme
                SideEffect {
                    window.statusBarColor = colors.surface.toArgb()
                    window.navigationBarColor = colors.surface.toArgb()
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !isDarkMode
                        isAppearanceLightNavigationBars = !isDarkMode
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (username.isBlank()) {
                        UsernameOnboarding { chosen ->
                            username = chosen.trim()
                            preferences.edit().putString(PREFERENCE_USERNAME, username).apply()
                        }
                    } else {
                        GameScreen(
                            viewModel = gameViewModel,
                            catalogViewModel = catalogViewModel,
                            isDarkMode = isDarkMode,
                            onDarkModeChange = { enabled ->
                                isDarkMode = enabled
                                preferences.edit().putBoolean(PREFERENCE_DARK_MODE, enabled).apply()
                            },
                            username = username,
                            onUsernameChange = { value ->
                                username = value
                                preferences.edit().putString(PREFERENCE_USERNAME, value).apply()
                            },
                            onLaunchQrScanner = ::launchQrScanner
                        )
                    }
                }
            }
        }
    }

    private fun launchQrScanner() {
        GmsBarcodeScanning.getClient(this)
            .startScan()
            .addOnSuccessListener { barcode: Barcode? ->
                gameViewModel.processQrPayload(barcode?.rawValue)
            }
            .addOnCanceledListener {
                gameViewModel.onQrScanCancelled()
            }
            .addOnFailureListener {
                gameViewModel.onQrScannerError()
            }
    }

    companion object {
        const val PREFERENCES_NAME = "qrhry_preferences"
        const val PREFERENCE_DARK_MODE = "dark_mode"
        const val PREFERENCE_USERNAME = "local_username"
    }
}

@androidx.compose.runtime.Composable
private fun UsernameOnboarding(onComplete: (String) -> Unit) {
    var username by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(stringResource(com.qrhry.app.R.string.onboarding_title), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(com.qrhry.app.R.string.onboarding_description), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = username,
            onValueChange = { if (it.length <= 24 && it.none(Char::isISOControl)) username = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(com.qrhry.app.R.string.profile_username)) },
            singleLine = true
        )
        Spacer(Modifier.height(12.dp))
        Button(onClick = { onComplete(username) }, enabled = username.trim().isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(com.qrhry.app.R.string.onboarding_continue))
        }
    }
}
