package com.yasliks.hiddify_library_lib.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.hiddify.core.PlatformInterface
import com.hiddify.core.SetupOptions
import com.hiddify.core.addGrpcClientPublicKey
import com.hiddify.core.getServerPublicKey
import com.hiddify.core.setupWithPlatform
import com.yasliks.hiddify_library_lib.model.TrafficStats
import io.grpc.CallOptions
import io.grpc.Context
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.ClientCalls
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager

internal class CoreSession private constructor(
    private val channel: ManagedChannel,
    private val store: KeyStore,
    private val alias: String,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    fun start(config: String) {
        val request = encode {
            writeString(2, config)
            writeBool(6, true)
        }
        val accepted = CoreMessage(call("StartService", request))
        check(accepted.number(1) == 1L) { "The core did not accept the start request." }
        val context = Context.current().withCancellation()
        val previous = context.attach()
        try {
            val states = stream("CoreInfoListener", timeout = 20)
            while (states.hasNext()) {
                val update = CoreMessage(states.next())
                when (update.number(1)) {
                    2L, 5L, 6L -> return
                    0L -> if (update.number(2) != 0L) {
                        throw CoreConfigRejected(code = update.number(2))
                    }
                }
            }
            error("The core stopped before it finished starting.")
        } finally {
            context.detach(previous)
            context.cancel(null)
        }
    }

    fun traffic(): TrafficStats {
        val stats = CoreMessage(call("GetSystemInfo"))
        return TrafficStats(
            uplinkSpeed = stats.number(6),
            downlinkSpeed = stats.number(7),
            uplinkTotal = stats.number(8),
            downlinkTotal = stats.number(9),
        )
    }

    fun logs(): Iterator<ByteArray> = stream("LogListener", timeout = 0)

    fun groups(): Iterator<ByteArray> = stream("OutboundsInfo", timeout = 0)

    private fun call(method: String, request: ByteArray = byteArrayOf()): ByteArray =
        ClientCalls.blockingUnaryCall(
            channel,
            descriptor(method = method, type = MethodDescriptor.MethodType.UNARY),
            CallOptions.DEFAULT.withDeadlineAfter(15, TimeUnit.SECONDS),
            request,
        )

    private fun stream(method: String, timeout: Long): Iterator<ByteArray> =
        ClientCalls.blockingServerStreamingCall(
            channel,
            descriptor(method = method, type = MethodDescriptor.MethodType.SERVER_STREAMING),
            if (timeout == 0L) CallOptions.DEFAULT else CallOptions.DEFAULT.withDeadlineAfter(timeout, TimeUnit.SECONDS),
            byteArrayOf(),
        )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        channel.shutdownNow()
        try {
            com.hiddify.core.stop()
        } finally {
            try {
                com.hiddify.core.close(mode = MODE)
            } finally {
                try {
                    store.deleteEntry(alias)
                } finally {
                    active.set(false)
                }
            }
        }
    }

    companion object {
        private const val MODE = 2
        private val active = AtomicBoolean()
        private val marshaller = object : MethodDescriptor.Marshaller<ByteArray> {
            override fun stream(value: ByteArray): InputStream = value.inputStream()
            override fun parse(stream: InputStream): ByteArray = stream.readBytes()
        }

        fun open(
            directory: File,
            temporaryDirectory: File,
            platform: PlatformInterface,
        ): CoreSession {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "easyvpn-hiddify-${UUID.randomUUID()}"
            val port = ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", 0))
                it.localPort
            }
            check(active.compareAndSet(false, true)) { "This process already owns an active Hiddify core." }
            try {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                            .build(),
                    )
                }.generateKeyPair()
                val identity = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
                setupWithPlatform(
                    options = SetupOptions(
                        basePath = directory.absolutePath,
                        workingDir = directory.absolutePath,
                        tempDir = temporaryDirectory.absolutePath,
                        listen = "127.0.0.1:$port",
                        secret = "",
                        debug = false,
                        mode = MODE,
                        fixAndroidStack = true,
                        memoryLimit = 0,
                        lowMemory = false,
                        appVersion = "",
                        appMarketingVersion = "",
                    ),
                    platform = platform,
                )
                val certificate = Base64.encodeToString(identity.certificate.encoded, Base64.NO_WRAP)
                addGrpcClientPublicKey(
                    clientPublicKey = "-----BEGIN CERTIFICATE-----\n$certificate\n-----END CERTIFICATE-----\n".toByteArray(),
                )
                val channel = OkHttpChannelBuilder.forAddress("127.0.0.1", port)
                    .sslSocketFactory(clientContext(alias = alias, identity = identity).socketFactory)
                    .build()
                return CoreSession(channel = channel, store = store, alias = alias)
            } catch (failure: Exception) {
                runCatching { com.hiddify.core.close(mode = MODE) }
                try {
                    store.deleteEntry(alias)
                } finally {
                    active.set(false)
                }
                throw failure
            }
        }

        private fun clientContext(alias: String, identity: KeyStore.PrivateKeyEntry): SSLContext {
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(getServerPublicKey().inputStream())
            val trustedCore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("core", certificate)
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trustedCore)
            }
            val clientKey = object : X509ExtendedKeyManager() {
                override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
                    alias.takeIf { "EC" in types }
                override fun getClientAliases(type: String, issuers: Array<out Principal>?) =
                    arrayOf(alias).takeIf { type == "EC" }
                override fun getCertificateChain(requested: String): Array<X509Certificate>? =
                    arrayOf(identity.certificate as X509Certificate).takeIf { requested == alias }
                override fun getPrivateKey(requested: String): PrivateKey? =
                    identity.privateKey.takeIf { requested == alias }
                override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?): String? = null
                override fun getServerAliases(type: String, issuers: Array<out Principal>?): Array<String>? = null
            }
            return SSLContext.getInstance("TLS").apply {
                init(arrayOf(clientKey), trust.trustManagers, null)
            }
        }

        private fun descriptor(method: String, type: MethodDescriptor.MethodType) =
            MethodDescriptor.newBuilder<ByteArray, ByteArray>()
                .setType(type)
                .setFullMethodName(MethodDescriptor.generateFullMethodName("hcore.Core", method))
                .setRequestMarshaller(marshaller)
                .setResponseMarshaller(marshaller)
                .build()

        private fun encode(write: CodedOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().let { bytes ->
            CodedOutputStream.newInstance(bytes).apply {
                write()
                flush()
            }
            bytes.toByteArray()
        }
    }
}

internal class CoreConfigRejected(val code: Long) : IllegalStateException("The core rejected the configuration.")

/** The narrow subset of hcore.proto consumed by the SDK. */
internal class CoreMessage(bytes: ByteArray) {
    private val numbers = mutableMapOf<Int, Long>()
    private val values = mutableMapOf<Int, MutableList<ByteArray>>()

    init {
        val input = CodedInputStream.newInstance(bytes)
        while (!input.isAtEnd) {
            val tag = input.readTag()
            when (tag and 7) {
                0 -> numbers[tag ushr 3] = input.readInt64()
                2 -> values.getOrPut(tag ushr 3) { mutableListOf() }.add(input.readByteArray())
                else -> input.skipField(tag)
            }
        }
    }

    fun number(field: Int): Long = numbers[field] ?: 0L
    fun text(field: Int): String = values[field]?.lastOrNull()?.decodeToString().orEmpty()
    fun children(field: Int): List<CoreMessage> = values[field].orEmpty().map(::CoreMessage)
}
