package com.limelight.utils;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.UpdateApkProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight self-updater backed by GitHub Releases (Fiddl3/moonlight-tcl) using only
 * framework APIs (HttpsURLConnection, org.json, MessageDigest, UpdateApkProvider).
 */
public final class AppUpdater {
    private static final String RELEASES_API = "https://api.github.com/repos/Fiddl3/moonlight-tcl/releases/latest";
    private static final String USER_AGENT = "Moonlight-TCL-Updater/" + BuildConfig.VERSION_NAME;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int MAX_REDIRECTS = 6;

    private static volatile boolean checkedThisSession;

    public static final class ReleaseInfo {
        public final String tagName;
        public final String notes;
        public final String apkUrl;
        public final String apkName;
        public final long apkSize;
        public final String sha256Url;

        ReleaseInfo(String tagName, String notes, String apkUrl, String apkName, long apkSize, String sha256Url) {
            this.tagName = tagName;
            this.notes = notes;
            this.apkUrl = apkUrl;
            this.apkName = apkName;
            this.apkSize = apkSize;
            this.sha256Url = sha256Url;
        }
    }

    public interface Callback {
        void onUpdateAvailable(ReleaseInfo info);
    }

    private AppUpdater() {
    }

    public static void checkSilently(Activity activity, Callback onFound) {
        if (checkedThisSession) {
            return;
        }
        checkedThisSession = true;
        new Thread(() -> {
            try {
                ReleaseInfo info = fetchLatestRelease();
                if (info != null && isNewer(info.tagName, BuildConfig.VERSION_NAME)) {
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            onFound.onUpdateAvailable(info);
                        }
                    });
                }
            } catch (Exception e) {
                LimeLog.info("Silent update check skipped: " + e.getMessage());
            }
        }, "app-update-check").start();
    }

    public static void checkInteractive(Activity activity) {
        SpinnerDialog spinner = SpinnerDialog.displayDialog(
                activity,
                activity.getString(R.string.title_check_update),
                activity.getString(R.string.update_checking),
                false);
        new Thread(() -> {
            try {
                ReleaseInfo info = fetchLatestRelease();
                activity.runOnUiThread(() -> {
                    spinner.dismiss();
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    if (info != null && isNewer(info.tagName, BuildConfig.VERSION_NAME)) {
                        showUpdateDialog(activity, info);
                    }
                    else {
                        Dialog.displayDialog(
                                activity,
                                activity.getString(R.string.title_check_update),
                                activity.getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                                false);
                    }
                });
            } catch (Exception e) {
                LimeLog.warning("Update check failed: " + e.getMessage());
                activity.runOnUiThread(() -> {
                    spinner.dismiss();
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    Dialog.displayDialog(
                            activity,
                            activity.getString(R.string.title_check_update),
                            activity.getString(R.string.update_check_failed, String.valueOf(e.getMessage())),
                            false);
                });
            }
        }, "app-update-check-ui").start();
    }

    public static void showUpdateDialog(Activity activity, ReleaseInfo info) {
        if (activity.isFinishing() || activity.isDestroyed() || info == null) {
            return;
        }
        String notes = info.notes != null ? info.notes.trim() : "";
        if (notes.length() > 600) {
            notes = notes.substring(0, 600) + "…";
        }
        String body = activity.getString(R.string.update_available_body,
                BuildConfig.VERSION_NAME, info.tagName, notes);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_available_title, info.tagName))
                .setMessage(body)
                .setPositiveButton(R.string.update_download_install, (d, w) -> downloadAndInstall(activity, info))
                .setNegativeButton(R.string.update_later, null)
                .create();
        dialog.show();
        Dialog.compact(dialog);
    }

    private static void downloadAndInstall(Activity activity, ReleaseInfo info) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            AlertDialog permDialog = new AlertDialog.Builder(activity)
                    .setTitle(R.string.update_permission_title)
                    .setMessage(R.string.update_permission_message)
                    .setPositiveButton(R.string.update_open_settings, (d, w) -> {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                    })
                    .setNegativeButton(R.string.update_later, null)
                    .create();
            permDialog.show();
            Dialog.compact(permDialog);
            return;
        }

        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * density);
        layout.setPadding(pad, Math.round(12 * density), pad, Math.round(12 * density));

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(info.apkSize <= 0);
        layout.addView(progressBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView status = new TextView(activity);
        status.setTextColor(0xFFCBD5E1);
        status.setTextSize(13);
        status.setPadding(0, Math.round(10 * density), 0, 0);
        layout.addView(status);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_downloading_title, info.tagName))
                .setView(layout)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (d, w) -> cancelled.set(true))
                .create();
        progressDialog.show();
        Dialog.compact(progressDialog);

        File apkFile = UpdateApkProvider.getUpdateFile(activity);
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = openConnectionFollowRedirects(info.apkUrl);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code);
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) {
                    total = info.apkSize;
                }
                final long totalBytes = total;

                if (apkFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    apkFile.delete();
                }

                long downloaded = 0;
                int lastPercent = -1;
                byte[] buf = new byte[16384];
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(apkFile)) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled.get()) {
                            //noinspection ResultOfMethodCallIgnored
                            apkFile.delete();
                            return;
                        }
                        out.write(buf, 0, n);
                        downloaded += n;
                        if (totalBytes > 0) {
                            int percent = (int) Math.min(100, (downloaded * 100L) / totalBytes);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final long dl = downloaded;
                                activity.runOnUiThread(() -> {
                                    progressBar.setIndeterminate(false);
                                    progressBar.setProgress(percent);
                                    status.setText(activity.getString(R.string.update_downloading_progress,
                                            percent, dl / 1048576f, totalBytes / 1048576f));
                                });
                            }
                        }
                    }
                    out.flush();
                }

                if (info.sha256Url != null) {
                    activity.runOnUiThread(() -> {
                        progressBar.setIndeterminate(true);
                        status.setText(R.string.update_verifying);
                    });
                    if (!verifySha256(apkFile, info.sha256Url, info.apkName)) {
                        //noinspection ResultOfMethodCallIgnored
                        apkFile.delete();
                        activity.runOnUiThread(() -> {
                            progressDialog.dismiss();
                            if (!activity.isFinishing() && !activity.isDestroyed()) {
                                Dialog.displayDialog(activity,
                                        activity.getString(R.string.title_check_update),
                                        activity.getString(R.string.update_verify_failed),
                                        false);
                            }
                        });
                        return;
                    }
                }

                activity.runOnUiThread(() -> {
                    progressDialog.dismiss();
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(UpdateApkProvider.getApkUri(), "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        activity.startActivity(install);
                    } catch (Exception e) {
                        Toast.makeText(activity,
                                activity.getString(R.string.update_download_failed, String.valueOf(e.getMessage())),
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                if (apkFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    apkFile.delete();
                }
                if (cancelled.get()) {
                    return;
                }
                LimeLog.warning("Update download failed: " + e.getMessage());
                activity.runOnUiThread(() -> {
                    progressDialog.dismiss();
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        Dialog.displayDialog(activity,
                                activity.getString(R.string.title_check_update),
                                activity.getString(R.string.update_download_failed, String.valueOf(e.getMessage())),
                                false);
                    }
                });
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }, "app-update-download").start();
    }

    private static ReleaseInfo fetchLatestRelease() throws Exception {
        String body = fetchText(RELEASES_API, "application/vnd.github+json");
        JSONObject json = new JSONObject(body);
        String tagName = json.optString("tag_name", "");
        String notes = json.optString("body", "");
        JSONArray assets = json.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        String apkUrl = null;
        String apkName = null;
        long apkSize = 0;
        String shaUrl = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            String name = a.optString("name", "");
            String url = a.optString("browser_download_url", "");
            if (name.endsWith(".apk") && (apkUrl == null || name.contains("armeabi-v7a"))) {
                apkUrl = url;
                apkName = name;
                apkSize = a.optLong("size", 0);
            }
            else if ("SHA256SUMS.txt".equalsIgnoreCase(name)) {
                shaUrl = url;
            }
        }
        if (tagName.isEmpty() || apkUrl == null) {
            return null;
        }
        return new ReleaseInfo(tagName, notes, apkUrl, apkName, apkSize, shaUrl);
    }

    private static boolean verifySha256(File file, String shaUrl, String assetName) throws Exception {
        String text = fetchText(shaUrl, "text/plain");
        String expected = null;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            if (parts.length >= 2 && parts[0].length() == 64 && parts[1].contains(assetName)) {
                expected = parts[0].toLowerCase(Locale.ROOT);
                break;
            }
            if (expected == null && parts[0].length() == 64) {
                expected = parts[0].toLowerCase(Locale.ROOT);
            }
        }
        if (expected == null) {
            return true;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[16384];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        StringBuilder actual = new StringBuilder(64);
        for (byte b : digest.digest()) {
            actual.append(String.format(Locale.ROOT, "%02x", b));
        }
        return expected.equals(actual.toString());
    }

    private static String fetchText(String url, String accept) throws IOException {
        HttpURLConnection conn = openConnectionFollowRedirects(url, accept);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConnectionFollowRedirects(String initialUrl) throws IOException {
        return openConnectionFollowRedirects(initialUrl, null);
    }

    private static HttpURLConnection openConnectionFollowRedirects(String initialUrl, String accept) throws IOException {
        String current = initialUrl;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            if (accept != null) {
                conn.setRequestProperty("Accept", accept);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    public static boolean isNewer(String remoteTag, String currentVersion) {
        if (remoteTag == null || currentVersion == null) {
            return false;
        }
        String r = stripLeadingV(remoteTag.trim());
        String c = stripLeadingV(currentVersion.trim());
        String[] rParts = r.split("-", 2);
        String[] cParts = c.split("-", 2);
        int[] rCore = parseInts(rParts[0]);
        int[] cCore = parseInts(cParts[0]);
        int len = Math.max(rCore.length, cCore.length);
        for (int i = 0; i < len; i++) {
            int rv = i < rCore.length ? rCore[i] : 0;
            int cv = i < cCore.length ? cCore[i] : 0;
            if (rv != cv) {
                return rv > cv;
            }
        }
        boolean rHasSuffix = rParts.length > 1 && !rParts[1].isEmpty();
        boolean cHasSuffix = cParts.length > 1 && !cParts[1].isEmpty();
        if (rHasSuffix != cHasSuffix) {
            return rHasSuffix;
        }
        if (!rHasSuffix) {
            return false;
        }
        int rNum = parseTrailingInt(rParts[1]);
        int cNum = parseTrailingInt(cParts[1]);
        if (rNum >= 0 && cNum >= 0 && rNum != cNum) {
            return rNum > cNum;
        }
        return rParts[1].compareToIgnoreCase(cParts[1]) > 0;
    }

    private static String stripLeadingV(String s) {
        return (s.startsWith("v") || s.startsWith("V")) ? s.substring(1) : s;
    }

    private static int[] parseInts(String version) {
        String[] segs = version.split("\\.");
        int[] out = new int[segs.length];
        for (int i = 0; i < segs.length; i++) {
            try {
                out[i] = Integer.parseInt(segs[i].replaceAll("[^0-9]", ""));
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }

    private static int parseTrailingInt(String s) {
        int end = s.length();
        while (end > 0 && Character.isDigit(s.charAt(end - 1))) {
            end--;
        }
        if (end < s.length()) {
            try {
                return Integer.parseInt(s.substring(end));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }
}
