package dev.pageturner.core

import java.nio.charset.StandardCharsets
import java.security.InvalidKeyException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.util.HashMap
import java.util.HashSet
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The authenticated datagram envelope shared with the KOReader plugin.
 *
 * Wire format, in both directions:
 *
 * `pt1 <counter> <mac-hex> <payload>`
 *
 * The MAC is HMAC-SHA256 over `"pt1\n<counter>\n<payload>"`. The counter and
 * version are inside the MAC input so neither can be edited without detection.
 * Replies stay plain text and carry no authority.
 */
class UdpAuth private constructor() {

    /** A parsed `pt1 <counter> <mac> <payload>` datagram. */
    class Envelope internal constructor(
        // @JvmField: Java listeners and harnesses read these directly.
        @JvmField val counter: Long,
        @JvmField val mac: String?,
        @JvmField val payload: String?,
    )

    /**
     * The receive-side replay window, per source host.
     *
     * Counters are monotonic per sender. A datagram that overtook a newer one
     * is accepted once; anything already seen, or older than [size], is a
     * replay. Not thread-safe: one listener thread owns it.
     */
    class ReplayWindow {
        private class Host {
            var highest: Long = 0
            val seen: HashSet<Long> = HashSet()
        }

        private val size: Int
        private val hosts: HashMap<String?, Host> = HashMap()

        constructor() : this(UdpAuth.WINDOW)

        constructor(size: Int) {
            this.size = maxOf(1, size)
        }

        /** True when this counter has not been accepted before. */
        fun accept(host: String?, counter: Long): Boolean {
            var state = hosts[host]
            if (state == null) {
                state = Host()
                hosts[host] = state
            }
            if (counter > state.highest) {
                state.highest = counter
                state.seen.add(counter)
                val cutoff = counter - size
                state.seen.removeIf { value -> value <= cutoff }
                return true
            }
            if (counter <= state.highest - size) {
                return false
            }
            return state.seen.add(counter)
        }
    }

    companion object {

        /** 32 random bytes, the size of a SHA-256 key. */
        const val KEY_BYTES = 32

        /** Accepted counters in the past, matching the plugin's window. */
        const val WINDOW = 64

        private const val PREFIX = "pt1"

        /** Same bound as the plugin: counters past 2^53 cannot be represented exactly. */
        private const val MAX_COUNTER = 9_007_199_254_740_992L // 2^53

        private val HEX = "0123456789abcdef".toCharArray()

        /** A fresh pairing key. The caller owns it and must store it verbatim. */
        @JvmStatic
        fun randomKey(): ByteArray {
            val key = ByteArray(KEY_BYTES)
            SecureRandom().nextBytes(key)
            return key
        }

        @JvmStatic
        fun macInput(counter: Long, payload: String?): String {
            return "$PREFIX\n${java.lang.Long.toUnsignedString(counter)}\n$payload"
        }

        /** The full datagram for one authenticated request. */
        @JvmStatic
        fun envelope(key: ByteArray?, counter: Long, payload: String?): String {
            return "$PREFIX ${java.lang.Long.toUnsignedString(counter)} " +
                "${macHex(key, counter, payload)} $payload"
        }

        @JvmStatic
        fun macHex(key: ByteArray?, counter: Long, payload: String?): String {
            val input = macInput(counter, payload).toByteArray(StandardCharsets.UTF_8)
            return bytesToHex(hmac(key, input))
        }

        /** Raw HMAC, exposed for the RFC 4231 vector check. */
        @JvmStatic
        fun hmac(key: ByteArray?, message: ByteArray?): ByteArray {
            try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                return mac.doFinal(message)
            } catch (e: NoSuchAlgorithmException) {
                // HmacSHA256 is mandatory on every Android API this app supports.
                throw IllegalStateException("HmacSHA256 unavailable", e)
            } catch (e: InvalidKeyException) {
                throw IllegalStateException("HmacSHA256 unavailable", e)
            }
        }

        /** True when a stored preference is a usable 32-byte hex key. */
        @JvmStatic
        fun isKeyHex(hex: String?): Boolean {
            if (hex == null || hex.length != KEY_BYTES * 2) {
                return false
            }
            for (i in 0 until hex.length) {
                if (Character.digit(hex[i], 16) < 0) {
                    return false
                }
            }
            return true
        }

        @JvmStatic
        fun hexToBytes(hex: String?): ByteArray {
            if (hex == null || hex.length % 2 != 0) {
                throw IllegalArgumentException("odd hex")
            }
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val high = Character.digit(hex[i * 2], 16)
                val low = Character.digit(hex[i * 2 + 1], 16)
                if (high < 0 || low < 0) {
                    throw IllegalArgumentException("bad hex")
                }
                out[i] = ((high shl 4) or low).toByte()
            }
            return out
        }

        @JvmStatic
        fun bytesToHex(bytes: ByteArray?): String {
            val source = bytes ?: throw NullPointerException()
            val out = CharArray(source.size * 2)
            for (i in source.indices) {
                val value = source[i].toInt() and 0xff
                out[i * 2] = HEX[value ushr 4]
                out[i * 2 + 1] = HEX[value and 0x0f]
            }
            return String(out)
        }

        /** First eight hex characters, enough to tell two keys apart in a log. */
        @JvmStatic
        fun fingerprint(hex: String?): String {
            if (hex == null || !isKeyHex(hex)) {
                return "none"
            }
            return hex.substring(0, 8).lowercase(Locale.ROOT)
        }

        /** Constant-time equality for two MAC hex strings. */
        @JvmStatic
        fun macEquals(left: String?, right: String?): Boolean {
            if (left == null || right == null) {
                return false
            }
            return MessageDigest.isEqual(
                left.lowercase(Locale.ROOT).toByteArray(StandardCharsets.US_ASCII),
                right.lowercase(Locale.ROOT).toByteArray(StandardCharsets.US_ASCII),
            )
        }

        /**
         * Parses a datagram that claims to be an envelope.
         *
         * Returns null for anything that is not a well-formed envelope. A
         * datagram starting with `pt1` that does not parse must be treated as an
         * authentication failure, never as a plain command.
         */
        @JvmStatic
        fun parseEnvelope(text: String?): Envelope? {
            if (text == null || !text.startsWith("$PREFIX ")) {
                return null
            }
            val first = PREFIX.length + 1
            val second = text.indexOf(' ', first)
            if (second < 0) {
                return null
            }
            val third = text.indexOf(' ', second + 1)
            if (third < 0) {
                return null
            }
            val counterText = text.substring(first, second)
            val mac = text.substring(second + 1, third)
            val payload = text.substring(third + 1)
            if (mac.length != KEY_BYTES * 2) {
                return null
            }
            for (i in mac.indices) {
                if (Character.digit(mac[i], 16) < 0) {
                    return null
                }
            }
            if (counterText.isEmpty() || counterText.length > 15) {
                return null
            }
            val counter = try {
                counterText.toLong()
            } catch (e: NumberFormatException) {
                return null
            }
            if (counter < 1 || counter >= MAX_COUNTER) {
                return null
            }
            return Envelope(counter, mac.lowercase(Locale.ROOT), payload)
        }

        /** True when the envelope's MAC matches the key over its own payload. */
        @JvmStatic
        fun verify(key: ByteArray?, envelope: Envelope?): Boolean {
            if (key == null || key.size != KEY_BYTES || envelope == null) {
                return false
            }
            return macEquals(macHex(key, envelope.counter, envelope.payload), envelope.mac)
        }
    }
}
