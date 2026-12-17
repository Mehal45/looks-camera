package com.mehal.lookscamera;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.LinearLayout;

import androidx.core.content.FileProvider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Checks GitHub for a newer build when the app opens. If there is one, offers to download and install it
 * right inside the app.
 */
final class Updater {
    private static final String BASE = "https://github.com/Mehal45/looks-camera/releases/latest/download/";
    private static boolean checkedThisRun = false;

    private final Activity act;
    private File pendingApk;

    Updater(Activity act) {
        this.act = act;
    }

    /** Looks for an update in the background; shows the popup only if a newer version exists. */
    void check() {
        if (checkedThisRun) return;
        checkedThisRun = true;
        new Thread(() -> {
            try {
                String text = fetchText(BASE + "version.txt").trim();
                long latest = Long.parseLong(text);
                if (latest > installedVersion()) act.runOnUiThread(() -> offer(latest));
            } catch (Exception ignored) {
                // No internet or GitHub unreachable: just try again next time.
            }
        }, "update-check").start();
    }

    /** Called from the activity's onResume: finishes an install that was waiting for permission. */
    void resume() {
        if (pendingApk != null && canInstall()) {
            File f = pendingApk;
            pendingApk = null;
            install(f);
        }
    }

    private long installedVersion() throws Exception {
        PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }

    private void offer(long latest) {
        if (act.isFinishing() || act.isDestroyed()) return;
        new AlertDialog.Builder(act)
                .setTitle("Update available")
                .setMessage("A new version of Looks Camera is ready (1.0." + latest + "). Update now?")
                .setPositiveButton("Update", (d, w) -> download())
                .setNegativeButton("Later", null)
                .show();
    }

    private void download() {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * act.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad / 2);
        ProgressBar bar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        TextView pct = new TextView(act);
        pct.setText("Starting…");
        box.addView(bar);
        box.addView(pct);
        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("Downloading update")
                .setView(box)
                .setCancelable(false)
                .show();

        new Thread(() -> {
            try {
                File dir = new File(act.getCacheDir(), "updates");
                dir.mkdirs();
                File apk = new File(dir, "LooksCamera.apk");
                HttpURLConnection c = open(BASE + "LooksCamera.apk");
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int n, lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int p = (int) (done * 100 / total);
                            if (p != lastPct) {
                                lastPct = p;
                                long mb = done / (1024 * 1024), tmb = total / (1024 * 1024);
                                act.runOnUiThread(() -> {
                                    bar.setProgress(p);
                                    pct.setText(p + "%  (" + mb + " / " + tmb + " MB)");
                                });
                            }
                        }
                    }
                } finally {
                    c.disconnect();
                }
                act.runOnUiThread(() -> {
                    dlg.dismiss();
                    if (canInstall()) {
                        install(apk);
                    } else {
                        // First time only: Android asks to allow this app to install updates.
                        pendingApk = apk;
                        new AlertDialog.Builder(act)
                                .setTitle("One-time permission")
                                .setMessage("Turn on \"Allow from this source\" on the next screen, then come back to finish the update.")
                                .setPositiveButton("OK", (d, w) -> act.startActivity(new Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + act.getPackageName()))))
                                .setNegativeButton("Cancel", (d, w) -> pendingApk = null)
                                .show();
                    }
                });
            } catch (Exception e) {
                act.runOnUiThread(() -> {
                    dlg.dismiss();
                    new AlertDialog.Builder(act)
                            .setTitle("Update failed")
                            .setMessage("Couldn't download the update. Check your internet and try again next time you open the app.")
                            .setPositiveButton("OK", null)
                            .show();
                });
            }
        }, "update-download").start();
    }

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || act.getPackageManager().canRequestPackageInstalls();
    }

    private void install(File apk) {
        Uri uri = FileProvider.getUriForFile(act, act.getPackageName() + ".updates", apk);
        act.startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static HttpURLConnection open(String url) throws Exception {
        // Follow GitHub's redirect to its download server by hand (works across hosts).
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "LooksCamera-updater");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                url = new URL(new URL(url), next).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new Exception("HTTP " + code);
            }
            return c;
        }
        throw new Exception("Too many redirects");
    }

    private static String fetchText(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }
}
