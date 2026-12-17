// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat

/**
 * Platform-native biometric and device credential authentication without extra third-party
 * dependencies. Supports API 30+ BiometricPrompt authenticators, API 29 device credential prompt,
 * and API 28 KeyguardManager confirmation fallback.
 */
object AppLockAuthenticator {
    fun isDeviceSecure(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    fun authenticate(
        context: Context,
        title: String = "解锁 Whisp",
        subtitle: String = "验证指纹、人脸或锁屏密码以继续",
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        onCancel: () -> Unit = {},
        onLegacyCredentialIntent: (Intent) -> Unit,
    ): CancellationSignal? {
        if (!isDeviceSecure(context)) {
            onSuccess()
            return null
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val builder = BiometricPrompt.Builder(context).setTitle(title).setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
            } else {
                @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
            }
            val signal = CancellationSignal()
            val launched = runCatching {
                builder
                    .build()
                    .authenticate(
                        signal,
                        ContextCompat.getMainExecutor(context),
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(
                                result: BiometricPrompt.AuthenticationResult?,
                            ) = onSuccess()

                            override fun onAuthenticationError(
                                errorCode: Int,
                                errString: CharSequence?,
                            ) {
                                if (
                                    errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                ) {
                                    onCancel()
                                } else {
                                    onError(
                                        errString?.toString().orEmpty().ifBlank { "身份验证未完成" },
                                    )
                                }
                            }
                        },
                    )
            }
            if (launched.isFailure) {
                onError("当前设备暂时无法拉起生物识别验证，请重试")
                return null
            }
            return signal
        }
        @Suppress("DEPRECATION")
        val legacyIntent =
            context
                .getSystemService(KeyguardManager::class.java)
                ?.createConfirmDeviceCredentialIntent(title, subtitle)
        if (legacyIntent != null) onLegacyCredentialIntent(legacyIntent) else onSuccess()
        return null
    }
}
