/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.service

/**
 * The two fragments the framework always puts in the UiAutomation clash
 * message, e.g.
 *
 * ```
 * java.lang.IllegalStateException: UiAutomationService
 * android.accessibilityservice.IAccessibilityServiceClient$Stub$Proxy@5813368
 * already registered!
 * ```
 *
 * The system allows a single UiAutomation registration, so this clash means
 * either another automation app holds it (another build of AutoTask, Thanox'
 * Automation, ...) or our own privileged process has not been torn down yet.
 *
 * Matching this pair is far tighter than the bare `"registered"` substring the
 * caller used to test: that word also appears in unrelated framework and app
 * errors, which were then reported as a bogus "automation app conflict".
 */
private const val KEY_UIAUTOMATION = "UiAutomationService"
private const val KEY_ALREADY_REGISTERED = "already registered"

/**
 * Message raised by [top.xjunz.tasker.service.controller.ShizukuServiceController]
 * when the user-service binder arrives null or already dead. Right after an
 * upgrade this is expected exactly once: Shizuku drops the previous service
 * record because its version code no longer matches ("old=60, new=61") and the
 * replacement process has not published its binder yet. The next bind succeeds,
 * so this must not be shown to the user straight away.
 */
private const val KEY_INVALID_BINDER = "Got an invalid binder!"

private fun String.isUiAutomationClash(): Boolean =
    contains(KEY_UIAUTOMATION) && contains(KEY_ALREADY_REGISTERED)

/**
 * Tells whether this throwable is the UiAutomation "already registered" conflict.
 */
fun Throwable.isAutomationAlreadyRegistered(): Boolean =
    message?.isUiAutomationClash() == true

/**
 * Tells whether this throwable is worth one more reconnect attempt without
 * bothering the user: either the UiAutomation clash (our previous privileged
 * process still holds the registration) or a lost binder during the upgrade
 * hand-over. Both clear on their own within a moment; a genuine conflict with
 * another automation app keeps failing and is then reported normally.
 */
fun Throwable.isTransientServiceBindingFailure(): Boolean =
    isAutomationAlreadyRegistered() || message?.contains(KEY_INVALID_BINDER) == true

/**
 * Same as [isTransientServiceBindingFailure], but accepts the loosely typed
 * error payload the service controllers pass around: a [Throwable] when the
 * failure happened in this process, or a [String] holding the remote stack
 * trace when the privileged process reported it back over the binder.
 */
fun Any?.isTransientServiceBindingFailure(): Boolean = when (this) {
    is Throwable -> isTransientServiceBindingFailure()
    is String -> contains(KEY_INVALID_BINDER) || isUiAutomationClash()
    else -> false
}
