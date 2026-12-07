package io.legado.app.help.sourceapi

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties as KP
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Non-exportable, local to this app installation. Explicit keys never enter the keystore. */
internal object SourceKeys {
    @Synchronized fun aes(source: String): SecretKey {
        val alias = "legado.source.aes." + source.toByteArray().digest("SHA-256").hex()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KP.PURPOSE_ENCRYPT or KP.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KP.BLOCK_MODE_CBC, KP.BLOCK_MODE_ECB)
            .setEncryptionPaddings(KP.ENCRYPTION_PADDING_PKCS7, KP.ENCRYPTION_PADDING_NONE)
            // Needed for interoperable ECB and caller-supplied CBC IVs. Automatic CBC uses SecureRandom.
            .setRandomizedEncryptionRequired(false).build()
        return KeyGenerator.getInstance(KP.KEY_ALGORITHM_AES, "AndroidKeyStore").run { init(spec); generateKey() }
    }
}
