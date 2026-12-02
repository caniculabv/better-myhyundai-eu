package com.custom.hyundai.data.auth

import org.json.JSONObject
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

/**
 * Kotlin port of the Hyundai EU OneApp GSPA white-box AES-128-CFB cipher (`X-Stamp` + `tsid`).
 */
class GspaCipher private constructor(
    private val sbox: IntArray,
    private val sboxGroups: Map<String, Map<Int, SboxParam>>,
    private val linGroups: Map<String, Map<Int, LinParam>>,
) {
    private class SboxParam(
        val m1: LongArray,
        val a: Int,
        val m2: LongArray,
        val t2: Int,
        val lCols: LongArray,
        val c: Long,
        val isByte: Boolean,
    )

    private class LinParam(
        val lCols: LongArray,
        val lConst: Long,
    )

    fun encryptBlock(plaintext16: ByteArray): ByteArray {
        require(plaintext16.size == 16) { "Block must be exactly 16 bytes" }
        var state = IntArray(16) { plaintext16[it].toInt() and 0xFF }

        val phases = listOf(
            Triple("X4", "X27", 8),
            Triple("GAP", "POST_X27", 5),
        )
        for ((sboxGroup, linGroup, rounds) in phases) {
            for (rnd in 0 until rounds) {
                state = runRound(state, sboxGroup, linGroup, rnd)
            }
        }

        val finalGroup = sboxGroups.getValue("X8")
        return ByteArray(16) { k ->
            val p = finalGroup.getValue(k)
            (sboxLookup(p, state[SR_POSITIONS[k]]) and 0xFF).toByte()
        }
    }

    fun encryptCfb(iv16: ByteArray, plaintext: ByteArray): ByteArray {
        require(iv16.size == 16) { "IV must be 16 bytes, got ${iv16.size}" }
        val out = ByteArray(plaintext.size)
        var feedback = iv16.copyOf()
        var offset = 0
        while (offset < plaintext.size) {
            val enc = encryptBlock(feedback)
            val blockLen = minOf(16, plaintext.size - offset)
            val nextFeedback = ByteArray(blockLen)
            for (j in 0 until blockLen) {
                val cipherByte = ((enc[j].toInt() and 0xFF) xor (plaintext[offset + j].toInt() and 0xFF)).toByte()
                out[offset + j] = cipherByte
                nextFeedback[j] = cipherByte
            }
            feedback = if (blockLen == 16) nextFeedback else feedback
            offset += 16
        }
        return out
    }

    fun computeXStamp(
        tsid: String,
        epochSeconds: Long,
        userId: String = "",
    ): String {
        val payload = "$tsid:$epochSeconds:$userId".toByteArray(StandardCharsets.UTF_8)
        val encrypted = encryptCfb(EU_IV, payload)
        return Base64.getEncoder().encodeToString(encrypted)
    }

    private fun runRound(
        inputState: IntArray,
        sboxGroupName: String,
        linGroupName: String,
        rnd: Int,
    ): IntArray {
        val shifted = IntArray(16) { inputState[SR_POSITIONS[it]] }
        val sg = sboxGroups.getValue(sboxGroupName)
        val lg = linGroups.getValue(linGroupName)
        val outState = IntArray(16)
        val rBase = rnd * 16
        for (col in 0 until 4) {
            val base = rBase + col * 4
            val sBase = col * 4
            val s0 = sboxLookup(sg.getValue(base), shifted[sBase])
            val s1 = sboxLookup(sg.getValue(base + 1), shifted[sBase + 1])
            val s2 = sboxLookup(sg.getValue(base + 2), shifted[sBase + 2])
            val s3 = sboxLookup(sg.getValue(base + 3), shifted[sBase + 3])
            val inter = s0 xor s1 xor s2 xor s3

            val l0 = linLookup(lg.getValue(base), ((inter ushr 24) and 0xFFL).toInt())
            val l1 = linLookup(lg.getValue(base + 1), ((inter ushr 16) and 0xFFL).toInt())
            val l2 = linLookup(lg.getValue(base + 2), ((inter ushr 8) and 0xFFL).toInt())
            val l3 = linLookup(lg.getValue(base + 3), (inter and 0xFFL).toInt())
            val outWord = l0 xor l1 xor l2 xor l3
            for (j in 0 until 4) {
                outState[sBase + j] = ((outWord ushr (8 * (3 - j))) and 0xFFL).toInt()
            }
        }
        return outState
    }

    private fun sboxLookup(p: SboxParam, x: Int): Long {
        val a1 = matLookup(p.m1, x xor p.a).toInt() and 0xFF
        val s = sbox[a1]
        val a2 = matLookup(p.m2, s).toInt() xor p.t2
        return if (p.isByte) {
            (p.c xor (a2.toLong() and 0xFFFFFFFFL)) and 0xFFL
        } else {
            p.c xor lapply(p.lCols, a2)
        }
    }

    private fun linLookup(p: LinParam, b: Int): Long =
        p.lConst xor lapply(p.lCols, b)

    private fun matLookup(cols: LongArray, xInput: Int): Long {
        var x = xInput
        var y = 0L
        var i = 0
        while (x != 0) {
            if ((x and 1) != 0) {
                y = y xor cols[i]
            }
            x = x ushr 1
            i++
        }
        return y
    }

    private fun lapply(cols: LongArray, cInput: Int): Long {
        var c = cInput
        var v = 0L
        var i = 0
        while (c != 0) {
            if ((c and 1) != 0) {
                v = v xor cols[i]
            }
            c = c ushr 1
            i++
        }
        return v
    }

    companion object {
        private val SR_POSITIONS = intArrayOf(0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11)
        private const val TSID_EPOCH_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
        private val EU_IV = "iv.ccsp.stamp.eu".toByteArray(StandardCharsets.US_ASCII)
        private val random = SecureRandom()

        fun createTsid(deviceIdHex: String = "", nowMs: Long = System.currentTimeMillis(), counter: Int = 0): String {
            val tsOffset = nowMs - TSID_EPOCH_MS
            val packed = ByteBuffer.allocate(8).putLong(tsOffset).array()
            val tsBytes = packed.copyOfRange(3, 8) // 5 bytes

            val cleanHex = deviceIdHex.replace("-", "")
            val nodeBytes = if (cleanHex.length >= 16) {
                ByteArray(8) { idx ->
                    cleanHex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
                }
            } else {
                ByteArray(8).also { random.nextBytes(it) }
            }

            val lastByte = (((counter and 0x0F) shl 4) or ((counter ushr 4) and 0x0F) or 6).toByte()
            val combined = tsBytes + nodeBytes + byteArrayOf(lastByte)
            return Base64.getEncoder().withoutPadding().encodeToString(combined)
        }

        fun extractJwtClaim(jwt: String?, claim: String): String? {
            if (jwt.isNullOrBlank()) return null
            val clean = jwt.removePrefix("Bearer ").trim()
            val parts = clean.split(".")
            if (parts.size < 2) return null
            return runCatching {
                val payloadJson = String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                JSONObject(payloadJson).optString(claim).takeIf { it.isNotBlank() && it != "null" }
            }.getOrNull()
        }

        fun fromStream(input: InputStream): GspaCipher {
            val jsonText = input.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return fromJsonString(jsonText)
        }

        fun fromJsonString(jsonText: String): GspaCipher {
            val root = JSONObject(jsonText)
            val sboxArr = root.getJSONArray("sbox")
            val sbox = IntArray(sboxArr.length()) { idx ->
                sboxArr.getString(idx).removePrefix("0x").toInt(16)
            }

            val parsedSboxGroups = mutableMapOf<String, Map<Int, SboxParam>>()
            for (groupName in listOf("X4", "GAP", "X8")) {
                val obj = root.getJSONObject(groupName)
                val map = HashMap<Int, SboxParam>(obj.length())
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val sub = obj.getJSONObject(k)
                    map[k.toInt()] = SboxParam(
                        m1 = sub.getJSONArray("M1").toHexLongArray(),
                        a = sub.getInt("a"),
                        m2 = sub.getJSONArray("M2").toHexLongArray(),
                        t2 = sub.getInt("t2"),
                        lCols = sub.getJSONArray("Lcols").toHexLongArray(),
                        c = sub.getLong("c"),
                        isByte = sub.getBoolean("is_byte"),
                    )
                }
                parsedSboxGroups[groupName] = map
            }

            val parsedLinGroups = mutableMapOf<String, Map<Int, LinParam>>()
            for (groupName in listOf("X27", "POST_X27")) {
                val obj = root.getJSONObject(groupName)
                val map = HashMap<Int, LinParam>(obj.length())
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val sub = obj.getJSONObject(k)
                    map[k.toInt()] = LinParam(
                        lCols = sub.getJSONArray("lcols").toHexLongArray(),
                        lConst = sub.getLong("lconst"),
                    )
                }
                parsedLinGroups[groupName] = map
            }

            return GspaCipher(
                sbox = sbox,
                sboxGroups = parsedSboxGroups,
                linGroups = parsedLinGroups,
            )
        }

        private fun org.json.JSONArray.toHexLongArray(): LongArray =
            LongArray(length()) { idx -> getString(idx).removePrefix("0x").toLong(16) }
    }
}
