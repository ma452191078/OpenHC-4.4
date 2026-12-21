package io.github.gcbond.openhc.net

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals

class Tls12SocketFactoryTest {

    @Test
    fun ignoresOkHttpSslv3Fallback() {
        val provider = BouncyCastleJsseProvider(BouncyCastleProvider())
        val context = SSLContext.getInstance("TLSv1.2", provider)
        context.init(null, null, null)
        val socket = Tls12SocketFactory(context.socketFactory).createSocket() as SSLSocket
        try {
            assertEquals(listOf("TLSv1.2"), socket.enabledProtocols.toList())
            socket.enabledProtocols = arrayOf("SSLv3")
            assertEquals(listOf("TLSv1.2"), socket.enabledProtocols.toList())
        } finally {
            socket.close()
        }
    }
}
