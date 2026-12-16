package de.wispr.talk

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import okhttp3.OkHttpClient

// Only the public certificate leaves the app. Each installation gets a distinct
// key and changing the packaged service origin creates a new identity.
internal object DeviceIdentity {
    private const val STORE = "AndroidKeyStore"
    private val alias = "wispr-" + BuildConfig.PUBLIC_ORIGIN
    private val keys by lazy {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (!store.containsAlias(alias)) {
            val params = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=WISPR"))
                .setCertificateNotAfter(Date(System.currentTimeMillis() + 730L * 86_400_000))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply {
                initialize(params)
                generateKeyPair()
            }
        }
        store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }

    val certificate get() = keys.certificate as X509Certificate
    fun fingerprint(): String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    fun client(base: OkHttpClient): OkHttpClient {
        val key = keys
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val manager = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
                alias.takeIf { "EC" in types }
            override fun chooseEngineClientAlias(types: Array<out String>, issuers: Array<out Principal>?, engine: SSLEngine?) =
                alias.takeIf { "EC" in types }
            override fun getClientAliases(type: String, issuers: Array<out Principal>?) =
                arrayOf(alias).takeIf { type == "EC" }
            override fun getPrivateKey(name: String): PrivateKey? = key.privateKey.takeIf { name == alias }
            override fun getCertificateChain(name: String) = arrayOf(certificate).takeIf { name == alias }
            override fun getServerAliases(type: String, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        val tls = SSLContext.getInstance("TLS")
        tls.init(arrayOf(manager), arrayOf(trust), null)
        return base.newBuilder().sslSocketFactory(tls.socketFactory, trust).build()
    }
}
