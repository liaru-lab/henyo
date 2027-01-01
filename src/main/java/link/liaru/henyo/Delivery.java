package link.liaru.henyo;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class Delivery {
    static final long LIMIT = 256L * 1024 * 1024;
    static final String TRUST = "updates.";
    private static final String ITEM = "item";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("delivery", Context.MODE_PRIVATE);
    }

    private static File apk(Context context) {
        return new File(context.getNoBackupFilesDir(), "delivery.apk");
    }

    private static JSONObject result(boolean ok, String key, String value) {
        try {
            return new JSONObject().put("ok", ok).put(key, value);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static JSONObject status(Context context) {
        try {
            String saved = prefs(context).getString(ITEM, null);
            return saved == null ? result(true, "state", "empty") : new JSONObject(saved);
        } catch (JSONException invalid) {
            return result(false, "error", "invalid_state");
        }
    }

    static void save(Context context, JSONObject item, String state) throws JSONException {
        item.put("state", state);
        if (!prefs(context).edit().putString(ITEM, item.toString()).commit()) {
            throw new IllegalStateException("Cannot persist delivery");
        }
    }

    static synchronized JSONObject receive(Context context, String body, Runnable authorize) {
        authorize.run();
        try {
            JSONObject request = new JSONObject(body);
            String hash = request.getString("sha256");
            long size = request.getLong("size");
            if (!hash.matches("[a-f0-9]{64}") || size <= 0 || size > LIMIT) {
                return result(false, "error", "invalid_metadata");
            }
            JSONObject item = status(context);
            String state = item.optString("state");
            boolean same = hash.equals(item.optString("sha256")) && size == item.optLong("size");
            File file = apk(context);
            switch (request.getString("action")) {
                case "begin":
                    if (same && !"receiving".equals(state)) return item;
                    if ("installing".equals(state) || "review".equals(state) || "failed".equals(state)) {
                        return result(false, "error", "inbox_busy");
                    }
                    if (!same || file.length() > size) {
                        if (file.exists() && !file.delete()) throw new IOException();
                        item = result(true, "sha256", hash).put("size", size);
                        save(context, item, "receiving");
                    }
                    return item.put("offset", file.length());
                case "chunk":
                    if (!same || !"receiving".equals(state)) {
                        return result(false, "error", "offset_conflict");
                    }
                    byte[] bytes = Base64.decode(request.getString("data"), Base64.NO_WRAP);
                    try {
                        DeliveryPolicy.append(file, request.getLong("offset"), size, bytes);
                    } catch (IllegalArgumentException invalid) {
                        return result(false, "error", invalid.getMessage());
                    }
                    return item.put("offset", file.length());
                case "finish":
                    if (!same || !"receiving".equals(state) || file.length() != size) {
                        return result(false, "error", "incomplete_upload");
                    }
                    if (!hash.equals(digest(file))) {
                        discard(context, hash);
                        return result(false, "error", "digest_mismatch");
                    }
                    try {
                        inspect(context, item);
                    } catch (IllegalArgumentException invalid) {
                        discard(context, hash);
                        return result(false, "error", invalid.getMessage());
                    }
                    save(context, item, "review");
                    if (canUpdate(context, item)) install(context, hash, true, authorize);
                    return status(context);
                default:
                    return result(false, "error", "unknown_action");
            }
        } catch (JSONException | IllegalArgumentException invalid) {
            return result(false, "error", "invalid_request");
        } catch (IOException | RuntimeException failure) {
            return result(false, "error", "delivery_failed");
        }
    }

    static synchronized void discard(Context context, String hash) {
        JSONObject item = status(context);
        if (!hash.equals(item.optString("sha256")) || "installing".equals(item.optString("state"))) return;
        prefs(context).edit().remove(ITEM).commit();
        apk(context).delete();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder value = new StringBuilder();
        for (byte b : digest) value.append(String.format("%02x", b & 255));
        return value.toString();
    }

    private static String digest(File file) throws IOException {
        MessageDigest digest = sha256();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }

    private static String signer(PackageInfo info) {
        Signature[] signatures = Build.VERSION.SDK_INT >= 28 && info.signingInfo != null
                ? info.signingInfo.getApkContentsSigners() : info.signatures;
        if (signatures == null || signatures.length != 1) throw new IllegalArgumentException("invalid_signer");
        return hex(sha256().digest(signatures[0].toByteArray()));
    }

    private static long version(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static void inspect(Context context, JSONObject item) throws JSONException {
        PackageManager manager = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo info = manager.getPackageArchiveInfo(apk(context).getPath(), flags);
        if (info == null || info.applicationInfo == null) throw new IllegalArgumentException("invalid_apk");
        String name = info.packageName;
        if (context.getPackageName().equals(name)) throw new IllegalArgumentException("self_install");
        String certificate = signer(info);
        info.applicationInfo.sourceDir = apk(context).getPath();
        info.applicationInfo.publicSourceDir = info.applicationInfo.sourceDir;
        String label = info.applicationInfo.loadLabel(manager).toString().trim();
        if (label.length() > 100 || label.equals(name)) label = "";
        item.put("package", name).put("signer", certificate).put("versionCode", version(info))
                .put("version", info.versionName).put("label", label);
        item.remove("installedCode");
        try {
            PackageInfo current = manager.getPackageInfo(name, flags);
            DeliveryPolicy.checkUpdate(certificate, signer(current), version(info), version(current));
            item.put("installedCode", version(current));
        } catch (PackageManager.NameNotFoundException firstInstall) {
            // Always present new installs for local review.
        }
    }

    private static boolean canUpdate(Context context, JSONObject item) throws JSONException {
        return DeliveryPolicy.automatic(Build.VERSION.SDK_INT, item.has("installedCode"),
                context.getPackageManager().canRequestPackageInstalls(), item.getString("signer"),
                prefs(context).getString(TRUST + item.getString("package"), ""));
    }

    static synchronized void install(Context context, String hash, boolean automatic, Runnable authorize) {
        JSONObject item = status(context);
        String state = item.optString("state");
        if (!hash.equals(item.optString("sha256")) || !("review".equals(state) || "failed".equals(state))) return;
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        int id = -1;
        try {
            if (!automatic && !hash.equals(digest(apk(context)))) throw new IOException();
            inspect(context, item);
            String name = item.getString("package");
            if (automatic && !canUpdate(context, item)) return;
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(name);
            params.setSize(item.getLong("size"));
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(automatic ? PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                        : PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            }
            id = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(id)) {
                try (FileInputStream in = new FileInputStream(apk(context));
                     OutputStream out = session.openWrite("base.apk", 0, item.getLong("size"))) {
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                    session.fsync(out);
                }
                Intent callback = new Intent(context, InstallResult.class).setAction("install." + id);
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                PendingIntent pending = PendingIntent.getBroadcast(context, id, callback, flags);
                item.remove("reason");
                save(context, item.put("session", id).put("automatic", automatic), "installing");
                if (automatic) {
                    authorize.run();
                    if (!canUpdate(context, item)) throw new IllegalStateException("Permission revoked");
                }
                session.commit(pending.getIntentSender());
            }
        } catch (Exception error) {
            abandon(context, id);
            fail(context, item, "install_failed");
        }
    }

    static synchronized void cancel(Context context, String hash) {
        JSONObject item = status(context);
        if (!hash.equals(item.optString("sha256")) || !"installing".equals(item.optString("state"))) return;
        abandon(context, item.optInt("session", -1));
        fail(context, item, "cancelled");
    }

    static void abandon(Context context, int id) {
        if (id < 0) return;
        try {
            context.getPackageManager().getPackageInstaller().abandonSession(id);
        } catch (RuntimeException alreadyClosed) {
            // Android may already have disposed of the session.
        }
    }

    static void fail(Context context, JSONObject item, String reason) {
        try {
            save(context, item.put("reason", reason), "failed");
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static synchronized void onResult(Context context, Intent intent) {
        JSONObject item = status(context);
        int id = item.optInt("session", -1);
        if (id < 0 || !("install." + id).equals(intent.getAction())
                || !"installing".equals(item.optString("state"))) return;
        int code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (!item.optBoolean("automatic") && DeliveryActivity.confirm(confirmation)) return;
            abandon(context, id);
            fail(context, item, "confirmation_required");
        } else if (code == PackageInstaller.STATUS_SUCCESS) {
            try {
                save(context, item, "installed");
                apk(context).delete();
            } catch (JSONException impossible) {
                throw new AssertionError(impossible);
            }
        } else {
            fail(context, item, "android_status_" + code);
        }
    }
}
