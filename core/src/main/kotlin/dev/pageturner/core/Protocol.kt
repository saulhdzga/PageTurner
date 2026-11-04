package dev.pageturner.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale

/**
 * Wire protocol for the KOReader page-turn plugin.
 *
 * Plain text UDP on [PORT], LAN only. Once a pairing key is installed through
 * [setAuth], every request is wrapped in the HMAC envelope described by [UdpAuth];
 * discovery probes included, so a strict plugin still answers a sweep.
 */
class Protocol private constructor() {

    /**
     * A send the phone refused, as opposed to one the Kindle never answered.
     *
     * Kept as its own type so callers do not have to parse a message to tell an
     * environmental block from a page that failed to turn.
     */
    class NetworkBlockedException internal constructor(message: String?, cause: Throwable?) :
        IOException(message, cause)

    /**
     * The plugin refused the request's signature: wrong key, replayed counter,
     * or an unsigned packet while it is strict. Retrying this is pointless and
     * a retry loop would only hammer a device that will never agree.
     */
    class AuthException internal constructor() : IOException(Protocol.AUTH_REJECTED)

    /**
     * Supplies the pairing key and the next counter.
     *
     * The counter must be monotonic across process restarts; the app's store
     * starts a window above the persisted value so a crash cannot reuse one the
     * plugin has already seen. Returning a null key disables signing.
     */
    interface Auth {
        fun key(): ByteArray?

        fun nextCounter(): Long
    }

    companion object {

        const val PORT = 9099

        /** What the reader sees when the plugin refuses the signature. */
        const val AUTH_REJECTED = "Kindle rejected the command \u2014 re-pair"

        const val CMD_PING = "ping"
        const val CMD_NEXT = "next"
        const val CMD_PREV = "prev"
        const val CMD_STATUS = "status"
        const val CMD_TEXT = "text"
        const val CMD_LIST = "list"
        const val CMD_LS = "ls"
        const val CMD_OPEN = "open"
        const val CMD_DIAG = "diag"
        const val CMD_PROGRESS = "progress"
        const val CMD_FETCH = "fetch"
        const val CMD_RM = "rm"

        const val REPLY_PONG = "pong"
        const val REPLY_OK = "ok"

        /** Page turns and pings answer in a couple of bytes. */
        private const val MAX_REPLY = 64

        /** JSON replies: `ls` over a full library is a few KB. */
        const val MAX_REPLY_JSON = 65535

        private const val READ_SLICE_MS = 120

        /**
         * Errno text that means the platform refused to let the datagram out:
         * no network, or an app policy (screen off on MIUI, radio off, MDM).
         * A Kindle that is merely unreachable answers with a timeout instead,
         * which is a real failure and is deliberately not listed here.
         */
        private val BLOCKED_TEXT = arrayOf(
            "eperm", "operation not permitted",
            "eacces", "permission denied",
            "enetunreach", "network is unreachable",
            "enetdown", "network is down",
            "ehostunreach", "no route to host",
        )

        @Volatile
        private var auth: Auth? = null

        /** Installs the pairing key used by every subsequent request. */
        @JvmStatic
        fun setAuth(value: Auth?) {
            auth = value
        }

        /**
         * Send one command and wait for the reply.
         *
         * @return the trimmed reply, e.g. `"ok"` or `"pong"`
         * @throws IOException on network failure or timeout
         */
        @JvmStatic
        @Throws(IOException::class)
        fun send(host: String?, command: String, timeoutMs: Int): String {
            return request(host, command, timeoutMs, MAX_REPLY)
        }

        /**
         * Sends the one datagram that establishes the shared key.
         *
         * This is deliberately unauthenticated: there is no key to sign with
         * yet. The plugin accepts it only while it has no key of its own, so an
         * attacker cannot silently replace an existing pairing.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun pair(host: String?, keyHex: String?, timeoutMs: Int): String {
            if (!UdpAuth.isKeyHex(keyHex)) {
                throw IOException("pairing key must be 64 hex characters")
            }
            val command = "pair pt1 " + keyHex!!.lowercase(Locale.ROOT)
            return exchange(host, command, timeoutMs, MAX_REPLY, false)
        }

        /**
         * Send one command and wait for a reply of up to [maxBytes].
         *
         * JSON commands need the larger buffer: a 64-byte datagram buffer
         * truncates `status` and silently mangles `ls`.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun request(host: String?, command: String, timeoutMs: Int, maxBytes: Int): String {
            return exchange(host, command, timeoutMs, maxBytes, true)
        }

        @Throws(IOException::class)
        private fun exchange(
            host: String?,
            command: String,
            timeoutMs: Int,
            maxBytes: Int,
            signed: Boolean,
        ): String {
            val target = host?.trim { it <= ' ' }
            if (target == null || target.isEmpty()) {
                throw IOException("no host")
            }
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = timeoutMs
                    val address = InetAddress.getByName(target)
                    var wire = command
                    val current = if (signed) auth else null
                    if (current != null) {
                        val key = current.key()
                        if (key != null && key.size == UdpAuth.KEY_BYTES) {
                            wire = UdpAuth.envelope(key, current.nextCounter(), command)
                        }
                    }
                    val payload = wire.toByteArray(StandardCharsets.UTF_8)
                    socket.send(DatagramPacket(payload, payload.size, address, PORT))

                    val buffer = ByteArray(maxOf(MAX_REPLY, maxBytes))
                    val reply = DatagramPacket(buffer, buffer.size)
                    socket.receive(reply)
                    return String(
                        reply.data,
                        0,
                        reply.length,
                        StandardCharsets.UTF_8,
                    ).trim { it <= ' ' }
                }
            } catch (e: IOException) {
                if (blockedText(e.message)) {
                    throw NetworkBlockedException(e.message, e)
                }
                throw e
            }
        }

        /** True when a reply is the plugin refusing authentication. */
        @JvmStatic
        fun isAuthError(reply: String?): Boolean {
            if (reply == null) {
                return false
            }
            val text = reply.lowercase(Locale.ROOT)
            return text.startsWith("error: auth") || text.startsWith("error: not paired") ||
                text.startsWith("error: already paired")
        }

        /**
         * The exception a non-OK reply should become.
         *
         * An auth refusal gets a stable, actionable message because the reader
         * cannot act on `error: auth failed`; every other reply keeps the
         * plugin's own wording.
         */
        @JvmStatic
        fun failure(reply: String?): IOException {
            return if (isAuthError(reply)) AuthException() else IOException(reply)
        }

        /** True when a failure came from authentication, not transport. */
        @JvmStatic
        fun isAuthFailure(error: Throwable?): Boolean {
            var current = error
            var depth = 0
            while (current != null && depth < 4) {
                if (current is AuthException) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        /**
         * True when a transport failure is the phone refusing network access
         * rather than the Kindle being unreachable or the command being wrong.
         *
         * Read-along treats these as environmental: the screen going off is not
         * a broken page turn, so such failures must not count toward a retry cap.
         * The message is the marker, not the class: the platform raises this as a
         * [java.net.SocketException] on some builds and as a plain [IOException]
         * carrying the same errno text on others. A receive timeout ("Poll timed
         * out" / "Receive timed out") deliberately matches nothing here, so a
         * dead Kindle still counts against the cap.
         */
        @JvmStatic
        fun isNetworkBlocked(e: IOException?): Boolean {
            var current: Throwable? = e
            var depth = 0
            while (current != null && depth < 4) {
                if (current is NetworkBlockedException) {
                    return true
                }
                if (blockedText(current.message)) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        private fun blockedText(message: String?): Boolean {
            if (message == null) {
                return false
            }
            val text = message.lowercase(Locale.ROOT)
            for (token in BLOCKED_TEXT) {
                if (text.contains(token)) {
                    return true
                }
            }
            return false
        }

        /**
         * True if the host answers a `ping` within the timeout.
         */
        @JvmStatic
        fun isAlive(host: String?, timeoutMs: Int): Boolean {
            return try {
                REPLY_PONG == send(host, CMD_PING, timeoutMs)
            } catch (e: IOException) {
                false
            }
        }

        /**
         * Sweep a /24 for devices answering `ping`.
         *
         * One socket, fire all probes, then collect replies until the deadline.
         * A per-probe socket/thread approach needs ~5 s for 254 hosts and is easy
         * to time out prematurely; this finishes in about `windowMs`.
         *
         * @param subnetPrefix e.g. `"192.168.1."`
         * @param windowMs     how long to keep listening for replies
         * @return responding addresses, sorted
         */
        @JvmStatic
        fun scan(subnetPrefix: String?, windowMs: Int): List<String> {
            val found = ArrayList<String>()
            if (subnetPrefix == null) {
                return found
            }

            val payload = CMD_PING.toByteArray(StandardCharsets.UTF_8)
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = READ_SLICE_MS
                    socket.broadcast = true

                    val current = auth
                    val key = current?.key()
                    for (i in 1..254) {
                        try {
                            val address = InetAddress.getByName(subnetPrefix + i)
                            val datagram = if (key != null && key.size == UdpAuth.KEY_BYTES) {
                                UdpAuth.envelope(key, current.nextCounter(), CMD_PING)
                                    .toByteArray(StandardCharsets.UTF_8)
                            } else {
                                payload
                            }
                            socket.send(DatagramPacket(datagram, datagram.size, address, PORT))
                        } catch (ignored: IOException) {
                            // unreachable address, keep sweeping
                        }
                    }

                    val deadline = System.currentTimeMillis() + windowMs
                    val buffer = ByteArray(MAX_REPLY)
                    while (System.currentTimeMillis() < deadline) {
                        val reply = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(reply)
                            val text = String(
                                reply.data,
                                0,
                                reply.length,
                                StandardCharsets.UTF_8,
                            ).trim { it <= ' ' }
                            if (REPLY_PONG == text) {
                                val host = reply.address.hostAddress
                                if (host != null && !found.contains(host)) {
                                    found.add(host)
                                }
                            }
                        } catch (ignored: SocketTimeoutException) {
                            // no reply in this slice, keep listening until the deadline
                        }
                    }
                }
            } catch (e: IOException) {
                // return whatever was collected
            }

            Collections.sort(found)
            return found
        }

        /**
         * Derive the /24 prefix from a local IPv4 address, e.g. 192.168.1.37 -> "192.168.1.".
         */
        @JvmStatic
        fun subnetPrefixFrom(localIp: String?): String? {
            if (localIp == null) {
                return null
            }
            val lastDot = localIp.lastIndexOf('.')
            if (lastDot <= 0) {
                return null
            }
            return localIp.substring(0, lastDot + 1)
        }
    }
}
