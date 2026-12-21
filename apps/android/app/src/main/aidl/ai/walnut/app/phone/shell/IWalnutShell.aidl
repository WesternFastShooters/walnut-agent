package ai.walnut.app.phone.shell;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Surface;

// Shell-UID (uid 2000) daemon interface ported from Mika Agent (IMikaShell).
interface IWalnutShell {
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void releaseDisplay(int displayId) = 2;
    int startApp(int displayId, String packageName) = 3;
    int topTaskId(int displayId) = 4;
    boolean moveTask(int taskId, int displayId) = 5;
    boolean injectKey(int displayId, int keyCode) = 6;
    boolean injectTap(int displayId, int x, int y) = 7;
    boolean setAudioMuted(String packageName, boolean muted) = 8;
    int restartApp(int displayId, String packageName) = 9;
    String getAudioMode(String packageName) = 10;
    boolean setAudioMode(String packageName, String mode) = 11;
    int displayOfTask(int taskId) = 12;
    String packageOfTask(int taskId) = 13;
    int setClipText(String text) = 14;
    boolean restoreClip() = 15;
    int startView(int displayId, String action, String uri, String packageName) = 17;
    int displayOfPackage(String packageName) = 18;
    String savedClipText() = 19;
    boolean restoreClipText(String original, String ours) = 20;
    int[] identity() = 21;
    void releaseAll() = 22;
    Bundle runSystemCommand(int displayId, String command) = 24;
    String topActivity(int displayId) = 25;
    int injectCtrlKey(int displayId, int keyCode) = 26;
    String listUsers() = 27;
    String listPackages(int userId) = 28;
    boolean isSystemPackage(String packageName) = 29;
    int startShare(int displayId, String packageName, String text) = 30;
    int watchMainScreen(int windowMs) = 31;
    Bundle mainArrivals(long sinceUptimeMs) = 32;
    int userOfTask(int taskId) = 33;
    boolean injectStroke(int displayId, in int[] xs, in int[] ys, in long[] times) = 34;
    int startSystemAction(int displayId, in Intent intent, in PendingIntent asMika) = 35;
    Bundle runCommand(String command) = 36;
    void setRestoreWish(int flags) = 37;
    Bundle appCopyUsers() = 38;
    int startAppInUser(int displayId, String packageName, int userId, boolean cold) = 39;
    int displayOfPackageInUser(String packageName, int userId) = 40;
    boolean wakeDevice() = 41;
    boolean dismissDeviceKeyguard() = 42;
    boolean enterDeviceCredential(int kind, in byte[] credential, int clear) = 43;
    String getAudioModeInUser(String packageName, int userId) = 44;
    boolean setAudioMutedInUser(String packageName, int userId, boolean muted) = 45;
    boolean setAudioModeInUser(String packageName, int userId, String mode) = 46;
    boolean visibleOnMainScreen(String packageName, int userId) = 47;
    Bundle finishDisplay(int displayId, in String[] keep, in String[] close) = 48;
    boolean revealDeviceCredential() = 49;
    int injectAsciiText(int displayId, int taskId, String packageName, String text) = 50;
    boolean revealDeviceCredentialTap(int x, int y) = 51;
    int startShareFile(int displayId, String packageName, String uri, String mime, String text) = 61;
    boolean resizeDisplay(int displayId, in Surface surface, int width, int height, int dpi) = 62;
    @nullable int[] findTaskForPackage(String packageName, int userId, int displayId) = 63;
    @nullable String readClipText() = 64;

    void destroy() = 16777114;
}
