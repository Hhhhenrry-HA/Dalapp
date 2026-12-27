package com.henry.dalapp.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.henry.dalapp.env.lanFingerprint
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit.DAYS
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** One app-owned TLS identity, independent of client keys and encryption-at-rest keys. */
internal class PhoneLanIdentity private constructor(val context: SSLContext, val fingerprint: String) {
    companion object {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "dalapp.phone-lan.tls.v1"

        @Synchronized fun load(): PhoneLanIdentity {
            val store = KeyStore.getInstance(STORE).apply { load(null) }
            if (!store.containsAlias(ALIAS)) {
                val now = Instant.now()
                val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // Android's TLS provider may supply an already hashed handshake to the signing key.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(X500Principal("CN=Dalapp Phone LAN"))
                    .setCertificateNotBefore(Date.from(now.minus(1, DAYS)))
                    .setCertificateNotAfter(Date.from(now.plus(7305, DAYS)))
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).run {
                    initialize(spec)
                    generateKeyPair()
                }
            }
            val key = store.getKey(ALIAS, null) as PrivateKey
            val leaf = store.getCertificate(ALIAS) as X509Certificate
            leaf.checkValidity()
            leaf.verify(leaf.publicKey)
            // Expose only this alias to TLS, not other keys in the app's AndroidKeyStore.
            val context = SSLContext.getInstance("TLS").apply {
                init(arrayOf(IdentityKeyManager(key, leaf)), null, null)
                serverSessionContext.sessionCacheSize = 32
            }
            return PhoneLanIdentity(context, lanFingerprint(leaf))
        }

        private class IdentityKeyManager(private val key: PrivateKey, private val leaf: X509Certificate) : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == KeyProperties.KEY_ALGORITHM_EC) arrayOf(ALIAS) else null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                getServerAliases(keyType, issuers)?.single()
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
                chooseServerAlias(keyType, issuers, null)
            override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == ALIAS) arrayOf(leaf) else null
            override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == ALIAS }
        }
    }
}
