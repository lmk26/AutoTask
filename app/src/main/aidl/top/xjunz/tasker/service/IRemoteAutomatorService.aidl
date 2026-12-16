// IRemoteAutomatorService.aidl
package top.xjunz.tasker.service;

import top.xjunz.tasker.task.runtime.IRemoteTaskManager;
import top.xjunz.tasker.service.IRemoteLogSink;
import android.view.accessibility.AccessibilityNodeInfo;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import java.util.List;
import top.xjunz.tasker.engine.dto.XTaskDTO;
import top.xjunz.tasker.task.runtime.ITaskCompletionCallback;
import android.os.ResultReceiver;

interface IRemoteAutomatorService {

    void connect(boolean acquireWakeLock, in ResultReceiver callback) = 1;

    long getStartTimestamp() = 2;

    boolean isConnected() = 4;

    IRemoteTaskManager getTaskManager() = 8;

    void setSystemTypefaceSharedMemory(in SharedMemory mem) = 9;

    void suppressResidentTaskScheduler(boolean suppress) = 10;

    void scheduleOneshotTask(long id, in ITaskCompletionCallback callback) = 11;

    void stopOneshotTask(long id) = 12;

    void setPremiumContextStoragePath(in String path) = 13;

    void loadPremiumContext() = 14;

    void acquireWakeLock() = 15;

    void releaseWakeLock() = 16;

    byte[] takeScreenshot() = 17;

    oneway void onBluetoothDeviceConnected(String name, String address) = 18;

    oneway void onBluetoothDeviceDisconnected(String name, String address) = 21;

    oneway void setDebugLogEnabled(boolean enabled) = 19;

    byte[] getPrivilegedTraceLog() = 20;

    String getCurrentPackage() = 25;

    oneway void onManualTriggerTapped(String pkg, long taskId) = 26;

    // The privileged user service forwards its log lines here (it cannot write
    // the app's external files dir). The app process writes them to trace.log.
    oneway void registerLogSink(IRemoteLogSink sink) = 27;

    // How long a shell command may run before it is killed (milliseconds).
    // The shell action only runs in the privileged process, which cannot read
    // the shared preferences, so the app process pushes the value here.
    oneway void setShellCommandTimeoutMillis(long millis) = 28;

    oneway void destroy() = 16777114; // Destroy method defined by Shizuku server

}