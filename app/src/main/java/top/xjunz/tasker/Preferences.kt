/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker

import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import top.xjunz.tasker.api.ai.SecretStore
import top.xjunz.tasker.service.OperatingMode
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlin.reflect.jvm.javaType

/**
 * @author xjunz 2022/04/21
 */
object Preferences {

    private val global by lazy {
        app.sharedPrefsOf("global")
    }

    var operatingMode by global.primitive("operating_mode", OperatingMode.Privilege.VALUE)

    var startTaskWithRememberedMode by global.primitive("start_task_with_remembered_mode", true)

    var bluetoothPermissionRequested by global.primitive("bluetooth_permission_requested", false)

    /**
     * Whether the Android 13+ POST_NOTIFICATIONS runtime permission has already been
     * requested once. Kept so the prompt is shown at most once instead of on every launch.
     */
    var notificationPermissionRequested by global.primitive("notification_permission_requested", false)

    var showLongClickToSelectTip by global.primitive("tip_long_click_to_select", true)
    var showSwipeToRemoveTip by global.primitive("tip_swipe_to_remove", true)
    var showDragToMoveTip by global.primitive("tip_drag_to_move", true)
    var showToggleRelationTip by global.primitive("tip_toggle_relation", true)
    var showLongClickToHost by global.primitive("tip_long_click_to_host", true)

    var nightMode by global.primitive("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    var privacyPolicyAcknowledged by global.primitive("privacy_policy_acknowledged", false)

    var enableWakeLock by global.primitive("enable_wake_lock", false)

    var enableDebugLog by global.primitive("enable_debug_log", false)

    /**
     * How many hours of trace.log to keep. The file is trimmed automatically to
     * this rolling window (3h default, 6h optional) so an old log can never
     * crowd out — or be mistaken for — the events the user is reporting.
     * Read through [top.xjunz.shared.trace.TraceFileLog.retentionHours], which
     * falls back to 3h for any value outside {3, 6}.
     */
    var debugLogRetentionHours by global.primitive("debug_log_retention_hours", 3)

    /**
     * How long a 「执行Shell指令」 / 「执行.sh脚本文件」 command may run before it is judged as
     * timed out, in milliseconds.
     *
     * The action itself only ever runs in the privileged (Shizuku) process, which cannot read
     * the shared preferences; the value is pushed over the privileged AIDL bridge
     * (`IRemoteAutomatorService.setShellCommandTimeoutMillis`) and cached in
     * [top.xjunz.tasker.task.applet.action.ShellCommandTimeout].
     */
    var shellCommandTimeoutMillis by global.primitive(
        "shell_command_timeout_millis",
        top.xjunz.tasker.task.applet.action.ShellCommandTimeout.DEFAULT_MILLIS.toInt()
    )

    /**
     * Hide the app from the recents (task switcher) list. Applied in `MainActivity.onCreate`;
     * requires a recreate (or a relaunch) to take effect.
     */
    var hideFromRecents by global.primitive("hide_from_recents", false)

    /**
     * How a copied rule travels when the user copies rules in the task editor:
     * [top.xjunz.tasker.engine.applet.clipboard.RuleClipboardMode.IN_APP] (default, value 0)
     * keeps the payload inside this process only and never touches the system clipboard;
     * [top.xjunz.tasker.engine.applet.clipboard.RuleClipboardMode.CLIPBOARD] (value 1) writes it
     * to the system clipboard as text so it can be sent to another device.
     *
     * Stored as an Int because [PrimitiveConfiguration] supports primitives only, and read through
     * `RuleClipboardMode.fromValue`, which falls back to IN_APP for any unknown value.
     */
    var ruleCopyMode by global.primitive("rule_copy_mode", 0)

    /**
     * How the editor's *测试规则* action behaves:
     * [top.xjunz.tasker.engine.applet.clipboard.RuleTestMode.EXECUTE] (default, value 0) really
     * executes the selected rules — the closed-source original does the same, and a "test" that
     * only inspects structure is not what a user means by testing a rule; on the other hand it can
     * never promise that the rule *works*.
     * [top.xjunz.tasker.engine.applet.clipboard.RuleTestMode.STATIC] (value 1) keeps the
     * side-effect-free inspector for users who only want a structural check.
     *
     * Read through `RuleTestMode.fromValue`, which falls back to EXECUTE for unknown values so a
     * corrupt preference can only ever be *less* safe by the user's own later choice, not by
     * silently downgrading what the closed-source app did.
     */
    var ruleTestMode by global.primitive("rule_test_mode", 0)

    var manualTriggerBubbleSize by global.primitive("manual_trigger_bubble_size", 36)

    /**
     * Position of the manual-trigger bubble, stored as a ratio of the available drag range
     * (`screen - bubble`) instead of raw pixels, so it survives rotation and any layout size
     * change instead of ending up pinned to a screen edge.
     *
     * x counts from the RIGHT edge because the overlay window uses `Gravity.TOP or END`, so a
     * raw x is "distance from the right edge" and the ratio has to mean the same thing.
     *
     * `-1f` means "never saved yet": the caller then falls back to its own default anchor
     * rather than treating 0 as a real position on the top/right edge.
     */
    var bubbleRelX by global.primitive("bubble_rel_x", -1f)

    var bubbleRelY by global.primitive("bubble_rel_y", -1f)

    /**
     * Pins the manual-trigger bubble: a pinned bubble still handles taps, it just never
     * follows a drag. Position persistence above applies either way.
     */
    var bubbleLocked by global.primitive("bubble_locked", false)

    var ignoreBatteryOptimizationAsked by global.primitive("ignore_battery_optimization_asked", false)


    var recordedVersionCode by global.primitive("recorded_version_code", -1)

    /**
     * Set from the 「不再提醒」 button of the beta update prompt.
     *
     * Deliberately *not* a general "stop telling me about updates" switch: it
     * only mutes releases whose tag carries a `-beta` pre-release marker. A
     * newer stable release is still announced, because
     * [top.xjunz.tasker.api.decideUpdatePrompt] resolves the stable case before
     * it ever reads this flag - see the tests in
     * `app/src/test/.../VersionChannelTest.kt`.
     */
    var suppressBetaUpdates by global.primitive("suppress_beta_updates", false)

    // ---- AI 生成配置 ----
    /**
     * The API key is stored **encrypted**: the value held in SharedPreferences
     * is `base64(iv):base64(aes-gcm ciphertext)` produced by
     * [top.xjunz.tasker.api.ai.SecretStore], whose key lives in the Android
     * Keystore. Reading transparently decrypts; a legacy plaintext value
     * (written before encryption existed) is migrated on first read.
     */
    var aiApiKey: String?
        get() {
            val stored = global.getString(KEY_AI_API_KEY, null) ?: return null
            SecretStore.decrypt(stored)?.let { return it }
            // Not an encrypted payload: it is a legacy plaintext value written
            // before encryption existed. Migrate it now and hand it back.
            if (stored.indexOf(':') < 0) {
                aiApiKey = stored
                return stored
            }
            // Encrypted but undecryptable: the Keystore key was lost (data
            // restored to another device). Treat as "not configured".
            return null
        }
        set(value) {
            global.edit {
                if (value.isNullOrBlank()) {
                    remove(KEY_AI_API_KEY)
                } else {
                    // Never persist the secret in plaintext: if the Keystore
                    // is unavailable we simply do not store it.
                    SecretStore.encrypt(value)?.let { putString(KEY_AI_API_KEY, it) }
                }
            }
        }
    var aiApiUrl: String? by global.nullable("ai_api_url", null)
    var aiModel: String? by global.nullable("ai_model", null)
    var aiThinkingLevel by global.primitive("ai_thinking_level", 1)
    var aiAllowRunningRecords by global.primitive("ai_allow_running_records", true)

    /** Whether the AI may drive the device through the MCP automation tools. */
    var aiAllowTools by global.primitive("ai_allow_tools", false)

    /** Whether an applied AI plan is written to the conversation history. */
    var aiKeepRecords by global.primitive("ai_keep_records", false)

    /** When to snapshot a task before an AI rewrite: 0 never, 1 AI only, 2 always. */
    var taskBackupPolicy by global.primitive("task_backup_policy", 1)

    private const val KEY_AI_API_KEY = "ai_api_key_enc"

    private fun <T> SharedPreferences.nullable(
        name: String,
        defValue: T?
    ): NullableConfiguration<T> {
        return NullableConfiguration(this, name, defValue)
    }

    private fun <T> SharedPreferences.primitive(
        name: String,
        defValue: T
    ): PrimitiveConfiguration<T> {
        return PrimitiveConfiguration(this, name, defValue)
    }

    @Suppress("UNCHECKED_CAST")
    class PrimitiveConfiguration<T>(
        private val sp: SharedPreferences,
        private val key: String,
        private val defValue: T
    ) : ReadWriteProperty<Any, T> {
        override fun getValue(thisRef: Any, property: KProperty<*>): T {
            return when (val type = property.returnType.javaType) {
                Boolean::class.java -> sp.getBoolean(key, defValue as Boolean) as T
                Int::class.java -> sp.getInt(key, defValue as Int) as T
                Long::class.java -> sp.getLong(key, defValue as Long) as T
                Float::class.java -> sp.getFloat(key, defValue as Float) as T
                else -> error("unsupported type: $type")
            }
        }

        override fun setValue(thisRef: Any, property: KProperty<*>, value: T) {
            sp.edit {
                when (val type = property.returnType.javaType) {
                    Boolean::class.java -> putBoolean(key, value as Boolean)
                    Int::class.java -> putInt(key, value as Int)
                    Long::class.java -> putLong(key, value as Long)
                    Float::class.java -> putFloat(key, value as Float)
                    else -> error("unsupported type: $type")
                }
            }
        }

    }

    @Suppress("UNCHECKED_CAST")
    class NullableConfiguration<T : Any?>(
        private val sp: SharedPreferences,
        private val key: String,
        private val defValue: T?
    ) : ReadWriteProperty<Any, T?> {

        override fun getValue(thisRef: Any, property: KProperty<*>): T? {
            return when (val type = property.returnType.javaType) {
                String::class.java -> sp.getString(key, defValue as? String) as T
                Set::class.java -> sp.getStringSet(
                    key, defValue as? Set<String>
                ) as T

                else -> error("unsupported type: $type")
            }
        }

        override fun setValue(thisRef: Any, property: KProperty<*>, value: T?) {
            sp.edit {
                when (val type = property.returnType.javaType) {
                    String::class.java -> putString(key, value as? String)
                    Set::class.java -> putStringSet(key, value as? Set<String>)
                    else -> error("unsupported type: $type")
                }
            }
        }
    }
}