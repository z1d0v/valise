package dev.valise.android.ui

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.valise.android.R

private val LockObsidian = Color(0xFF08080A)
private val LockGold = Color(0xFFC5A164)
private val LockSub = Color(0xFF868C9B)

fun triggerBiometricUnlock(
    context: Context,
    onSuccess: () -> Unit,
    onFailure: (String) -> Unit
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        onSuccess()
        return
    }
    try {
        val builder = BiometricPrompt.Builder(context)
            .setTitle("Unlock Valise")
            .setSubtitle("Verify your identity to access your private vault")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }

        val prompt = builder.build()
        val cancel = CancellationSignal()
        prompt.authenticate(
            cancel,
            context.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    onFailure(errString?.toString() ?: "Authentication cancelled")
                }
            }
        )
    } catch (e: Exception) {
        onFailure(e.message ?: "Biometric unlock unavailable")
    }
}

@Composable
fun BiometricLockScreen(
    onRequestUnlock: () -> Unit
) {
    LaunchedEffect(Unit) {
        onRequestUnlock()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LockObsidian),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(32.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_launcher_fg),
                contentDescription = "Valise",
                modifier = Modifier.size(84.dp)
            )
            Text(
                text = "V A L I S E",
                color = LockGold,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 4.sp
            )
            Text(
                text = "Your private pocket vault is locked",
                color = LockSub,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onRequestUnlock,
                colors = ButtonDefaults.buttonColors(
                    containerColor = LockGold,
                    contentColor = LockObsidian
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Unlock", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
