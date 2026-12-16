/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.factory.AppletFactory

/**
 * The two ways a rule selection can travel between tasks / devices.
 *
 * @see RuleClipboard
 */
enum class RuleClipboardMode(val value: Int) {

    /**
     * Default. The payload only lives in this process' memory (and survives across editors and
     * tasks while the app runs). The system clipboard is never read or written, so nothing the
     * user copies here can leak into another app or be overwritten by it.
     */
    IN_APP(0),

    /**
     * The payload is written to the system clipboard as text, so it can be sent through
     * QQ/WeChat and pasted on another device running this app.
     */
    CLIPBOARD(1);

    companion object {
        fun fromValue(value: Int): RuleClipboardMode =
            entries.firstOrNull { it.value == value } ?: IN_APP
    }
}

/**
 * Minimal system-clipboard boundary. Implemented by `ClipboardManagerBridge` in the app module;
 * a fake is used by the JVM suite so the "must not touch the clipboard" guarantee is observable.
 */
interface RuleClipboardBridge {
    fun writeText(text: String)
    fun readText(): CharSequence?
}

/**
 * Holds the copied rule payload and resolves it back into applets.
 *
 * This is the single place that decides *where* a copy goes, which keeps the two modes from
 * leaking into each other:
 * - [RuleClipboardMode.IN_APP] never calls [RuleClipboardBridge].
 * - [RuleClipboardMode.CLIPBOARD] writes through [RuleClipboardBridge] and reads it back on paste.
 *
 * Encoding/decoding is delegated to [AppletClipboardCodec], so both modes share one wire format.
 *
 * @author chenyubo10665 2026/11/20
 */
object RuleClipboard {

    /** Set once from the app module (`App.onCreate`/first use). Null disables clipboard mode. */
    @Volatile
    var bridge: RuleClipboardBridge? = null

    /** The last in-app payload, or null when nothing was copied in this process. */
    @Volatile
    var inAppPayload: String? = null
        private set

    /** How many rules the last in-app copy held, for user feedback ("已复制 N 项"). */
    @Volatile
    var inAppPayloadCount: Int = 0
        private set

    sealed class CopyOutcome {
        class Success(val count: Int, val mode: RuleClipboardMode) : CopyOutcome()

        /**
         * Clipboard mode was requested but the platform clipboard is unavailable, so the copy was
         * kept in memory instead. The UI must say so rather than pretending it is shareable.
         */
        class ClipboardUnavailable(val count: Int) : CopyOutcome()
    }

    sealed class PasteOutcome {
        class Success(val applets: List<Applet>) : PasteOutcome()

        /**
         * @param reason codec/holder level reason
         * @param requiresClipboardMode true when the only payload available is in-app while
         *   clipboard mode was requested (or vice versa): the UI should hint at the mode switch
         */
        class Failure(
            val reason: AppletClipboardCodec.Reason,
            val requiresClipboardMode: Boolean = false,
        ) : PasteOutcome()
    }

    /**
     * Copy [applets] in [mode]. The payload is always encoded, so a later paste in either mode
     * yields an equivalent tree.
     */
    fun copy(applets: List<Applet>, mode: RuleClipboardMode): CopyOutcome {
        require(applets.isNotEmpty()) { "Refusing to copy an empty rule selection!" }
        val encoded = AppletClipboardCodec.encode(applets)
        inAppPayload = encoded
        inAppPayloadCount = applets.size
        if (mode == RuleClipboardMode.IN_APP) {
            return CopyOutcome.Success(applets.size, mode)
        }
        val target = bridge ?: return CopyOutcome.ClipboardUnavailable(applets.size)
        val written = runCatching { target.writeText(encoded) }.isSuccess
        return if (written) CopyOutcome.Success(applets.size, mode)
        else CopyOutcome.ClipboardUnavailable(applets.size)
    }

    /**
     * Read the payload for [mode] and materialize fresh applets. Never throws.
     */
    fun paste(mode: RuleClipboardMode, factory: AppletFactory): PasteOutcome {
        if (mode == RuleClipboardMode.IN_APP) {
            val payload = inAppPayload
                ?: return PasteOutcome.Failure(AppletClipboardCodec.Reason.EMPTY)
            return when (val decoded = AppletClipboardCodec.decode(payload, factory)) {
                is AppletClipboardCodec.DecodeResult.Success -> PasteOutcome.Success(decoded.applets)
                is AppletClipboardCodec.DecodeResult.Failure -> PasteOutcome.Failure(decoded.reason)
            }
        }
        val clipboard = bridge
            ?: return PasteOutcome.Failure(
                AppletClipboardCodec.Reason.EMPTY, requiresClipboardMode = true
            )
        val text = runCatching { clipboard.readText() }.getOrNull()
        if (text.isNullOrBlank()) {
            // Nothing on the system clipboard: fall back to what this process already holds so
            // that switching modes mid-session does not lose the user's copy.
            val payload = inAppPayload
                ?: return PasteOutcome.Failure(AppletClipboardCodec.Reason.EMPTY)
            return when (val decoded = AppletClipboardCodec.decode(payload, factory)) {
                is AppletClipboardCodec.DecodeResult.Success -> PasteOutcome.Success(decoded.applets)
                is AppletClipboardCodec.DecodeResult.Failure -> PasteOutcome.Failure(decoded.reason)
            }
        }
        return when (val decoded = AppletClipboardCodec.decode(text, factory)) {
            is AppletClipboardCodec.DecodeResult.Success -> PasteOutcome.Success(decoded.applets)
            is AppletClipboardCodec.DecodeResult.Failure -> PasteOutcome.Failure(
                decoded.reason, requiresClipboardMode = true
            )
        }
    }

    /**
     * Whether a paste menu entry should be offered. Cheap: it never decodes the payload.
     */
    fun canPaste(mode: RuleClipboardMode): Boolean {
        if (mode == RuleClipboardMode.IN_APP) return !inAppPayload.isNullOrEmpty()
        return AppletClipboardCodec.looksLikePayload(inAppPayload) ||
            AppletClipboardCodec.looksLikePayload(runCatching { bridge?.readText() }.getOrNull())
    }

    /** Clear the in-app payload (used by tests and by "clear clipboard" style flows). */
    fun clearInAppPayload() {
        inAppPayload = null
        inAppPayloadCount = 0
    }
}
