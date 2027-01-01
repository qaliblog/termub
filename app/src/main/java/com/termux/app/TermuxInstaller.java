package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.util.Pair;
import android.view.WindowManager;

import com.termux.R;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

/**
 * Install the Termux bootstrap packages if necessary by following the below steps:
 * <p/>
 * (1) If $PREFIX already exist, assume that it is correct and be done. Note that this relies on that we do not create a
 * broken $PREFIX directory below.
 * <p/>
 * (2) A progress dialog is shown with "Installing..." message and a spinner.
 * <p/>
 * (3) A staging directory, $STAGING_PREFIX, is cleared if left over from broken installation below.
 * <p/>
 * (4) The zip file is loaded from a shared library.
 * <p/>
 * (5) The zip, containing entries relative to the $PREFIX, is is downloaded and extracted by a zip input stream
 * continuously encountering zip file entries:
 * <p/>
 * (5.1) If the zip entry encountered is SYMLINKS.txt, go through it and remember all symlinks to setup.
 * <p/>
 * (5.2) For every other zip entry, extract it into $STAGING_PREFIX and set execute permissions if necessary.
 */
public final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";

    /** Performs bootstrap setup if necessary. */
    public static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        // This will also call Context.getFilesDir(), which should ensure that termux files directory
        // is created if it does not already exist
        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        // Termux can only be run as the primary user (device owner) since only that
        // account has the expected file system paths. Verify that:
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message,
                MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.exitAppWithErrorMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage);
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError);
            //noinspection SdCardPath
            if (PackageUtils.isAppInstalledOnExternalStorage(activity) &&
                !TermuxConstants.TERMUX_FILES_DIR_PATH.equals(activity.getFilesDir().getAbsolutePath().replaceAll("^/data/user/0/", "/data/data/"))) {
                bootstrapErrorMessage += "\n\n" + activity.getString(R.string.bootstrap_error_installed_on_portable_sd,
                    MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            }

            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.showMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage, null);
            return;
        }

        // If prefix directory exists, even if its a symlink to a valid directory and symlink is not broken/dangling
        if (FileUtils.directoryFileExists(TERMUX_PREFIX_DIR_PATH, true)) {
            if (TermuxFileUtils.isTermuxPrefixDirectoryEmpty()) {
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains specific unimportant files.");
            } else if (new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash").isFile()) {
                // The prefix is populated and the core bootstrap is present: nothing to do.
                whenDone.run();
                return;
            } else {
                // The prefix has files but no core bootstrap (no bin/bash). This happens when
                // something wrote into the prefix before the bootstrap ran - notably the Lomiri
                // desktop overlay, which lands a single script in $PREFIX/bin. Treating that as
                // "already bootstrapped" would leave bash permanently missing (it sits in the
                // staging directory, never renamed into place) and the desktop unable to start,
                // because its host entry point is launched through $PREFIX/bin/bash. The bootstrap
                // is therefore (re)run: it deletes the prefix and staging directory and extracts
                // the real packages, after which the desktop overlay is reinstalled on top.
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH
                    + "\" exists but the core bootstrap (bash) is not installed; running the bootstrap.");
            }
        } else if (FileUtils.fileExists(TERMUX_PREFIX_DIR_PATH, false)) {
            Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
        }

        final ProgressDialog progress = ProgressDialog.show(activity, null, activity.getString(R.string.bootstrap_installer_body), true, false);
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing " + TermuxConstants.TERMUX_APP_NAME + " bootstrap packages.");

                    Error error;

                    // Delete prefix staging directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Delete prefix directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix staging directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Extracting bootstrap zip to prefix staging directory \"" + TERMUX_STAGING_PREFIX_DIR_PATH + "\".");

                    final byte[] buffer = new byte[8096];
                    final List<Pair<String, String>> symlinks = new ArrayList<>(50);

                    final byte[] zipBytes = loadZipBytes();
                    try (ZipInputStream zipInput = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                        ZipEntry zipEntry;
                        while ((zipEntry = zipInput.getNextEntry()) != null) {
                            if (zipEntry.getName().equals("SYMLINKS.txt")) {
                                BufferedReader symlinksReader = new BufferedReader(new InputStreamReader(zipInput));
                                String line;
                                while ((line = symlinksReader.readLine()) != null) {
                                    String[] parts = line.split("←");
                                    if (parts.length != 2)
                                        throw new RuntimeException("Malformed symlink line: " + line);
                                    String oldPath = parts[0];
                                    String newPath = TERMUX_STAGING_PREFIX_DIR_PATH + "/" + parts[1];
                                    symlinks.add(Pair.create(oldPath, newPath));

                                    error = ensureDirectoryExists(new File(newPath).getParentFile());
                                    if (error != null) {
                                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                        return;
                                    }
                                }
                            } else {
                                String zipEntryName = zipEntry.getName();
                                File targetFile = new File(TERMUX_STAGING_PREFIX_DIR_PATH, zipEntryName);
                                boolean isDirectory = zipEntry.isDirectory();

                                error = ensureDirectoryExists(isDirectory ? targetFile : targetFile.getParentFile());
                                if (error != null) {
                                    showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                    return;
                                }

                                if (!isDirectory) {
                                    try (FileOutputStream outStream = new FileOutputStream(targetFile)) {
                                        int readBytes;
                                        while ((readBytes = zipInput.read(buffer)) != -1)
                                            outStream.write(buffer, 0, readBytes);
                                    }
                                    if (zipEntryName.startsWith("bin/") || zipEntryName.startsWith("libexec") ||
                                        zipEntryName.startsWith("lib/apt/apt-helper") || zipEntryName.startsWith("lib/apt/methods")) {
                                        //noinspection OctalInteger
                                        Os.chmod(targetFile.getAbsolutePath(), 0700);
                                    }
                                }
                            }
                        }
                    }

                    if (symlinks.isEmpty())
                        throw new RuntimeException("No SYMLINKS.txt encountered");
                    for (Pair<String, String> symlink : symlinks) {
                        Os.symlink(symlink.first, symlink.second);
                    }

                    Logger.logInfo(LOG_TAG, "Moving termux prefix staging to prefix directory.");

                    if (!TERMUX_STAGING_PREFIX_DIR.renameTo(TERMUX_PREFIX_DIR)) {
                        throw new RuntimeException("Moving termux prefix staging to prefix directory failed");
                    }

                    Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully.");

                    // Recreate env file since termux prefix was wiped earlier
                    TermuxShellEnvironment.writeEnvironmentToFile(activity);

                    activity.runOnUiThread(whenDone);

                } catch (final Exception e) {
                    showBootstrapErrorDialog(activity, whenDone, Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)));

                } finally {
                    activity.runOnUiThread(() -> {
                        try {
                            progress.dismiss();
                        } catch (RuntimeException e) {
                            // Activity already dismissed - ignore.
                        }
                    });
                }
            }
        }.start();
    }

    public static void showBootstrapErrorDialog(Activity activity, Runnable whenDone, String message) {
        Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);

        // Send a notification with the exception so that the user knows why bootstrap setup failed
        sendBootstrapCrashReportNotification(activity, message);

        activity.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(activity).setTitle(R.string.bootstrap_error_title).setMessage(R.string.bootstrap_error_body)
                    .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                        dialog.dismiss();
                        activity.finish();
                    })
                    .setPositiveButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                        dialog.dismiss();
                        FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
                    }).show();
            } catch (WindowManager.BadTokenException e1) {
                // Activity already dismissed - ignore.
            }
        });
    }

    private static void sendBootstrapCrashReportNotification(Activity activity, String message) {
        final String title = TermuxConstants.TERMUX_APP_NAME + " Bootstrap Error";

        // Add info of all install Termux plugin apps as well since their target sdk or installation
        // on external/portable sd card can affect Termux app files directory access or exec.
        TermuxCrashUtils.sendCrashReportNotification(activity, LOG_TAG,
            title, null, "## " + title + "\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(activity),
            true, false, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES, true);
    }

    static void setupStorageSymlinks(final Context context) {
        final String LOG_TAG = "termux-storage";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup Storage Error";

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        new Thread() {
            public void run() {
                try {
                    Error error;
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;

                    error = FileUtils.clearDirectory("~/storage", storageDir.getAbsolutePath());
                    if (error != null) {
                        Logger.logErrorAndShowToast(context, LOG_TAG, error.getMessage());
                        Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                        TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                            "## " + title + "\n\n" + Error.getErrorMarkdownString(error),
                            true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

                    // Get primary storage root "/storage/emulated/0" symlink
                    File sharedDir = Environment.getExternalStorageDirectory();
                    Os.symlink(sharedDir.getAbsolutePath(), new File(storageDir, "shared").getAbsolutePath());

                    File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                    Os.symlink(documentsDir.getAbsolutePath(), new File(storageDir, "documents").getAbsolutePath());

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    Os.symlink(downloadsDir.getAbsolutePath(), new File(storageDir, "downloads").getAbsolutePath());

                    File dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                    Os.symlink(dcimDir.getAbsolutePath(), new File(storageDir, "dcim").getAbsolutePath());

                    File picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                    Os.symlink(picturesDir.getAbsolutePath(), new File(storageDir, "pictures").getAbsolutePath());

                    File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    Os.symlink(musicDir.getAbsolutePath(), new File(storageDir, "music").getAbsolutePath());

                    File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
                    Os.symlink(moviesDir.getAbsolutePath(), new File(storageDir, "movies").getAbsolutePath());

                    File podcastsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS);
                    Os.symlink(podcastsDir.getAbsolutePath(), new File(storageDir, "podcasts").getAbsolutePath());

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        File audiobooksDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS);
                        Os.symlink(audiobooksDir.getAbsolutePath(), new File(storageDir, "audiobooks").getAbsolutePath());
                    }

                    // Dir 0 should ideally be for primary storage
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/app/ContextImpl.java;l=818
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=219
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=181
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/services/core/java/com/android/server/StorageManagerService.java;l=3796
                    // https://cs.android.com/android/platform/superproject/+/android-7.0.0_r36:frameworks/base/services/core/java/com/android/server/MountService.java;l=3053

                    // Create "Android/data/com.termux" symlinks
                    File[] dirs = context.getExternalFilesDirs(null);
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "external-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    // Create "Android/media/com.termux" symlinks
                    dirs = context.getExternalMediaDirs();
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "media-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
                    TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                        "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                        true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                }
            }
        }.start();
    }

    private static Error ensureDirectoryExists(File directory) {
        return FileUtils.createDirectoryFile(directory.getAbsolutePath());
    }

    public static byte[] loadZipBytes() {
        // Only load the shared library when necessary to save memory usage.
        System.loadLibrary("termux-bootstrap");
        return getZip();
    }

    public static native byte[] getZip();



    /*
     * TermUB offline runtime installation.
     * These methods handle extraction of bundled Ubuntu rootfs, proot-distro,
     * Box64, and other offline runtime components from the APK assets.
     */

    private static final String TERMUB_ASSETS_DIR = "termub-runtime";
    private static final String TERMUB_VERSION_FILE = TERMUB_ASSETS_DIR + "/config/termub-version.json";
    private static final String TERMUB_BOOTSTRAP_DIR = TERMUB_ASSETS_DIR + "/bootstrap";
    private static final String TERMUB_PROOT_DIR = TERMUB_ASSETS_DIR + "/proot";
    private static final String TERMUB_UBUNTU_DIR = TERMUB_ASSETS_DIR + "/ubuntu";
    private static final String TERMUB_BOX64_DIR = TERMUB_ASSETS_DIR + "/box64";
    private static final String TERMUB_ADB_DIR = TERMUB_ASSETS_DIR + "/adb";
    private static final String TERMUB_BOX64_LIBS_DIR = TERMUB_ASSETS_DIR + "/box64-libs";
    private static final String TERMUB_PROOT_DISTRO_DIR = TERMUB_ASSETS_DIR + "/proot-distro";
    private static final String TERMUB_CONFIG_DIR = TERMUB_ASSETS_DIR + "/config";

    /**
     * Lomiri desktop overlay bundled only by the Lomiri desktop build variant.
     * Keeping it in its own asset directory isolates the desktop build from the
     * original terminal build: a base APK simply has no such directory and
     * {@link #hasDesktopAssets(Context)} returns {@code false}.
     */
    private static final String TERMUB_DESKTOP_ASSETS_DIR = "termub-desktop";
    private static final String TERMUB_DESKTOP_VERSION_FILE = TERMUB_DESKTOP_ASSETS_DIR + "/termub-desktop-version.json";

    /**
     * Shared path definitions for the TermUB shell scripts. NOTE: paths derive from
     * $PREFIX instead of ${ANDROID_DATA:-...}: Android always sets ANDROID_DATA=/data,
     * so the fallback would never trigger and paths would resolve under /data instead
     * of the app's data directory.
     */
    private static final String TERMUB_PATHS =
        "TERMUB_PREFIX=\"${PREFIX:-/data/data/com.qali.termub/files/usr}\"\n" +
        "TERMUB_APP_DIR=\"${TERMUB_PREFIX%/files/usr}\"\n" +
        "TERMUB_HOME=\"${TERMUB_APP_DIR}/files/home\"\n" +
        "TERMUB_UROOT=\"${TERMUB_APP_DIR}/files/ubuntu-root\"\n" +
        "PROOT=\"${TERMUB_PREFIX}/bin/proot\"\n" +
        "BOX64=\"${TERMUB_PREFIX}/bin/box64\"";

    /**
     * Real-root detection for the shell scripts. Must NOT use `command -v su`: the
     * Termux bootstrap ships its own su script in $PREFIX/bin (a termux-user switch,
     * not an Android root grant), so a bare su lookup is always "true" and would make
     * every session try (and fail) native mode. Only uid 0 or a known Android root
     * daemon/binary counts as real root.
     */
    private static final String TERMUB_HAS_ROOT_FN =
        "termub_has_root() {\n" +
        "  [ \"$(id -u)\" = \"0\" ] && return 0\n" +
        "  for p in /system/bin/su /system/xbin/su /sbin/su /vendor/bin/su /system/bin/magisk /data/adb/magisk/magisk /data/adb/ksu/bin/ksud; do\n" +
        "    [ -x \"$p\" ] && return 0\n" +
        "  done\n" +
        "  return 1\n" +
        "}";

    /**
     * Shared body of the termub-syscheck diagnostics command. Installed in both the
     * host ($PREFIX/bin) and the guest (/usr/local/bin) with the appropriate shebang.
     * Context-aware: when run inside the Ubuntu guest it reports guest state; when run
     * on the host it reports the device capabilities that decide whether systemd can
     * run as PID 1 (native mode) or whether TermUB must fall back to proot mode.
     */
    private static final String TERMUB_SYSCHECK_BODY =
        "# termub-syscheck - TermUB runtime & systemd capability diagnostics\n" +
        "# Copyright (c) TermUB Contributors - MIT License\n\n" +
        "# ---- Inside the Ubuntu guest? ----\n" +
        "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ] && [ -x /usr/bin/apt-get ]; then\n" +
        "  echo \"=== TermUB Guest Diagnostics ===\"\n" +
        "  . /etc/os-release 2>/dev/null\n" +
        "  echo \"Ubuntu:            ${PRETTY_NAME:-unknown}\"\n" +
        "  echo \"Kernel (host):     $(uname -r) $(uname -m)\"\n" +
        "  echo \"PID 1:             $(cat /proc/1/comm 2>/dev/null || echo unknown)\"\n" +
        "  echo \"systemd binary:    $(test -x /usr/lib/systemd/systemd && echo present || echo 'missing (provisioning pending)')\"\n" +
        "  echo \"systemd running:   $(test -d /run/systemd/system && echo yes || echo no)\"\n" +
        "  if [ -d /run/systemd/system ] && command -v systemctl >/dev/null 2>&1; then\n" +
        "    echo \"systemd version:   $(systemctl --version 2>/dev/null | head -1)\"\n" +
        "  fi\n" +
        "  echo \"/proc:              $(mountpoint -q /proc 2>/dev/null && echo mounted || echo 'not mounted')\"\n" +
        "  echo \"/sys/fs/cgroup:     $(test -d /sys/fs/cgroup && echo present || echo missing)\"\n" +
        "  echo \"Box64:             $(/usr/local/bin/box64 --version 2>&1 | head -1 || echo 'not runnable')\"\n" +
        "  echo \"Box64 layer:       $(test -x /usr/local/libexec/termub-x86_64-launcher && test -x /usr/local/bin/termub-wrap64 && echo 'on-disk wrapping (termub-wrap64)' || echo 'NOT INSTALLED')\"\n" +
        "  echo \"Wrap watcher:      $(test -x /usr/local/libexec/termub-wrapd && (pgrep -f termub-wrapd >/dev/null 2>&1 && echo 'running (termub-wrapd, inotify)' || echo 'installed (not running)') || echo MISSING)\"\n" +
        "  echo \"Wrapped x86_64:    $(find /root /opt /usr/local -name '.termub-x86_64' -type d 2>/dev/null | wc -l) dir(s) (launcher replaces each x86_64 binary)\"\n" +
        "  echo \"LD_PRELOAD:        ${LD_PRELOAD:-none (clean - no global interposer)}\"\n" +
        "  echo \"x86_64 glibc libs: $(test -f /usr/lib/x86_64-linux-gnu/libc.so.6 && echo present || echo MISSING)\"\n" +
        "  echo \"DNS:               $(getent hosts ports.ubuntu.com >/dev/null 2>&1 && echo working || echo FAILING)\"\n" +
        "  echo \"apt:               $(test -x /usr/bin/apt-get && echo present || echo missing)\"\n" +
        "  exit 0\n" +
        "fi\n\n" +
        "# ---- Host context ----\n" +
        TERMUB_PATHS + "\n" +
        TERMUB_HAS_ROOT_FN + "\n\n" +
        "echo \"=== TermUB Runtime Diagnostics ===\"\n" +
        "echo \"User:              uid=$(id -u) ($(id -un 2>/dev/null || echo '?'))\"\n" +
        "if [ \"$(id -u)\" = \"0\" ]; then\n" +
        "  ROOT_LINE=\"yes (process is root)\"\n" +
        "elif termub_has_root; then\n" +
        "  ROOT_LINE=\"yes (su/magisk available)\"\n" +
        "else\n" +
        "  ROOT_LINE=\"no (no root on this device - systemd unavailable)\"\n" +
        "fi\n" +
        "echo \"Root (su):         $ROOT_LINE\"\n" +
        "echo \"Kernel:            $(uname -r) $(uname -m)\"\n" +
        "echo \"SELinux:           $(getenforce 2>/dev/null || echo 'not readable')\"\n" +
        "echo \"Cgroup v2:         $(test -f /sys/fs/cgroup/cgroup.controllers && echo present || echo absent)\"\n" +
        "echo \"PID namespaces:    $(unshare --pid --fork true 2>/dev/null && echo available || echo 'NOT available (Android blocks unshare)')\"\n" +
        "echo \"Mount capability:  $(test -w /proc/sys && echo 'writable /proc/sys' || echo 'not writable (no mount capability)')\"\n" +
        "echo \"Ubuntu rootfs:     $(test -f ${TERMUB_UROOT}/etc/os-release && echo present || echo MISSING)\"\n" +
        "echo \"Merged /usr:       $(test -L ${TERMUB_UROOT}/bin && test -L ${TERMUB_UROOT}/lib64 && echo ok || echo 'incomplete')\"\n" +
        "echo \"Guest DNS:         $(test -s ${TERMUB_UROOT}/etc/resolv.conf && echo configured || echo EMPTY)\"\n" +
        "echo \"systemd (guest):   $(test -x ${TERMUB_UROOT}/usr/lib/systemd/systemd && echo installed || echo 'not yet (provision on next Ubuntu start)')\"\n" +
        "echo \"Box64 (host):      $(test -x ${TERMUB_PREFIX}/bin/box64 && echo present || echo MISSING)\"\n" +
        "echo \"Wrap watcher:      $(test -x ${TERMUB_PREFIX}/bin/termub-wrapd && (pgrep -f termub-wrapd >/dev/null 2>&1 && echo 'running (termub-wrapd, inotify)' || echo 'installed (not running)') || echo MISSING)\"\n" +
        "echo \"proot:             $(test -x ${TERMUB_PREFIX}/bin/proot && echo present || echo MISSING)\"\n" +
        "echo \"\"\n" +
        "if termub_has_root; then\n" +
        "  if test -f /sys/fs/cgroup/cgroup.controllers && unshare --pid --fork true 2>/dev/null; then\n" +
        "    echo \"SYSTEMD: AVAILABLE - TermUB starts Ubuntu with systemd as PID 1 (native mode).\"\n" +
        "  else\n" +
        "    echo \"SYSTEMD: NOT AVAILABLE - root exists but the kernel blocks PID namespaces or cgroups.\"\n" +
        "    echo \"  TermUB uses proot mode instead. Unlock/root your device for systemd.\"\n" +
        "  fi\n" +
        "else\n" +
        "  echo \"SYSTEMD: NOT AVAILABLE - no root on this device; Android keeps apps unprivileged.\"\n" +
        "  echo \"  TermUB uses proot mode (full Ubuntu userspace, no systemd).\"\n" +
        "  echo \"  To get systemd: root the device (Magisk/KernelSU) and grant TermUB root.\"\n" +
        "fi\n" +
        "exit 0\n";

    /**
     * Shared body of the termub-provision command. Installed in both the host
     * ($PREFIX/bin) and the guest (/usr/local/bin) with the appropriate shebang.
     * Context-aware: when run inside the Ubuntu guest it runs apt to install systemd,
     * dbus, ca-certificates and locales (a complete userspace); when run on the host it
     * launches the guest copy through proot. Idempotent and resumable: the marker
     * /etc/termub-provisioned is written only on success, so an interrupted or offline
     * provisioning retries on the next session start.
     */
    private static final String TERMUB_PROVISION_BODY =
        "# termub-provision - Provision the Ubuntu userspace (systemd, dbus, ...)\n" +
        "# Copyright (c) TermUB Contributors - MIT License\n\n" +
        "# ---- Inside the Ubuntu guest? ----\n" +
        "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ] && [ -x /usr/bin/apt-get ]; then\n" +
        "  [ -f /etc/termub-provisioned ] && { echo \"TermUB: Ubuntu userspace already provisioned.\"; exit 0; }\n" +
        "\n" +
        "  # Check if packages are already present (pre-provisioned rootfs bundled in APK).\n" +
        "  # When the rootfs ships with systemd/dbus/ca-certificates/locales pre-installed,\n" +
        "  # skip the slow apt-get network calls and write the marker directly.\n" +
        "  if [ -x /usr/lib/systemd/systemd ] && [ -x /usr/bin/dbus-daemon ]; then\n" +
        "    # Generate locale if missing (fast, no network needed). locale-gen\n" +
        "    # reads /etc/locale.gen, so enable it explicitly first.\n" +
        "    if ! locale -a 2>/dev/null | grep -qE 'en_US.UTF-8|en_US.utf8' && command -v locale-gen >/dev/null 2>&1; then\n" +
        "      if [ -f /etc/locale.gen ] && ! grep -qE '^en_US.UTF-8[[:space:]]+UTF-8' /etc/locale.gen; then\n" +
        "        printf 'en_US.UTF-8 UTF-8\\n' >> /etc/locale.gen\n" +
        "      fi\n" +
        "      timeout 120 locale-gen >/dev/null 2>&1 || true\n" +
        "    fi\n" +
        "    touch /etc/termub-provisioned\n" +
        "    echo \"TermUB: Ubuntu userspace already provisioned (packages bundled in rootfs).\"\n" +
        "    exit 0\n" +
        "  fi\n" +
        "\n" +
        "  # Packages not present - fall back to apt-get (online provisioning).\n" +
        "  # Ubuntu 26.04 LTS ships deb822 ubuntu.sources; disable a duplicate legacy\n" +
        "  # sources.list while preserving it for diagnostics.\n" +
        "  if [ -s /etc/apt/sources.list.d/ubuntu.sources ] && [ -f /etc/apt/sources.list ]; then\n" +
        "    mv /etc/apt/sources.list /etc/apt/sources.list.termub-disabled\n" +
        "  fi\n" +
        "  mkdir -p /var/lib/apt/lists/partial /var/cache/apt/archives/partial /usr/share/man/man1\n" +
        "  export DEBIAN_FRONTEND=noninteractive\n" +
        "  export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n" +
        "  echo \"TermUB: running apt-get update...\"\n" +
        "  timeout 180 apt-get update -qq 2>&1 | tail -2\n" +
        "  rc=${PIPESTATUS[0]:-$?}\n" +
        "  if [ \"$rc\" != \"0\" ]; then\n" +
        "    echo \"TermUB: apt-get update failed (offline?). Provisioning will retry on the next start.\"\n" +
        "    exit 1\n" +
        "  fi\n" +
        "  echo \"TermUB: installing systemd, dbus, ca-certificates, locales...\"\n" +
        "  timeout 600 apt-get install -y --no-install-recommends systemd dbus ca-certificates locales 2>&1 | tail -3\n" +
        "  rc=${PIPESTATUS[0]:-$?}\n" +
        "  # dpkg maintainer scripts (systemd postinst) may warn under proot; what matters\n" +
        "  # is that the systemd binary landed in the guest.\n" +
        "  if [ \"$rc\" != \"0\" ] && [ ! -x /usr/lib/systemd/systemd ]; then\n" +
        "    echo \"TermUB: package installation failed; provisioning will retry on the next start.\"\n" +
        "    exit 1\n" +
        "  fi\n" +
        "  # Ensure an en_US.UTF-8 locale exists (Ubuntu 26.04 LTS ships a minimal\n" +
        "  # locale-archive; regenerate only if needed). locale-gen can be very slow\n" +
        "  # under proot, so it is time-boxed - a timeout here must not block the\n" +
        "  # session or the marker.\n" +
        "  if ! locale -a 2>/dev/null | grep -qE 'en_US.UTF-8|en_US.utf8' && command -v locale-gen >/dev/null 2>&1; then\n" +
        "    if [ -f /etc/locale.gen ] && ! grep -qE '^en_US.UTF-8[[:space:]]+UTF-8' /etc/locale.gen; then\n" +
        "      printf 'en_US.UTF-8 UTF-8\\n' >> /etc/locale.gen\n" +
        "    fi\n" +
        "    timeout 120 locale-gen >/dev/null 2>&1 || true\n" +
        "  fi\n" +
        "  touch /etc/termub-provisioned\n" +
        "  echo \"TermUB: Ubuntu userspace provisioned - systemd is now installed in the guest.\"\n" +
        "  # The transparent Box64 layer is refreshed on the HOST by termub-ubuntu at\n" +
        "  # every session start (no proot overhead), so nothing to do here.\n" +
        "  exit 0\n" +
        "fi\n\n" +
        "# ---- Host context: launch the guest copy through proot ----\n" +
        TERMUB_PATHS + "\n" +
        "[ -d \"${TERMUB_UROOT}\" ] || { echo \"TermUB: Ubuntu rootfs missing.\"; exit 1; }\n" +
        "[ -x \"${PROOT}\" ] || { echo \"TermUB: proot binary not found at ${PROOT} - cannot provision Ubuntu.\"; exit 1; }\n\n" +
        "mkdir -p \"${TERMUB_HOME}/storage\" \"${TERMUB_PREFIX}/tmp\" \"${TERMUB_PREFIX}/tmp/shm\"\n" +
        "export PROOT_TMP_DIR=\"${TERMUB_PREFIX}/tmp\"\n" +
        "\"${PROOT}\" \\\n" +
        "  --link2symlink --kill-on-exit --root-id --cwd=/root \\\n" +
        "  -b /dev -b /proc -b /sys \\\n" +
        "  -b \"${TERMUB_HOME}:/root\" \\\n" +
        "  -b \"${TERMUB_HOME}/storage:/mnt/storage\" \\\n" +
        "  -b \"/storage/emulated/0:/sdcard\" \\\n" +
        "  -b \"${TERMUB_PREFIX}/tmp:/tmp\" \\\n" +
        "  -b \"${TERMUB_PREFIX}/tmp/shm:/dev/shm\" \\\n" +
        "  -b \"${BOX64}:/usr/local/bin/box64\" \\\n" +
        "  -b \"${TERMUB_PREFIX}/etc/resolv.conf:/etc/resolv.conf\" \\\n" +
        "  -r \"${TERMUB_UROOT}\" \\\n" +
        "  /usr/bin/env -i HOME=/root USER=root TERM=\"${TERM:-xterm-256color}\" \\\n" +
        "  LANG=en_US.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \\\n" +
        "  /usr/local/bin/termub-provision\n" +
        "exit $?\n";

    /**
     * Shared body of the termub-wrap64 command - TermUB's transparent Box64
     * execution layer. Installed in both the host ($PREFIX/bin) and the guest
     * (/usr/local/bin) with the appropriate shebang.
     *
     * Every x86_64 ELF executable is replaced on disk by an ARM64 launcher (the
     * original moves to <dir>/.termub-x86_64/). Because the file is now an ARM64
     * binary, ALL exec mechanisms work - execve, execvp, posix_spawn, JDK 17's
     * jspawnhelper, direct kernel exec - with no LD_PRELOAD and no interposer, and
     * native ARM64 binaries are never touched. New x86_64 tools (e.g. an Android
     * SDK aapt2) then "just work", including as subprocesses of native ARM64
     * parents like Gradle's JVM.
     */
    private static final String TERMUB_WRAP64_BODY =
        "# termub-wrap64 - TermUB transparent Box64 execution layer\n" +
        "#\n" +
        "# Scans directories for x86_64 (Intel/AMD) ELF *executables* and replaces\n" +
        "# each with an ARM64 launcher that routes execution through box64\n" +
        "# automatically:\n" +
        "#\n" +
        "#   aapt2  ->  (launcher, ARM64)   +   .termub-x86_64/aapt2  (real x86_64)\n" +
        "#\n" +
        "# Because the file on disk is now an ARM64 binary, EVERY exec mechanism works\n" +
        "# - execve, execvp, posix_spawn, JDK 17's jspawnhelper, direct kernel exec -\n" +
        "# no LD_PRELOAD, no interposer, no binfmt_misc required. Native ARM64\n" +
        "# binaries, scripts and shared libraries (.so) are never touched. New x86_64\n" +
        "# tools (e.g. an Android SDK aapt2, including the copy the Android Gradle\n" +
        "# Plugin downloads into ~/.gradle/caches) just work, including as\n" +
        "# subprocesses of native ARM64 parents like Gradle's JVM.\n" +
        "#\n" +
        "# The Android SDK is discovered dynamically, so it works regardless of what\n" +
        "# the folder is called or where it lives: $ANDROID_HOME/$ANDROID_SDK_ROOT,\n" +
        "# ANY directory under $HOME containing a build-tools/ folder, any\n" +
        "# local.properties sdk.dir found under $HOME (guest /root paths are\n" +
        "# translated), and common locations on /sdcard (host /storage/emulated/0).\n" +
        "# `termub-wrap64 --print-sdk-roots` prints the discovered roots one per\n" +
        "# line so the caller can hand them to termub-wrapd for real-time watching.\n" +
        "#\n" +
        "# The heavy lifting is done by the compiled termub-scan64 (raw syscalls, no\n" +
        "# per-file process spawning), so scans stay fast even inside proot. Its\n" +
        "# freshness state lives in a sidecar file in the app's own data dir - the\n" +
        "# layer never writes anything into user/project directories (an earlier\n" +
        "# stamp-file design broke `aapt2 link`, which consumes whole directories).\n" +
        "#\n" +
        "# Usage: termub-wrap64 [dir...]\n" +
        "#   With no arguments, scans the PATH directories plus /usr/local, /opt,\n" +
        "#   $HOME (recursively), the Gradle/Android caches and the discovered SDK\n" +
        "#   roots. Explicit dir arguments replace the defaults.\n" +
        "#   termub-wrap64 --print-sdk-roots   Prints discovered SDK roots (1/line).\n" +
        "#\n" +
        "# Copyright (c) TermUB Contributors - MIT License\n" +
        "\n" +
        "# ---- Context: inside the Ubuntu guest or on the host? ----\n" +
        "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ]; then\n" +
        "    # Inside the Ubuntu guest.\n" +
        "    LAUNCHER=/usr/local/libexec/termub-x86_64-launcher\n" +
        "    SCANNER=/usr/local/libexec/termub-scan64\n" +
        "    STATE=/var/lib/termub/scan-state\n" +
        "    HOME_D=\"${HOME:-/root}\"\n" +
        "    SDCARD_ROOT=/sdcard\n" +
        "    DEFAULT_ROOTS=()\n" +
        "    IFS=: read -r -a DEFAULT_ROOTS <<< \"$PATH\"\n" +
        "    DEFAULT_ROOTS+=(\"/usr/local\" \"/opt\")\n" +
        "    DEFAULT_ROOTS+=(\"$HOME_D\")\n" +
        "else\n" +
        "    # On the host: operate directly on the app data dir (no proot needed).\n" +
        "    TERMUB_PREFIX=\"${PREFIX:-/data/data/com.qali.termub/files/usr}\"\n" +
        "    TERMUB_APP_DIR=\"${TERMUB_PREFIX%/files/usr}\"\n" +
        "    TERMUB_HOME=\"${TERMUB_APP_DIR}/files/home\"\n" +
        "    TERMUB_UROOT=\"${TERMUB_APP_DIR}/files/ubuntu-root\"\n" +
        "    LAUNCHER=\"${TERMUB_UROOT}/usr/local/libexec/termub-x86_64-launcher\"\n" +
        "    SCANNER=\"${TERMUB_UROOT}/usr/local/libexec/termub-scan64\"\n" +
        "    STATE=\"${TERMUB_APP_DIR}/files/termub-scan-state\"\n" +
        "    HOME_D=\"${TERMUB_HOME}\"\n" +
        "    SDCARD_ROOT=/storage/emulated/0\n" +
        "    DEFAULT_ROOTS=(\"${TERMUB_UROOT}/usr/local\" \"${TERMUB_UROOT}/usr/bin\"\n" +
        "                   \"${TERMUB_UROOT}/usr/sbin\" \"${TERMUB_UROOT}/opt\" \"${TERMUB_HOME}\")\n" +
        "fi\n" +
        "\n" +
        "# Hidden binary caches that hold x86_64 toolchain binaries: the Android Gradle\n" +
        "# Plugin downloads its own aapt2/aidl/zipalign into\n" +
        "# ~/.gradle/caches/<version>/transforms and spawns them as subprocesses of the\n" +
        "# (native ARM64) JVM - they must be wrapped too. The general recursion skips\n" +
        "# hidden dirs for speed, so list them explicitly.\n" +
        "if [ -n \"${HOME_D:-}\" ]; then\n" +
        "    for t in \"$HOME_D\"/.gradle/caches/*/transforms; do\n" +
        "        [ -d \"$t\" ] && DEFAULT_ROOTS+=(\"$t\")\n" +
        "    done\n" +
        "    [ -d \"$HOME_D/.android\" ] && DEFAULT_ROOTS+=(\"$HOME_D/.android\")\n" +
        "fi\n" +
        "\n" +
        "# ---- SDK root discovery (name- and location-independent) ----\n" +
        "SDK_ROOTS=()\n" +
        "\n" +
        "sdk_root_contains() {\n" +
        "    local r\n" +
        "    for r in \"${SDK_ROOTS[@]}\"; do [ \"$r\" = \"$1\" ] && return 0; done\n" +
        "    return 1\n" +
        "}\n" +
        "\n" +
        "sdk_add_dir() {\n" +
        "    [ -n \"$1\" ] && [ -d \"$1\" ] || return\n" +
        "    sdk_root_contains \"$1\" || SDK_ROOTS+=(\"$1\")\n" +
        "}\n" +
        "\n" +
        "# Read sdk.dir from a local.properties, translating guest /root -> $HOME_D.\n" +
        "sdk_add_local_properties() {\n" +
        "    local lp sd\n" +
        "    [ -f \"$1\" ] || return\n" +
        "    sd=$(sed -n 's/^sdk\\.dir[[:space:]]*=[[:space:]]*//p' \"$1\" 2>/dev/null | head -1)\n" +
        "    [ -n \"$sd\" ] || return\n" +
        "    case \"$sd\" in\n" +
        "        /root/*) sd=\"${HOME_D}${sd#/root}\" ;;\n" +
        "    esac\n" +
        "    sdk_add_dir \"$sd\"\n" +
        "}\n" +
        "\n" +
        "discover_sdk_roots() {\n" +
        "    # 1. Explicit environment.\n" +
        "    sdk_add_dir \"$ANDROID_HOME\"\n" +
        "    sdk_add_dir \"$ANDROID_SDK_ROOT\"\n" +
        "    # 2. ANY directory under $HOME containing build-tools (whatever it is\n" +
        "    #    called): the parent of each build-tools dir is an SDK root.\n" +
        "    local bt\n" +
        "    while IFS= read -r bt; do\n" +
        "        [ -n \"$bt\" ] || continue\n" +
        "        sdk_add_dir \"$(dirname \"$bt\")\"\n" +
        "    done < <(find \"$HOME_D\" -maxdepth 5 -type d -name build-tools 2>/dev/null)\n" +
        "    # 3. local.properties sdk.dir references under $HOME (projects the user\n" +
        "    #    cloned/placed there).\n" +
        "    local lp\n" +
        "    while IFS= read -r lp; do\n" +
        "        sdk_add_local_properties \"$lp\"\n" +
        "    done < <(find \"$HOME_D\" -maxdepth 3 -name local.properties -type f 2>/dev/null)\n" +
        "    # 4. /sdcard (host: /storage/emulated/0): common locations + shallow\n" +
        "    #    local.properties scan (a full sdcard walk every session is too\n" +
        "    #    costly, so only look in likely places and project markers).\n" +
        "    if [ -d \"$SDCARD_ROOT\" ] && [ -r \"$SDCARD_ROOT\" ]; then\n" +
        "        local p\n" +
        "        for p in android-sdk Android/Sdk sdk tools termub-sdk Termux Android/Sdk/platform-tools; do\n" +
        "            sdk_add_dir \"$SDCARD_ROOT/$p\"\n" +
        "        done\n" +
        "        while IFS= read -r lp; do\n" +
        "            sdk_add_local_properties \"$lp\"\n" +
        "        done < <(find \"$SDCARD_ROOT\" -maxdepth 2 -name local.properties -type f 2>/dev/null)\n" +
        "    fi\n" +
        "}\n" +
        "\n" +
        "# Append discovered SDK roots to the default scan set (dedup).\n" +
        "sdk_append_to_defaults() {\n" +
        "    local r\n" +
        "    for r in \"${SDK_ROOTS[@]}\"; do\n" +
        "        sdk_root_contains \"$r\" && continue\n" +
        "        DEFAULT_ROOTS+=(\"$r\")\n" +
        "    done\n" +
        "}\n" +
        "\n" +
        "main() {\n" +
        "    if [ ! -x \"$LAUNCHER\" ]; then\n" +
        "        echo \"termub-wrap64: launcher missing at $LAUNCHER - reinstall TermUB\" >&2\n" +
        "        return 1\n" +
        "    fi\n" +
        "    if [ ! -x \"$SCANNER\" ]; then\n" +
        "        echo \"termub-wrap64: scanner missing at $SCANNER - reinstall TermUB\" >&2\n" +
        "        return 1\n" +
        "    fi\n" +
        "    discover_sdk_roots\n" +
        "    if [ \"$1\" = \"--print-sdk-roots\" ]; then\n" +
        "        local r\n" +
        "        for r in \"${SDK_ROOTS[@]}\"; do echo \"$r\"; done\n" +
        "        return 0\n" +
        "    fi\n" +
        "    sdk_append_to_defaults\n" +
        "    local roots=()\n" +
        "    if [ \"$#\" -gt 0 ]; then\n" +
        "        roots=(\"$@\")\n" +
        "    else\n" +
        "        roots=(\"${DEFAULT_ROOTS[@]}\")\n" +
        "    fi\n" +
        "    local existing=()\n" +
        "    local r\n" +
        "    for r in \"${roots[@]}\"; do\n" +
        "        [ -n \"$r\" ] || continue\n" +
        "        [ -d \"$r\" ] || continue\n" +
        "        existing+=(\"$r\")\n" +
        "    done\n" +
        "    if [ \"${#existing[@]}\" -gt 0 ]; then\n" +
        "        mkdir -p \"$(dirname \"$STATE\")\" 2>/dev/null || true\n" +
        "        \"$SCANNER\" \"$LAUNCHER\" \"$STATE\" \"${existing[@]}\"\n" +
        "    fi\n" +
        "    return 0\n" +
        "}\n" +
        "\n" +
        "main \"$@\"\n" +
        "\n";

    /**
     * Check if TermUB offline runtime assets are bundled in the APK.
     */
    public static boolean hasTermUBAssets(Context context) {
        try {
            String[] assets = context.getAssets().list(TERMUB_ASSETS_DIR);
            return assets != null && assets.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Check if the Lomiri desktop overlay is bundled in the APK. Only the Lomiri
     * desktop build variant ships it, so this also acts as the feature switch that
     * routes the launcher into {@code LomiriDesktopActivity}.
     */
    public static boolean hasDesktopAssets(Context context) {
        try {
            String[] assets = context.getAssets().list(TERMUB_DESKTOP_ASSETS_DIR);
            return assets != null && assets.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Install the Lomiri desktop overlay from the APK assets.
     *
     * <p>The heavy packages (Lomiri, Mir and dependencies) are already installed
     * inside the bundled Ubuntu 26.04 LTS rootfs at build time; this only places the
     * small runtime overlay: the host entry point in {@code $PREFIX/bin}, the guest
     * session script and the Mir frame/input bridge in the guest's
     * {@code /usr/local/bin}, plus the Mir desktop configuration.
     */
    public static void installDesktopRuntime(final Activity activity, final Runnable whenDone) {
        new Thread() {
            @Override
            public void run() {
                Context context = activity.getApplicationContext();
                File filesDir = context.getFilesDir();
                try {
                    Logger.logInfo(LOG_TAG, "Installing TermUB Lomiri desktop overlay...");

                    File hostBinDir = new File(filesDir, "usr/bin");
                    hostBinDir.mkdirs();
                    File hostEntry = new File(hostBinDir, "termub-desktop");
                    extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR + "/host/termub-desktop", hostEntry);
                    setExecutable(hostEntry);

                    // Everything below the host entry point is optional in the sense that a
                    // desktop build need not ship it: the guest session script may already be
                    // baked into the rootfs, the Mir bridge always is, and the guest /etc overlay
                    // is only a convenience. Each is therefore installed on its own, so that a
                    // missing one degrades to a warning. Failing the whole overlay for one absent
                    // asset used to abort the installation before the marker was written, and the
                    // desktop then came up with no session at all.
                    File ubuntuRoot = new File(filesDir, "ubuntu-root");
                    if (ubuntuRoot.isDirectory()) {
                        File guestBinDir = new File(ubuntuRoot, "usr/local/bin");
                        guestBinDir.mkdirs();
                        try {
                            File session = new File(guestBinDir, "termub-desktop-session");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR + "/guest/termub-desktop-session", session);
                            setExecutable(session);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled guest session script (the rootfs' own copy is used): "
                                + e.getMessage());
                        }

                        // The Mir bridge binary is compiled and installed into the rootfs
                        // at build time (provision-desktop.sh). Extract a bundled copy only
                        // when the desktop build also ships one; absence is not fatal.
                        try {
                            File bridge = new File(guestBinDir, "termub-mir-bridge");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR + "/guest/termub-mir-bridge", bridge);
                            setExecutable(bridge);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled Mir bridge (the rootfs' own copy is used): " + e.getMessage());
                        }

                        try {
                            ensureDir(new File(ubuntuRoot, "etc/termub"), 0755);
                            extractAssetDirectory(context, TERMUB_DESKTOP_ASSETS_DIR + "/guest/etc",
                                new File(ubuntuRoot, "etc/termub"));
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled guest etc overlay: " + e.getMessage());
                        }

                        // Desktop overlay payload verified on the reference device:
                        // the udev/libevdev pointer shim, the Qt cursor-position shim,
                        // the fake systemd user manager used by the launcher app
                        // launcher, and the QML visibility/placement fixes. Each is
                        // installed on its own so one missing asset degrades to a
                        // warning instead of aborting the whole overlay install.
                        try {
                            File fakeSystemd = new File(guestBinDir, "termub-fake-systemd.py");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/bin/termub-fake-systemd.py", fakeSystemd);
                            setExecutable(fakeSystemd);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled fake systemd daemon (launcher apps may not start): "
                                + e.getMessage());
                        }

                        // Guest-side Parallel Execution Manager (launch workers, background
                        // preparation, monitor) inside the same persistent PRoot.
                        try {
                            File tpem = new File(guestBinDir, "termub-tpem.py");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/bin/termub-tpem.py", tpem);
                            setExecutable(tpem);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled TPEM daemon (launches spawn directly): "
                                + e.getMessage());
                        }

                        try {
                            File cursorShim = new File(guestBinDir, "termub-cursor-shim.so");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/bin/termub-cursor-shim.so", cursorShim);
                            setExecutable(cursorShim);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled cursor shim: " + e.getMessage());
                        }

                        try {
                            File udevShim = new File(ubuntuRoot, "usr/local/lib/termub-udev-input-shim.so");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/lib/termub-udev-input-shim.so", udevShim);
                            setExecutable(udevShim);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled udev input shim: " + e.getMessage());
                        }

                        // Text-input focus helper, installed under the path QtMir trusts for
                        // input methods (/usr/bin/maliit6-server). It binds the nested Lomiri
                        // compositor's input-method protocol and publishes focus state in
                        // /run/termub/text-input so the Android keyboard opens only on real
                        // text inputs.
                        try {
                            File inputState = new File(ubuntuRoot, "usr/bin/maliit6-server");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/bin/maliit6-server", inputState);
                            setExecutable(inputState);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled text-input focus helper: " + e.getMessage());
                        }

                        // Shared clipboard helper: runs on Lomiri's Wayland socket and
                        // exchanges framed UTF-8 text with the Android host's abstract socket.
                        try {
                            File clipboardHelper = new File(guestBinDir, "termub-clipboard");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/bin/termub-clipboard", clipboardHelper);
                            setExecutable(clipboardHelper);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled clipboard helper: " + e.getMessage());
                        }

                        // Application-side clipboard capture shim (LD_PRELOAD): QtMir only
                        // sends Wayland selection events to the focused client, so this
                        // captures copied text at the source and forwards it to the helper.
                        try {
                            File clipboardShim = new File(ubuntuRoot,
                                "usr/local/lib/termub-clipboard-shim.so");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/local/lib/termub-clipboard-shim.so", clipboardShim);
                            setExecutable(clipboardShim);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled clipboard capture shim: " + e.getMessage());
                        }

                        // Official Ubuntu Touch file manager packages for in-place upgrades
                        // of rootfs images provisioned before the file manager was added.
                        // The session script installs them once with dpkg when the binary
                        // is absent; fresh rootfs images already contain the app.
                        try {
                            extractAssetDirectory(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/termub/filemanager",
                                new File(ubuntuRoot, "usr/share/termub/filemanager"));
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled file manager packages: " + e.getMessage());
                        }

                        // Patched Mir virtual display platform: applies a live output resize
                        // when the Android app writes /run/termub/display-resize, so a rotation
                        // does not need to restart Mir/Lomiri (see mir-virtual-resize).
                        try {
                            File serverVirtual = new File(ubuntuRoot,
                                "usr/lib/aarch64-linux-gnu/mir/server-platform/server-virtual.so.23");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/lib/aarch64-linux-gnu/mir/server-platform/server-virtual.so.23",
                                serverVirtual);
                            setExecutable(serverVirtual);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled virtual display platform: " + e.getMessage());
                        }

                        // Patched Mir Wayland display platform: resizes the nested output
                        // surface in place so QtMir/Lomiri follow Android rotation without
                        // restarting the desktop session.
                        try {
                            File graphicsWayland = new File(ubuntuRoot,
                                "usr/lib/aarch64-linux-gnu/mir/server-platform/graphics-wayland.so.23");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/lib/aarch64-linux-gnu/mir/server-platform/graphics-wayland.so.23",
                                graphicsWayland);
                            setExecutable(graphicsWayland);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled wayland display platform: " + e.getMessage());
                        }

                        try {
                            File lomiriDir = new File(ubuntuRoot, "usr/share/lomiri");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/OrientedShell.qml",
                                new File(lomiriDir, "OrientedShell.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Shell.qml",
                                new File(lomiriDir, "Shell.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Launcher/Launcher.qml",
                                new File(lomiriDir, "Launcher/Launcher.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Stage/Stage.qml",
                                new File(lomiriDir, "Stage/Stage.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Panel/Panel.qml",
                                new File(lomiriDir, "Panel/Panel.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Panel/PanelMenu.qml",
                                new File(lomiriDir, "Panel/PanelMenu.qml"));
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/share/lomiri/Panel/PanelBar.qml",
                                new File(lomiriDir, "Panel/PanelBar.qml"));
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled Lomiri QML overlay: " + e.getMessage());
                        }

                        // Reflow-capable QMLTermWidget plugin: re-wraps Terminal history
                        // and screen lines when rotation changes the column count, instead
                        // of clipping lines at the old width.
                        try {
                            File termWidgetLib = new File(ubuntuRoot,
                                "usr/lib/aarch64-linux-gnu/qt5/qml/QMLTermWidget/libqmltermwidget.so");
                            extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                + "/guest/usr/lib/aarch64-linux-gnu/qt5/qml/QMLTermWidget/libqmltermwidget.so",
                                termWidgetLib);
                            setExecutable(termWidgetLib);
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled reflow-capable qmltermwidget: " + e.getMessage());
                        }

                        // Root's terminal app config: the guest runs as root and the
                        // terminal app otherwise demands an authentication dialog that
                        // cannot be satisfied in this session. Seed it only when absent;
                        // an existing config is only patched if it still asks for auth.
                        try {
                            File homeDir = new File(filesDir, "home");
                            if (homeDir.isDirectory()) {
                                File conf = new File(homeDir,
                                    ".config/terminal.ubports/terminal.ubports.conf");
                                boolean writeSeed = !conf.isFile();
                                if (!writeSeed) {
                                    byte[] existing = readFileBytes(conf);
                                    String text = new String(existing, "UTF-8");
                                    String patched = text;
                                    boolean changed = false;
                                    if (patched.contains("authenticationRequired=true")) {
                                        patched = patched.replace(
                                            "authenticationRequired=true",
                                            "authenticationRequired=false");
                                        changed = true;
                                        Logger.logInfo(LOG_TAG,
                                            "Patched terminal.ubports.conf authenticationRequired=false");
                                    }
                                    // An older TermUB build forced the font size to 16,
                                    // which clipped characters in the Qt terminal. Restore
                                    // the terminal app's default size of 12 (the size the
                                    // QML is laid out for). Any other user-chosen size is
                                    // left alone.
                                    String restored = patched.replaceAll(
                                        "(?m)^fontSize=16\\s*$", "fontSize=12");
                                    if (!restored.equals(patched)) {
                                        patched = restored;
                                        changed = true;
                                        Logger.logInfo(LOG_TAG,
                                            "Patched terminal.ubports.conf fontSize=12");
                                    }
                                    if (changed) {
                                        writeFileBytes(conf, patched.getBytes("UTF-8"));
                                    }
                                }
                                if (writeSeed) {
                                    extractAsset(context, TERMUB_DESKTOP_ASSETS_DIR
                                        + "/guest/root/.config/terminal.ubports/terminal.ubports.conf",
                                        conf);
                                }
                            }
                        } catch (Exception e) {
                            Logger.logWarn(LOG_TAG, "No bundled terminal app config: " + e.getMessage());
                        }
                    } else {
                        Logger.logWarn(LOG_TAG, "Ubuntu rootfs not present; desktop overlay partially installed");
                    }

                    java.io.FileOutputStream marker = new java.io.FileOutputStream(new File(filesDir, "termub-desktop.installed"));
                    marker.write(getDesktopVersion(context).getBytes());
                    marker.close();

                    Logger.logInfo(LOG_TAG, "Lomiri desktop overlay installed.");
                    activity.runOnUiThread(whenDone);
                } catch (Exception e) {
                    Logger.logError(LOG_TAG, "Desktop overlay installation failed: " + e.getMessage());
                    activity.runOnUiThread(whenDone);
                }
            }
        }.start();
    }

    /**
     * True when the installed guest rootfs carries the Lomiri desktop payload
     * ({@code /etc/termub-desktop-provisioned}, written by provision-desktop.sh at
     * build time, or the Mir/Lomiri binaries it installs).
     *
     * <p>A rootfs unpacked from an APK built before the desktop payload was bundled in
     * the rootfs lacks all of these, and the guest session aborts with
     * "no Mir server binary found".
     */
    public static boolean isDesktopProvisioned(File ubuntuRoot) {
        if (ubuntuRoot == null || !ubuntuRoot.isDirectory()) return false;
        if (new File(ubuntuRoot, "etc/termub-desktop-provisioned").isFile()) return true;
        File guestBin = new File(ubuntuRoot, "usr/bin");
        for (String guestBinary : new String[]{"lomiri", "lomiri-system-compositor", "mir_demo_server", "miral-shell"}) {
            if (new File(guestBin, guestBinary).exists()) return true;
        }
        return false;
    }

    /**
     * True when the host-side Lomiri desktop overlay has been installed from the APK
     * assets. The overlay lives in {@code $PREFIX/bin/termub-desktop} (the host entry
     * point that enters Ubuntu via proot and starts the guest session).
     *
     * <p>Unlike {@link #isDesktopProvisioned} (which checks the guest rootfs), this
     * checks the host files directory. After an APK upgrade that preserved {@code files/},
     * the guest rootfs may still be desktop-provisioned while the host overlay is missing
     * (e.g. because the previous install was a non-desktop build that never ran
     * {@link #installDesktopRuntime}). In that case the desktop activity must install the
     * overlay before it can start a session.
     */
    public static boolean isDesktopHostOverlayInstalled(Context context) {
        if (context == null) return false;
        File hostBinDir = new File(context.getFilesDir(), "usr/bin");
        return new File(hostBinDir, "termub-desktop").isFile();
    }

    /**
     * True when the installed host overlay is the one this APK ships.
     *
     * <p>The overlay install is what makes a fix to the host entry point reach the device, and an
     * overlay that is merely *present* cannot be distinguished from an outdated one: after an APK
     * upgrade that preserved {@code files/}, the script left by the previous build stays in
     * {@code $PREFIX/bin} and is what the desktop keeps starting. The version recorded when the overlay
     * was installed is therefore compared with the one bundled in the APK, so that a new build's
     * overlay is installed over the old one.
     */
    public static boolean isDesktopHostOverlayCurrent(Context context) {
        if (context == null || !isDesktopHostOverlayInstalled(context)) return false;
        String bundled = getDesktopVersion(context);
        if (bundled == null || bundled.isEmpty() || "unknown".equals(bundled)) return true;
        File marker = new File(context.getFilesDir(), "termub-desktop.installed");
        try (java.io.FileInputStream in = new java.io.FileInputStream(marker)) {
            byte[] data = new byte[(int) marker.length()];
            int read = in.read(data);
            String installed = read > 0 ? new String(data, 0, read).trim() : "";
            return installed.equals(bundled);
        } catch (Exception e) {
            // No marker, or it is unreadable: which build installed the overlay is unknown, so it
            // is installed again from this APK.
            return false;
        }
    }

    /**
     * Remove the installed Ubuntu runtime and reinstall it from the APK assets.
     *
     * <p>{@link #installTermUBRuntime} only extracts the bundled rootfs when
     * {@code ubuntu-root} does not exist yet, so a rootfs unpacked from an APK that
     * shipped a desktop APK without the Lomiri/Mir payload would survive every app
     * update. Dropping the rootfs here makes the next install unpack the bundled, fully
     * provisioned rootfs.
     *
     * <p>The guest home ({@code /root} is bound to {@code files/home}) is not part of the
     * rootfs and is preserved, so user files survive. Packages installed inside the guest
     * with apt are removed with the old rootfs.
     */
    public static void reinstallTermUBRuntime(final Activity activity, final Runnable whenDone) {
        new Thread() {
            @Override
            public void run() {
                Context context = activity.getApplicationContext();
                File filesDir = context.getFilesDir();
                try {
                    Logger.logInfo(LOG_TAG, "Reinstalling the TermUB Ubuntu runtime so the bundled desktop rootfs is unpacked...");
                    File ubuntuDir = new File(filesDir, "ubuntu-root");
                    if (ubuntuDir.exists()) {
                        FileUtils.deleteFile("termub desktop ubuntu rootfs", ubuntuDir.getAbsolutePath(), true);
                    }
                    File readyMarker = new File(filesDir, ".termub-runtime-ready-v2");
                    if (readyMarker.exists() && !readyMarker.delete()) {
                        Logger.logWarn(LOG_TAG, "Could not remove the runtime ready marker; reinstall still proceeds");
                    }
                    File stagingDir = new File(filesDir, "ubuntu-root.staging");
                    if (stagingDir.exists()) {
                        FileUtils.deleteFile("termub ubuntu staging directory", stagingDir.getAbsolutePath(), true);
                    }
                } catch (Exception e) {
                    Logger.logError(LOG_TAG, "Could not remove the stale Ubuntu runtime: " + e.getMessage());
                }
                installTermUBRuntime(activity, whenDone);
            }
        }.start();
    }

    /** Read the bundled Lomiri desktop overlay version. */
    public static String getDesktopVersion(Context context) {
        try {
            java.io.InputStream is = context.getAssets().open(TERMUB_DESKTOP_VERSION_FILE);
            byte[] data = new byte[is.available()];
            is.read(data);
            is.close();
            String json = new String(data);
            int idx = json.indexOf("\"desktop_version\"");
            if (idx > 0) {
                int colonIdx = json.indexOf(":", idx);
                int quoteStart = json.indexOf("\"", colonIdx + 1);
                int quoteEnd = json.indexOf("\"", quoteStart + 1);
                return json.substring(quoteStart + 1, quoteEnd);
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }

    /**
     * Get the TermUB environment version from bundled assets.
     */
    public static String getTermUBVersion(Context context) {
        try {
            java.io.InputStream is = context.getAssets().open(TERMUB_VERSION_FILE);
            byte[] data = new byte[is.available()];
            is.read(data);
            is.close();
            String json = new String(data);
            // Simple JSON parsing - extract termub_version value
            int idx = json.indexOf("\"termub_version\"");
            if (idx > 0) {
                int colonIdx = json.indexOf(":", idx);
                int quoteStart = json.indexOf("\"", colonIdx + 1);
                int quoteEnd = json.indexOf("\"", quoteStart + 1);
                return json.substring(quoteStart + 1, quoteEnd);
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to read TermUB version: " + e.getMessage());
        }
        return "unknown";
    }

    /**
     * Install TermUB offline runtime components.
     * This extracts Ubuntu rootfs, proot-distro, Box64, and configuration
     * files from the APK assets to the app's data directory.
     *
     * This must be called during first-run initialization to ensure
     * the device can operate completely offline.
     */
    public static void installTermUBRuntime(Activity activity, Runnable whenDone) {
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing TermUB offline runtime...");

                    Context context = activity.getApplicationContext();

                    // proot is the Ubuntu launch path. proot-distro is bundled as
                    // reference scripts only: it is a Python program and the Termux
                    // bootstrap ships no python3, so it cannot launch the guest here.
                    File filesDir = context.getFilesDir();
                    File ubuntuDir = new File(filesDir, "ubuntu-root");
                    File readyMarker = new File(filesDir, ".termub-runtime-ready-v2");

                    // Fast path: a previous install already validated the runtime. Just make
                    // sure the launch scripts are present and skip the heavy work.
                    boolean alreadyReady = readyMarker.isFile() && new File(ubuntuDir, "etc/os-release").isFile();
                    if (alreadyReady) {
                        Logger.logInfo(LOG_TAG, "TermUB runtime already installed and validated (fast path).");
                        try {
                            installTermUBShellScripts(context, filesDir);
                            installTermUBGuestScripts(context, filesDir);
                            installTermUBAdbClient(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Shell script refresh failed (non-fatal): " + e.getMessage());
                        }
                    } else {
                        // Resumable, interruption-safe installation:
                        //  * The Ubuntu rootfs is extracted into a staging directory and only
                        //    renamed to ubuntu-root after the whole archive was extracted, so an
                        //    interrupted install never leaves a half-written rootfs. A leftover
                        //    staging directory is removed on the next launch and extraction retried.
                        //  * Every configuration step below is idempotent, so a relaunch after an
                        //    interruption simply continues where it left off.
                        //  * The .termub-runtime-ready-v2 marker is written only after the whole
                        //    runtime has been validated (validateTermUBRuntime()).

                        File stagingDir = new File(filesDir, "ubuntu-root.staging");
                        if (stagingDir.exists()) {
                            Logger.logWarn(LOG_TAG, "Removing leftover staging dir from an interrupted extraction");
                            FileUtils.deleteFile("termub ubuntu staging directory", stagingDir.getAbsolutePath(), true);
                        }

                        // Extract proot binary and its runtime libraries (non-fatal if missing).
                        // proot is NOT part of the core Termux bootstrap, so the offline runtime
                        // bundles it under termub-runtime/proot/{bin,libexec,lib}.
                        // NOTE: do NOT use extractAssetDirectory() here - it flattens the directory
                        // structure, so proot's loaders would land at $PREFIX/libexec/loader instead
                        // of $PREFIX/libexec/proot/loader, which is what PROOT_LOADER references.
                        try {
                            extractAsset(context, TERMUB_PROOT_DIR + "/bin/proot", new File(filesDir, "usr/bin/proot"));
                            extractAsset(context, TERMUB_PROOT_DIR + "/libexec/loader", new File(filesDir, "usr/libexec/proot/loader"));
                            extractAsset(context, TERMUB_PROOT_DIR + "/libexec/loader32", new File(filesDir, "usr/libexec/proot/loader32"));
                            extractAssetDirectory(context, TERMUB_PROOT_DIR + "/lib", new File(filesDir, "usr/lib"));
                            Logger.logInfo(LOG_TAG, "proot extracted successfully");
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "proot extraction failed (non-fatal): " + e.getMessage());
                        }

                        // Extract Box64 binary (non-fatal if missing)
                        try {
                            extractAsset(context, TERMUB_BOX64_DIR + "/box64",
                                new File(filesDir, "usr/bin/box64"));
                            Logger.logInfo(LOG_TAG, "Box64 extracted successfully");
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Box64 extraction failed (non-fatal): " + e.getMessage());
                        }

                        // Extract the continuous wrap watcher (termub-wrapd). It runs on the
                        // HOST at session start (backgrounded by termub-ubuntu) and keeps the
                        // transparent Box64 layer up to date while the session runs - AGP
                        // re-extracts x86_64 tools into fresh Gradle transform dirs during a
                        // build, which a one-shot scan cannot see. (Non-fatal if missing.)
                        try {
                            extractAsset(context, TERMUB_BOX64_DIR + "/termub-wrapd",
                                new File(filesDir, "usr/bin/termub-wrapd"));
                            setExecutable(new File(filesDir, "usr/bin/termub-wrapd"));
                            Logger.logInfo(LOG_TAG, "termub-wrapd extracted successfully");
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "termub-wrapd extraction failed (non-fatal): " + e.getMessage());
                        }

                        // Extract proot-distro scripts (non-fatal if missing)
                        try {
                            extractAssetDirectory(context, TERMUB_PROOT_DISTRO_DIR,
                                new File(filesDir, "usr/share/proot-distro"));
                            Logger.logInfo(LOG_TAG, "proot-distro extracted successfully");
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "proot-distro extraction failed (non-fatal): " + e.getMessage());
                        }

                        // Extract Ubuntu rootfs (large file). Extract into staging, then rename
                        // atomically so an interrupted extraction is detected and retried on the
                        // next launch instead of leaving a corrupt rootfs.
                        // An earlier interrupted extraction, or a rootfs extracted from a
                        // tarball with hard links (which Android app-data filesystems refuse
                        // to create), leaves ubuntu-root present but unusable (dangling
                        // /usr/bin/env and coreutils symlinks). Do not reuse such a tree
                        // forever: remove it and extract the fixed rootfs asset again.
                        if (ubuntuDir.exists() && !isRootfsUsable(ubuntuDir)) {
                            Logger.logWarn(LOG_TAG, "Existing Ubuntu rootfs is incomplete; removing it and re-extracting");
                            FileUtils.deleteFile("incomplete ubuntu rootfs", ubuntuDir.getAbsolutePath(), true);
                        }

                        if (!ubuntuDir.exists()) {
                            try {
                                if (!stagingDir.mkdirs() && !stagingDir.isDirectory()) {
                                    throw new Exception("Failed to create staging dir " + stagingDir.getAbsolutePath());
                                }
                                extractUbuntuRootfs(context, stagingDir);
                                if (!stagingDir.renameTo(ubuntuDir)) {
                                    throw new Exception("Failed to move staged rootfs to " + ubuntuDir.getAbsolutePath());
                                }
                                Logger.logInfo(LOG_TAG, "Ubuntu rootfs extracted and staged successfully");
                            } catch (Exception e) {
                                Logger.logError(LOG_TAG, "Ubuntu rootfs extraction failed (non-fatal, will retry on next launch): " + e.getMessage());
                            }
                        }

                        // Configure the extracted Ubuntu rootfs: welcome message, filesystem
                        // layout, merged /usr, Android supplementary group names and DNS
                        // servers (idempotent, non-fatal).
                        try {
                            configureUbuntuRootfs(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Ubuntu rootfs configuration failed (non-fatal): " + e.getMessage());
                        }

                        // Extract the x86_64 glibc runtime libraries into the guest. box64 needs
                        // these (libc, ld-linux-x86-64, libgcc_s, libstdc++, zlib) to run
                        // dynamically-linked x86_64 binaries such as aapt2 (non-fatal if missing).
                        if (ubuntuDir.exists()) {
                            try {
                                extractTarAsset(context, TERMUB_BOX64_LIBS_DIR + "/box64-libs.tar.gz", ubuntuDir);
                                Logger.logInfo(LOG_TAG, "Box64 x86_64 libraries extracted successfully");
                            } catch (Exception e) {
                                Logger.logError(LOG_TAG, "Box64 x86_64 libraries extraction failed (non-fatal): " + e.getMessage());
                            }

                            // Make the rootfs a proper merged-usr layout (/lib64 -> usr/lib64).
                            try {
                                fixupMergedUsr(filesDir);
                            } catch (Exception e) {
                                Logger.logError(LOG_TAG, "Merged /usr fixup failed (non-fatal): " + e.getMessage());
                            }
                        }

                        // Extract TermUB configuration scripts (non-fatal)
                        try {
                            extractAssetDirectory(context, TERMUB_CONFIG_DIR,
                                new File(filesDir, "usr/share/termub/config"));
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Config extraction failed (non-fatal): " + e.getMessage());
                        }

                        // Rewrite bootstrap script shebangs that point at the official
                        // "com.termux" prefix so fork commands (am, termux-am,
                        // termux-setup-storage, apt helpers, ...) can actually run.
                        try {
                            fixBootstrapShebangs(filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Bootstrap shebang fix failed (non-fatal): " + e.getMessage());
                        }

                        // Install TermUB shell scripts into $PREFIX/bin/
                        try {
                            installTermUBShellScripts(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Shell script installation failed (non-fatal): " + e.getMessage());
                        }

                        // Install TermUB shell scripts into the Ubuntu guest (so
                        // termub-host / termub-storage / termub-provision / termub-syscheck
                        // work from inside Ubuntu too).
                        try {
                            installTermUBGuestScripts(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Guest shell script installation failed (non-fatal): " + e.getMessage());
                        }

                        // Install the ADB bridge guest client as /usr/bin/adb so
                        // programs inside Ubuntu use the normal adb interface.
                        try {
                            installTermUBAdbClient(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "ADB client installation failed (non-fatal): " + e.getMessage());
                        }

                        // Set executable permissions on binaries
                        setExecutable(new File(filesDir, "usr/bin/proot"));
                        setExecutable(new File(filesDir, "usr/libexec/proot/loader"));
                        setExecutable(new File(filesDir, "usr/libexec/proot/loader32"));
                        setExecutable(new File(filesDir, "usr/bin/box64"));
                        setExecutable(new File(filesDir, "usr/bin/termub-ubuntu"));
                        setExecutable(new File(filesDir, "usr/bin/termub-host"));
                        setExecutable(new File(filesDir, "usr/bin/termub-storage"));
                        setExecutable(new File(filesDir, "usr/bin/termub-native"));
                        setExecutable(new File(filesDir, "usr/bin/termub-syscheck"));
                        setExecutable(new File(filesDir, "usr/bin/termub-provision"));
                        setExecutable(new File(filesDir, "usr/bin/termub-shell-wrapper"));
                        setExecutable(new File(filesDir, "usr/bin/termub-exec"));

                        // Setup Box64 ELF detection wrapper (non-fatal)
                        try {
                            setupElfWrapper(filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "ELF wrapper setup failed (non-fatal): " + e.getMessage());
                        }

                        // Write the install-time runtime facts consumed by the shell scripts and
                        // the diagnostics command (non-fatal).
                        try {
                            writeRuntimeConfigFile(context, filesDir);
                        } catch (Exception e) {
                            Logger.logError(LOG_TAG, "Runtime config write failed (non-fatal): " + e.getMessage());
                        }

                        // Validate the whole runtime (Ubuntu + merged usr + Box64 + proot + DNS).
                        // The ready marker is written ONLY if validation passes, so a failed or
                        // interrupted install is re-attempted on the next launch.
                        boolean valid = validateTermUBRuntime(filesDir);
                        if (valid) {
                            writeReadyMarker(filesDir);
                            Logger.logInfo(LOG_TAG, "TermUB runtime installed AND validated successfully.");
                        } else {
                            Logger.logError(LOG_TAG, "TermUB runtime validation FAILED - first start will re-attempt installation.");
                        }
                    }

                } catch (Exception e) {
                    Logger.logError(LOG_TAG, "TermUB runtime installation failed (non-fatal): " + e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Installation Error", e);
                    // Do NOT call showBootstrapErrorDialog here - it deletes the entire prefix
                    // directory including the bootstrap and libandroid-support.so. TermUB
                    // offline features (Ubuntu, Box64) are optional; the native shell must
                    // still work even if the offline runtime fails to install.
                }

                // ALWAYS launch the terminal session, even if offline runtime install failed.
                // The native TermUB shell works fine with just the Termux bootstrap.
                activity.runOnUiThread(whenDone);
            }
        }.start();
    }

    /**
     * Extract a single asset file to a destination.
     */
    private static void extractAsset(Context context, String assetPath, File destFile) throws Exception {
        try {
            java.io.InputStream is = context.getAssets().open(assetPath);
            destFile.getParentFile().mkdirs();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(destFile);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = is.read(buffer)) != -1) {
                fos.write(buffer, 0, read);
            }
            fos.close();
            is.close();
            Logger.logInfo(LOG_TAG, "Extracted asset: " + assetPath + " -> " + destFile.getAbsolutePath());
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to extract asset " + assetPath + ": " + e.getMessage());
            throw e;
        }
    }

    /**
     * Extract a tar archive asset (tar.gz / tar.xz / plain tar, auto-detected)
     * into a destination directory. Used for the box64 x86_64 library bundle.
     * Note: AGP may transparently decompress .gz assets during packaging, so the
     * plain .tar fallback is required.
     */
    private static void extractTarAsset(Context context, String assetPath, File destDir) throws Exception {
        try {
            // AGP may transparently decompress .tar.gz assets to plain .tar during
            // packaging (it does for the ubuntu rootfs and box64-libs), so fall back
            // to the uncompressed name if the .gz variant is not present.
            String actualAsset = assetPath;
            boolean assetExists = false;
            try (java.io.InputStream probe = context.getAssets().open(assetPath)) {
                assetExists = true;
            } catch (Exception ignored) { /* fall through */ }
            if (!assetExists && assetPath.endsWith(".tar.gz")) {
                String alt = assetPath.substring(0, assetPath.length() - 3);
                try (java.io.InputStream probe = context.getAssets().open(alt)) {
                    actualAsset = alt;
                } catch (Exception ignored) { /* fall through */ }
            }

            java.io.InputStream is = context.getAssets().open(actualAsset);
            File tmpTar = File.createTempFile("termub-asset", ".tar", context.getCacheDir());
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmpTar);
            byte[] buffer = new byte[8192];
            int read;
            long total = 0;
            while ((read = is.read(buffer)) != -1) {
                fos.write(buffer, 0, read);
                total += read;
            }
            fos.close();
            is.close();

            // Flags must match the actual asset bytes, not the requested name:
            // AGP may have decompressed a .tar.gz to a plain .tar.
            String tarFlags;
            if (actualAsset.endsWith(".tar.xz")) {
                tarFlags = "-xJf";
            } else if (actualAsset.endsWith(".tar.gz") || actualAsset.endsWith(".tgz")) {
                tarFlags = "-xzf";
            } else {
                tarFlags = "-xf";
            }

            ProcessBuilder pb = new ProcessBuilder(
                "tar", tarFlags, tmpTar.getAbsolutePath(),
                "-C", destDir.getAbsolutePath()
            );
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(proc.getInputStream()));
            while (reader.readLine() != null) { /* consume output */ }
            proc.waitFor();
            tmpTar.delete();
            if (proc.exitValue() != 0) {
                throw new Exception("tar extraction failed with exit code " + proc.exitValue()
                    + " (asset: " + actualAsset + ")");
            }
            Logger.logInfo(LOG_TAG, "Extracted tar asset: " + assetPath + " (" + (total / (1024 * 1024)) + " MB)");
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to extract tar asset " + assetPath + ": " + e.getMessage());
            throw e;
        }
    }

    /**
     * Extract an entire asset directory to a destination.
     */
    private static void extractAssetDirectory(Context context, String assetDir, File destDir) throws Exception {
        try {
            String[] files = context.getAssets().list(assetDir);
            if (files == null || files.length == 0) {
                // It's a file, not a directory - extract it
                extractAsset(context, assetDir, destDir);
                return;
            }
            destDir.mkdirs();
            for (String file : files) {
                String assetPath = assetDir + "/" + file;
                File destFile = new File(destDir, file);
                // Check if it's a file or directory
                String[] subFiles = context.getAssets().list(assetPath);
                if (subFiles != null && subFiles.length > 0) {
                    extractAssetDirectory(context, assetPath, destFile);
                } else {
                    extractAsset(context, assetPath, destFile);
                }
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to extract directory " + assetDir + ": " + e.getMessage());
            throw e;
        }
    }

    /**
     * Extract Ubuntu rootfs from bundled tar.xz assets.
     * Uses streaming extraction to avoid loading the entire archive into RAM.
     * The archive is extracted incrementally to handle large rootfs files.
     */
    private static void extractUbuntuRootfs(Context context, File destDir) throws Exception {
        Logger.logInfo(LOG_TAG, "Extracting Ubuntu rootfs to " + destDir.getAbsolutePath());

        // List Ubuntu rootfs assets
        String[] ubuntuAssets = context.getAssets().list(TERMUB_UBUNTU_DIR);
        if (ubuntuAssets == null || ubuntuAssets.length == 0) {
            Logger.logError(LOG_TAG, "No Ubuntu rootfs assets found");
            return;
        }

        for (String asset : ubuntuAssets) {
            if (asset.endsWith(".tar.xz") || asset.endsWith(".tar.gz") || asset.endsWith(".tar")) {
                // Extract the tarball using streaming
                java.io.InputStream is = context.getAssets().open(TERMUB_UBUNTU_DIR + "/" + asset);
                File tarFile = new File(destDir, asset);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(tarFile);
                byte[] buffer = new byte[65536];
                int read;
                long total = 0;
                while ((read = is.read(buffer)) != -1) {
                    fos.write(buffer, 0, read);
                    total += read;
                    if (total % (10 * 1024 * 1024) == 0) {
                        Logger.logInfo(LOG_TAG, "  Extracted " + (total / (1024 * 1024)) + " MB...");
                    }
                }
                fos.close();
                is.close();

                Logger.logInfo(LOG_TAG, "Ubuntu rootfs extracted: " + (total / (1024 * 1024)) + " MB");

                // Extract the tarball, picking the flag to match the archive compression
                try {
                    String tarFlags;
                    if (asset.endsWith(".tar.xz")) {
                        tarFlags = "-xJf";
                    } else if (asset.endsWith(".tar.gz") || asset.endsWith(".tgz")) {
                        tarFlags = "-xzf";
                    } else {
                        tarFlags = "-xf";
                    }
                    ProcessBuilder pb = new ProcessBuilder(
                        "tar", tarFlags, tarFile.getAbsolutePath(),
                        "-C", destDir.getAbsolutePath(),
                        "--strip-components=0"
                    );
                    pb.redirectErrorStream(true);
                    Process proc = pb.start();
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(proc.getInputStream()));
                    while (reader.readLine() != null) { /* consume output */ }
                    proc.waitFor();

                    // Clean up the tarball after successful extraction
                    tarFile.delete();
                    Logger.logInfo(LOG_TAG, "Ubuntu rootfs extracted successfully");
                } catch (Exception e) {
                    Logger.logError(LOG_TAG, "Ubuntu rootfs tar extraction failed: " + e.getMessage());
                    Logger.logInfo(LOG_TAG, "Ubuntu rootfs tarball preserved at: " + tarFile.getAbsolutePath());
                }

                break; // Only extract one rootfs archive
            }
        }
    }

    /**
     * Configure the extracted Ubuntu rootfs with TermUB-specific files:
     * - A welcome message (/etc/profile.d/termub-welcome.sh) shown on login that
     *   informs the user about the system, box64 and storage.
     * - /etc/group entries for the Android supplementary group ids the process
     *   carries (inet, everybody, app cache/shared gids, ...). Without these the
     *   `groups`, `id` and `ls -l` commands inside Ubuntu warn that they cannot
     *   find a name for the group ids, even though the groups themselves work.
     * - /etc/resolv.conf with the device's real DNS servers so that DNS resolution
     *   (and therefore all networking) works inside the guest. The Ubuntu 26.04 LTS
     *   rootfs ships an empty resolv.conf, so without this every name lookup in
     *   Ubuntu fails with "Temporary failure in name resolution".
     * Non-fatal: the shell works fine even if this fails.
     */
    private static void configureUbuntuRootfs(Context context, File filesDir) {
        File ubuntuRoot = new File(filesDir, "ubuntu-root");
        if (!ubuntuRoot.isDirectory()) return;

        // 1. Install the welcome message shown on Ubuntu login (idempotent).
        try {
            File profileDir = new File(ubuntuRoot, "etc/profile.d");
            profileDir.mkdirs();
            String welcome = "#!/bin/sh\n" +
                "# TermUB welcome message (generated at install time)\n" +
                "[ -t 0 ] || return 0\n\n" +
                "# Report the actual runtime mode: systemd (native, real root) or proot.\n" +
                "if [ -d /run/systemd/system ] && [ -e /run/systemd/pid1 ]; then\n" +
                "  RUNTIME=\"systemd as PID 1 (native mode)\"\n" +
                "else\n" +
                "  RUNTIME=\"proot mode (no real root; systemd needs root, see 'termub-syscheck')\"\n" +
                "fi\n\n" +
                "echo \"\"\n" +
                "echo -e \"\\033[1;32m   Welcome to TermUB Ubuntu!\\033[0m\"\n" +
                "echo -e \"\\033[1;36m   OS:\\033[0m      Ubuntu 26.04 LTS (Resolute Raccoon) - ARM64 (full userspace)\"\n" +
                "echo -e \"\\033[1;36m   Runtime:\\033[0m \\$RUNTIME\"\n" +
                "echo \"\"\n" +
                "echo -e \"\\033[1;36m   Box64\\033[0m (x86_64 emulation):\"\n" +
                "echo \"   x86_64 (Intel/AMD) binaries run transparently through box64,\"\n" +
                "echo \"   including as subprocesses of ARM64 programs (Gradle/JDK,\"\n" +
                "echo \"   e.g. aapt2) - no prefix and no LD_PRELOAD needed.\"\n" +
                "echo -e \"   Manual use: \\033[1;33mbox64 ./program\\033[0m\"\n" +
                "echo \"\"\n" +
                "echo -e \"\\033[1;36m   Storage:\\033[0m\"\n" +
                "echo \"   Android shared storage is mounted at /sdcard\"\n" +
                "echo -e \"   Grant access with \\033[1;33m'termub-storage'\\033[0m (asks TermUB for storage permission).\"\n" +
                "echo \"\"\n" +
                "echo -e \"   Run \\033[1;33m'termub-host'\\033[0m to return to the native TermUB shell.\"\n" +
                "echo -e \"   Run \\033[1;33m'termub-syscheck'\\033[0m for systemd/kernel diagnostics.\"\n" +
                "echo \"\"\n";
            java.io.FileWriter welcomeWriter = new java.io.FileWriter(new File(profileDir, "termub-welcome.sh"));
            welcomeWriter.write(welcome);
            welcomeWriter.close();

            // 1b. Colorful prompt, ls/grep colors and colored man pages for the
            // Ubuntu session. The guest shell emits no color codes by default
            // (plain PS1, uncolored ls), which is why the terminal looks white.
            String colors = "#!/bin/sh\n" +
                "# TermUB color configuration (generated at install time)\n" +
                "[ -t 0 ] || return 0\n\n" +
                "# Colorful root prompt: user@host:cwd#\n" +
                "PS1='\\[\\e[1;32m\\]\\u\\[\\e[0m\\]@\\[\\e[1;36m\\]\\h\\[\\e[0m\\]:\\[\\e[1;34m\\]\\w\\[\\e[0m\\]\\$ '\n\n" +
                "# ls / grep colors\n" +
                "if command -v dircolors >/dev/null 2>&1; then\n" +
                "  eval \"$(dircolors -b 2>/dev/null)\"\n" +
                "fi\n" +
                "alias ls='ls --color=auto'\n" +
                "alias ll='ls -l --color=auto'\n" +
                "alias la='ls -la --color=auto'\n" +
                "alias l='ls --color=auto'\n" +
                "alias grep='grep --color=auto'\n" +
                "alias egrep='egrep --color=auto'\n" +
                "alias fgrep='fgrep --color=auto'\n\n" +
                "# Colored man pages\n" +
                "export LESS_TERMCAP_mb=$'\\e[1;31m'\n" +
                "export LESS_TERMCAP_md=$'\\e[1;36m'\n" +
                "export LESS_TERMCAP_me=$'\\e[0m'\n" +
                "export LESS_TERMCAP_se=$'\\e[0m'\n" +
                "export LESS_TERMCAP_so=$'\\e[1;33m'\n" +
                "export LESS_TERMCAP_ue=$'\\e[0m'\n" +
                "export LESS_TERMCAP_us=$'\\e[1;4;32m'\n";
            java.io.FileWriter colorsWriter = new java.io.FileWriter(new File(profileDir, "termub-colors.sh"));
            colorsWriter.write(colors);
            colorsWriter.close();
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Welcome/color setup failed (non-fatal): " + e.getMessage());
        }

        // 2. Add Android supplementary group names to the guest /etc/group so that
        // `groups`, `id` and `ls -l` resolve names instead of printing warnings.
        try {
            File groupFile = new File(ubuntuRoot, "etc/group");
            if (!groupFile.isFile()) return;

            StringBuilder existing = new StringBuilder();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(groupFile))) {
                String line;
                while ((line = reader.readLine()) != null) existing.append(line).append('\n');
            }
            String existingContent = existing.toString();
            StringBuilder toAppend = new StringBuilder();

            // Read the supplementary group ids of this process from /proc/self/status
            // (android.system.Os does not expose getgroups()).
            String groupsLine = null;
            try (java.io.BufferedReader statusReader = new java.io.BufferedReader(new java.io.FileReader("/proc/self/status"))) {
                String line;
                while ((line = statusReader.readLine()) != null) {
                    if (line.startsWith("Groups:")) { groupsLine = line; break; }
                }
            }
            if (groupsLine == null) return;

            String[] groupIds = groupsLine.substring("Groups:".length()).trim().split("\\s+");
            for (String groupIdStr : groupIds) {
                if (groupIdStr.isEmpty()) continue;
                int gid;
                try {
                    gid = Integer.parseInt(groupIdStr);
                } catch (NumberFormatException e) {
                    continue;
                }

                // Skip if this gid already has an entry
                if (existingContent.contains(":" + gid + ":")) continue;

                String name;
                switch (gid) {
                    case 3003: name = "inet"; break;
                    case 9997: name = "everybody"; break;
                    case 1015: name = "sdcard_rw"; break;
                    case 1016: name = "sdcard_r"; break;
                    default:
                        if (gid >= 20000 && gid < 30000) name = "u0_a" + (gid - 20000) + "_cache";
                        else if (gid >= 30000 && gid < 40000) name = "u0_a" + (gid - 30000) + "_ext";
                        else if (gid >= 40000 && gid < 50000) name = "u0_a" + (gid - 40000) + "_ext_cache";
                        else if (gid >= 50000 && gid < 60000) name = "u0_a" + (gid - 50000) + "_shared";
                        else name = "gid_" + gid;
                        break;
                }
                toAppend.append(name).append(":x:").append(gid).append(":\n");
            }

            if (toAppend.length() > 0) {
                java.io.FileWriter writer = new java.io.FileWriter(groupFile, true);
                writer.write(toAppend.toString());
                writer.close();
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Android group setup failed (non-fatal): " + e.getMessage());
        }

        // 2.5. Filesystem layout for a proper Linux userspace. The Ubuntu 26.04 LTS rootfs
        // ships mostly-empty /dev, /proc, /sys and /run directories and is missing
        // /dev/pts and /dev/shm entirely. Create the full layout with correct
        // permissions so both proot mode (which binds into these) and native mode
        // (which mounts into them) work. Also write /etc/hosts, /etc/hostname and an
        // /etc/fstab documenting the expected mounts.
        try {
            ensureDir(new File(ubuntuRoot, "dev/pts"), 0755);
            ensureDir(new File(ubuntuRoot, "dev/shm"), 01777);
            ensureDir(new File(ubuntuRoot, "proc"), 0555);
            ensureDir(new File(ubuntuRoot, "sys"), 0555);
            ensureDir(new File(ubuntuRoot, "run"), 0755);
            ensureDir(new File(ubuntuRoot, "run/lock"), 01777);
            ensureDir(new File(ubuntuRoot, "tmp"), 01777);
            ensureDir(new File(ubuntuRoot, "var/tmp"), 01777);
            ensureDir(new File(ubuntuRoot, "root"), 0700);
            ensureDir(new File(ubuntuRoot, "home"), 0755);
            ensureDir(new File(ubuntuRoot, "mnt"), 0755);

            // /etc/hostname and /etc/hosts so hostname(1) and name resolution work.
            File hostnameFile = new File(ubuntuRoot, "etc/hostname");
            if (!hostnameFile.isFile()) {
                java.io.FileWriter hw = new java.io.FileWriter(hostnameFile);
                hw.write("termub\n");
                hw.close();
            }
            File hostsFile = new File(ubuntuRoot, "etc/hosts");
            String hosts = "127.0.0.1 localhost\n" +
                "127.0.1.1 termub\n" +
                "::1     localhost ip6-localhost ip6-loopback\n" +
                "ff02::1 ip6-allnodes\n" +
                "ff02::2 ip6-allrouters\n";
            if (!hostsFile.isFile()) {
                java.io.FileWriter hw = new java.io.FileWriter(hostsFile);
                hw.write(hosts);
                hw.close();
            }

            // /etc/fstab: informational in proot mode (proot emulates binds), used by
            // native/systemd mode for the real mounts.
            File fstabFile = new File(ubuntuRoot, "etc/fstab");
            if (!fstabFile.isFile()) {
                java.io.FileWriter fw = new java.io.FileWriter(fstabFile);
                fw.write("# TermUB mounts (proot mode: emulated; native/systemd mode: real)\n" +
                    "proc    /proc           proc    defaults        0 0\n" +
                    "sysfs   /sys            sysfs   defaults        0 0\n" +
                    "devpts  /dev/pts        devpts  gid=5,mode=620 0 0\n" +
                    "tmpfs   /dev/shm        tmpfs   defaults        0 0\n" +
                    "tmpfs   /run            tmpfs   defaults        0 0\n" +
                    "cgroup2 none            /sys/fs/cgroup  cgroup2 defaults 0 0\n");
                fw.close();
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Filesystem layout setup failed (non-fatal): " + e.getMessage());
        }

        // 2.6. Remove a stale 0-byte /usr/local/bin/box64 placeholder that older installs
        // left inside the rootfs. The current design binds the host box64 into the guest
        // at /usr/local/bin/box64 at launch, and a leftover placeholder would shadow it.
        try {
            File staleBox64 = new File(ubuntuRoot, "usr/local/bin/box64");
            if (staleBox64.isFile() && staleBox64.length() == 0) {
                staleBox64.delete();
                Logger.logInfo(LOG_TAG, "Removed stale 0-byte guest /usr/local/bin/box64 placeholder");
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Stale box64 cleanup failed (non-fatal): " + e.getMessage());
        }

        // 3. Write the device's DNS servers into the guest /etc/resolv.conf and the
        // host $PREFIX/etc/resolv.conf. The Ubuntu 26.04 LTS rootfs ships an empty
        // resolv.conf, so without real nameservers every DNS lookup inside Ubuntu
        // fails ("Temporary failure in name resolution") and the terminal appears
        // to have no network at all. Writing both files keeps the guest working
        // immediately after install, and the proot launch binds the host file into
        // the guest (termub-ubuntu: -b $PREFIX/etc/resolv.conf:/etc/resolv.conf)
        // so DNS stays correct across network/VPN changes.
        try {
            List<InetAddress> dnsServers = getAndroidDnsServers(context);
            if (dnsServers.isEmpty()) {
                Logger.logWarn(LOG_TAG, "No Android DNS servers found, keeping existing resolv.conf");
            } else {
                StringBuilder resolvConf = new StringBuilder();
                resolvConf.append("# Generated by TermUB at install time from the active Android network.\n");
                for (InetAddress dns : dnsServers) {
                    resolvConf.append("nameserver ").append(dns.getHostAddress()).append('\n');
                }

                File guestResolvConf = new File(ubuntuRoot, "etc/resolv.conf");
                java.io.FileWriter guestWriter = new java.io.FileWriter(guestResolvConf);
                guestWriter.write(resolvConf.toString());
                guestWriter.close();
                Logger.logInfo(LOG_TAG, "Wrote " + dnsServers.size() + " nameserver(s) to " + guestResolvConf.getAbsolutePath());

                // Keep the host resolv.conf in sync: it is bound into the guest at
                // proot launch time (see termub-ubuntu), so it must carry the same
                // working nameservers, not the bootstrap's static defaults.
                File hostResolvConf = new File(filesDir, "usr/etc/resolv.conf");
                if (hostResolvConf.isFile()) {
                    java.io.FileWriter hostWriter = new java.io.FileWriter(hostResolvConf);
                    hostWriter.write(resolvConf.toString());
                    hostWriter.close();
                    Logger.logInfo(LOG_TAG, "Updated host resolv.conf at " + hostResolvConf.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "DNS setup failed (non-fatal): " + e.getMessage());
        }
    }

    /**
     * Get the DNS servers of the currently active Android network (the same
     * nameservers the system resolver uses). Falls back to public DNS if the
     * active network exposes none.
     */
    private static List<InetAddress> getAndroidDnsServers(Context context) {
        List<InetAddress> dnsServers = new ArrayList<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network activeNetwork = cm.getActiveNetwork();
            if (activeNetwork != null) {
                LinkProperties linkProperties = cm.getLinkProperties(activeNetwork);
                if (linkProperties != null) {
                    dnsServers.addAll(linkProperties.getDnsServers());
                }
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to read Android DNS servers: " + e.getMessage());
        }

        // Fall back to well-known public resolvers if the platform reported none
        // (e.g. airplane-mode edge cases or restricted networks).
        if (dnsServers.isEmpty()) {
            try {
                dnsServers.add(InetAddress.getByName("8.8.8.8"));
                dnsServers.add(InetAddress.getByName("1.1.1.1"));
            } catch (Exception ignored) { /* leave empty */ }
        }
        return dnsServers;
    }

    /**
     * Set executable permission on a file.
     */
    private static void setExecutable(File file) {
        if (file.exists()) {
            file.setExecutable(true, false);
            file.setReadable(true, false);
        }
    }

    private static byte[] readFileBytes(File file) throws java.io.IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }

    private static void writeFileBytes(File file, byte[] data) throws java.io.IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(data);
        }
    }

    /**
     * Create a directory (and parents) if missing and clamp its permissions with chmod
     * (tar extraction preserves modes, but for directories created here the explicit
     * mode guarantees a proper Linux userspace layout, e.g. 01777 for /tmp).
     */
    private static void ensureDir(File dir, int mode) {
        if (!dir.isDirectory()) {
            if (!dir.mkdirs() && !dir.isDirectory()) {
                throw new RuntimeException("Failed to create directory " + dir.getAbsolutePath());
            }
        }
        try {
            //noinspection OctalInteger
            Os.chmod(dir.getAbsolutePath(), mode);
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Failed to chmod " + dir.getAbsolutePath() + ": " + e.getMessage());
        }
    }

    /** Returns true if the file is a symbolic link (not a regular file/dir). */
    private static boolean isSymlink(File file) {
        try {
            return Os.readlink(file.getAbsolutePath()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Make the guest rootfs a proper merged-usr layout: /bin, /sbin, /lib and /lib64
     * must be symlinks into /usr. Ubuntu 26.04 LTS (Resolute Raccoon) ships /bin, /sbin and /lib
     * as symlinks already, but /lib64 is a real (empty) directory. The box64 x86_64
     * library bundle extracts ld-linux-x86-64.so.2 into /lib64, so move the contents
     * into /usr/lib64 first, then replace the directory with the symlink.
     */
    private static void fixupMergedUsr(File filesDir) {
        File ubuntuRoot = new File(filesDir, "ubuntu-root");
        if (!ubuntuRoot.isDirectory()) return;

        ensureUsrSymlink(ubuntuRoot, "bin", "usr/bin");
        ensureUsrSymlink(ubuntuRoot, "sbin", "usr/sbin");
        ensureUsrSymlink(ubuntuRoot, "lib", "usr/lib");

        File lib64 = new File(ubuntuRoot, "lib64");
        File usrLib64 = new File(ubuntuRoot, "usr/lib64");
        if (lib64.isDirectory() && !isSymlink(lib64)) {
            File[] entries = lib64.listFiles();
            if (entries != null && entries.length > 0) {
                ensureDir(usrLib64, 0755);
                for (File entry : entries) {
                    File dest = new File(usrLib64, entry.getName());
                    try {
                        if (!dest.exists()) {
                            entry.renameTo(dest);
                        } else {
                            entry.delete();
                        }
                    } catch (Exception e) {
                        Logger.logWarn(LOG_TAG, "Failed to move " + entry.getName() + " to usr/lib64: " + e.getMessage());
                    }
                }
            }
            lib64.delete();
        }
        ensureUsrSymlink(ubuntuRoot, "lib64", "usr/lib64");
    }

    /** Turn a top-level rootfs directory into a symlink to a /usr path if it is not one yet. */
    private static void ensureUsrSymlink(File root, String name, String target) {
        File path = new File(root, name);
        if (isSymlink(path)) return;
        if (!path.exists()) {
            try {
                Os.symlink(target, path.getAbsolutePath());
                Logger.logInfo(LOG_TAG, "Created merged-usr symlink " + name + " -> " + target);
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Failed to create symlink " + name + ": " + e.getMessage());
            }
            return;
        }
        // Real directory with content we do not own: leave it, warn.
        File[] entries = path.listFiles();
        if (entries == null || entries.length == 0) {
            path.delete();
            try {
                Os.symlink(target, path.getAbsolutePath());
                Logger.logInfo(LOG_TAG, "Replaced empty dir " + name + " with merged-usr symlink -> " + target);
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Failed to create symlink " + name + ": " + e.getMessage());
            }
        } else {
            Logger.logWarn(LOG_TAG, "Merged-usr: " + name + " is a non-empty real dir; leaving as-is");
        }
    }

    /**
     * Write install-time runtime facts to $PREFIX/share/termub/termub-runtime.json.
     * These are informational; the shell scripts re-detect capabilities at session start
     * (termub-ubuntu / termub-native / termub-syscheck), since root/su availability and
     * kernel features are dynamic.
     */
    private static void writeRuntimeConfigFile(Context context, File filesDir) throws Exception {
        File configDir = new File(filesDir, "usr/share/termub");
        configDir.mkdirs();

        String arch = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown";
        String ubuntuVersion = "unknown";
        File osRelease = new File(filesDir, "ubuntu-root/etc/os-release");
        if (osRelease.isFile()) {
            String content = readFileContents(osRelease);
            for (String line : content.split("\n")) {
                if (line.startsWith("VERSION_ID=")) {
                    ubuntuVersion = line.substring("VERSION_ID=".length()).replace("\"", "");
                    break;
                }
            }
        }

        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"termub_version\": \"").append(getTermUBVersion(context)).append("\",\n");
        json.append("  \"runtime\": \"ubuntu\",\n");
        json.append("  \"ubuntu_version\": \"").append(ubuntuVersion).append("\",\n");
        json.append("  \"arch\": \"").append(arch).append("\",\n");
        json.append("  \"kernel\": \"").append(System.getProperty("os.version", "unknown")).append("\",\n");
        json.append("  \"cgroup_v2\": ").append(new File("/sys/fs/cgroup/cgroup.controllers").canRead()).append(",\n");
        json.append("  \"root_available\": ").append(isRootAvailable()).append(",\n");
        json.append("  \"systemd_provisioned\": ").append(new File(filesDir, "ubuntu-root/etc/termub-provisioned").isFile()).append("\n");
        json.append("}\n");

        java.io.FileWriter writer = new java.io.FileWriter(new File(configDir, "termub-runtime.json"));
        writer.write(json.toString());
        writer.close();
        Logger.logInfo(LOG_TAG, "Runtime config written to " + configDir.getAbsolutePath() + "/termub-runtime.json");
    }

    /** Best-effort check whether a root shell (su) exists on this device. */
    private static boolean isRootAvailable() {
        if (android.os.Process.myUid() == 0) return true;
        String[] suPaths = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su",
            "/system/bin/magisk", "/data/adb/magisk/magisk", "/data/adb/ksu/bin/ksud"
        };
        for (String path : suPaths) {
            if (new File(path).isFile()) return true;
        }
        return false;
    }

    private static String readFileContents(File file) {
        try {
            return new String(java.nio.file.Files.readAllBytes(file.toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Validate the installed runtime before declaring TermUB ready. Checks the Ubuntu
     * rootfs (os-release, merged /usr, DNS, filesystem layout, core tools), the proot
     * binary and its loaders, the Box64 stack (host binary, guest auto-router, guest
     * x86_64 glibc runtime) and the TermUB launch scripts. Logs every check so failures
     * are diagnosable, and returns false if anything required is missing so the caller
     * does not write the ready marker (install is retried on next launch).
     */
    private static boolean validateTermUBRuntime(File filesDir) {
        File ubuntuRoot = new File(filesDir, "ubuntu-root");
        List<String> passed = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        boolean hasRootfs = ubuntuRoot.isDirectory();

        // 1. Ubuntu identification
        boolean osReleaseOk = false;
        if (hasRootfs) {
            File osRelease = new File(ubuntuRoot, "etc/os-release");
            osReleaseOk = osRelease.isFile() && readFileContents(osRelease).contains("Ubuntu");
        }
        addValidationResult(passed, failed, "Ubuntu os-release", osReleaseOk);

        // 2. Merged /usr
        boolean mergedUsrOk = hasRootfs &&
            isSymlink(new File(ubuntuRoot, "bin")) &&
            isSymlink(new File(ubuntuRoot, "sbin")) &&
            isSymlink(new File(ubuntuRoot, "lib")) &&
            isSymlink(new File(ubuntuRoot, "lib64"));
        addValidationResult(passed, failed, "merged /usr (/bin /sbin /lib /lib64 -> usr/*)", mergedUsrOk);

        // 3. Filesystem layout
        boolean fsLayoutOk = hasRootfs &&
            new File(ubuntuRoot, "dev").isDirectory() &&
            new File(ubuntuRoot, "dev/pts").isDirectory() &&
            new File(ubuntuRoot, "dev/shm").isDirectory() &&
            new File(ubuntuRoot, "proc").isDirectory() &&
            new File(ubuntuRoot, "sys").isDirectory() &&
            new File(ubuntuRoot, "run").isDirectory() &&
            new File(ubuntuRoot, "tmp").isDirectory();
        addValidationResult(passed, failed, "filesystem layout (/dev/pts /dev/shm /proc /sys /run /tmp)", fsLayoutOk);

        // 4. DNS (resolv.conf must be non-empty, else the guest has no network)
        boolean dnsOk = hasRootfs && new File(ubuntuRoot, "etc/resolv.conf").length() > 0;
        addValidationResult(passed, failed, "guest /etc/resolv.conf (DNS)", dnsOk);

        // 5. proot + loaders
        boolean prootOk = isExecutableFile(new File(filesDir, "usr/bin/proot")) &&
            new File(filesDir, "usr/libexec/proot/loader").isFile() &&
            new File(filesDir, "usr/libexec/proot/loader32").isFile();
        addValidationResult(passed, failed, "proot + loaders", prootOk);

        // 6. Box64 stack: binary + transparent on-disk wrapping layer + x86_64 glibc.
        // The wrapping layer (termub-wrap64 + ARM64 launcher) replaces the old global
        // LD_PRELOAD interposer: it covers every exec path (execve/execvp/posix_spawn/
        // JDK jspawnhelper) without ever preloading into native ARM64 processes.
        boolean box64Ok = hasRootfs &&
            isExecutableFile(new File(filesDir, "usr/bin/box64")) &&
            new File(ubuntuRoot, "usr/local/bin/termub-wrap64").isFile() &&
            new File(ubuntuRoot, "usr/local/libexec/termub-x86_64-launcher").isFile() &&
            new File(ubuntuRoot, "usr/local/libexec/termub-scan64").isFile() &&
            new File(ubuntuRoot, "usr/local/libexec/termub-wrapd").isFile() &&
            isExecutableFile(new File(filesDir, "usr/bin/termub-wrapd")) &&
            new File(ubuntuRoot, "usr/lib/x86_64-linux-gnu/libc.so.6").isFile() &&
            new File(ubuntuRoot, "lib64/ld-linux-x86-64.so.2").exists();
        addValidationResult(passed, failed, "Box64 stack (binary + wrap64 layer + wrapd watcher + x86_64 glibc)", box64Ok);

        // 7. Guest core tools
        boolean guestToolsOk = hasRootfs &&
            new File(ubuntuRoot, "bin/bash").exists() &&
            new File(ubuntuRoot, "usr/bin/env").isFile() &&
            new File(ubuntuRoot, "usr/bin/ls").isFile() &&
            new File(ubuntuRoot, "usr/bin/apt-get").exists();
        addValidationResult(passed, failed, "guest core tools (bash, env, apt-get)", guestToolsOk);

        // 8. Launch scripts
        boolean scriptsOk =
            isExecutableFile(new File(filesDir, "usr/bin/termub-ubuntu")) &&
            isExecutableFile(new File(filesDir, "usr/bin/termub-shell-wrapper")) &&
            isExecutableFile(new File(filesDir, "usr/bin/termub-native")) &&
            isExecutableFile(new File(filesDir, "usr/bin/termub-syscheck")) &&
            isExecutableFile(new File(filesDir, "usr/bin/termub-provision"));
        addValidationResult(passed, failed, "TermUB launch scripts", scriptsOk);

        // 9. Writable /tmp inside the guest (a proper Linux userspace needs it)
        boolean tmpWritable = false;
        if (hasRootfs) {
            File probe = new File(ubuntuRoot, "tmp/.termub-write-probe");
            try {
                java.io.FileWriter w = new java.io.FileWriter(probe);
                w.write("ok");
                w.close();
                tmpWritable = probe.delete();
            } catch (Exception e) {
                tmpWritable = false;
            }
        }
        addValidationResult(passed, failed, "guest /tmp writable", tmpWritable);

        boolean ok = failed.isEmpty();
        Logger.logInfo(LOG_TAG, "--- TermUB runtime validation " + (ok ? "PASSED" : "FAILED") + " ---");
        for (String s : passed) Logger.logInfo(LOG_TAG, "  [PASS] " + s);
        for (String s : failed) Logger.logError(LOG_TAG, "  [FAIL] " + s);
        return ok;
    }

    private static void addValidationResult(List<String> passed, List<String> failed, String name, boolean ok) {
        (ok ? passed : failed).add(name);
    }

    private static boolean isExecutableFile(File file) {
        return file.isFile() && file.canExecute();
    }

    /**
     * Whether an extracted Ubuntu rootfs is complete enough to enter. Follows symlinks
     * (File.isFile() resolves them), so a rootfs whose /usr/bin/env -> coreutils symlink
     * is dangling is correctly reported as unusable.
     */
    private static boolean isRootfsUsable(File ubuntuDir) {
        return new File(ubuntuDir, "etc/os-release").isFile()
            && new File(ubuntuDir, "bin/bash").exists()
            && new File(ubuntuDir, "usr/bin/env").isFile()
            && new File(ubuntuDir, "usr/bin/ls").isFile()
            && new File(ubuntuDir, "usr/bin/apt-get").exists();
    }

    /** Write the marker that declares the runtime installed and validated. */
    private static void writeReadyMarker(File filesDir) throws Exception {
        File marker = new File(filesDir, ".termub-runtime-ready-v2");
        java.io.FileWriter writer = new java.io.FileWriter(marker);
        writer.write("TermUB runtime installed and validated at " + new java.util.Date().toString() + "\n");
        writer.close();
        Logger.logInfo(LOG_TAG, "Ready marker written: " + marker.getAbsolutePath());
    }

    /**
     * Install TermUB shell scripts into $PREFIX/bin/.
     *
     * These scripts provide:
     * - termub-ubuntu: Main entry point that launches Ubuntu via proot-distro
     * - termub-host: Escape command to exit Ubuntu and return to native TermUB shell
     * - termub-shell-wrapper: Default login shell that routes to Ubuntu automatically
     *
     * The termub-shell-wrapper is placed at $PREFIX/bin/termub-shell-wrapper and
     * is prioritized in the login shell selection, so new terminal sessions automatically
     * enter the Ubuntu ARM64 environment.
     *
     * To access the native TermUB shell, users can:
     * - Run 'termub-host' from inside Ubuntu
     * - Use failsafe mode
     */
    private static void installTermUBShellScripts(Context context, File filesDir) throws Exception {
        File binDir = new File(filesDir, "usr/bin");
        binDir.mkdirs();

        // Install termub-ubuntu (main Ubuntu entry point)
        // NOTE: the shebang must be the absolute path to the fork's bash, since /bin/bash
        // does not exist in the Android root filesystem.
        String shebang = "#!" + filesDir.getAbsolutePath() + "/usr/bin/bash\n";
        String ubuntuScript = shebang +
            "# termub-ubuntu - Enter Ubuntu Linux (full userspace)\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            TERMUB_PATHS + "\n" +
            "# Already inside the Ubuntu guest (proot or native chroot)? Run a shell.\n" +
            "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ]; then\n" +
            "  exec /bin/bash --login\n" +
            "fi\n\n" +
            "# Check if Ubuntu rootfs exists\n" +
            "if [ ! -d \"${TERMUB_UROOT}\" ] || [ ! -f \"${TERMUB_UROOT}/etc/os-release\" ]; then\n" +
            "  echo \"TermUB: Ubuntu rootfs not found at ${TERMUB_UROOT}\"\n" +
            "  echo \"TermUB: Falling back to native TermUB shell.\"\n" +
            "  exec \"${TERMUB_PREFIX}/bin/bash\" --login\n" +
            "fi\n\n" +
            "# First-start provisioning: install systemd, dbus, ca-certificates and locales\n" +
            "# into the guest so the environment is a complete Ubuntu userspace. Idempotent\n" +
            "# and resumable - termub-provision writes /etc/termub-provisioned in the guest\n" +
            "# on success and is retried on the next session start until then. Skip with\n" +
            "# TERMUB_SKIP_PROVISION=1.\n" +
            "if [ \"${TERMUB_SKIP_PROVISION:-0}\" != \"1\" ] && [ ! -f \"${TERMUB_UROOT}/etc/termub-provisioned\" ]; then\n" +
            "  echo \"TermUB: Provisioning Ubuntu userspace (systemd, dbus, ca-certificates)...\"\n" +
            "  if [ -x \"${TERMUB_PREFIX}/bin/termub-provision\" ]; then\n" +
            "    \"${TERMUB_PREFIX}/bin/termub-provision\"\n" +
            "  fi\n" +
            "fi\n\n" +
            "# Export Box64 configuration\n" +
            "# NOTE: STRONGMEM and BLEEDING_EDGE are deliberately NOT set: on-device\n" +
            "# testing showed they hang some x86_64 binaries (e.g. Bun-compiled apps)\n" +
            "# under the dynarec. The plain dynarec defaults run everything tested.\n" +
            "export BOX64_DYNAREC=1\n" +
            "export BOX64_DYNAREC_BIGBLOCK=1\n" +
            "export BOX64_DYNAREC_SAFEFLAGS=1\n" +
            "export BOX64_ENV=0\n" +
            "export BOX64_NOBANNER=0\n\n" +
            "# Native mode (systemd as PID 1) needs real root plus kernel features.\n" +
            "# termub-native performs the capability checks, mounts and chroot+systemd\n" +
            "# launch; it exits non-zero with diagnostics when the Android kernel cannot\n" +
            "# support it, and we fall back to proot mode.\n" +
            TERMUB_HAS_ROOT_FN + "\n" +
            "if termub_has_root; then\n" +
            "  if [ -x \"${TERMUB_PREFIX}/bin/termub-native\" ]; then\n" +
            "    \"${TERMUB_PREFIX}/bin/termub-native\"\n" +
            "    native_status=\"$?\"\n" +
            "    if [ \"${TERMUB_FORCE_NATIVE:-0}\" = \"1\" ]; then\n" +
            "      exit \"$native_status\"\n" +
            "    fi\n" +
            "    if [ \"$native_status\" -ne 0 ]; then\n" +
            "      echo \"TermUB: native (systemd) launch unavailable, falling back to proot mode.\"\n" +
            "      echo \"TermUB: run 'termub-syscheck' for systemd/kernel diagnostics.\"\n" +
            "    fi\n" +
            "  fi\n" +
            "fi\n\n" +
            "# Discover the Android SDK wherever it lives: termub-wrap64 locates it\n" +
            "# regardless of the folder's name or location (env vars, any directory\n" +
            "# containing build-tools, local.properties sdk.dir, /sdcard) - see\n" +
            "# termub-wrap64 --print-sdk-roots. The roots are handed to the watcher\n" +
            "# below so a freshly placed SDK gets real-time inotify coverage, not\n" +
            "# just the periodic sweep.\n" +
            "TERMUB_SDK_ROOTS=\"\"\n" +
            "if [ -x \"${TERMUB_PREFIX}/bin/termub-wrap64\" ]; then\n" +
            "  TERMUB_SDK_ROOTS=$(\"${TERMUB_PREFIX}/bin/termub-wrap64\" --print-sdk-roots 2>/dev/null | tr '\\n' ' ')\n" +
            "fi\n\n" +
            "# Refresh the transparent Box64 layer (on the HOST, no proot/ptrace overhead):\n" +
            "# wrap any x86_64 ELF executables under the home tree, /usr/local, /usr/bin,\n" +
            "# the Gradle cache and the discovered SDK roots with ARM64 launchers so they\n" +
            "# run through box64 - including as subprocesses of native ARM64 parents\n" +
            "# (Gradle/JDK aapt2). Runs before the guest starts, so the environment is\n" +
            "# always up to date on entry. (termub-wrap64 rediscovers the SDK itself.)\n" +
            "if [ -x \"${TERMUB_PREFIX}/bin/termub-wrap64\" ] && [ -f \"${TERMUB_UROOT}/etc/os-release\" ]; then\n" +
            "  \"${TERMUB_PREFIX}/bin/termub-wrap64\" >/dev/null 2>&1 || true\n" +
            "fi\n\n" +
            "# Continuous Box64 wrap watcher (termub-wrapd): keeps the transparent\n" +
            "# layer up to date while the session runs. Gradle/AGP re-extracts\n" +
            "# x86_64 tools (aapt2, zipalign) into fresh\n" +
            "# ~/.gradle/caches/<ver>/transforms directories during a build - the\n" +
            "# one-shot wrap above cannot see those. The watcher uses inotify to wrap\n" +
            "# any new x86_64 ELF executable the instant it is written or moved in,\n" +
            "# BEFORE the ARM64 JVM can spawn it, plus a periodic full sweep.\n" +
            "# Discovered SDK roots are passed as CLI args so they are watched in\n" +
            "# real time too (any name, any location). Single-instance (flock),\n" +
            "# backgrounded, logs to the TermUB tmp dir.\n" +
            "if [ -x \"${TERMUB_PREFIX}/bin/termub-wrapd\" ] && [ -f \"${TERMUB_UROOT}/etc/os-release\" ]; then\n" +
            "  # shellcheck disable=SC2086  # intentional word-splitting of SDK root list\n" +
            "  nohup \"${TERMUB_PREFIX}/bin/termub-wrapd\" ${TERMUB_SDK_ROOTS} \\\n" +
            "    >\"${TERMUB_PREFIX}/tmp/termub-wrapd.log\" 2>&1 &\n" +
            "  wrapd_pid=$!\n" +
            "  # Detach from the watcher: if it dies, don't kill the session.\n" +
            "  disown $wrapd_pid 2>/dev/null || true\n" +
            "fi\n\n" +
            "# Create bind sources\n" +
            "mkdir -p \"${TERMUB_HOME}/storage\" \"${TERMUB_PREFIX}/tmp\" \"${TERMUB_PREFIX}/tmp/shm\"\n" +
            "# Source user ~/.bashrc at shell startup. The guest runs bash as a\n" +
            "# login shell, which reads ~/.profile (not ~/.bashrc) - and /root\n" +
            "# inside the guest is bind-mounted from ${TERMUB_HOME}, which has no\n" +
            "# .profile. If the user placed config in .bashrc it silently never ran.\n" +
            "# Create a .profile that sources .bashrc (Ubuntu's default), but only\n" +
            "# if the user has not provided their own .profile/.bash_profile.\n" +
            "if [ -f \"${TERMUB_HOME}/.bashrc\" ] && \\\n" +
            "   [ ! -f \"${TERMUB_HOME}/.profile\" ] && \\\n" +
            "   [ ! -f \"${TERMUB_HOME}/.bash_profile\" ]; then\n" +
            "    cat > \"${TERMUB_HOME}/.profile\" <<'TERMUB_PROFILE_EOF'\n" +
            "# ~/.profile: executed by login shells. Source ~/.bashrc (Ubuntu default).\n" +
            "if [ -n \"$BASH_VERSION\" ] && [ -f \"$HOME/.bashrc\" ]; then\n" +
            "    . \"$HOME/.bashrc\"\n" +
            "fi\n" +
            "TERMUB_PROFILE_EOF\n" +
            "fi\n\n" +
            "# Keep proot temporary files in this app's writable sandbox; the bundled\n" +
            "# proot default points at the upstream com.termux package path.\n" +
            "export PROOT_TMP_DIR=\"${TERMUB_PREFIX}/tmp\"\n\n" +
            "# Launch Ubuntu with the bundled proot binary (no root required). proot-distro\n" +
            "# is also bundled, but it is a Python program and the Termux bootstrap ships no\n" +
            "# python3, so it cannot be used here - proot is the launch path.\n" +
            "# The upstream Termux proot launch script can fail on non-TMUX installs when\n" +
            "# $PREFIX/tmp is not writable (Android 11+ can restrict access to /data/data/com.termux\n" +
            "# paths), yielding a cryptic \"/bin/bash: No such file or directory\" (exit 127).\n" +
            "# If proot is missing or unusable, show a clear error and drop to the native shell.\n" +
            "if [ ! -x \"${PROOT}\" ]; then\n" +
            "  echo \"TermUB: proot binary not found at ${PROOT}\"\n" +
            "  echo \"TermUB: The Ubuntu environment cannot start without it.\"\n" +
            "  echo \"TermUB: Reinstall TermUB, or run 'termub-syscheck' for diagnostics.\"\n" +
            "  echo \"TermUB: Falling back to the native TermUB shell (Ubuntu features unavailable).\"\n" +
            "  exec \"${TERMUB_PREFIX}/bin/bash\" --login\n" +
            "fi\n\n" +
            "# Check if proot actually runs (some Android versions block it)\n" +
            "if ! \"${PROOT}\" --help >/dev/null 2>&1; then\n" +
            "  echo \"TermUB: proot at ${PROOT} is present but not runnable (blocked by Android?).\"\n" +
            "  echo \"TermUB: Falling back to the native TermUB shell (Ubuntu features unavailable).\"\n" +
            "  exec \"${TERMUB_PREFIX}/bin/bash\" --login\n" +
            "fi\n\n" +
            "# Launch Ubuntu via proot (no root required): complete Linux userspace with\n" +
            "# /proc, /sys, /dev, /dev/pts, tmpfs-style /dev/shm, /run, /sdcard, storage,\n" +
            "# DNS and Box64 all bound in.\n" +
            "exec \"${PROOT}\" \\\n" +
            "  --link2symlink --kill-on-exit --root-id --cwd=/root \\\n" +
            "  -b /dev -b /proc -b /sys \\\n" +
            "  -b \"${TERMUB_HOME}:/root\" \\\n" +
            "  -b \"${TERMUB_HOME}/storage:/mnt/storage\" \\\n" +
            "  -b \"/storage/emulated/0:/sdcard\" \\\n" +
            "  -b \"${TERMUB_PREFIX}/tmp:/tmp\" \\\n" +
            "  -b \"${TERMUB_PREFIX}/tmp/shm:/dev/shm\" \\\n" +
            "  -b \"${BOX64}:/usr/local/bin/box64\" \\\n" +
            // Bind the host resolv.conf into the guest so DNS keeps working inside
            // Ubuntu. The guest rootfs ships an empty /etc/resolv.conf; without
            // real nameservers every name lookup fails and the terminal appears
            // to have no network at all. Binding (instead of only writing the file
            // once at install time) keeps DNS correct across network/VPN changes.
            "  -b \"${TERMUB_PREFIX}/etc/resolv.conf:/etc/resolv.conf\" \\\n" +
            "  -r \"${TERMUB_UROOT}\" \\\n" +
            "  /usr/bin/env -i HOME=/root USER=root TERM=\"${TERM:-xterm-256color}\" \\\n" +
            "  LANG=en_US.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \\\n" +
            "  BOX64_LD_LIBRARY_PATH=/lib/x86_64-linux-gnu:/usr/lib/x86_64-linux-gnu:/lib64:/usr/lib64 \\\n" +
            "  BOX64_DYNAREC=1 BOX64_DYNAREC_BIGBLOCK=1 BOX64_DYNAREC_SAFEFLAGS=1 \\\n" +
            "  /bin/bash --login\n";

        writeScriptToFile(new File(binDir, "termub-ubuntu"), ubuntuScript);

        // Install termub-native (real chroot + systemd as PID 1, requires root)
        String nativeScript = shebang +
            "# termub-native - Launch Ubuntu as a real chroot with systemd as PID 1.\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "# Only possible when TermUB has real root (su) AND the Android kernel\n" +
            "# exposes the features systemd needs: mountable /proc /sys /dev, a cgroup\n" +
            "# filesystem, and PID namespaces (unshare). When any piece is missing this\n" +
            "# prints a diagnostic and exits non-zero so termub-ubuntu falls back to\n" +
            "# proot mode.\n\n" +
            TERMUB_PATHS + "\n" +
            TERMUB_HAS_ROOT_FN + "\n" +
            "# Re-exec as root when possible (Magisk/KernelSU su).\n" +
            "if [ \"$(id -u)\" != \"0\" ]; then\n" +
            "  if termub_has_root; then\n" +
            "    for p in /system/bin/su /system/xbin/su /sbin/su /vendor/bin/su; do\n" +
            "      if [ -x \"$p\" ]; then\n" +
            "        exec \"$p\" -c \"PREFIX='${TERMUB_PREFIX}' HOME='${TERMUB_HOME}' TERM='${TERM:-xterm-256color}' '$0' '$@'\"\n" +
            "      fi\n" +
            "    done\n" +
            "  fi\n" +
            "  echo \"termub-native: root access required but no Android su was found.\"\n" +
            "  echo \"termub-native: systemd needs real root; TermUB will use proot mode instead.\"\n" +
            "  exit 1\n" +
            "fi\n\n" +
            "# ---- Kernel feature diagnostics (each failure explains why systemd cannot run) ----\n" +
            "if [ ! -d \"${TERMUB_UROOT}\" ] || [ ! -f \"${TERMUB_UROOT}/etc/os-release\" ]; then\n" +
            "  echo \"termub-native: Ubuntu rootfs missing at ${TERMUB_UROOT}\"\n" +
            "  exit 1\n" +
            "fi\n\n" +
            "if [ ! -d /sys/fs/cgroup ]; then\n" +
            "  echo \"termub-native: /sys/fs/cgroup not present - kernel cgroups unavailable.\"\n" +
            "  exit 1\n" +
            "fi\n\n" +
            "if ! unshare --pid --fork true 2>/dev/null; then\n" +
            "  echo \"termub-native: PID namespace creation (unshare) not permitted by this kernel.\"\n" +
            "  echo \"termub-native: systemd must be PID 1 in its own namespace; it cannot run otherwise.\"\n" +
            "  exit 1\n" +
            "fi\n\n" +
            "# ---- Mount the guest filesystems (idempotent, real mounts - requires root) ----\n" +
            "UROOT=\"${TERMUB_UROOT}\"\n" +
            "mount_guest() {\n" +
            "  local spec=\"$1\" target=\"$2\"\n" +
            "  [ -e \"$target\" ] || mkdir -p \"$target\"\n" +
            "  mountpoint -q \"$target\" 2>/dev/null && return 0\n" +
            "  mount $spec \"$target\" 2>/dev/null || { echo \"termub-native: failed to mount $spec on $target\"; return 1; }\n" +
            "}\n" +
            "mount_guest -t proc proc \"${UROOT}/proc\" || exit 1\n" +
            "mount_guest -t sysfs sysfs \"${UROOT}/sys\" || exit 1\n" +
            "mount_guest --bind /dev \"${UROOT}/dev\" || true\n" +
            "mount_guest -t devpts devpts \"${UROOT}/dev/pts\" || true\n" +
            "mount_guest -t tmpfs tmpfs \"${UROOT}/dev/shm\" || true\n" +
            "mount_guest -t tmpfs tmpfs \"${UROOT}/run\" || true\n" +
            "mount_guest --bind /storage/emulated/0 \"${UROOT}/sdcard\" || true\n" +
            "mount_guest --bind \"${TERMUB_PREFIX}/etc/resolv.conf\" \"${UROOT}/etc/resolv.conf\" || true\n" +
            "mount_guest --bind \"${BOX64}\" \"${UROOT}/usr/local/bin/box64\" || true\n" +
            "# cgroup v2 preferred, else bind the existing v1 hierarchy\n" +
            "if [ -f /sys/fs/cgroup/cgroup.controllers ]; then\n" +
            "  mount_guest -t cgroup2 cgroup2 \"${UROOT}/sys/fs/cgroup\" || true\n" +
            "else\n" +
            "  mount_guest --bind /sys/fs/cgroup \"${UROOT}/sys/fs/cgroup\" || true\n" +
            "fi\n\n" +
            "# ---- Launch systemd as PID 1 inside a new PID+mount namespace ----\n" +
            "if [ -x \"${UROOT}/usr/lib/systemd/systemd\" ]; then\n" +
            "  echo \"TermUB: starting systemd as PID 1 (native mode)...\"\n" +
            "  mkdir -p \"${UROOT}/run\" \"${UROOT}/run/lock\"\n" +
            "  # --mount-proc needs util-linux unshare; toybox unshare lacks it. systemd\n" +
            "  # mounts /proc itself when running as PID 1 in a container.\n" +
            "  if unshare --mount --pid --fork --mount-proc true 2>/dev/null; then\n" +
            "    exec unshare --mount --pid --fork --mount-proc \\\n" +
            "      chroot \"${UROOT}\" /usr/lib/systemd/systemd --system\n" +
            "  else\n" +
            "    exec unshare --mount --pid --fork \\\n" +
            "      chroot \"${UROOT}\" /usr/lib/systemd/systemd --system\n" +
            "  fi\n" +
            "fi\n\n" +
            "# systemd not installed yet (provisioning pending): plain chroot shell.\n" +
            "echo \"TermUB: systemd not found in the guest (run 'termub-ubuntu' to provision).\"\n" +
            "echo \"TermUB: starting Ubuntu in a plain chroot shell.\"\n" +
            "exec chroot \"${UROOT}\" /bin/bash --login\n";

        writeScriptToFile(new File(binDir, "termub-native"), nativeScript);

        // Install termub-syscheck (runtime + systemd capability diagnostics)
        writeScriptToFile(new File(binDir, "termub-syscheck"), shebang + TERMUB_SYSCHECK_BODY);

        // Install termub-provision (first-start Ubuntu userspace provisioning)
        writeScriptToFile(new File(binDir, "termub-provision"), shebang + TERMUB_PROVISION_BODY);

        // Install termub-wrap64 (transparent Box64 execution layer; the guest copy
        // in /usr/local/bin does the actual wrapping)
        writeScriptToFile(new File(binDir, "termub-wrap64"), shebang + TERMUB_WRAP64_BODY);

        // Install termub-host (escape to native TermUB shell)
        //
        // When run from inside the Ubuntu proot guest it cannot exec a host binary
        // (proot ptrace-wraps the whole process tree, and the host paths do not
        // exist inside the fake root), so it writes a marker file into the bound
        // home (/root inside the guest == $HOME on the host) and exits. The login
        // shell wrapper (termub-shell-wrapper) then picks up the marker and drops
        // the user into the native TermUB shell.
        String hostScript = shebang +
            "# termub-host - Exit Ubuntu to native TermUB shell\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "if [ \"${1:-}\" = \"help\" ] || [ \"${1:-}\" = \"--help\" ] || [ \"${1:-}\" = \"-h\" ]; then\n" +
            "  echo \"termub-host - Exit Ubuntu to native TermUB shell\"\n" +
            "  echo \"\"\n" +
            "  echo \"Usage: termub-host\"\n" +
            "  echo \"  termub-host    Exit Ubuntu and return to TermUB shell\"\n" +
            "  echo \"\"\n" +
            "  echo \"From the native TermUB shell, re-enter Ubuntu with: termub-ubuntu\"\n" +
            "  exit 0\n" +
            "fi\n\n" +
            "TERMUB_PREFIX=\"${PREFIX:-/data/data/com.qali.termub/files/usr}\"\n" +
            "TERMUB_APP_DIR=\"${TERMUB_PREFIX%/files/usr}\"\n" +
            "TERMUB_HOME=\"${TERMUB_APP_DIR}/files/home\"\n\n" +
            "# Inside the Ubuntu proot guest: uid is 0 and /etc/os-release is the guest's.\n" +
            "# Write the marker into the bound home (/root == host \\$HOME) and exit.\n" +
            "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ]; then\n" +
            "  echo \"Exiting Ubuntu...\"\n" +
            "  if touch /root/.termub-host 2>/dev/null; then\n" +
            "    exit 0\n" +
            "  fi\n" +
            "fi\n\n" +
            "# Not inside proot (or marker failed): just start a regular TermUB shell.\n" +
            "exec \"${TERMUB_PREFIX}/bin/bash\" --login\n";

        writeScriptToFile(new File(binDir, "termub-host"), hostScript);

        // Install termub-storage (grant Android storage access)
        String storageScript = shebang +
            "# termub-storage - Grant Android storage access to TermUB\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "if [ \"${1:-}\" = \"help\" ] || [ \"${1:-}\" = \"--help\" ] || [ \"${1:-}\" = \"-h\" ]; then\n" +
            "  echo \"termub-storage - Grant Android storage access to TermUB\"\n" +
            "  echo \"\"\n" +
            "  echo \"Usage: termub-storage\"\n" +
            "  echo \"  termub-storage    Ask TermUB for the storage permission\"\n" +
            "  echo \"\"\n" +
            "  echo \"Grant the permission dialog to access Android shared storage.\"\n" +
            "  echo \"Symlinks are then created at ~/storage (shared, downloads, dcim, ...).\"\n" +
            "  echo \"Inside Ubuntu, shared storage is mounted at /sdcard.\"\n" +
            "  exit 0\n" +
            "fi\n\n" +
            "TERMUB_PREFIX=\"${PREFIX:-/data/data/com.qali.termub/files/usr}\"\n" +
            "TERMUB_APP_DIR=\"${TERMUB_PREFIX%/files/usr}\"\n" +
            "TERMUB_HOME=\"${TERMUB_APP_DIR}/files/home\"\n\n" +
            "# When run from inside Ubuntu, delegate to the host shell: write the marker\n" +
            "# that termub-shell-wrapper picks up when the proot session exits, then leave.\n" +
            "if [ -f /etc/os-release ] && [ \"$(id -u 2>/dev/null)\" = \"0\" ]; then\n" +
            "  if touch /root/.termub-storage 2>/dev/null; then\n" +
            "    echo \"Requesting the storage permission from the TermUB host shell...\"\n" +
            "    echo \"Leaving Ubuntu to show the permission dialog; return with 'termub-ubuntu'.\"\n" +
            "    exit 0\n" +
            "  fi\n" +
            "fi\n\n" +
            "echo \"Requesting Android storage permission...\"\n" +
            "ACTION=\"com.qali.termub.app.request_storage_permissions\"\n\n" +
            "status=1\n" +
            "# Preferred: go through the app's own am socket server (termux-am).\n" +
            "if [ -x \"${TERMUB_PREFIX}/bin/termux-am\" ] && [ \"${TERMUX_APP__AM_SOCKET_SERVER_ENABLED:-false}\" = \"true\" ]; then\n" +
            "  if \"${TERMUB_PREFIX}/bin/termux-am\" broadcast --action \"$ACTION\" >/dev/null 2>&1; then\n" +
            "    status=0\n" +
            "  fi\n" +
            "fi\n\n" +
            "# Fallback: system am binary. --user 0 is required when called from an app uid.\n" +
            "if [ \"$status\" != 0 ] && [ -x /system/bin/am ]; then\n" +
            "  if /system/bin/am broadcast --user 0 -a \"$ACTION\" >/dev/null 2>&1; then\n" +
            "    status=0\n" +
            "  fi\n" +
            "fi\n\n" +
            "if [ \"$status\" != 0 ]; then\n" +
            "  echo \"Failed to ask the TermUB app for the storage permission.\"\n" +
            "  echo \"Make sure the TermUB terminal is open and visible, then try again.\"\n" +
            "  exit 1\n" +
            "fi\n\n" +
            "echo \"A permission dialog should appear in the TermUB app. Grant it to\"\n" +
            "echo \"access Android shared storage. Symlinks are created automatically\"\n" +
            "echo \"at: ${TERMUB_HOME}/storage (shared, downloads, dcim, pictures, ...).\"\n" +
            "echo \"Inside Ubuntu, shared storage is mounted at /sdcard.\"\n";

        writeScriptToFile(new File(binDir, "termub-storage"), storageScript);

        // Install termub-shell-wrapper (default login shell that routes to Ubuntu)
        //
        // termub-ubuntu is RUN (not exec'd) so that when the proot session ends
        // (either by 'exit' or by the marker written by termub-host/termub-storage
        // from inside the guest) the wrapper can act on it: drop into the native
        // TermUB shell when requested. A plain 'exit' from Ubuntu still closes the
        // session like before.
        String wrapperScript = shebang +
            "# termub-shell-wrapper - Default login shell for TermUB\n" +
            "# Automatically enters Ubuntu ARM64 environment\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "export TERMUB_DEFAULT_SESSION=\"ubuntu\"\n" +
            "export TERMUB_HOST_SHELL=\"${PREFIX:-/data/data/com.qali.termub/files/usr}/bin/bash\"\n" +
            "TERMUB_PREFIX=\"${PREFIX:-/data/data/com.qali.termub/files/usr}\"\n" +
            "TERMUB_APP_DIR=\"${TERMUB_PREFIX%/files/usr}\"\n" +
            "TERMUB_HOME=\"${TERMUB_APP_DIR}/files/home\"\n\n" +
            "# Shell startup: source the user's ~/.bashrc so aliases/functions/exports\n" +
            "# are applied every session. A login shell reads ~/.profile, not\n" +
            "# ~/.bashrc - so, mirroring Ubuntu's default, create a ~/.profile that\n" +
            "# sources it (only if the user has no .profile/.bash_profile of their own).\n" +
            "if [ -f \"${TERMUB_HOME}/.bashrc\" ] && \\\n" +
            "   [ ! -f \"${TERMUB_HOME}/.profile\" ] && \\\n" +
            "   [ ! -f \"${TERMUB_HOME}/.bash_profile\" ]; then\n" +
            "    cat > \"${TERMUB_HOME}/.profile\" <<'TERMUB_PROFILE_EOF'\n" +
            "# ~/.profile: executed by login shells. Source ~/.bashrc (Ubuntu default).\n" +
            "if [ -n \"$BASH_VERSION\" ] && [ -f \"$HOME/.bashrc\" ]; then\n" +
            "    . \"$HOME/.bashrc\"\n" +
            "fi\n" +
            "TERMUB_PROFILE_EOF\n" +
            "fi\n\n" +
            "# If bash was invoked with arguments, execute them directly\n" +
            "if [ \"$1\" = \"-c\" ] || [ \"$#\" -gt 0 ]; then\n" +
            "  exec \"${TERMUB_PREFIX}/bin/bash\" \"$@\"\n" +
            "fi\n\n" +
            "# Try termub-ubuntu entry point\n" +
            "TERMUB_UBUNTU=\"${TERMUB_PREFIX}/bin/termub-ubuntu\"\n" +
            "if [ -x \"${TERMUB_UBUNTU}\" ]; then\n" +
            "  # Run it, not exec: act on how the Ubuntu session ended.\n" +
            "  \"${TERMUB_UBUNTU}\"\n" +
            "  status=\"$?\"\n\n" +
            "  # termub-storage was requested from inside Ubuntu: run it now (shows\n" +
            "  # the storage permission dialog) and then drop into the native shell.\n" +
            "  if [ -f \"${TERMUB_HOME}/.termub-storage\" ]; then\n" +
            "    rm -f \"${TERMUB_HOME}/.termub-storage\"\n" +
            "    if [ -x \"${TERMUB_PREFIX}/bin/termub-storage\" ]; then\n" +
            "      \"${TERMUB_PREFIX}/bin/termub-storage\"\n" +
            "    fi\n" +
            "    exec \"${TERMUB_PREFIX}/bin/bash\" --login\n" +
            "  fi\n\n" +
            "  # termub-host was requested from inside Ubuntu: drop into native shell.\n" +
            "  if [ -f \"${TERMUB_HOME}/.termub-host\" ]; then\n" +
            "    rm -f \"${TERMUB_HOME}/.termub-host\"\n" +
            "    exec \"${TERMUB_PREFIX}/bin/bash\" --login\n" +
            "  fi\n\n" +
            "  # Plain 'exit' from Ubuntu: close the session like before.\n" +
            "  exit \"$status\"\n" +
            "fi\n\n" +
            "# Fallback to native shell\n" +
            "exec \"${TERMUB_PREFIX}/bin/bash\" --login\n";

        writeScriptToFile(new File(binDir, "termub-shell-wrapper"), wrapperScript);

        Logger.logInfo(LOG_TAG, "TermUB shell scripts installed to " + binDir.getAbsolutePath());
    }

    /**
     * Install TermUB shell scripts into the Ubuntu guest rootfs so they are
     * available inside the proot environment (guest PATH includes /usr/local/bin):
     *
     * - termub-host: writes the /root/.termub-host marker (root == the bound host
     *   home) and exits, so termub-shell-wrapper drops the user into the native
     *   TermUB shell.
     * - termub-storage: if /sdcard is not writable yet, writes the
     *   /root/.termub-storage marker and exits, so termub-shell-wrapper runs the
     *   host termub-storage (which shows the Android storage permission dialog).
     *
     * The guest copies use the guest's own /bin/bash shebang (the fork's bash path
     * does not exist inside the fake root).
     */
    private static void installTermUBGuestScripts(Context context, File filesDir) throws Exception {
        File ubuntuRoot = new File(filesDir, "ubuntu-root");
        if (!ubuntuRoot.isDirectory()) return;

        File guestBinDir = new File(ubuntuRoot, "usr/local/bin");
        guestBinDir.mkdirs();

        String guestHostScript = "#!/bin/bash\n" +
            "# termub-host - Exit Ubuntu to native TermUB shell (guest copy)\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "if [ \"${1:-}\" = \"help\" ] || [ \"${1:-}\" = \"--help\" ] || [ \"${1:-}\" = \"-h\" ]; then\n" +
            "  echo \"termub-host - Exit Ubuntu to native TermUB shell\"\n" +
            "  echo \"\"\n" +
            "  echo \"Usage: termub-host\"\n" +
            "  echo \"  termub-host    Exit Ubuntu and return to TermUB shell\"\n" +
            "  echo \"\"\n" +
            "  echo \"From the native TermUB shell, re-enter Ubuntu with: termub-ubuntu\"\n" +
            "  exit 0\n" +
            "fi\n\n" +
            "# We are inside the Ubuntu proot guest (/root is the bound host home).\n" +
            "echo \"Exiting Ubuntu...\"\n" +
            "touch /root/.termub-host 2>/dev/null\n" +
            "exit 0\n";
        writeScriptToFile(new File(guestBinDir, "termub-host"), guestHostScript);

        String guestStorageScript = "#!/bin/bash\n" +
            "# termub-storage - Grant Android storage access to TermUB (guest copy)\n" +
            "# Copyright (c) TermUB Contributors - MIT License\n\n" +
            "if [ \"${1:-}\" = \"help\" ] || [ \"${1:-}\" = \"--help\" ] || [ \"${1:-}\" = \"-h\" ]; then\n" +
            "  echo \"termub-storage - Grant Android storage access to TermUB\"\n" +
            "  echo \"\"\n" +
            "  echo \"Android shared storage is mounted at /sdcard.\"\n" +
            "  echo \"If /sdcard is not writable yet, this command exits Ubuntu, shows\"\n" +
            "  echo \"the storage permission dialog in the TermUB app, and returns\"\n" +
            "  echo \"you to the native TermUB shell. Re-enter Ubuntu with 'termub-ubuntu'.\"\n" +
            "  exit 0\n" +
            "fi\n\n" +
            "# Already writable? /sdcard/Android is created by the system on every\n" +
            "# device, so require it: if the proot bind failed, /sdcard is an empty\n" +
            "# rootfs directory and the write test would give a false positive.\n" +
            "if [ -d /sdcard/Android ] && touch /sdcard/.termub-storage-test 2>/dev/null; then\n" +
            "  rm -f /sdcard/.termub-storage-test\n" +
            "  echo \"Storage is already accessible. Android shared storage is mounted at /sdcard.\"\n" +
            "  exit 0\n" +
            "fi\n\n" +
            "# Ask the host shell to request the permission for us.\n" +
            "echo \"Storage permission not granted yet.\"\n" +
            "echo \"Exiting Ubuntu to request it from the TermUB app...\"\n" +
            "touch /root/.termub-storage 2>/dev/null\n" +
            "exit 0\n";
        writeScriptToFile(new File(guestBinDir, "termub-storage"), guestStorageScript);

        // Guest copies of termub-provision, termub-syscheck and termub-wrap64: the
        // shared bodies are context-aware (they detect being inside the guest), so only
        // the shebang differs. The guest shebang is /bin/bash (the fork's bash path does
        // not exist inside the fake root). termub-provision must exist in the guest
        // BEFORE the first provision run, since the host launcher executes
        // /usr/local/bin/termub-provision inside proot to do the apt work.
        String guestShebang = "#!/bin/bash\n";
        writeScriptToFile(new File(guestBinDir, "termub-provision"), guestShebang + TERMUB_PROVISION_BODY);
        writeScriptToFile(new File(guestBinDir, "termub-syscheck"), guestShebang + TERMUB_SYSCHECK_BODY);
        writeScriptToFile(new File(guestBinDir, "termub-wrap64"), guestShebang + TERMUB_WRAP64_BODY);

        // The ARM64 launcher and scanner used by termub-wrap64 (launcher replaces
        // each x86_64 binary; the scanner finds them with raw syscalls so scans stay
        // fast even under proot). They must live at the exact paths the wrap tool
        // expects.
        File guestLibexecDir = new File(ubuntuRoot, "usr/local/libexec");
        guestLibexecDir.mkdirs();
        try {
            extractAsset(context, TERMUB_BOX64_DIR + "/termub-x86_64-launcher",
                new File(guestLibexecDir, "termub-x86_64-launcher"));
            setExecutable(new File(guestLibexecDir, "termub-x86_64-launcher"));
            extractAsset(context, TERMUB_BOX64_DIR + "/termub-scan64",
                new File(guestLibexecDir, "termub-scan64"));
            setExecutable(new File(guestLibexecDir, "termub-scan64"));
            extractAsset(context, TERMUB_BOX64_DIR + "/termub-wrapd",
                new File(guestLibexecDir, "termub-wrapd"));
            setExecutable(new File(guestLibexecDir, "termub-wrapd"));
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Box64 launcher/scanner/watcher installation failed (non-fatal): " + e.getMessage());
        }

        // The Box64 layer is refreshed on the HOST side by termub-ubuntu before
        // entering the guest (no proot/ptrace overhead, so it is fast enough to run
        // at every session start). Remove the old guest login hook if present.
        try {
            new File(ubuntuRoot, "etc/profile.d/termub-box64.sh").delete();
        } catch (Exception ignored) {
        }

        Logger.logInfo(LOG_TAG, "TermUB guest scripts installed to " + guestBinDir.getAbsolutePath());
    }

    /**
     * Install the ADB bridge guest client as ${TERMUB_UROOT}/usr/bin/adb so
     * programs inside the Ubuntu/PRoot guest use the normal adb interface
     * (adb devices/shell/push/install/...). The server side runs in the app
     * process (TermubAdbBridge) and is reached over the shared loopback, so
     * the guest only needs the binary. Idempotent: re-extracted on every app
     * start like the other TermUB runtime files. Non-fatal on failure: the
     * guest then simply has no adb command, like a device without
     * platform-tools.
     */
    private static void installTermUBAdbClient(Context context, File filesDir) {
        File ubuntuRoot = new File(filesDir, "ubuntu-root");
        if (!ubuntuRoot.isDirectory()) {
            Logger.logDebug(LOG_TAG, "ADB client install skipped: no Ubuntu rootfs yet");
            return;
        }
        try {
            File adbBin = new File(ubuntuRoot, "usr/bin/adb");
            adbBin.getParentFile().mkdirs();
            extractAsset(context, TERMUB_ADB_DIR + "/adb", adbBin);
            setExecutable(adbBin);
            Logger.logInfo(LOG_TAG, "ADB guest client installed to " + adbBin.getAbsolutePath());
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "ADB guest client not installed: " + e.getMessage());
        }
    }

    /**
     * Rewrite the shebang line of bootstrap shell scripts that point at the official
     * "com.termux" prefix. The bootstrap packages are built for com.termux, so 90+
     * scripts in $PREFIX/bin (am, termux-am, termux-setup-storage, apt helpers, ...)
     * start with "#!/data/data/com.termux/files/usr/bin/{bash,sh}", which cannot be
     * executed by a fork with a different package name ("Permission denied" from the
     * kernel when it tries to open the interpreter). Point them at this fork's own
     * bash/sh instead. Non-fatal and idempotent.
     */
    private static void fixBootstrapShebangs(File filesDir) {
        File binDir = new File(filesDir, "usr/bin");
        File[] scripts = binDir.listFiles();
        if (scripts == null) return;

        String oldBashShebang = "#!/data/data/com.termux/files/usr/bin/bash";
        String oldShShebang = "#!/data/data/com.termux/files/usr/bin/sh";
        String newBashShebang = "#!" + new File(binDir, "bash").getAbsolutePath();
        String newShShebang = "#!" + new File(binDir, "sh").getAbsolutePath();

        int fixed = 0;
        for (File script : scripts) {
            if (!script.isFile()) continue;
            try {
                String content = new String(java.nio.file.Files.readAllBytes(script.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
                // Replace the whole first line (NOT in-place byte patching): the fork's
                // shebang is longer than the com.termux one, so overwriting in place would
                // clobber the start of the second line and corrupt every script.
                String replacement = null;
                if (content.startsWith(oldBashShebang + "\n"))
                    replacement = newBashShebang + content.substring(oldBashShebang.length());
                else if (content.startsWith(oldBashShebang + "\r\n"))
                    replacement = newBashShebang + "\n" + content.substring(oldBashShebang.length() + 2);
                else if (content.startsWith(oldShShebang + "\n"))
                    replacement = newShShebang + content.substring(oldShShebang.length());
                else if (content.startsWith(oldShShebang + "\r\n"))
                    replacement = newShShebang + "\n" + content.substring(oldShShebang.length() + 2);

                if (replacement == null) continue;
                // Writing to the existing file preserves its permissions.
                java.nio.file.Files.write(script.toPath(),
                    replacement.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fixed++;
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Failed to fix shebang of " + script.getName() + ": " + e.getMessage());
            }
        }
        if (fixed > 0)
            Logger.logInfo(LOG_TAG, "Fixed " + fixed + " bootstrap script shebangs to the fork prefix");
    }

    /**
     * Write a script to a file and set it executable.
     */
    private static void writeScriptToFile(File file, String content) throws Exception {
        java.io.FileWriter writer = new java.io.FileWriter(file);
        writer.write(content);
        writer.close();
        file.setExecutable(true, false);
        file.setReadable(true, false);
    }

    /**
     * Setup the ELF architecture detection wrapper.
     * This creates a shell script that transparently routes x86_64 binaries through Box64.
     */
    private static void setupElfWrapper(File filesDir) throws Exception {
        File wrapperScript = new File(filesDir, "usr/bin/termub-exec");
        wrapperScript.getParentFile().mkdirs();

        String wrapperContent = "#!" + filesDir.getAbsolutePath() + "/usr/bin/bash\n" +
            "# TermUB ELF Architecture Detection Wrapper\n" +
            "# Automatically routes x86_64 binaries through Box64\n" +
            "TERMUB_PREFIX=\"" + filesDir.getParent() + "/files/usr\"\n" +
            "BOX64=\"${TERMUB_PREFIX}/bin/box64\"\n" +
            "\n" +
            "if [ -z \"$1\" ]; then\n" +
            "  echo \"Usage: termub-exec <program> [args...]\"\n" +
            "  exit 1\n" +
            "fi\n" +
            "\n" +
            "# Check ELF magic and architecture\n" +
            "MAGIC=$(xxd -l 4 -p \"$1\" 2>/dev/null || head -c 4 \"$1\" 2>/dev/null | od -A n -t x1 | tr -d ' ')\n" +
            "if [ \"$MAGIC\" = \"7f454c46\" ]; then\n" +
            "  ELF_CLASS=$(xxd -s 4 -l 1 -p \"$1\" 2>/dev/null)\n" +
            "  if [ \"$ELF_CLASS\" = \"02\" ]; then\n" +
            "    ELF_MACHINE=$(xxd -s 18 -l 2 -e \"$1\" 2>/dev/null | awk '{print $2}')\n" +
            "    if [ \"$ELF_MACHINE\" = \"b7\" ]; then\n" +
            "      exec \"$1\" \"$@\"\n" +
            "    elif [ \"$ELF_MACHINE\" = \"3e\" ]; then\n" +
            "      if [ -x \"$BOX64\" ]; then\n" +
            "        exec \"$BOX64\" \"$1\" \"$@\"\n" +
            "      fi\n" +
            "    fi\n" +
            "  fi\n" +
            "fi\n" +
            "exec \"$1\" \"$@\"\n";

        java.io.FileWriter writer = new java.io.FileWriter(wrapperScript);
        writer.write(wrapperContent);
        writer.close();
        wrapperScript.setExecutable(true, false);
    }

}
