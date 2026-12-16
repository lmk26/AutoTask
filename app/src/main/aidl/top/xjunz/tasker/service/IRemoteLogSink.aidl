// IRemoteLogSink.aidl
package top.xjunz.tasker.service;

/**
 * Implemented in the app process, called by the privileged (Shizuku/KSU) user
 * service to forward log lines. The privileged process cannot write the app's
 * external files dir (no supplementary groups -> EACCES), so the app process
 * writes on its behalf.
 */
interface IRemoteLogSink {
    oneway void log(String message);
}
