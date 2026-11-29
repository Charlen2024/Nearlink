package com.charlen2024.nearlink

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import java.net.Socket
import java.security.Principal
import javax.security.auth.x500.X500Principal

/** Stable device TLS identity, held by Android Keystore, with strict per-peer certificate pinning. */
internal class PhoneTlsIdentity(deviceId: String) {
    private val alias = "nearlink-${deviceId.filter(Char::isLetterOrDigit).take(32).ifBlank { "phone" }}-tls2"
    private val keyStore: KeyStore

    init {
        keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(alias)) createKeyPair()
    }

    val fingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02X".format(it) }

    private val certificate: X509Certificate
        get() = keyStore.getCertificate(alias) as? X509Certificate
            ?: throw IllegalStateException("Android Keystore 中没有 Nearlink 设备证书")

    fun serverContext(): SSLContext {
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, null)
        }
        val delegate = managers.keyManagers.filterIsInstance<X509KeyManager>().firstOrNull()
            ?: throw IllegalStateException("Android Keystore 没有可用的 TLS 密钥管理器")
        val selectedKeyManager = SelectedServerKeyManager(delegate, alias, KeyProperties.KEY_ALGORITHM_EC)
        return SSLContext.getInstance("TLS").apply { init(arrayOf(selectedKeyManager), null, SecureRandom()) }
    }

    fun pinnedClientContext(expectedFingerprint: String): SSLContext {
        val trustManager = pinnedTrustManager(expectedFingerprint)
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), SecureRandom()) }
    }

    fun pinnedTrustManager(expectedFingerprint: String): X509TrustManager {
        val expected = normalize(expectedFingerprint)
        require(expected.length == 64 && expected.all { it.digitToIntOrNull(16) != null }) {
            "附近设备没有有效的安全身份，请重新搜索"
        }
        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Nearlink 不接受客户端证书认证")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("对端没有提供证书")
                val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString("") { "%02X".format(it) }
                if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray()))
                    throw CertificateException("设备安全身份不匹配，请重新配对")
            }
        }
        return trustManager
    }

    fun fingerprintMatches(certificate: X509Certificate, expectedFingerprint: String): Boolean {
        val expected = normalize(expectedFingerprint)
        if (expected.length != 64 || expected.any { it.digitToIntOrNull(16) == null }) return false
        val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02X".format(it) }
        return MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())
    }

    private fun createKeyPair() {
        val now = System.currentTimeMillis()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            // TLS stacks hash the handshake and ask Android Keystore to sign the raw digest.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setCertificateSubject(X500Principal("CN=$alias"))
            .setCertificateSerialNumber(BigInteger.valueOf(now.coerceAtLeast(1L)))
            .setCertificateNotBefore(Date(now - 60_000L))
            .setCertificateNotAfter(Date(now + 10L * 365 * 24 * 60 * 60 * 1000))
            .build()
        generator.initialize(spec)
        generator.generateKeyPair()
        keyStore.load(null)
    }

    private fun normalize(value: String): String = value.replace(":", "").trim().uppercase()

    private class SelectedServerKeyManager(
        private val delegate: X509KeyManager,
        private val selectedAlias: String,
        private val algorithm: String
    ) : X509ExtendedKeyManager() {
        private fun compatible(keyType: String?): Boolean = keyType != null &&
            (keyType.equals(algorithm, ignoreCase = true) || keyType.endsWith("_${algorithm}", ignoreCase = true))

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            delegate.getClientAliases(keyType, issuers)

        override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
            delegate.chooseClientAlias(keyTypes, issuers, socket)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (compatible(keyType)) arrayOf(selectedAlias) else null

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            if (compatible(keyType)) selectedAlias else null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == selectedAlias) delegate.getCertificateChain(selectedAlias) else null

        override fun getPrivateKey(alias: String?): java.security.PrivateKey? =
            if (alias == selectedAlias) delegate.getPrivateKey(selectedAlias) else null

        override fun chooseEngineClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            (delegate as? X509ExtendedKeyManager)?.chooseEngineClientAlias(keyTypes, issuers, engine)

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            if (compatible(keyType)) selectedAlias else null
    }
}
