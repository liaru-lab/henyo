package link.liaru.henyo;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import java.util.TreeMap;

public final class DeliveryActivity extends Activity {
    private static DeliveryActivity visible;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes = (prefs, key) -> render();
    private LinearLayout list;
    private int ink, muted, surface, blue;

    static boolean confirm(Intent intent) {
        if (visible == null || intent == null || visible.isFinishing()) return false;
        try {
            visible.startActivity(intent);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        ink = dark ? 0xfff5f5f7 : 0xff18181b;
        muted = dark ? 0xffb2b2ba : 0xff626269;
        surface = dark ? 0xff1c1c1e : 0xffffffff;
        blue = dark ? 0xff68b6ff : 0xff005fc7;
        int paper = dark ? 0xff000000 : 0xfff2f2f7;
        getWindow().setStatusBarColor(paper);
        getWindow().setNavigationBarColor(paper);
        if (!dark) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(paper);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        if (Build.VERSION.SDK_INT >= 34) list.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES);
        int inset = Math.max(dp(20), (getResources().getDisplayMetrics().widthPixels - dp(580)) / 2);
        list.setPadding(inset, dp(6), inset, dp(40));
        scroll.addView(list);
        setContentView(scroll);
    }

    @Override protected void onResume() {
        super.onResume();
        visible = this;
        Delivery.prefs(this).registerOnSharedPreferenceChangeListener(changes);
        render();
    }

    @Override protected void onPause() {
        if (visible == this) visible = null;
        Delivery.prefs(this).unregisterOnSharedPreferenceChangeListener(changes);
        super.onPause();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(LinearLayout parent, String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(4), 0, dp(4));
        parent.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private LinearLayout group() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(16));
        background.setColor(surface);
        box.setBackground(background);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.setMargins(0, dp(10), 0, dp(22));
        list.addView(box, layout);
        return box;
    }

    private void action(LinearLayout parent, String value, int color, View.OnClickListener click) {
        TextView link = text(parent, value, 17, color);
        link.setMinHeight(dp(48));
        link.setGravity(Gravity.CENTER_VERTICAL);
        link.setFilterTouchesWhenObscured(true);
        android.util.TypedValue highlight = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, highlight, true);
        link.setBackgroundResource(highlight.resourceId);
        link.setOnClickListener(click);
    }

    private String failure(String reason) {
        switch (reason) {
            case "confirmation_required": return "Android needs your confirmation.";
            case "cancelled":
            case "android_status_" + PackageInstaller.STATUS_FAILURE_ABORTED: return "Installation cancelled.";
            case "android_status_" + PackageInstaller.STATUS_FAILURE_STORAGE: return "Free up storage and try again.";
            case "android_status_" + PackageInstaller.STATUS_FAILURE_BLOCKED: return "Android blocked this installation.";
            case "android_status_" + PackageInstaller.STATUS_FAILURE_INVALID: return "Android rejected this APK.";
            case "android_status_" + PackageInstaller.STATUS_FAILURE_CONFLICT: return "Another installed app conflicts with this APK.";
            case "android_status_" + PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "This build is incompatible with this device.";
            default: return "Installation failed. Review the APK and try again.";
        }
    }

    private void render() {
        list.removeAllViews();
        action(list, "‹  Henyo", blue, v -> finish());
        TextView title = text(list, "App deliveries", 32, ink);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(-0.035f);
        title.setPadding(0, dp(8), 0, dp(18));
        JSONObject item = Delivery.status(this);
        String state = item.optString("state");
        String hash = item.optString("sha256");
        String name = item.optString("package");
        SharedPreferences prefs = Delivery.prefs(this);
        if ("empty".equals(state)) {
            text(list, "No deliveries yet", 20, ink).setTypeface(Typeface.DEFAULT_BOLD);
            text(list, "Allow APK delivery for a paired client, then send an APK with henyo deliver.", 16, muted);
        } else {
            LinearLayout box = group();
            if ("receiving".equals(state)) {
                text(box, "Receiving APK", 19, ink);
                text(box, android.text.format.Formatter.formatFileSize(this, item.optLong("size")), 16, ink);
                text(box, "If interrupted, send the same file again to resume.", 15, muted);
            } else {
                String label = item.optString("label", "");
                text(box, label.isEmpty() ? name : label, 21, ink).setTypeface(Typeface.DEFAULT_BOLD);
                if (!label.isEmpty()) text(box, name, 15, muted);
                String previous = item.has("installedCode") ? item.optLong("installedCode") + " → " : "";
                text(box, "Version " + item.optString("version", "—") + "   ·   Build "
                        + previous + item.optLong("versionCode"), 16, ink);
                text(box, "Signing certificate · SHA-256", 14, muted).setPadding(0, dp(16), 0, 0);
                TextView signer = text(box, item.optString("signer"), 13, muted);
                signer.setTypeface(Typeface.MONOSPACE);
                signer.setTextIsSelectable(true);
                if ("installed".equals(state)) {
                    text(box, "Installed", 17, ink);
                    if (Build.VERSION.SDK_INT >= 31) {
                        updateSwitch(box, "Automatic updates", name, item.optString("signer"));
                    }
                } else if ("installing".equals(state)) {
                    text(box, "Waiting for Android…", 17, muted);
                    action(box, "Cancel request", muted, v -> new Thread(() -> Delivery.cancel(getApplicationContext(), hash)).start());
                } else {
                    if ("failed".equals(state)) {
                        text(box, failure(item.optString("reason")), 15, ink);
                    }
                    if (getPackageManager().canRequestPackageInstalls()) {
                        action(box, item.has("installedCode") ? "Review update" : "Review installation", blue, v -> {
                            v.setEnabled(false);
                            new Thread(() -> Delivery.install(getApplicationContext(), hash, false, null)).start();
                        });
                    } else {
                        action(box, "Allow installs from Henyo", blue, v -> {
                            try {
                                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + getPackageName())));
                            } catch (RuntimeException unavailable) {
                                Toast.makeText(this, "Open Install unknown apps in Settings", Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }
            }
            if (!"installing".equals(state)) {
                action(box, "installed".equals(state) ? "Done" : "Discard APK", muted,
                        v -> new Thread(() -> Delivery.discard(getApplicationContext(), hash)).start());
            }
        }
        LinearLayout trusted = null;
        for (String key : new TreeMap<>(prefs.getAll()).keySet()) {
            if (!key.startsWith(Delivery.TRUST)) continue;
            String pkg = key.substring(Delivery.TRUST.length());
            if (pkg.equals(name) && "installed".equals(state)) continue;
            if (trusted == null) {
                text(list, "Automatic updates", 20, ink).setTypeface(Typeface.DEFAULT_BOLD);
                trusted = group();
            }
            updateSwitch(trusted, pkg, pkg, prefs.getString(key, ""));
        }
    }

    private void updateSwitch(LinearLayout parent, String label, String name, String signer) {
        SharedPreferences prefs = Delivery.prefs(this);
        String key = Delivery.TRUST + name;
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setTextSize(16);
        toggle.setTextColor(ink);
        toggle.setMinHeight(dp(52));
        toggle.setFilterTouchesWhenObscured(true);
        toggle.setChecked(signer.equals(prefs.getString(key, null)));
        toggle.setOnCheckedChangeListener((button, enabled) ->
                prefs.edit().putString(key, enabled ? signer : null).apply());
        parent.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
    }
}
