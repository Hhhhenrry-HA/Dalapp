package com.henry.dalapp.server

import com.henry.dalapp.env.lanFingerprint
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit.DAYS
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** The QR pins this exact self-signed leaf, not a public CA. The enclosing file, including the
 * PKCS12 private key, is a current-user DPAPI blob. A missing paired identity is never regenerated. */
internal class WindowsLanIdentity private constructor(val context: SSLContext, val fingerprint: String) {
    companion object {
        private const val ALIAS = "dalapp"
        fun open(root: Path, serverId: String, paired: Boolean): WindowsLanIdentity {
            val path = root.resolve("lan.identity")
            val password = charArrayOf() // DPAPI, not this in-memory container, protects the private key.
            val store = KeyStore.getInstance("PKCS12")
            if (!paired && Files.notExists(path, NOFOLLOW_LINKS)) {
                store.load(null, password)
                val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
                val now = Instant.now()
                val subject = X500Name("CN=$serverId")
                val cert = JcaX509v3CertificateBuilder(subject, BigInteger(152, SecureRandom()).add(BigInteger.ONE),
                    Date.from(now.minus(1, DAYS)), Date.from(now.plus(7305, DAYS)), subject, keys.public)
                    .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private))
                store.setKeyEntry(ALIAS, keys.private, password, arrayOf(JcaX509CertificateConverter().getCertificate(cert)))
                val bytes = ByteArrayOutputStream().apply { store.store(this, password) }.toByteArray()
                try { WindowsStorage.writeRecord(path, root, WindowsUserProtection.protect(bytes), replace = false) }
                finally { bytes.fill(0) }
            }
            val bytes = WindowsUserProtection.unprotect(WindowsStorage.readKey(path))
            try { store.load(bytes.inputStream(), password) } finally { bytes.fill(0) }
            val leaf = store.getCertificate(ALIAS) as X509Certificate
            check(store.size() == 1 && store.isKeyEntry(ALIAS) && leaf.subjectX500Principal.name == "CN=$serverId")
            leaf.checkValidity()
            leaf.verify(leaf.publicKey)
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
            val context = SSLContext.getInstance("TLS").apply { init(factory.keyManagers, null, null) }
            return WindowsLanIdentity(context, lanFingerprint(leaf))
        }
    }
}
