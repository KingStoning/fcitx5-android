/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Either [apiKey] (new console), or [appId] with [accessToken] (legacy console)
 */
@Serializable
data class VoiceCredentials(
    val apiKey: String = "",
    val appId: String = "",
    val accessToken: String = ""
) {
    val hasApiKey get() = apiKey.isNotEmpty()

    val hasLegacyKey get() = appId.isNotEmpty() && accessToken.isNotEmpty()

    fun isUsableFor(mode: VoiceRecognitionMode) = when (mode) {
        VoiceRecognitionMode.Sentence -> hasApiKey || hasLegacyKey
        VoiceRecognitionMode.Realtime -> hasApiKey
    }

    // never print secrets, even by accident
    override fun toString() = "VoiceCredentials(<redacted>)"

    companion object {
        /** only visible ASCII characters are allowed, since the values go to HTTP headers */
        fun isValidValue(value: String) = value.all { it in '!'..'~' }
    }
}

/**
 * Credentials are encrypted by a non-exportable key in Android Keystore, and saved in
 * [Context.getNoBackupFilesDir]. Thus they won't be included in
 * [exported user data][org.fcitx.fcitx5.android.data.UserDataManager] or system backup.
 */
class VoiceCredentialStore(context: Context) {

    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }

    fun exists() = file.baseFile.exists()

    fun load(): VoiceCredentials {
        if (!exists()) return VoiceCredentials()
        return try {
            val data = file.readFully()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, data, 0, IV_SIZE)
            )
            val plain = cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE)
            Json.decodeFromString(plain.decodeToString())
        } catch (e: Exception) {
            // eg. keystore was reset. only log the type because message may contain decrypted content
            Timber.w("Cannot load voice credentials: ${e.javaClass.name}")
            VoiceCredentials()
        }
    }

    /**
     * @throws Exception when keystore or storage is not available
     */
    fun save(credentials: VoiceCredentials) {
        if (credentials == VoiceCredentials()) {
            file.delete()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(Json.encodeToString(credentials).encodeToByteArray())
        val stream = file.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    companion object {
        private const val FILE_NAME = "voice_credentials"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "voice_credentials"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
    }
}
