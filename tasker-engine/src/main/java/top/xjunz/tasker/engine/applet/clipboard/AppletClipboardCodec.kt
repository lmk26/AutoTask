/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.factory.AppletFactory
import top.xjunz.tasker.engine.dto.AppletDTO
import top.xjunz.tasker.engine.dto.AppletDTO.Serializer.toDTO
import top.xjunz.tasker.engine.dto.XTaskJson
import java.util.zip.CRC32
import kotlinx.serialization.builtins.ListSerializer

/**
 * Text codec for the rule (applet) clipboard.
 *
 * The payload is a single-line, versioned, checksummed envelope so that it survives a system
 * clipboard and chat apps (QQ/WeChat) on its way to another device:
 *
 * ```
 * AUTOTASK-RULES/1#<crc32-of-body-as-8-hex>#<json-array-of-AppletDTO>
 * ```
 *
 * Design notes:
 * - The body reuses [AppletDTO] — exactly the structure the app already writes to storage — so a
 *   copied subtree keeps values, referents, references, comments, enabled/inverted flags and the
 *   whole nested child hierarchy.
 * - The CRC32 covers the JSON body only. It reliably catches truncation (the usual failure mode of
 *   chat apps and clipboard size limits) as well as hand editing.
 * - [decode] never throws: every malformed input maps to a [DecodeResult.Failure] carrying a
 *   precise [Reason], so UI layers can always show a readable message and never crash.
 *
 * This object has no Android dependency; it is exercised by the JVM production suite.
 *
 * @author chenyubo10665 2026/11/20
 */
object AppletClipboardCodec {

    /** Marker placed at the head of every payload. Never localized, never translated. */
    const val MAGIC = "AUTOTASK-RULES"

    /** Current payload version. Bump only for an incompatible body change. */
    const val CURRENT_VERSION = 1

    /**
     * Guard against pathological payloads: a rule tree is tiny, 512 KiB is far above any realistic
     * selection while still bounding memory use for hostile input.
     */
    const val MAX_PAYLOAD_LENGTH = 512 * 1024

    private const val SEPARATOR = '#'
    private const val VERSION_SEPARATOR = '/'
    private const val CRC_HEX_LENGTH = 8
    private const val HEX_DIGITS = "0123456789abcdef"

    private val serializer = ListSerializer(AppletDTO.serializer())

    /** Why a payload could not be turned back into applets. */
    enum class Reason {
        /** The clipboard/memory text is blank. */
        EMPTY,

        /** The text does not carry our marker at all (e.g. a phone number or a URL). */
        UNRECOGNIZED,

        /** The marker is there but the envelope is malformed (truncated header, missing CRC...). */
        MALFORMED,

        /** Envelope is intact but the CRC32 does not match: truncated or hand-edited. */
        CHECKSUM_MISMATCH,

        /** Written by a newer AutoTask than this one. */
        UNSUPPORTED_VERSION,

        /** Longer than [MAX_PAYLOAD_LENGTH]. */
        OVERSIZED,

        /** Envelope and CRC are fine but the JSON body is not a valid applet tree. */
        BROKEN_BODY,

        /** A rule type in the payload does not exist in this build's registry. */
        UNKNOWN_APPLET_TYPE,
    }

    sealed class DecodeResult {
        class Success(val applets: List<Applet>) : DecodeResult()
        class Failure(val reason: Reason) : DecodeResult()
    }

    /**
     * Snapshot [applets] (with their whole subtree) into clipboard text.
     */
    fun encode(applets: List<Applet>): String {
        require(applets.isNotEmpty()) { "Refusing to encode an empty rule selection!" }
        val body = XTaskJson.encodeToString(serializer, applets.map { it.toDTO() })
        return buildString(body.length + 64) {
            append(MAGIC).append(VERSION_SEPARATOR).append(CURRENT_VERSION)
            append(SEPARATOR).append(crc32(body))
            append(SEPARATOR).append(body)
        }
    }

    /**
     * Cheap pre-check used to decide whether the "paste" menu entries are worth showing.
     */
    fun looksLikePayload(text: CharSequence?): Boolean {
        if (text.isNullOrBlank()) return false
        if (text.length > MAX_PAYLOAD_LENGTH) return false
        return normalize(text).indexOf(MAGIC + VERSION_SEPARATOR) >= 0
    }

    /**
     * Parse clipboard text back into fresh [Applet]s. Never throws.
     *
     * Resulting applets are detached (no parent, index -1) and must be adopted by a [Flow] by the
     * caller; see [AppletClipboardPaster].
     */
    fun decode(text: CharSequence?, factory: AppletFactory): DecodeResult {
        if (text.isNullOrBlank()) return fail(Reason.EMPTY)
        if (text.length > MAX_PAYLOAD_LENGTH) return fail(Reason.OVERSIZED)
        val normalized = normalize(text)
        val marker = normalized.indexOf(MAGIC)
        if (marker < 0) return fail(Reason.UNRECOGNIZED)

        var cursor = marker + MAGIC.length
        if (cursor >= normalized.length || normalized[cursor] != VERSION_SEPARATOR) {
            return fail(Reason.MALFORMED)
        }
        cursor++
        val versionEnd = normalized.indexOf(SEPARATOR, cursor)
        if (versionEnd < 0) return fail(Reason.MALFORMED)
        val version = normalized.substring(cursor, versionEnd).trim().toIntOrNull()
            ?: return fail(Reason.MALFORMED)
        if (version != CURRENT_VERSION) return fail(Reason.UNSUPPORTED_VERSION)

        cursor = versionEnd + 1
        val crcEnd = normalized.indexOf(SEPARATOR, cursor)
        if (crcEnd < 0) return fail(Reason.MALFORMED)
        val declaredCrc = normalized.substring(cursor, crcEnd).trim().lowercase()
        if (declaredCrc.length != CRC_HEX_LENGTH || declaredCrc.any { it !in HEX_DIGITS }) {
            return fail(Reason.MALFORMED)
        }
        val body = normalized.substring(crcEnd + 1)
        if (body.isBlank()) return fail(Reason.MALFORMED)
        if (body.length > MAX_PAYLOAD_LENGTH) return fail(Reason.OVERSIZED)

        // Chat apps may append their own footer (e.g. "—— 来自 QQ"); accept the longest
        // JSON-array-looking prefix that still validates, otherwise report corruption honestly.
        // The body is a JSON array, so `]` is its terminator: cutting at the last `]` removes a
        // footer without breaking the array.
        val candidates = ArrayList<String>(2)
        candidates.add(body)
        val lastBracket = body.lastIndexOf(']')
        if (lastBracket in 0 until body.lastIndex) {
            candidates.add(body.substring(0, lastBracket + 1))
        }
        var checksumMatched = false
        for (candidate in candidates) {
            val exact = candidate.trim()
            if (crc32(exact) != declaredCrc) continue
            checksumMatched = true
            val dtos = runCatching { XTaskJson.decodeFromString(serializer, exact) }.getOrNull()
                ?: return fail(Reason.BROKEN_BODY)
            return materialize(dtos, factory)
        }
        return fail(if (checksumMatched) Reason.BROKEN_BODY else Reason.CHECKSUM_MISMATCH)
    }

    private fun materialize(dtos: List<AppletDTO>, factory: AppletFactory): DecodeResult {
        if (dtos.isEmpty()) return fail(Reason.BROKEN_BODY)
        val applets = ArrayList<Applet>(dtos.size)
        for (dto in dtos) {
            val applet = runCatching { dto.toApplet(factory, false) }.getOrNull()
                ?: return fail(Reason.UNKNOWN_APPLET_TYPE)
            applets.add(applet)
        }
        return DecodeResult.Success(applets)
    }

    /**
     * Strip BOM / zero-width characters and normalize exotic spaces, because chat apps and
     * keyboards like to decorate pasted text.
     */
    private fun normalize(text: CharSequence): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '\u00A0', '\u2007', '\u202F' -> sb.append(' ')
                '\u200B', '\u200C', '\u200D', '\uFEFF' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    private fun crc32(body: String): String {
        val crc = CRC32()
        crc.update(body.toByteArray(Charsets.UTF_8))
        return crc.value.toString(16).padStart(CRC_HEX_LENGTH, '0')
    }

    private fun fail(reason: Reason) = DecodeResult.Failure(reason)
}
