package com.ispmanager.app.data

import android.net.Network
import com.jcraft.jsch.SocketFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** A local receiver login cannot follow the default route onto a different network. */
internal class DishLan(
    private val network: Network,
    val firstLogin: Boolean,
    private val current: () -> Boolean
) {
    fun checkRoute() {
        if (!current()) throw IOException(tr("Connect to the selected router's local network to control receivers."))
    }

    fun sockets(timeoutMs: Int): SocketFactory = object : SocketFactory {
        override fun createSocket(host: String, port: Int): Socket {
            checkRoute()
            val socket = Socket()
            try {
                network.bindSocket(socket)
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                checkRoute()
                return socket
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
        override fun getInputStream(socket: Socket) = socket.getInputStream()
        override fun getOutputStream(socket: Socket) = socket.getOutputStream()
    }
}

internal fun localDishAddress(host: String, router: RouterConn): Boolean =
    privateSetupHost(host) && host == host.trim() && host != router.host && host != router.tunnelHost &&
        !overlapsManagementAddress(host) && privateSetupHost(router.host) && router.host != router.tunnelHost &&
        router.useHttps && !router.certFingerprint.isNullOrBlank()
