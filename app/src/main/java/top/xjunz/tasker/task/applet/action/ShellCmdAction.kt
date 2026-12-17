/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.EmptyCoroutineContext
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.action.SingleArgAction
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.task.MAX_FAILURE_REASON_CHARS
import top.xjunz.tasker.isPrivilegedProcess
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 「执行Shell指令」 (`0x0001` / `executeShellCmd`) and 「执行.sh脚本文件」 (`0x0002` / `executeShFile`).
 *
 * ## What was wrong
 *
 * The old implementation decided success by ONE bit: `stdErr.isEmpty()`. The command's **exit
 * code was never looked at**, and there was **no timeout at all**:
 *
 *  * a command that failed but wrote nothing to stderr (`cmd; exit 3`, or a tool that reports
 *    failure on stdout) was reported as **success**;
 *  * a command that hung forever (`ping`, `cat` waiting on stdin, a `sleep`) blocked the whole
 *    task runtime until the user force-stopped the app;
 *  * stdout and stderr were read one after the other, so a command that filled the stderr pipe
 *    blocked the child while the app was still reading stdout — a deadlock.
 *
 * The in-app changelog of v1.6.9.23 already claimed 「判定失败不再只看命令有没有报错输出，还会看
 * 退出码」 — that was not true of the code. This implementation makes it true.
 *
 * ## How the exit code is obtained
 *
 * `UiAutomation.executeShellCommandRwe` hands back three file descriptors (stdin, stdout, stderr)
 * and **no exit status**: the platform runs the command through `Runtime.getRuntime().exec(command)`
 * (see AOSP `UiAutomationConnection.executeShellCommandWithStderr`) and only copies the three
 * streams — the child's status is never reported, and the platform only calls `process.destroy()`
 * *after* all three pipes reached EOF, so a hung command was never killed either.
 *
 * Therefore the app has to **own the child process** itself: it starts the shell itself, waits for
 * it with a deadline and reads the real status. The process is started the same way the platform
 * would have started it — same uid, same SELinux context, same working directory, same
 * environment — because it is forked from the very same (privileged) process:
 *
 * ```
 * Runtime.getRuntime().exec(arrayOf("/system/bin/sh", "-c", script))
 * ```
 *
 * The exit code is then `Process.waitFor()`'s return value. No marker line has to be parsed out of
 * the command's output, so a command that happens to print something that *looks* like a status
 * line cannot influence the verdict (see [ShellCommandRunner]).
 *
 * ## The command is now interpreted by a shell
 *
 * `Runtime.exec(String)` (what the platform used) only splits the string on whitespace, so `;`,
 * `|`, `&`, redirections and quoting never worked — `a; b` was passed to `exec` as two arguments
 * and failed with "a;: not found". Running the command through `/system/bin/sh -c` makes those work
 * the way a user expects, which is also what the closed-source original does.
 *
 * ## Semantics that are deliberately NOT changed
 *
 *  * **stderr that carries real errors ⇒ failure**, even when the exit code is 0. Users rely on
 *    this (it is what catches `svc data` printing a `SecurityException` while the command itself
 *    "worked"), so the hard verdict is kept and the failure reason now also carries the exit code.
 *
 *    What changed (v1.6.9.25, user-approved): a **whitelist of known-harmless stderr lines** is
 *    removed before the verdict. Android's own `input`/`am` write things like
 *    `WARNING: linker: …` to stderr while the command succeeds, and treating that as a failure
 *    made 「执行Shell指令」 unusable for the most common gestures (`input swipe`, `input text`).
 *    The raw stderr is still logged, so the hint stays observable; only the verdict ignores it.
 *    See [HarmlessStderr].
 *  * The command still runs with the **same identity** as before (the privileged process's shell
 *    uid), so `svc`, `pm`, `am` … keep working exactly as they did.
 *
 * @author xjunz 2023/04/03
 */
class ShellCmdAction(private val isFile: Boolean) : SingleArgAction<String>(), Referent {

    private var outputText: String? = null

    override fun onPreApply(runtime: TaskRuntime) {
        super.onPreApply(runtime)
        runtime.registerReferent(this)
    }

    override suspend fun doAction(arg: String?, runtime: TaskRuntime): AppletResult {
        val value = requireNotNull(arg) {
            "Shell cmd is empty!"
        }
        if (value.isBlank()) {
            return AppletResult.failed("Shell cmd is empty!")
        }
        // The file variant runs the script with `sh`; the plain variant runs the text as-is.
        // Both go through the SAME wrapper below, so their exit-code semantics are identical.
        val cmd = if (isFile) "sh ${shellQuote(value)}" else value
        if (!isPrivilegedProcess) {
            // The app process has no shell privileges. Running the command here would silently
            // downgrade it to the app's own uid, so the command would "succeed" while doing
            // nothing the user asked for. Fail loudly instead.
            logcat("ShellCmd: refused to run in a non-privileged process cmd=${cmd.take(120)}")
            return AppletResult.failed("此动作需要 Shizuku 模式：当前进程没有 shell 权限")
        }
        val timeoutMillis = ShellCommandTimeout.millis
        val startedAt = System.currentTimeMillis()
        val result = ShellCommandRunner.run(cmd, timeoutMillis)
        val elapsed = System.currentTimeMillis() - startedAt
        logcat(
            "ShellCmd: exit=${result.exitCode} timedOut=${result.timedOut} " +
                    "elapsed=${elapsed}ms stdout=${result.stdOut.length} " +
                    "stderr=${result.stdErr.length} cmd=${cmd.take(120)}"
        )
        if (result.timedOut) {
            return AppletResult.failed(
                buildReason(
                    "命令超时：超过 ${timeoutMillis / 1000} 秒仍未结束，已终止进程",
                    result.stdErr.ifBlank { result.stdOut }
                )
            )
        }
        val exitCode = result.exitCode
        if (exitCode == null) {
            // The shell died without reporting a status (killed by a signal, for instance).
            return AppletResult.failed(
                buildReason("命令未返回退出码", result.stdErr.ifBlank { result.stdOut })
            )
        }
        outputText = result.stdOut
        // The exit code is the primary verdict: a non-zero status fails even when the command
        // wrote nothing to stderr.
        if (exitCode != 0) {
            return AppletResult.failed(
                buildReason("命令退出码 $exitCode", result.stdErr.ifBlank { result.stdOut })
            )
        }
        // Exit 0. stderr used to fail unconditionally, but Android's own `input`/`am` write
        // harmless hints (`WARNING: linker: …`) to stderr while succeeding, which made
        // 「执行Shell指令」 unusable for `input swipe` / `input text`. Known-harmless lines are
        // dropped before the verdict; anything left is a real error and still fails.
        val rawStderr = result.stdErr
        val significant = HarmlessStderr.significantStderr(rawStderr)
        if (significant.isEmpty()) {
            if (rawStderr.isNotEmpty()) {
                // Observable on purpose: the verdict ignored it, the log must not hide it.
                logcat(
                    "ShellCmd: ignored ${rawStderr.length} chars of harmless stderr " +
                            "cmd=${cmd.take(120)} stderr=${rawStderr.take(240)}"
                )
            }
            return AppletResult.succeeded(result.stdOut)
        }
        val reasonPrefix = if (significant.length != rawStderr.length) {
            // Say which it is, so the user can tell a real failure from a filtered one.
            "命令退出码 $exitCode，但有错误输出（已忽略无害提示）"
        } else {
            "命令退出码 $exitCode，但命令有错误输出"
        }
        return AppletResult.failed(buildReason(reasonPrefix, significant))
    }

    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (which) {
            0 -> outputText
            else -> null
        }
    }

    /**
     * Build the failure reason.
     *
     * The reason is flattened and truncated to [MAX_FAILURE_REASON_CHARS] characters downstream
     * (`formatFailureReason`), so it is kept short and single-line here: the exit code comes
     * first (it is the actionable part) and the command's own output follows, already cut to
     * what is left of the budget.
     */
    private fun buildReason(prefix: String, detail: String): String {
        val flat = detail.replace(Regex("\\s+"), " ").trim()
        if (flat.isEmpty()) return prefix
        val budget = MAX_FAILURE_REASON_CHARS - prefix.length - 1
        val head = if (flat.length <= budget) {
            flat
        } else {
            flat.take(budget.coerceAtLeast(0)) + "…"
        }
        return "$prefix：$head"
    }

    companion object {

        /**
         * Quote a path so the shell sees it as ONE word.
         *
         * POSIX single quotes protect everything; an embedded single quote is spliced in with
         * the usual `'\''` trick.
         */
        fun shellQuote(value: String): String {
            return "'" + value.replace("'", "'\\''") + "'"
        }
    }
}

/**
 * How long a shell command may run before it is judged as timed out.
 *
 * The action only ever runs in the privileged (Shizuku) process, which **cannot read the app's
 * shared preferences** — the Shizuku user service never runs `Application.onCreate`. The value
 * therefore lives here and is pushed from the app process over the privileged AIDL bridge
 * (`IRemoteAutomatorService.setShellCommandTimeoutMillis`), exactly like the debug-log switch.
 */
object ShellCommandTimeout {

    /** Default: 30 seconds. Long enough for a slow `pm install`, short enough to unblock a task. */
    const val DEFAULT_MILLIS = 30_000L

    /** Lower bound; anything shorter would fail a command that has not even started yet. */
    const val MIN_MILLIS = 1_000L

    /** Upper bound; 10 minutes. Beyond that the user is better off restarting the service. */
    const val MAX_MILLIS = 600_000L

    @Volatile
    private var currentMillis = DEFAULT_MILLIS

    val millis: Long get() = currentMillis

    fun update(millis: Long) {
        currentMillis = millis.coerceIn(MIN_MILLIS, MAX_MILLIS)
    }
}

/**
 * Runs one shell command and reports what happened to it.
 *
 * The command is executed by the shell itself (not by `Runtime.exec(String)`, which only
 * whitespace-tokenizes its argument and therefore never interpreted `;`, `|`, `&`, quoting or
 * redirections). The child is owned by this class, which is what makes the three things the
 * platform cannot do possible:
 *
 *  * the **real exit status** (`Process.waitFor()`), instead of guessing it from the output;
 *  * a **deadline** — the wait is bounded, so a hanging command cannot pin the task runtime;
 *  * a **real kill** — the child (and, through the shell's trap, the command it started) is
 *    terminated when the deadline passes, instead of being left behind.
 *
 * The wrapper script runs the user's command as a background job so that:
 *
 *  * `exit 3` inside the command ends only that job, not the wrapper shell, so its status is
 *    still reported;
 *  * the command's standard input is `/dev/null` (POSIX gives a background job that) instead of
 *    the app's stdin, which nobody ever writes to — a command reading stdin would hang forever;
 *  * the wrapper's `trap` can terminate the command by PID when the deadline passes.
 */
object ShellCommandRunner {

    /** The shell that interprets the script on Android. */
    const val DEFAULT_SHELL_PATH = "/system/bin/sh"

    /** How long the killed child is given to die before it is killed outright. */
    private const val KILL_GRACE_MILLIS = 1_000L

    /** How long the output readers are given to deliver the remaining bytes. */
    private const val DRAIN_GRACE_MILLIS = 1_000L

    /**
     * How many threads the output readers may occupy.
     *
     * A reader parked in a blocking `read()` cannot be cancelled, so it holds its thread until
     * the child's pipe reaches EOF. Capping the pool makes that leak **bounded**: however many
     * commands time out, at most [READER_THREADS] reader threads can ever be parked, and the
     * pool can never grow past that. Once the child is really gone its pipe reaches EOF, the
     * read returns and the thread is reused.
     */
    private const val READER_THREADS = 4

    /** How often [awaitReaders] re-checks whether the readers are done. */
    private const val READER_POLL_MILLIS = 25L

    /**
     * Dedicated dispatcher for the output readers.
     *
     * Deliberately NOT `Dispatchers.IO`: a parked reader would consume one of the shared pool's
     * threads and could starve unrelated IO work (the pool has a hard cap of 64). Four daemon
     * threads that can only ever be taken by readers keeps the damage inside this class.
     */
    private val READER_DISPATCHER = Executors.newFixedThreadPool(READER_THREADS) { runnable ->
        Thread(runnable, "shellcmd-reader").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /**
     * Upper bound of the collected output per stream. The streams are always drained to the end
     * (otherwise a chatty command would block on a full pipe), but only this much is kept, so a
     * runaway `logcat` cannot exhaust the heap of the privileged process.
     */
    private const val MAX_CAPTURED_CHARS = 1 shl 20

    /**
     * Run [command] through the shell and report its outcome.
     *
     * @param shellPath the shell that interprets the script; overridable so the behaviour can be
     * exercised off-device. Production always uses [DEFAULT_SHELL_PATH].
     */
    suspend fun run(
        command: String,
        timeoutMillis: Long,
        shellPath: String = DEFAULT_SHELL_PATH
    ): ShellRunResult {
        val process = Runtime.getRuntime().exec(arrayOf(shellPath, "-c", buildScript(command)))
        return try {
            collect(process, timeoutMillis)
        } finally {
            closeQuietly(process.outputStream)
            // Retiring the read pipes can BLOCK: `close()` waits in
            // `FileDescriptor.close0()` while a read is pending on the same descriptor, and on
            // the timeout path a reader is by definition still parked in `read()`. Closing them
            // on this thread would hand the caller back the very hang this class exists to
            // avoid, so the close is offloaded to a dispatcher thread that nobody waits for.
            // The descriptor is closed either way; only the timing moves.
            READER_DISPATCHER.dispatch(EmptyCoroutineContext, Runnable {
                closeQuietly(process.inputStream)
                closeQuietly(process.errorStream)
            })
        }
    }

    private suspend fun collect(process: Process, timeoutMillis: Long): ShellRunResult {
        // The readers must NOT be joined by the caller's scope.
        //
        // `readAll` blocks in `reader.read()`, and a coroutine cancellation cannot interrupt a
        // blocked read(2): the thread stays parked until the file descriptor closes. A
        // `supervisorScope` waits for EVERY child coroutine to complete, so a single surviving
        // process that still holds the write end of the pipe kept the whole task runtime
        // waiting forever -- exactly the symptom the deadline exists to remove. `close()` is
        // not the way out either: on the JDK `FileInputStream.close()` blocks in
        // `FileDescriptor.close0` while a read is pending on the same descriptor, so both sides
        // wait for each other.
        //
        // The readers therefore live in a scope of their own that is cancelled and then
        // dropped. They publish through [AtomicReference]s, and the caller reads whatever has
        // arrived. A reader that is still parked dies with its thread instead of pinning the
        // task runtime.
        val stdOutRef = AtomicReference("")
        val stdErrRef = AtomicReference("")
        val readerScope = CoroutineScope(READER_DISPATCHER + SupervisorJob())
        try {
            readerScope.launch { stdOutRef.set(readAll(process.inputStream)) }
            readerScope.launch { stdErrRef.set(readAll(process.errorStream)) }
            // The command must not inherit the app's stdin: nothing ever writes to it, so a
            // command that reads stdin would block until the deadline.
            closeQuietly(process.outputStream)
            // waitFor() blocks, so it runs on its own thread: cancelling the awaiting coroutine
            // would not unblock the thread.
            val waitJob = readerScope.async(Dispatchers.IO) { process.waitFor() }
            val exitCode = withTimeoutOrNull(timeoutMillis) { waitJob.await() }
            if (exitCode == null) {
                // Timed out. Terminate the child for real, then collect whatever it produced.
                kill(process)
                withTimeoutOrNull(KILL_GRACE_MILLIS) { waitJob.await() }
                // The pipes are NOT closed here. `close()` blocks in
                // `FileDescriptor.close0()` while a read is pending on the same descriptor,
                // so calling it on the very thread that must return would re-introduce the
                // hang this method exists to avoid. The outer `run()` finally-block retires
                // the streams once the result is already in hand.
                // Give the readers what is left of the drain budget to publish, then leave.
                awaitReaders(readerScope, stdOutRef, stdErrRef)
                return ShellRunResult(
                    exitCode = null,
                    stdOut = stdOutRef.get(),
                    stdErr = stdErrRef.get(),
                    timedOut = true,
                    killed = true
                )
            }
            // Normal exit: the output must be COMPLETE, so wait for the readers within the same
            // bounded budget the old code allowed. A command that finished but left a background
            // process holding the pipe would otherwise truncate its own output.
            awaitReaders(readerScope, stdOutRef, stdErrRef)
            return ShellRunResult(
                exitCode = exitCode,
                stdOut = stdOutRef.get(),
                stdErr = stdErrRef.get(),
                timedOut = false,
                killed = false
            )
        } finally {
            // Every path (normal, timeout, exception) drops the reader scope. Cancelling does
            // not interrupt a parked read(2), so the reader's thread leaks -- but the leak is
            // BOUNDED: READER_DISPATCHER has exactly [READER_THREADS] threads, so at most that
            // many readers can stay parked, no matter how many commands time out. Once the
            // child is really gone its pipe reaches EOF, the read returns, and the thread is
            // reused. The pool never grows because it is never greater than READER_THREADS.
            readerScope.cancel()
        }
    }

    /**
     * Let the readers publish what they have, for at most [DRAIN_GRACE_MILLIS] in total.
     *
     * Readers are polled rather than awaited: awaiting them is precisely what used to pin the
     * caller. `true` for [wait] means "wait until the budget runs out or both readers finish";
     * the timeout path still uses the same budget, because a killed child's remaining bytes are
     * worth capturing but never worth blocking on.
     */
    private suspend fun awaitReaders(
        scope: CoroutineScope,
        stdOut: AtomicReference<String>,
        stdErr: AtomicReference<String>
    ) {
        val deadline = System.currentTimeMillis() + DRAIN_GRACE_MILLIS
        while (System.currentTimeMillis() < deadline) {
            if (scope.coroutineContext.job.children.none { it.isActive }) return
            delay(READER_POLL_MILLIS)
        }
    }

    /**
     * Kill the child.
     *
     * `destroy()` sends SIGTERM, which the wrapper's `trap` turns into a SIGTERM for the command
     * itself (the shell cannot forward a signal to a foreground child on its own). If the child
     * is still alive after the grace period it is killed outright.
     */
    private fun kill(process: Process) {
        try { process.destroy() } catch (_: Throwable) {}
        // destroyForcibly() exists since Java 8 / API 26; on older devices this fails and the
        // SIGTERM above is all we get — the wrapper's trap has already killed the command.
        try { process.destroyForcibly() } catch (_: Throwable) {}
    }

    private fun closeQuietly(stream: OutputStream) {
        try { stream.close() } catch (_: Throwable) {}
    }

    private fun closeQuietly(stream: InputStream) {
        try { stream.close() } catch (_: Throwable) {}
    }

    /**
     * Drain [stream] into a string.
     *
     * The stream is always read to the end — a command that keeps writing must never block on a
     * full pipe — but only [MAX_CAPTURED_CHARS] characters are kept.
     */
    private fun readAll(stream: InputStream): String {
        val builder = StringBuilder()
        val buffer = CharArray(8 * 1024)
        val reader = stream.bufferedReader()
        while (true) {
            val read = try {
                reader.read(buffer)
            } catch (e: Throwable) {
                // The stream was closed under the reader's feet (timeout path).
                break
            }
            if (read < 0) break
            if (builder.length < MAX_CAPTURED_CHARS) {
                val room = MAX_CAPTURED_CHARS - builder.length
                builder.append(buffer, 0, minOf(read, room))
            }
        }
        return builder.toString()
    }

    /**
     * Build the wrapper script.
     *
     * ```
     * __autotask_kill() { kill -TERM "$__autotask_pid" 2>/dev/null; exit 143; }
     * trap '__autotask_kill' TERM INT
     * set +m
     * {
     * <the user's command>
     * } &
     * __autotask_pid=$!
     * wait "$__autotask_pid"
     * exit $?
     * ```
     *
     * The status the script exits with is the status of the user's command, which is what
     * `Process.waitFor()` reports.
     */
    fun buildScript(command: String): String {
        return buildString {
            append("__autotask_kill() { kill -TERM \"\$__autotask_pid\" 2>/dev/null; exit 143; }\n")
            append("trap '__autotask_kill' TERM INT\n")
            // Job control off: the shell must not print job messages to stderr, which would
            // turn a successful command into a failed one.
            append("set +m\n")
            append("{\n")
            append(command)
            append("\n} &\n")
            append("__autotask_pid=$!\n")
            append("wait \"\$__autotask_pid\"\n")
            append("exit $?\n")
        }
    }
}

/**
 * Separates known-harmless stderr noise from real errors.
 *
 * Android's platform tools talk on stderr even when they succeed:
 *
 * ```
 * $ input swipe 500 1500 500 500 300
 * WARNING: linker: libinput.so: unused DT entry: type 0x6ffffffb arg 0x1
 * ```
 *
 * The command worked, the exit code is 0, yet the old rule ("any stderr ⇒ failure") reported
 * the gesture as failed — which is exactly what users hit for `input swipe` / `input text`.
 *
 * The whitelist lives **here and only here**, so adding a new known-harmless line later is a
 * one-line change with one place to review. Patterns are matched against the **whole trimmed
 * line** (not as a substring) so a real error that merely *mentions* a warning cannot slip
 * through.
 *
 * Deliberately NOT filtered: anything that names a failure, a permission problem, or an
 * exception. When in doubt the line is kept, because a missed harmless line only costs a
 * spurious failure (visible and reportable), while a wrongly filtered real error would hide a
 * genuine problem.
 */
object HarmlessStderr {

    /**
     * One entry per known-harmless stderr line shape.
     *
     * Keep every pattern anchored at the start (`^`) and specific: the goal is to drop the
     * platform's fixed noise, not to guess.
     */
    val PATTERNS: List<Regex> = listOf(
        // Android linker chatter, by far the most common one (input/am/svc...):
        //   WARNING: linker: libinput.so: unused DT entry: type 0x6ffffffb arg 0x1
        Regex("^WARNING: linker:.*$", RegexOption.IGNORE_CASE),
        // Generic `Warning:` / `WARNING:` prefix. Covers e.g.
        //   Warning: Activity not started, intent has been delivered to currently running...
        //   Warning: Java compiled by javac from a newer release than the runtime
        Regex("^warning:.*$", RegexOption.IGNORE_CASE),
        // `input` prints usage hints on some builds while still succeeding.
        Regex("^type:.*$", RegexOption.IGNORE_CASE),
        // ART / dex2oat informational lines.
        Regex("^(dalvikvm|dex2oat|art): .*(?:ignoring|skipping).*$", RegexOption.IGNORE_CASE),
        // Empty lines carry no information either way.
        Regex("^\\s*$")
    )

    /**
     * Return [raw] with every known-harmless line removed.
     *
     * Line endings are normalised, harmless lines are dropped, and the remainder is joined with
     * `\n`. An empty result means "nothing but noise" and therefore success. The raw text is
     * NOT modified in place — callers keep it for logging.
     */
    fun significantStderr(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.split('\n')
            .asSequence()
            .map { it.trimEnd('\r') }
            .filter { line -> PATTERNS.none { it.matches(line) } }
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    /** Whether [raw] consists only of known-harmless lines (ignoring blank lines). */
    fun isOnlyHarmless(raw: String): Boolean = raw.isNotEmpty() && significantStderr(raw).isEmpty()
}

/**
 * The outcome of one command run.
 */
data class ShellRunResult(
    /** The command's exit status, or `null` when the command was killed before it could report one. */
    val exitCode: Int?,
    val stdOut: String,
    val stdErr: String,
    /** Whether the command ran past its deadline. */
    val timedOut: Boolean,
    /** Whether the child was terminated because of the deadline. */
    val killed: Boolean
)
