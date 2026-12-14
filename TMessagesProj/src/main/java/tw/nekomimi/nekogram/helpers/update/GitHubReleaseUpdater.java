package tw.nekomimi.nekogram.helpers.update;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import tw.nekomimi.nekogram.helpers.remote.UpdateHelper;

/**
 * Optional updater from the GitHub releases of {@link BuildConfig#GITHUB_UPDATE_REPO}: reads the manifest of the
 * latest release, downloads the APK for this device, verifies it against the digest from the manifest, the installed
 * package name, version code and signing certificates, and installs it with {@link PackageInstaller}.
 * <p>
 * Only github.com release download URLs are used, never the REST API: anonymous API requests are limited to 60 an
 * hour per IP address, which a shared VPN or NAT exit exhausts on its own.
 * <p>
 * Disabled (and the Telegram channel updater used instead) unless the build sets GITHUB_UPDATE_REPO, see
 * docs/github-release-updater.md.
 */
public final class GitHubReleaseUpdater {

    static final String ACTION_INSTALL_STATUS = "tw.nekomimi.nekogram.helpers.update.INSTALL_STATUS";

    private static final long AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final long RETRY_AFTER_FAILURE_MS = 60L * 60 * 1000;
    private static final long ORPHAN_SESSION_MS = 15L * 60 * 1000;
    private static final String PREFS = "github_release_updater";
    private static final String KEY_AUTO_CHECK = "auto_check";
    private static final String KEY_LAST_CHECK = "last_check_ms";
    private static final String KEY_SESSION_ID = "session_id";
    private static final String KEY_SESSION_PHASE = "session_phase";
    private static final String KEY_SESSION_TIME = "session_time_ms";
    private static final String KEY_AVAILABLE_TAG = "available_tag";
    private static final String KEY_AVAILABLE_CODE = "available_code";
    private static final String DIR = "github_update";
    private static final int MAX_JSON_BYTES = 256 * 1024;
    /** The automatic check never waits longer than this for a rate limit to reset. */
    private static final long MAX_RATE_LIMIT_WAIT_MS = AUTO_CHECK_INTERVAL_MS;
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;

    /**
     * Install pipeline state, main thread only.
     */
    private enum Phase {
        IDLE,
        /** Downloading, verifying or writing the session; cancellable until the commit. */
        DOWNLOADING,
        /** Committed to the installer, no confirmation requested (yet). */
        INSTALLING,
        /** The installer asked for a confirmation, {@link #pendingConfirm} holds its intent. */
        AWAITING_USER
    }

    private static final int PERSISTED_COMMITTED = 1;
    private static final int PERSISTED_AWAITING_USER = 2;
    private static final int PERSISTED_STAGING = 3;

    /** The automatic check: offers a newer release in a dialog, only in the foreground. */
    private static final int MODE_AUTO = 0;
    /** A manual check: reports the result, offers a newer release in a dialog. */
    private static final int MODE_MANUAL = 1;
    /** A check from the settings row: like {@link #MODE_MANUAL}, the download shows its progress in the row. */
    private static final int MODE_SETTINGS = 2;
    /** A tap on the settings row that shows a known update: installs a newer release right away. */
    private static final int MODE_SETTINGS_INSTALL = 3;

    /**
     * Notified on the main thread whenever the state shown by the settings row changes.
     */
    public interface StateListener {
        void onUpdaterStateChanged();
    }

    private static final GitHubReleaseUpdater INSTANCE = new GitHubReleaseUpdater();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "GitHubReleaseUpdater");
        t.setDaemon(true);
        return t;
    });

    // Main thread only.
    private Phase phase = Phase.IDLE;
    private boolean checking;
    // A manual check that arrived while an automatic one was running: the running check reports its result.
    private boolean manualCheckWaiting;
    private boolean restored;
    private Release pendingPermissionRelease;
    private Intent pendingConfirm;
    private boolean launchConfirmOnResume;
    private WeakReference<LaunchActivity> lastActivity = new WeakReference<>(null);
    private Download currentDownload;
    private boolean pendingPermissionInline;
    private final ArrayList<StateListener> listeners = new ArrayList<>();
    // Shown by the settings row.
    private String downloadTag;
    private int downloadPercent = -1;
    private String lastError;
    private boolean lastCheckLatest;
    // The release the row last displayed, and the one it displayed when it was tapped: a tap installs right away
    // only if the check finds that same release.
    private String shownTag;
    private long shownCode;
    // Taken when the row is touched and confirmed when that touch ends as a tap; dropped if the row shows something
    // else in between or before the click arrives, and while a newer touch is still in progress.
    private boolean touchPending;
    private boolean touchValid;
    private String touchTag;
    private long touchCode;
    private String advertisedTag;
    private long advertisedCode;

    // Guarded by this; the persisted copy lets a new process recognise the installer callbacks.
    private int activeSessionId = -1;

    private GitHubReleaseUpdater() {
    }

    public static GitHubReleaseUpdater getInstance() {
        return INSTANCE;
    }

    public static boolean isEnabled() {
        return !BuildConfig.DEBUG && GitHubReleaseLogic.isValidRepo(BuildConfig.GITHUB_UPDATE_REPO);
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isAutoCheckEnabled() {
        return prefs().getBoolean(KEY_AUTO_CHECK, true);
    }

    public static void setAutoCheckEnabled(boolean enabled) {
        prefs().edit().putBoolean(KEY_AUTO_CHECK, enabled).apply();
    }

    /**
     * Label of the settings item that toggles the automatic check.
     */
    public static String getAutoCheckToggleLabel() {
        return getString(R.string.GitHubUpdateAutoCheck) + " - " + getString(isAutoCheckEnabled() ? R.string.GitHubUpdateOn : R.string.GitHubUpdateOff);
    }

    private static String installedLabel() {
        return TextUtils.isEmpty(BuildConfig.GITHUB_RELEASE_TAG) ? BuildConfig.VERSION_NAME : BuildConfig.GITHUB_RELEASE_TAG;
    }

    // region Settings row

    public void addStateListener(StateListener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeStateListener(StateListener listener) {
        listeners.remove(listener);
    }

    private void notifyState() {
        for (StateListener listener : new ArrayList<>(listeners)) {
            listener.onUpdaterStateChanged();
        }
    }

    /**
     * Tag of the newer release found by the last check, kept across restarts until it is installed or a check no
     * longer reports it; null if there is none.
     */
    private static String getAvailableTag() {
        SharedPreferences prefs = prefs();
        String tag = prefs.getString(KEY_AVAILABLE_TAG, null);
        if (tag == null) {
            return null;
        }
        try {
            if (GitHubReleaseLogic.isNewer(installedVersionCode(), prefs.getLong(KEY_AVAILABLE_CODE, 0))) {
                return tag;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        prefs.edit().remove(KEY_AVAILABLE_TAG).remove(KEY_AVAILABLE_CODE).apply();
        return null;
    }

    private static void setAvailable(Release release) {
        SharedPreferences.Editor editor = prefs().edit();
        if (release == null) {
            editor.remove(KEY_AVAILABLE_TAG).remove(KEY_AVAILABLE_CODE);
        } else {
            editor.putString(KEY_AVAILABLE_TAG, release.tag).putLong(KEY_AVAILABLE_CODE, release.versionCode);
        }
        editor.apply();
    }

    /**
     * Title of the settings row: what a tap does, or what is going on.
     */
    public String getSettingsTitle() {
        if (phase != Phase.IDLE) {
            setShown(null, 0);
        }
        switch (phase) {
            case DOWNLOADING:
                return downloadPercent > 0
                        ? formatString(R.string.GitHubUpdateDownloadingPercent, downloadTag, downloadPercent)
                        : formatString(R.string.GitHubUpdateDownloading, downloadTag);
            case INSTALLING:
            case AWAITING_USER:
                return getString(R.string.GitHubUpdateInstalling);
        }
        if (checking) {
            setShown(null, 0);
            return getString(R.string.GitHubUpdateChecking);
        }
        String available = getAvailableTag();
        setShown(available, available != null ? prefs().getLong(KEY_AVAILABLE_CODE, 0) : 0);
        return available != null ? formatString(R.string.GitHubUpdateTo, available) : getString(R.string.CheckUpdate);
    }

    private void setShown(String tag, long code) {
        if (!TextUtils.equals(tag, shownTag) || code != shownCode) {
            shownTag = tag;
            shownCode = code;
            touchPending = false;
            touchValid = false;
        }
    }

    /**
     * Touch events of the settings row: the release the user sees when a tap ends is the one that tap installs.
     *
     * @param action {@link android.view.MotionEvent#ACTION_DOWN}, {@code ACTION_UP} or {@code ACTION_CANCEL}
     */
    public void onSettingsRowTouch(int action) {
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            touchPending = true;
            touchValid = false;
            touchTag = shownTag;
            touchCode = shownCode;
        } else if (action == android.view.MotionEvent.ACTION_UP) {
            touchValid = touchPending;
            touchPending = false;
        } else if (action == android.view.MotionEvent.ACTION_CANCEL) {
            touchPending = false;
            touchValid = false;
        }
    }

    /**
     * Detail line of the settings row: the installed version and the result of the last check.
     */
    public String getSettingsDetail() {
        String status = null;
        if (phase == Phase.DOWNLOADING) {
            status = getString(R.string.GitHubUpdateTapToCancel);
        } else if (phase == Phase.AWAITING_USER) {
            status = getString(R.string.GitHubUpdateTapToConfirm);
        } else if (phase == Phase.IDLE && !checking) {
            // The last error first: a tap on a known update retries it.
            if (lastError != null) {
                status = lastError;
            } else if (getAvailableTag() != null) {
                status = getString(R.string.GitHubUpdateTapToInstall);
            } else if (lastCheckLatest) {
                status = getString(R.string.GitHubUpdateLatest);
            }
        }
        String installed = formatString(R.string.GitHubUpdateInstalled, installedLabel());
        return status == null ? installed : installed + " · " + status;
    }

    /**
     * A tap on the settings row: installs a known update, otherwise checks and offers what it finds. Download
     * progress and errors are shown in the row.
     */
    public void onSettingsClick(LaunchActivity activity) {
        attach(activity);
        restoreOnce();
        reconcileSession(activity);
        if (checking) {
            return;
        }
        if (phase == Phase.DOWNLOADING) {
            Download download = currentDownload;
            if (download == null) {
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(formatString(R.string.GitHubUpdateDownloading, downloadTag));
            builder.setMessage(getString(R.string.GitHubUpdateStopDownload));
            builder.setPositiveButton(getString(R.string.Stop), (dialog, which) -> {
                if (!download.cancel()) {
                    toast(getString(R.string.GitHubUpdateInProgress));
                }
            });
            builder.setNegativeButton(getString(R.string.Cancel), null);
            showDialog(activity, builder.create());
            return;
        }
        // What the row displayed when it was touched: the click is dispatched with a delay, and a release that
        // appeared in the row meanwhile (or a click without a touch) gets the offer dialog first.
        advertisedTag = touchValid ? touchTag : null;
        advertisedCode = touchValid ? touchCode : 0;
        touchValid = false;
        runCheck(activity, advertisedTag != null ? MODE_SETTINGS_INSTALL : MODE_SETTINGS, null);
    }

    // endregion

    // region Check

    /**
     * Entry point from {@code LaunchActivity.checkAppUpdate}: manual checks (force) and the check on every resume,
     * which only hits the network once per 24 hours when the automatic check is on.
     */
    public void check(LaunchActivity activity, boolean force, Browser.Progress progress) {
        AndroidUtilities.runOnUIThread(() -> checkOnUi(activity, force, progress));
    }

    private void checkOnUi(LaunchActivity activity, boolean force, Browser.Progress progress) {
        attach(activity);
        restoreOnce();
        if (force) {
            reconcileSession(activity);
        }
        if (!force) {
            if (phase != Phase.IDLE || pendingPermissionRelease != null || !isAutoCheckEnabled()) {
                return;
            }
            long last = prefs().getLong(KEY_LAST_CHECK, 0);
            long now = System.currentTimeMillis();
            if (last <= now && now - last < AUTO_CHECK_INTERVAL_MS) {
                return;
            }
        }
        runCheck(activity, force ? MODE_MANUAL : MODE_AUTO, progress);
    }

    private void runCheck(LaunchActivity activity, int mode, Browser.Progress progress) {
        boolean force = mode != MODE_AUTO;
        if (checking) {
            if (force) {
                manualCheckWaiting = true;
            }
            endProgress(progress);
            return;
        }
        if (phase == Phase.AWAITING_USER && pendingConfirm != null) {
            // A manual check while the confirmation is pending brings the confirmation back.
            endProgress(progress);
            showConfirmWhenForeground();
            return;
        }
        if (phase != Phase.IDLE) {
            endProgress(progress);
            toast(getString(R.string.GitHubUpdateInProgress));
            return;
        }
        checking = true;
        lastError = null;
        lastCheckLatest = false;
        notifyState();
        if (progress != null) {
            progress.init();
        }
        executor.execute(() -> {
            Release release = null;
            String error = null;
            long retry = GitHubReleaseLogic.NOT_RATE_LIMITED;
            try {
                release = fetchLatestRelease();
            } catch (Exception e) {
                FileLog.e(e);
                error = describe(e);
                if (e instanceof HttpStatusException) {
                    retry = ((HttpStatusException) e).retryAtMs;
                }
            }
            final Release result = release;
            final String failure = error;
            final long retryAt = retry;
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                boolean manual = force || manualCheckWaiting;
                int reportMode = force ? mode : manual ? MODE_MANUAL : MODE_AUTO;
                manualCheckWaiting = false;
                endProgress(progress);
                // The activity that started the check may have been recreated meanwhile: report to the current one.
                // The automatic check offers an update only in the foreground, where the prompt cannot be lost.
                LaunchActivity target = manual ? liveActivity(activity) : (LaunchActivity) foregroundActivity();
                long now = System.currentTimeMillis();
                // After a failure or an unusable release the automatic check retries in an hour instead of on every
                // resume or only the next day, after a rate limit not before it resets. A newer release that cannot
                // be offered now is checked again on the next resume.
                boolean ok = failure == null && result.problem == null;
                if (!ok) {
                    prefs().edit().putLong(KEY_LAST_CHECK, retryTime(now, retryAt) - AUTO_CHECK_INTERVAL_MS).apply();
                } else if (!result.newer || target != null) {
                    prefs().edit().putLong(KEY_LAST_CHECK, now).apply();
                }
                onCheckResult(target, reportMode, result, failure);
                notifyState();
            });
        });
    }

    /**
     * When the automatic check may run again after a failure: in an hour, or after a rate limit resets (at most a day).
     */
    private static long retryTime(long now, long retryAt) {
        return Math.max(now + RETRY_AFTER_FAILURE_MS, Math.min(retryAt, now + MAX_RATE_LIMIT_WAIT_MS));
    }

    /**
     * Makes the next automatic check due no earlier than {@code atMs}; a later deadline is kept.
     */
    private static void postponeAutoCheck(long atMs) {
        long last = prefs().getLong(KEY_LAST_CHECK, 0);
        long due = last + AUTO_CHECK_INTERVAL_MS;
        long now = System.currentTimeMillis();
        if (last > now || due < atMs) {
            prefs().edit().putLong(KEY_LAST_CHECK, atMs - AUTO_CHECK_INTERVAL_MS).apply();
        }
    }

    private void onCheckResult(LaunchActivity activity, int mode, Release release, String error) {
        boolean force = mode != MODE_AUTO;
        if (error == null && release.problem != null) {
            error = release.problem;
            // The latest release is known and cannot be installed now: an offer of another release no longer
            // applies, an offer of this one stays (the problem may be temporary, and taps report it).
            if (!release.tag.equals(prefs().getString(KEY_AVAILABLE_TAG, null))) {
                setAvailable(null);
            }
        }
        if (error != null) {
            lastError = formatString(R.string.GitHubUpdateCheckFailed, error);
        } else if (release.newer) {
            setAvailable(release);
        } else {
            setAvailable(null);
            lastCheckLatest = true;
        }
        if (phase != Phase.IDLE) {
            return;
        }
        if (error != null) {
            if (force) {
                showAlert(activity, getString(R.string.ErrorOccurred), formatString(R.string.GitHubUpdateCheckFailed, error));
            }
            return;
        }
        if (!release.newer) {
            if (force) {
                BaseFragment fragment = LaunchActivity.getLastFragment();
                if (fragment != null) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, getString(R.string.YourVersionIsLatestNax)).show();
                } else {
                    toast(getString(R.string.YourVersionIsLatestNax));
                }
            }
            return;
        }
        if (activity == null) {
            return;
        }
        boolean inline = mode == MODE_SETTINGS || mode == MODE_SETTINGS_INSTALL;
        if (mode == MODE_SETTINGS_INSTALL && release.tag.equals(advertisedTag)
                && release.versionCode != null && release.versionCode == advertisedCode) {
            // The user tapped the update the row showed; a different release is offered in the dialog below.
            startUpdate(activity, release, true);
            return;
        }
        String notes = release.body == null ? "" : release.body.trim();
        if (notes.length() > 1500) {
            notes = notes.substring(0, 1500) + "…";
        }
        String message = formatString(R.string.GitHubUpdateMessage, installedLabel(), release.tag);
        if (!notes.isEmpty()) {
            message += "\n\n" + notes;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(getString(R.string.GitHubUpdateAvailable));
        builder.setMessage(message);
        builder.setPositiveButton(getString(R.string.GitHubUpdateInstall), (dialog, which) -> startUpdate(activity, release, inline));
        builder.setNegativeButton(getString(R.string.GitHubUpdateLater), null);
        showDialog(activity, builder.create());
    }

    /**
     * Runs on the worker thread.
     */
    private static Release fetchLatestRelease() throws Exception {
        // releases/latest/download redirects to the asset of the latest release (drafts and prereleases excluded),
        // served by github.com and its CDN without the API rate limit.
        String base = "https://github.com/" + BuildConfig.GITHUB_UPDATE_REPO + "/releases";
        byte[] bytes;
        try {
            bytes = httpGet(base + "/latest/download/" + GitHubReleaseLogic.MANIFEST, "application/json, application/octet-stream", MAX_JSON_BYTES);
        } catch (HttpStatusException e) {
            if (e.code == HttpURLConnection.HTTP_NOT_FOUND) {
                throw new UpdateException(formatString(R.string.GitHubUpdateNoManifest, GitHubReleaseLogic.MANIFEST));
            }
            throw e;
        }
        JSONObject json;
        try {
            json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JSONException | StackOverflowError e) {
            // A deeply nested document overflows the recursive parser.
            throw new UpdateException(formatString(R.string.GitHubUpdateBadManifest, GitHubReleaseLogic.MANIFEST));
        }
        Release release = new Release();
        release.tag = json.optString("tag", "");
        release.body = json.optString("notes", "");
        if (!GitHubReleaseLogic.isValidTag(release.tag)) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadManifest, GitHubReleaseLogic.MANIFEST));
        }
        release.versionCode = GitHubReleaseLogic.validVersionCode(GitHubReleaseLogic.exactLong(json.opt("versionCode")));
        if (release.versionCode == null) {
            // Missing version metadata makes the release unusable, whatever it contains.
            release.problem = getString(R.string.GitHubUpdateNoVersionCode);
            return release;
        }
        release.newer = GitHubReleaseLogic.isNewer(installedVersionCode(), release.versionCode);
        if (!release.newer) {
            return release;
        }
        JSONArray apks = json.optJSONArray("apks");
        List<String> names = new ArrayList<>();
        List<JSONObject> objects = new ArrayList<>();
        if (apks != null) {
            for (int i = 0; i < apks.length(); i++) {
                JSONObject apk = apks.optJSONObject(i);
                if (apk == null) {
                    continue;
                }
                names.add(apk.optString("name", ""));
                objects.add(apk);
            }
        }
        GitHubReleaseLogic.ApkChoice choice = GitHubReleaseLogic.selectApkAsset(names, Build.SUPPORTED_ABIS, BuildConfig.GITHUB_UPDATE_ASSET_FILTER);
        JSONObject chosen = null;
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i).equals(choice.name)) {
                if (chosen != null) {
                    // The same name listed twice: the manifest does not say which entry is right.
                    release.problem = getString(R.string.GitHubUpdateAmbiguousApk);
                    return release;
                }
                chosen = objects.get(i);
            }
        }
        if (choice.ambiguous) {
            release.problem = getString(R.string.GitHubUpdateAmbiguousApk);
        } else if (chosen == null) {
            release.problem = getString(R.string.GitHubUpdateNoApk);
        } else if (!GitHubReleaseLogic.isValidAssetName(choice.name)) {
            release.problem = formatString(R.string.GitHubUpdateBadManifest, GitHubReleaseLogic.MANIFEST);
        } else {
            release.apkName = choice.name;
            release.apkUrl = base + "/download/" + Uri.encode(release.tag) + "/" + release.apkName;
            release.apkSize = GitHubReleaseLogic.exactLong(chosen.opt("size"));
            Object sha256 = chosen.opt("sha256");
            release.sha256 = sha256 instanceof String ? GitHubReleaseLogic.normalizeSha256((String) sha256) : null;
            if (release.apkSize <= 0 || release.apkSize > MAX_APK_BYTES) {
                release.problem = formatString(R.string.GitHubUpdateBadApk, "size " + release.apkSize);
            } else if (release.sha256 == null) {
                release.problem = getString(R.string.GitHubUpdateNoChecksum);
            }
        }
        return release;
    }

    // endregion

    // region Download, verify, install

    /**
     * @param inline whether the progress is shown by the settings row instead of a dialog
     */
    private void startUpdate(LaunchActivity activity, Release release, boolean inline) {
        if (phase != Phase.IDLE || release.problem != null || !release.newer) {
            return;
        }
        if (!canInstallPackages()) {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(getString(R.string.GitHubUpdateAvailable));
            builder.setMessage(getString(R.string.GitHubUpdateInstallPermission));
            builder.setPositiveButton(getString(R.string.GitHubUpdateOpenSettings), (dialog, which) -> {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName()));
                try {
                    // Continued in onActivityResumed when the user comes back from the settings screen.
                    pendingPermissionRelease = release;
                    pendingPermissionInline = inline;
                    activity.startActivity(intent);
                } catch (Exception e) {
                    FileLog.e(e);
                    pendingPermissionRelease = null;
                    lastError = getString(R.string.GitHubUpdatePermissionDenied);
                    notifyState();
                    toast(lastError);
                }
            });
            builder.setNegativeButton(getString(R.string.Cancel), null);
            showDialog(activity, builder.create());
            return;
        }
        phase = Phase.DOWNLOADING;
        Download download = new Download();
        currentDownload = download;
        downloadTag = release.tag;
        downloadPercent = -1;
        lastError = null;
        notifyState();

        AlertDialog progressDialog;
        if (inline) {
            progressDialog = null;
        } else {
            progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_LOADING);
            progressDialog.setMessage(formatString(R.string.GitHubUpdateDownloading, release.tag));
            progressDialog.setNegativeButton(getString(R.string.Cancel), (dialog, which) -> {
                if (!download.cancel()) {
                    // Too late: the session is being committed.
                    toast(getString(R.string.GitHubUpdateInProgress));
                }
            });
            showDialog(activity, progressDialog);
        }

        executor.execute(() -> {
            String error = null;
            int committedSession = -1;
            try {
                File apk = downloadAndVerify(release, download, percent -> AndroidUtilities.runOnUIThread(() -> {
                    if (currentDownload == download && downloadPercent != percent) {
                        downloadPercent = percent;
                        notifyState();
                    }
                    if (progressDialog != null) {
                        try {
                            progressDialog.setProgress(percent);
                        } catch (Exception ignored) {
                        }
                    }
                }));
                download.checkCancelled();
                committedSession = commitSession(apk, download);
            } catch (Exception e) {
                if (!download.cancelled) {
                    FileLog.e(e);
                    error = describe(e);
                    if (e instanceof HttpStatusException && ((HttpStatusException) e).retryAtMs != GitHubReleaseLogic.NOT_RATE_LIMITED) {
                        // A rate-limited download: the automatic check would hit the same limit before then.
                        long next = retryTime(System.currentTimeMillis(), ((HttpStatusException) e).retryAtMs);
                        AndroidUtilities.runOnUIThread(() -> postponeAutoCheck(next));
                    }
                }
            } finally {
                // The session holds its own copy once written; nothing is kept on failure or cancellation.
                deleteUpdateDir();
            }
            final String failure = error;
            final boolean committed = committedSession != -1;
            AndroidUtilities.runOnUIThread(() -> {
                currentDownload = null;
                downloadPercent = -1;
                if (progressDialog != null) {
                    try {
                        progressDialog.dismiss();
                    } catch (Exception ignored) {
                    }
                }
                if (committed) {
                    // A fast installer callback may already have moved the phase on.
                    if (phase == Phase.DOWNLOADING) {
                        phase = Phase.INSTALLING;
                    }
                    notifyState();
                    return;
                }
                phase = Phase.IDLE;
                if (failure != null) {
                    lastError = formatString(R.string.GitHubUpdateFailed, failure);
                }
                notifyState();
                if (failure != null) {
                    Activity current = foregroundActivity();
                    if (current != null) {
                        showAlert(current, getString(R.string.ErrorOccurred), formatString(R.string.GitHubUpdateFailed, failure));
                    } else {
                        toast(formatString(R.string.GitHubUpdateFailed, failure));
                    }
                }
            });
        });
    }

    private interface ProgressListener {
        void onProgress(int percent);
    }

    /**
     * Runs on the worker thread.
     */
    private File downloadAndVerify(Release release, Download download, ProgressListener listener) throws Exception {
        Context context = ApplicationLoader.applicationContext;
        File dir = new File(context.getCacheDir(), DIR);
        deleteRecursively(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create " + dir);
        }
        File part = new File(dir, "update.apk.part");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        // The exact size from the manifest, checked when offering the release.
        long limit = release.apkSize > 0 ? release.apkSize : MAX_APK_BYTES;
        long received = 0;
        HttpURLConnection connection = connect(release.apkUrl, "application/octet-stream", download);
        try {
            long total = release.apkSize > 0 ? release.apkSize : connection.getContentLengthLong();
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int lastPercent = -1;
                int n;
                while ((n = in.read(buffer)) != -1) {
                    download.checkCancelled();
                    received += n;
                    if (received > limit) {
                        throw new IOException("download is larger than the release asset");
                    }
                    out.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                    if (total > 0) {
                        int percent = (int) Math.min(100, received * 100 / total);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            listener.onProgress(percent);
                        }
                    }
                }
            }
        } finally {
            download.connection = null;
            connection.disconnect();
        }
        download.checkCancelled();
        if (release.apkSize > 0 && received != release.apkSize) {
            throw new IOException("incomplete download");
        }
        if (!GitHubReleaseLogic.digestMatches(release.sha256, digest.digest())) {
            throw new UpdateException(getString(R.string.GitHubUpdateChecksumMismatch));
        }
        File apk = new File(dir, "update.apk");
        if (!part.renameTo(apk)) {
            throw new IOException("cannot rename downloaded file");
        }
        verifyArchive(context, apk, release);
        return apk;
    }

    @SuppressWarnings("deprecation")
    private static void verifyArchive(Context context, File apk, Release release) throws UpdateException {
        PackageManager pm = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        // Some Android 13 builds only collect the certificates of an archive when GET_SIGNATURES is also requested.
        int archiveFlags = flags | PackageManager.GET_SIGNATURES;
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), archiveFlags);
        if (archive == null) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadApk, "unreadable APK"));
        }
        if (!context.getPackageName().equals(archive.packageName)) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadApk, archive.packageName));
        }
        PackageInfo installed;
        try {
            installed = pm.getPackageInfo(context.getPackageName(), flags);
        } catch (PackageManager.NameNotFoundException e) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadApk, "package not installed"));
        }
        long code = versionCode(archive);
        if (release.versionCode == null || code != release.versionCode || code <= versionCode(installed)) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadApk, "versionCode " + code));
        }
        // Fail closed: the checksum comes from the same release as the APK, so the update must also be signed by
        // exactly the certificates of the installed app.
        Set<String> archiveSigners = signerDigests(archive);
        Set<String> installedSigners = signerDigests(installed);
        if (archiveSigners.isEmpty() || !archiveSigners.equals(installedSigners)) {
            throw new UpdateException(formatString(R.string.GitHubUpdateBadApk, "signature"));
        }
    }

    private static long installedVersionCode() throws PackageManager.NameNotFoundException {
        Context context = ApplicationLoader.applicationContext;
        return versionCode(context.getPackageManager().getPackageInfo(context.getPackageName(), 0));
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Set<String> signerDigests(PackageInfo info) {
        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (info.signingInfo != null) {
                // Current signers only, without the rotation history.
                signatures = info.signingInfo.getApkContentsSigners();
            }
        } else {
            signatures = info.signatures;
        }
        Set<String> result = new HashSet<>();
        if (signatures == null) {
            return result;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature signature : signatures) {
                result.add(GitHubReleaseLogic.toHex(md.digest(signature.toByteArray())));
            }
        } catch (Exception e) {
            FileLog.e(e);
            result.clear();
        }
        return result;
    }

    /**
     * Runs on the worker thread.
     *
     * @return the committed session id
     */
    private int commitSession(File apk, Download download) throws IOException {
        Context context = ApplicationLoader.applicationContext;
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        if (!canInstallPackages()) {
            throw new IOException(getString(R.string.GitHubUpdatePermissionDenied));
        }
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Lets Android 12+ skip the confirmation when it deems this self-update eligible; otherwise the usual
            // confirmation is requested through STATUS_PENDING_USER_ACTION.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE);
        }
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = null;
        boolean committed = false;
        try {
            // Recorded right away, so that a session left by a process killed while staging is abandoned later.
            if (!setActiveSession(sessionId, PERSISTED_STAGING)) {
                throw new IOException("cannot save the update state");
            }
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    download.checkCancelled();
                    out.write(buffer, 0, n);
                }
                session.fsync(out);
            }
            if (!download.beginCommit()) {
                throw new InterruptedIOException("cancelled");
            }
            // Persisted before the commit, so that a callback delivered to a new process is recognised.
            if (!setActiveSession(sessionId, PERSISTED_COMMITTED)) {
                throw new IOException("cannot save the update state");
            }
            Intent callback = new Intent(context, GitHubReleaseInstallReceiver.class)
                    .setAction(ACTION_INSTALL_STATUS)
                    .setPackage(context.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // The installer fills in EXTRA_STATUS and friends; the explicit component keeps it from being redirected.
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, callback, flags);
            session.commit(pending.getIntentSender());
            committed = true;
            return sessionId;
        } catch (Exception e) {
            if (!committed) {
                try {
                    if (session != null) {
                        session.abandon();
                    } else {
                        installer.abandonSession(sessionId);
                    }
                } catch (Exception ignored) {
                }
                clearActiveSession(sessionId);
            }
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
        } finally {
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Called by {@link GitHubReleaseInstallReceiver} on the main thread, possibly in a fresh process.
     */
    void onInstallStatus(Context context, Intent intent) {
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (!isActiveSession(sessionId)) {
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = getConfirmIntent(intent);
                if (confirm == null) {
                    abandon(context, sessionId);
                    finishInstall(sessionId, formatString(R.string.GitHubUpdateFailed, "no confirmation intent"));
                    return;
                }
                if (!setActiveSession(sessionId, PERSISTED_AWAITING_USER)) {
                    // Without the record a restarted process could not tell the confirmation was lost.
                    abandon(context, sessionId);
                    finishInstall(sessionId, formatString(R.string.GitHubUpdateFailed, "cannot save the update state"));
                    return;
                }
                phase = Phase.AWAITING_USER;
                pendingConfirm = confirm;
                notifyState();
                showConfirmWhenForeground();
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                // The process is replaced right after this.
                finishInstall(sessionId, null);
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                finishInstall(sessionId, getString(R.string.GitHubUpdateCancelled));
                break;
            default: {
                String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (TextUtils.isEmpty(detail)) {
                    detail = "status " + status;
                }
                finishInstall(sessionId, formatString(R.string.GitHubUpdateFailed, detail));
                break;
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent getConfirmIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    /**
     * Launching from the background would be dropped silently: without a resumed activity, wait for the next resume.
     */
    private void showConfirmWhenForeground() {
        Activity activity = foregroundActivity();
        if (activity != null && pendingConfirm != null) {
            launchConfirm(activity, pendingConfirm);
        } else {
            launchConfirmOnResume = true;
        }
    }

    private void launchConfirm(Activity activity, Intent confirm) {
        int sessionId = getActiveSessionId();
        if (sessionId == -1 || !sessionExists(activity, sessionId)) {
            finishInstall(sessionId, null);
            return;
        }
        launchConfirmOnResume = false;
        try {
            activity.startActivity(confirm);
        } catch (Exception e) {
            FileLog.e(e);
            abandon(activity, sessionId);
            finishInstall(sessionId, formatString(R.string.GitHubUpdateFailed, describe(e)));
        }
    }

    private void finishInstall(int sessionId, String message) {
        clearActiveSession(sessionId);
        phase = Phase.IDLE;
        pendingConfirm = null;
        launchConfirmOnResume = false;
        executor.execute(this::deleteUpdateDir);
        if (message != null) {
            lastError = message;
        }
        notifyState();
        if (message != null) {
            toast(message);
        }
    }

    /**
     * Once per process: brings back the session left by a previous process and drops the Telegram channel update
     * state, which cannot update this build.
     */
    private void restoreOnce() {
        if (restored) {
            return;
        }
        restored = true;
        if (SharedConfig.pendingAppUpdate != null) {
            UpdateHelper.cleanAppUpdate();
        }
        if (phase != Phase.IDLE) {
            // The installer already reported to this process.
            return;
        }
        int sessionId;
        int persistedPhase;
        synchronized (this) {
            sessionId = prefs().getInt(KEY_SESSION_ID, -1);
            persistedPhase = prefs().getInt(KEY_SESSION_PHASE, 0);
            activeSessionId = sessionId;
        }
        Context context = ApplicationLoader.applicationContext;
        if (sessionId == -1) {
            executor.execute(this::deleteUpdateDir);
        } else if (!sessionExists(context, sessionId)) {
            finishInstall(sessionId, null);
        } else if (persistedPhase == PERSISTED_AWAITING_USER || persistedPhase == PERSISTED_STAGING) {
            // The confirmation intent was lost with the previous process and is delivered only once, or the process
            // died before the session was committed.
            abandon(context, sessionId);
            finishInstall(sessionId, null);
        } else {
            // Committed and still running (e.g. a silent install): keep waiting for its callback. A session that
            // stopped making progress is dropped by the next manual check, see reconcileSession.
            phase = Phase.INSTALLING;
        }
    }

    /**
     * Before a manual check: forget a session the installer no longer knows about, and abandon a committed one that
     * stopped making progress, so that the user can start over.
     */
    private void reconcileSession(Context context) {
        if (phase != Phase.INSTALLING && phase != Phase.AWAITING_USER) {
            return;
        }
        int sessionId = getActiveSessionId();
        if (sessionId == -1 || !sessionExists(context, sessionId)) {
            finishInstall(sessionId, null);
            return;
        }
        long time = prefs().getLong(KEY_SESSION_TIME, 0);
        if (phase == Phase.INSTALLING && System.currentTimeMillis() - time > ORPHAN_SESSION_MS) {
            abandon(context, sessionId);
            finishInstall(sessionId, null);
        } else if (phase == Phase.AWAITING_USER && pendingConfirm == null) {
            abandon(context, sessionId);
            finishInstall(sessionId, null);
        }
    }

    private static boolean sessionExists(Context context, int sessionId) {
        try {
            return context.getPackageManager().getPackageInstaller().getSessionInfo(sessionId) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static void abandon(Context context, int sessionId) {
        try {
            context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
        } catch (Exception ignored) {
        }
    }

    /**
     * @return whether the state reached the disk
     */
    private synchronized boolean setActiveSession(int sessionId, int persistedPhase) {
        activeSessionId = sessionId;
        SharedPreferences.Editor editor = prefs().edit()
                .putInt(KEY_SESSION_ID, sessionId)
                .putInt(KEY_SESSION_PHASE, persistedPhase)
                .putLong(KEY_SESSION_TIME, System.currentTimeMillis());
        // Synchronous: recovery after a process restart depends on it (a few bytes, also on the main thread).
        return editor.commit();
    }

    private synchronized int getActiveSessionId() {
        return activeSessionId;
    }

    private synchronized boolean isActiveSession(int sessionId) {
        if (sessionId == -1) {
            return false;
        }
        if (activeSessionId == -1) {
            activeSessionId = prefs().getInt(KEY_SESSION_ID, -1);
        }
        return sessionId == activeSessionId;
    }

    private synchronized void clearActiveSession(int sessionId) {
        if (sessionId == -1 || activeSessionId == sessionId || prefs().getInt(KEY_SESSION_ID, -1) == sessionId) {
            activeSessionId = -1;
            prefs().edit().remove(KEY_SESSION_ID).remove(KEY_SESSION_PHASE).remove(KEY_SESSION_TIME).apply();
        }
    }

    // endregion

    // region Activity tracking

    /**
     * Follows the resumes of the activity to continue work that had to wait for the foreground: the installer
     * confirmation and the return from the unknown sources settings.
     */
    private void attach(LaunchActivity activity) {
        if (lastActivity.get() == activity) {
            return;
        }
        lastActivity = new WeakReference<>(activity);
        activity.getLifecycle().addObserver(new LifecycleEventObserver() {
            @Override
            public void onStateChanged(@NonNull LifecycleOwner source, @NonNull Lifecycle.Event event) {
                if (event == Lifecycle.Event.ON_RESUME) {
                    onActivityResumed(activity);
                } else if (event == Lifecycle.Event.ON_DESTROY) {
                    source.getLifecycle().removeObserver(this);
                }
            }
        });
    }

    /**
     * The activity that may start the installer confirmation: launching it from the background would be dropped
     * silently by the background activity launch rules.
     */
    private Activity foregroundActivity() {
        LaunchActivity activity = lastActivity.get();
        if (activity == null) {
            activity = LaunchActivity.instance;
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED) ? activity : null;
    }

    /**
     * The given activity if it is still alive, otherwise the one that replaced it, or null if there is none.
     */
    private LaunchActivity liveActivity(LaunchActivity activity) {
        LaunchActivity[] candidates = {activity, lastActivity.get(), LaunchActivity.instance};
        for (LaunchActivity candidate : candidates) {
            if (candidate != null && !candidate.isFinishing() && !candidate.isDestroyed()) {
                return candidate;
            }
        }
        return null;
    }

    private void onActivityResumed(LaunchActivity activity) {
        if (lastActivity.get() != activity) {
            return;
        }
        if (launchConfirmOnResume && phase == Phase.AWAITING_USER && pendingConfirm != null) {
            launchConfirm(activity, pendingConfirm);
        }
        Release release = pendingPermissionRelease;
        if (release != null) {
            pendingPermissionRelease = null;
            if (canInstallPackages()) {
                startUpdate(activity, release, pendingPermissionInline);
            } else {
                lastError = getString(R.string.GitHubUpdatePermissionDenied);
                notifyState();
                toast(lastError);
            }
        }
    }

    // endregion

    // region Helpers

    private static boolean canInstallPackages() {
        return ApplicationLoader.applicationContext.getPackageManager().canRequestPackageInstalls();
    }

    /**
     * Opens a GET connection, following up to {@link #MAX_REDIRECTS} redirects, every hop over HTTPS.
     */
    private static HttpURLConnection connect(String url, String accept, Download download) throws IOException {
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (url == null || !url.startsWith("https://")) {
                throw new IOException("refusing non-https URL");
            }
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(30_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", accept);
            connection.setRequestProperty("User-Agent", "NagramXF-updater");
            if (download != null) {
                download.connection = connection;
                download.checkCancelled();
            }
            int code;
            try {
                code = connection.getResponseCode();
            } catch (IOException e) {
                connection.disconnect();
                throw e;
            }
            if (code == HttpURLConnection.HTTP_OK) {
                return connection;
            }
            String location = connection.getHeaderField("Location");
            boolean redirect = code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308;
            if (!redirect || location == null) {
                long retryAt = GitHubReleaseLogic.rateLimitRetryAt(code, connection.getHeaderField("Retry-After"),
                        connection.getHeaderField("x-ratelimit-remaining"), connection.getHeaderField("x-ratelimit-reset"),
                        System.currentTimeMillis());
                connection.disconnect();
                throw new HttpStatusException(code, retryAt);
            }
            connection.disconnect();
            url = new URL(new URL(url), location).toString();
        }
        throw new IOException("too many redirects");
    }

    private static byte[] httpGet(String url, String accept, int maxBytes) throws IOException {
        HttpURLConnection connection = connect(url, accept, null);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > maxBytes) {
                    throw new IOException("response too large");
                }
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    private void deleteUpdateDir() {
        deleteRecursively(new File(ApplicationLoader.applicationContext.getCacheDir(), DIR));
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static String describe(Exception e) {
        if (e instanceof UpdateException) {
            return e.getMessage();
        }
        if (e instanceof HttpStatusException) {
            long retryAt = ((HttpStatusException) e).retryAtMs;
            if (retryAt > 0) {
                java.text.DateFormat format = DateUtils.isToday(retryAt)
                        ? android.text.format.DateFormat.getTimeFormat(ApplicationLoader.applicationContext)
                        : java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT);
                return formatString(R.string.GitHubUpdateRateLimitUntil, format.format(new Date(retryAt)));
            }
            if (retryAt == GitHubReleaseLogic.RETRY_TIME_UNKNOWN) {
                return getString(R.string.GitHubUpdateRateLimit);
            }
        }
        String message = e.getMessage();
        return TextUtils.isEmpty(message) ? e.getClass().getSimpleName() : message;
    }

    private static void endProgress(Browser.Progress progress) {
        if (progress != null) {
            progress.end();
        }
    }

    private static void showAlert(Activity activity, String title, String message) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            toast(message);
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setPositiveButton(getString(R.string.OK), null);
        showDialog(activity, builder.create());
    }

    private static void showDialog(Activity activity, AlertDialog dialog) {
        try {
            dialog.show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void toast(String message) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, message, Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {
            }
        });
    }

    // endregion

    private static final class Release {
        String tag;
        String body;
        Long versionCode;
        boolean newer;
        /** Why a newer release cannot be installed, shown on a manual check. */
        String problem;
        String apkName;
        String apkUrl;
        long apkSize = -1;
        String sha256;
    }

    private static final class Download {
        volatile boolean cancelled;
        volatile HttpURLConnection connection;
        private boolean committing;

        /**
         * @return false when the install is already being committed and can no longer be cancelled
         */
        synchronized boolean cancel() {
            if (committing) {
                return false;
            }
            cancelled = true;
            HttpURLConnection c = connection;
            if (c != null) {
                // Unblocks a pending read on the worker thread.
                new Thread(c::disconnect).start();
            }
            return true;
        }

        synchronized boolean beginCommit() {
            if (cancelled) {
                return false;
            }
            committing = true;
            return true;
        }

        void checkCancelled() throws InterruptedIOException {
            if (cancelled) {
                throw new InterruptedIOException("cancelled");
            }
        }
    }

    /**
     * A final response other than 200 or a redirect.
     */
    private static final class HttpStatusException extends IOException {
        final int code;
        /** {@link GitHubReleaseLogic#rateLimitRetryAt} of the response. */
        final long retryAtMs;

        HttpStatusException(int code, long retryAtMs) {
            super("HTTP " + code);
            this.code = code;
            this.retryAtMs = retryAtMs;
        }
    }

    private static final class UpdateException extends Exception {
        UpdateException(String message) {
            super(message);
        }
    }
}
