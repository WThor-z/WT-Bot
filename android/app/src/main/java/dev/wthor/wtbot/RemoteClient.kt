package dev.wthor.wtbot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class RemoteClient(context: Context) {
    private val app = context.applicationContext

    suspend fun load(): RemoteDevice? = credentials { load() }

    suspend fun pair(code: String, name: String): RemoteDevice {
        val invite = RemoteInvite.parse(code)
        val device = RemoteWire.pair(invite, name)
        credentials { save(device) }
        return device
    }

    suspend fun forget() = credentials { forget() }

    suspend fun enableRelay(device: RemoteDevice, expectedUrl: String): RemoteDevice {
        if (device.host.isBlank()) throw RemoteError("invalid_request")
        // Fetch only via the trusted direct endpoint. A lost response can be
        // retried on LAN, even after the previous route was replaced.
        val result = request(device.copy(relay = null), buildJsonObject { put("command", "relayAccess") })
        val route = RelayRoute.decode(result, "invalid_response")
        if (route.url != expectedUrl) throw RemoteError("relay_changed")
        val updated = device.copy(relay = route)
        credentials { save(updated) }
        return updated
    }

    suspend fun request(device: RemoteDevice, request: JsonObject): JsonElement =
        RemoteWire.request(device, request)

    suspend fun watch(device: RemoteDevice, id: String, onFrame: suspend (JsonObject) -> Unit) =
        RemoteWire.watch(device, id, onFrame)

    private suspend fun <T> credentials(block: DeviceStore.() -> T) = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                DeviceStore(app).block()
            } catch (_: GeneralSecurityException) {
                throw RemoteError("credentials_error")
            } catch (_: ProviderException) {
                throw RemoteError("credentials_error")
            } catch (_: IOException) {
                throw RemoteError("credentials_error")
            }
        }
    }

    private companion object {
        val lock = Mutex()
    }
}

// Credentials have a separate encrypted lifetime. No part of this record is in Workspace.
private class DeviceStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "remote-device.v1"))
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun existingKey() = keys.getKey(ALIAS, null) as? SecretKey

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun load(): RemoteDevice? {
        val stream = try {
            file.openRead()
        } catch (error: FileNotFoundException) {
            if (file.baseFile.exists()) throw error
            return null
        }
        val saved = stream.use {
            val size = it.channel.size()
            if (size !in (IV_BYTES + TAG_BYTES + 1).toLong()..MAX_RECORD.toLong()) throw IOException()
            ByteArray(size.toInt()).also { bytes -> DataInputStream(it).readFully(bytes) }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, existingKey() ?: throw IOException(),
            GCMParameterSpec(TAG_BYTES * 8, saved, 0, IV_BYTES),
        )
        cipher.updateAAD(ALIAS.encodeToByteArray())
        val plain = cipher.doFinal(saved, IV_BYTES, saved.size - IV_BYTES)
        return try {
            RemoteDevice.decode(plain)
        } finally {
            plain.fill(0)
        }
    }

    fun save(device: RemoteDevice) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val iv = cipher.iv
        cipher.updateAAD(ALIAS.encodeToByteArray())
        val plain = device.encode()
        val sealed = try {
            if (iv.size != IV_BYTES || plain.size + IV_BYTES + TAG_BYTES > MAX_RECORD) throw IOException()
            cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(iv)
            output.write(sealed)
            output.fd.sync()
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
        // AtomicFile can report a failed rename only in logcat. Confirm the new record is readable.
        if (load() != device) throw IOException()
    }

    fun forget() {
        file.delete()
        if (keys.containsAlias(ALIAS)) keys.deleteEntry(ALIAS)
        if (file.baseFile.exists()) throw IOException()
    }

    private companion object {
        const val ALIAS = "wtbot.desktop.v1"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_RECORD = 64 * 1024
    }
}
