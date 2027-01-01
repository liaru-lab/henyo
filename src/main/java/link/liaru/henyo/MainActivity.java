package link.liaru.henyo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {
    private static final int COLOR_BACKGROUND = Color.rgb(245, 247, 251);
    private static final int COLOR_TEXT = Color.rgb(32, 34, 40);
    private static final int COLOR_MUTED = Color.rgb(92, 96, 105);
    private static final int COLOR_ACCENT = Color.rgb(55, 83, 160);
    private static final int COLOR_DANGER = Color.rgb(180, 45, 55);
    private static final int COLOR_DANGER_BACKGROUND = Color.rgb(255, 235, 237);
    private static final int ID_BIND_LOCALHOST = 1001;
    private static final int ID_BIND_ALL_INTERFACES = 1002;
    private static final int REQUEST_TERMUX_RUN_COMMAND = 2001;
    private static final String TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::updateStatus;

    private TextView status;
    private Button controlButton;
    private TextView excludedAppsSummary;
    private TextView pairingStatus;
    private TextView pairingCode;
    private TextView pairingNextCode;
    private TextView pairingDetails;
    private PairingRingView pairingRing;
    private TextView message;
    private LinearLayout tokenList;
    private Switch remoteEnabled;
    private Switch tailscaleWatchdogEnabled;
    private RadioGroup bindHostGroup;
    private EditText cidrs;
    private TextView assistanceStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BACKGROUND);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        root.addView(sectionTitle("Henyo Accessibility Bridge"));
        TextView intro = bodyText();
        intro.setText("A local-first control bridge for secure device automation.");
        intro.setTextColor(COLOR_MUTED);
        root.addView(intro);
        status = bodyText();
        root.addView(status);
        controlButton = new Button(this);
        controlButton.setOnClickListener(v -> handler.post(() -> {
            HenyoAccessibilityService.setControlStopped(this,
                    !HenyoAccessibilityService.isControlStopped(this));
            updateStatus();
        }));
        root.addView(controlButton);
        TextView deliveries = label("App deliveries   ›");
        deliveries.setTextColor(COLOR_ACCENT);
        deliveries.setGravity(android.view.Gravity.CENTER_VERTICAL);
        deliveries.setMinHeight(dp(52));
        deliveries.setOnClickListener(v -> startActivity(new Intent(this, DeliveryActivity.class)));
        root.addView(deliveries);

        root.addView(sectionTitle("Targeting"));
        TextView targetingHelp = bodyText();
        targetingHelp.setText("Henyo will not choose excluded apps as automation targets. This changes target selection only; it does not hide those windows from Android.");
        root.addView(targetingHelp);
        excludedAppsSummary = bodyText();
        root.addView(excludedAppsSummary);
        Button chooseExcludedApps = new Button(this);
        chooseExcludedApps.setText("Choose Excluded Apps");
        chooseExcludedApps.setOnClickListener((View v) -> showExcludedAppPicker());
        styleSecondaryButton(chooseExcludedApps);
        root.addView(chooseExcludedApps);

        root.addView(sectionTitle("Observation effect"));
        TextView observationHelp = bodyText();
        observationHelp.setText("Choose a cue for screen observations. The connection indicator remains visible.");
        root.addView(observationHelp);
        RadioGroup observationModes = new RadioGroup(this);
        ObservationEffectModel.Mode[] modes = ObservationEffectModel.Mode.values();
        for (int i = 0; i < modes.length; i++) observationModes.addView(radio(3001 + i, modes[i].label));
        observationModes.check(3001 + HenyoAccessibilityService.observationMode(this).ordinal());
        observationModes.setOnCheckedChangeListener((group, id) -> {
            int index = id - 3001;
            if (index >= 0 && index < modes.length) HenyoAccessibilityService.setObservationMode(this, modes[index]);
        });
        root.addView(observationModes);

        root.addView(sectionTitle("Message appearance"));
        root.addView(label("Message background opacity"));
        TextView opacityValue = bodyText();
        int initialOpacity = HenyoAccessibilityService.messageBackgroundOpacity(this);
        opacityValue.setText(initialOpacity + "%");
        root.addView(opacityValue);
        MessagePanelPreview panelPreview = new MessagePanelPreview(this, initialOpacity);
        android.widget.SeekBar opacitySlider = new android.widget.SeekBar(this);
        opacitySlider.setMax(100);
        opacitySlider.setProgress(initialOpacity);
        opacitySlider.setContentDescription("Message background opacity");
        opacitySlider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar bar, int progress, boolean fromUser) {
                opacityValue.setText(progress + "%");
                panelPreview.setOpacity(progress);
                HenyoAccessibilityService.setMessageBackgroundOpacity(MainActivity.this, progress);
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar) {}
            public void onStopTrackingTouch(android.widget.SeekBar bar) {}
        });
        root.addView(opacitySlider);
        root.addView(panelPreview, new LinearLayout.LayoutParams(-1, dp(216)));
        Switch darkPreview = new Switch(this);
        darkPreview.setText("Preview on dark background");
        darkPreview.setOnCheckedChangeListener((button, checked) -> panelPreview.setDark(checked));
        root.addView(darkPreview);
        Button resetOpacity = new Button(this);
        resetOpacity.setText("Reset to default");
        resetOpacity.setOnClickListener(v -> opacitySlider.setProgress(MessagePanelStyle.DEFAULT_OPACITY));
        styleSecondaryButton(resetOpacity);
        root.addView(resetOpacity);

        root.addView(sectionTitle("On-device assistance"));
        D1Runtime assistance = D1Runtime.get(this);
        Switch enableAssistance = new Switch(this);
        enableAssistance.setText("Enable on-device assistance");
        enableAssistance.setChecked(assistance.enabled());
        enableAssistance.setOnCheckedChangeListener((button, checked) -> {
            assistance.setEnabled(checked);
            handler.post(this::updateStatus);
        });
        root.addView(enableAssistance);
        TextView assistanceHelp = bodyText();
        assistanceHelp.setText("Optional local d1 model for agent-defined UI checks. Requires a supported NPU and a separate 1.02 GiB model download. Existing control works with this off.");
        root.addView(assistanceHelp);
        assistanceStatus = bodyText();
        assistanceStatus.setText(assistance.statusText());
        root.addView(assistanceStatus);
        Button downloadModel = new Button(this);
        downloadModel.setText("Download model");
        downloadModel.setOnClickListener(v -> {
            if (!assistance.enabled()) showMessage("Enable on-device assistance first.");
            else { assistance.download(); handler.post(this::updateStatus); }
        });
        styleSecondaryButton(downloadModel);
        root.addView(downloadModel);
        Button prepareModel = new Button(this);
        prepareModel.setText("Prepare model");
        prepareModel.setOnClickListener(v -> { assistance.prepare(); handler.post(this::updateStatus); });
        styleSecondaryButton(prepareModel);
        root.addView(prepareModel);

        root.addView(sectionTitle("Remote Access"));
        remoteEnabled = new Switch(this);
        remoteEnabled.setText("Enable remote access");
        root.addView(remoteEnabled);

        bindHostGroup = new RadioGroup(this);
        bindHostGroup.setOrientation(RadioGroup.VERTICAL);
        bindHostGroup.addView(radio(ID_BIND_LOCALHOST, "Listen on 127.0.0.1 only"));
        bindHostGroup.addView(radio(ID_BIND_ALL_INTERFACES, "Listen on 0.0.0.0"));
        root.addView(bindHostGroup);

        cidrs = new EditText(this);
        cidrs.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        cidrs.setMinLines(3);
        cidrs.setSingleLine(false);
        cidrs.setHint("100.64.0.0/10\nfd7a:115c:a1e0::/48");
        root.addView(label("Allowed CIDRs, one per line"));
        root.addView(cidrs);

        Button saveRemoteAccess = new Button(this);
        saveRemoteAccess.setText("Save Remote Access");
        saveRemoteAccess.setOnClickListener((View v) -> saveRemoteAccess());
        stylePrimaryButton(saveRemoteAccess);
        root.addView(saveRemoteAccess);

        Button openDeveloperOptions = new Button(this);
        openDeveloperOptions.setText("Open Android Developer Options");
        openDeveloperOptions.setOnClickListener((View v) -> openDeveloperOptions());
        styleSecondaryButton(openDeveloperOptions);
        root.addView(openDeveloperOptions);

        root.addView(sectionTitle("Connectivity Watchdog"));
        tailscaleWatchdogEnabled = new Switch(this);
        tailscaleWatchdogEnabled.setText("Auto-recover Tailscale VPN");
        tailscaleWatchdogEnabled.setChecked(TailscaleWatchdog.isEnabled(this));
        tailscaleWatchdogEnabled.setOnCheckedChangeListener((button, enabled) -> {
            HenyoAccessibilityService.setTailscaleWatchdogEnabled(this, enabled);
            showMessage("Tailscale watchdog " + (enabled ? "enabled." : "disabled."));
        });
        root.addView(tailscaleWatchdogEnabled);
        TextView watchdogHelp = bodyText();
        watchdogHelp.setText("While remote access is enabled, Henyo checks for an Android VPN and opens Tailscale when the VPN disappears. Recovery attempts are rate limited.");
        root.addView(watchdogHelp);

        root.addView(sectionTitle("Pairing"));
        pairingStatus = bodyText();
        root.addView(pairingStatus);
        pairingCode = new TextView(this);
        pairingCode.setGravity(Gravity.CENTER);
        pairingCode.setTextSize(42);
        pairingCode.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairingCode.setPadding(0, dp(8), 0, dp(2));
        root.addView(pairingCode);

        pairingRing = new PairingRingView(this);
        LinearLayout.LayoutParams ringParams = new LinearLayout.LayoutParams(dp(120), dp(120));
        ringParams.gravity = Gravity.CENTER_HORIZONTAL;
        ringParams.setMargins(0, dp(4), 0, dp(8));
        root.addView(pairingRing, ringParams);

        pairingNextCode = bodyText();
        pairingNextCode.setGravity(Gravity.CENTER);
        pairingNextCode.setTypeface(Typeface.MONOSPACE);
        root.addView(pairingNextCode);

        pairingDetails = bodyText();
        pairingDetails.setGravity(Gravity.CENTER);
        root.addView(pairingDetails);

        Button startPairing = new Button(this);
        startPairing.setText("Start Remote Pairing");
        stylePrimaryButton(startPairing);
        startPairing.setOnClickListener((View v) -> {
            PairingSessionManager.StartResult result = PairingSessionManager.get().start(null, "MainActivity");
            if (!result.ok) showMessage("Pairing is already active.");
            updateStatus();
        });
        root.addView(startPairing);

        Button cancelPairing = new Button(this);
        cancelPairing.setText("Cancel Remote Pairing");
        styleSecondaryButton(cancelPairing);
        cancelPairing.setOnClickListener((View v) -> {
            PairingSessionManager.get().cancel();
            updateStatus();
        });
        root.addView(cancelPairing);

        root.addView(sectionTitle("Registered Clients"));
        TextView commandWarning = bodyText();
        commandWarning.setText("Termux command execution is disabled by default. Enabling it for a client grants that paired device the ability to run arbitrary commands with your full Termux user access.");
        root.addView(commandWarning);
        tokenList = new LinearLayout(this);
        tokenList.setOrientation(LinearLayout.VERTICAL);
        root.addView(tokenList);

        Button refreshTokens = new Button(this);
        refreshTokens.setText("Refresh Clients");
        refreshTokens.setOnClickListener((View v) -> updateStatus());
        styleSecondaryButton(refreshTokens);
        root.addView(refreshTokens);

        Button openSettings = new Button(this);
        openSettings.setText("Open Accessibility Settings");
        styleSecondaryButton(openSettings);
        openSettings.setOnClickListener((View v) ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(openSettings);

        message = bodyText();
        root.addView(message);

        setContentView(scroll);
        loadRemoteAccessFields();
        updateExcludedAppsSummary();
        updateStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refresh);
        refresh.run();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    private void loadRemoteAccessFields() {
        RemoteAccessConfig config = RemoteAccessConfig.load(this);
        remoteEnabled.setChecked(config.enabled);
        bindHostGroup.check("0.0.0.0".equals(config.bindHost) ? ID_BIND_ALL_INTERFACES : ID_BIND_LOCALHOST);
        cidrs.setText(joinLines(config.allowedCidrs));
    }

    private void saveRemoteAccess() {
        RemoteAccessConfig.Update update = new RemoteAccessConfig.Update();
        update.enabled = remoteEnabled.isChecked();
        update.bindHost = bindHostGroup.getCheckedRadioButtonId() == ID_BIND_ALL_INTERFACES ? "0.0.0.0" : "127.0.0.1";
        update.port = RemoteAccessConfig.DEFAULT_PORT;
        update.allowedCidrs = parseCidrs(cidrs.getText().toString());
        update.requireAuth = true;
        try {
            HenyoAccessibilityService.applyRemoteAccessConfig(this, update);
            showMessage("Remote access settings saved.");
            loadRemoteAccessFields();
        } catch (RemoteAccessConfig.ValidationException e) {
            showMessage("Invalid remote access settings: " + e.getMessage());
        } catch (IOException e) {
            showMessage("Could not bind listener: " + e.getMessage());
        }
        updateStatus();
    }

    private void showExcludedAppPicker() {
        PackageManager packageManager = getPackageManager();
        List<TargetingApp> apps = new ArrayList<>();
        for (android.content.pm.ApplicationInfo info : packageManager.getInstalledApplications(0)) {
            if (info == null || info.packageName == null || info.packageName.equals(getPackageName())) continue;
            String label = String.valueOf(info.loadLabel(packageManager));
            if (label.trim().isEmpty()) label = info.packageName;
            apps.add(new TargetingApp(label, info.packageName));
        }
        Collections.sort(apps, Comparator
                .comparing((TargetingApp app) -> app.label.toLowerCase(java.util.Locale.ROOT))
                .thenComparing(app -> app.packageName));

        Set<String> selected = new HashSet<>(ExcludedAppStore.load(this));
        CharSequence[] labels = new CharSequence[apps.size()];
        boolean[] checked = new boolean[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            TargetingApp app = apps.get(i);
            labels[i] = app.label + "\n" + app.packageName;
            checked[i] = selected.contains(app.packageName);
        }

        new AlertDialog.Builder(this)
                .setTitle("Excluded Apps")
                .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> {
                    String packageName = apps.get(which).packageName;
                    if (isChecked) selected.add(packageName);
                    else selected.remove(packageName);
                })
                .setPositiveButton("Save", (dialog, which) -> {
                    ExcludedAppStore.save(this, selected);
                    updateExcludedAppsSummary();
                    showMessage("Targeting exclusions saved.");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void updateExcludedAppsSummary() {
        int count = ExcludedAppStore.load(this).size();
        excludedAppsSummary.setText(count == 0
                ? "No apps are excluded."
                : count + (count == 1 ? " app is excluded." : " apps are excluded."));
    }

    private void updateStatus() {
        if (assistanceStatus != null) assistanceStatus.setText(D1Runtime.get(this).statusText());
        controlButton.setText(HenyoAccessibilityService.isControlStopped(this)
                ? "Resume control" : "Stop control");
        RemoteAccessConfig config = RemoteAccessConfig.load(this);
        status.setText(config.displayStatus() + "\nControl: " + HenyoAccessibilityService.controlState(this));

        PairingSessionManager manager = PairingSessionManager.get();
        long now = System.currentTimeMillis();
        PairingSessionManager.Display display = manager.displayStatusAt(now);
        PairingSessionManager.Status current = display.status;
        if (current.active && !display.currentPin.isEmpty()) {
            long remaining = Math.max(0, (current.expiresAt - now + 999) / 1000);
            boolean expiringPin = display.pinSecondsRemaining <= 10;
            pairingStatus.setText(expiringPin ? "Pairing code changes soon" : "Pairing code");
            pairingCode.setText(formatPin(display.currentPin));
            pairingRing.setCountdown(display.pinProgress, display.pinSecondsRemaining, expiringPin);
            pairingNextCode.setText((expiringPin ? "Use next code if telling an agent now: " : "Next code: ")
                    + formatPin(display.nextPin));
            pairingDetails.setText("Pairing expires in " + formatDuration(remaining) +
                    "\nAttempts remaining: " + current.attemptsRemaining +
                    "\nPairing ID: " + current.pairingId);
            setPairingDisplayVisible(true);
        } else {
            pairingStatus.setText("Remote pairing: " + current.state);
            pairingCode.setText("");
            pairingRing.setCountdown(0f, 0, false);
            pairingNextCode.setText("");
            pairingDetails.setText("");
            setPairingDisplayVisible(false);
        }

        renderTokens();
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, 1000);
    }

    private void renderTokens() {
        tokenList.removeAllViews();
        List<BearerTokenManager.TokenRecord> records = new BearerTokenManager(this).list();
        if (records.isEmpty()) {
            tokenList.addView(label("No registered clients."));
            return;
        }
        for (BearerTokenManager.TokenRecord record : records) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(16), dp(14), dp(16), dp(16));
            row.setBackground(roundBackground(Color.WHITE, dp(18)));
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowParams.setMargins(0, dp(8), 0, dp(4));
            tokenList.addView(row, rowParams);

            TextView details = bodyText();
            details.setText(tokenSummary(record));
            details.setTextColor(COLOR_TEXT);
            row.addView(details);

            if (!record.revoked) {
                TextView permissions = label("Permissions");
                permissions.setTextColor(COLOR_MUTED);
                permissions.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                addTopMargin(permissions, 8);
                row.addView(permissions);

                Switch termuxCommands = new Switch(this);
                termuxCommands.setText("Allow arbitrary commands in Termux");
                stylePermissionSwitch(termuxCommands);
                termuxCommands.setChecked(record.hasScope(BearerTokenManager.SCOPE_TERMUX_COMMAND));
                termuxCommands.setOnCheckedChangeListener((button, enabled) -> {
                    BearerTokenManager manager = new BearerTokenManager(this);
                    if (!manager.setScope(record.id, BearerTokenManager.SCOPE_TERMUX_COMMAND, enabled)) {
                        showMessage("Could not update Termux permission for " + record.name);
                        updateStatus();
                        return;
                    }
                    if (enabled && checkSelfPermission(TERMUX_RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{TERMUX_RUN_COMMAND_PERMISSION}, REQUEST_TERMUX_RUN_COMMAND);
                    }
                    if (!enabled) HenyoAccessibilityService.clientRevoked(record.id);
                    showMessage((enabled ? "Enabled" : "Disabled") + " Termux commands for " + record.name);
                    updateStatus();
                });
                row.addView(termuxCommands);

                Switch sensitiveUiControl = new Switch(this);
                sensitiveUiControl.setText("Allow protected Android controls");
                stylePermissionSwitch(sensitiveUiControl);
                sensitiveUiControl.setChecked(record.hasScope(BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL));
                sensitiveUiControl.setOnCheckedChangeListener((button, enabled) -> {
                    if (enabled && !record.hasScope(BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL)) {
                        confirmSensitiveUiControl(record);
                        return;
                    }
                    BearerTokenManager manager = new BearerTokenManager(this);
                    if (!manager.setScope(record.id, BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL, false)) {
                        showMessage("Could not update protected control permission for " + record.name);
                    } else {
                        HenyoAccessibilityService.clientRevoked(record.id);
                        showMessage("Disabled protected Android controls for " + record.name);
                    }
                    updateStatus();
                });
                row.addView(sensitiveUiControl);

                Switch adbWirelessEndpoint = new Switch(this);
                adbWirelessEndpoint.setText("Allow wireless ADB endpoint discovery");
                stylePermissionSwitch(adbWirelessEndpoint);
                adbWirelessEndpoint.setChecked(record.hasScope(BearerTokenManager.SCOPE_ADB_WIRELESS_ENDPOINT));
                adbWirelessEndpoint.setOnCheckedChangeListener((button, enabled) -> {
                    BearerTokenManager manager = new BearerTokenManager(this);
                    if (!manager.setScope(record.id, BearerTokenManager.SCOPE_ADB_WIRELESS_ENDPOINT, enabled)) {
                        showMessage("Could not update wireless ADB permission for " + record.name);
                    } else {
                        if (!enabled) HenyoAccessibilityService.clientRevoked(record.id);
                        showMessage((enabled ? "Enabled" : "Disabled") + " wireless ADB discovery for " + record.name);
                    }
                    updateStatus();
                });
                row.addView(adbWirelessEndpoint);

                Switch delivery = new Switch(this);
                delivery.setText("Allow APK delivery");
                delivery.setFilterTouchesWhenObscured(true);
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    delivery.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES);
                }
                stylePermissionSwitch(delivery);
                delivery.setChecked(record.hasScope(BearerTokenManager.SCOPE_DELIVERY));
                delivery.setOnCheckedChangeListener((button, enabled) -> {
                    if (!new BearerTokenManager(this).setScope(record.id, BearerTokenManager.SCOPE_DELIVERY, enabled)) {
                        showMessage("Could not update APK delivery permission");
                    } else if (!enabled) {
                        HenyoAccessibilityService.clientRevoked(record.id);
                    }
                    updateStatus();
                });
                row.addView(delivery);

                TextView danger = label("Danger zone");
                danger.setTextColor(COLOR_DANGER);
                danger.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                addTopMargin(danger, 16);
                row.addView(danger);

                Button revoke = new Button(this);
                revoke.setText("Revoke " + record.name);
                styleDangerButton(revoke);
                revoke.setOnClickListener((View v) -> confirmRevokeToken(record));
                row.addView(revoke);
            }
        }
    }

    private void openDeveloperOptions() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (RuntimeException error) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void confirmRevokeToken(BearerTokenManager.TokenRecord record) {
        new AlertDialog.Builder(this)
                .setTitle("Revoke client access?")
                .setMessage("This will immediately disable access for " + record.name + ". This action cannot be undone.")
                .setPositiveButton("Revoke", (dialog, which) -> {
                    if (!new BearerTokenManager(this).revoke(record.id)) {
                        showMessage("Could not revoke " + record.name);
                    } else {
                        HenyoAccessibilityService.clientRevoked(record.id);
                        showMessage("Client revoked: " + record.name);
                    }
                    updateStatus();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String tokenSummary(BearerTokenManager.TokenRecord record) {
        StringBuilder sb = new StringBuilder();
        sb.append(record.name).append(record.revoked ? " (revoked)" : " (active)");
        sb.append("\nScopes: ").append(joinComma(record.scopes));
        sb.append("\nTermux commands: ")
                .append(record.hasScope(BearerTokenManager.SCOPE_TERMUX_COMMAND) ? "allowed" : "not allowed");
        sb.append("\nProtected Android controls: ")
                .append(record.hasScope(BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL) ? "allowed" : "not allowed");
        sb.append("\nWireless ADB endpoint: ")
                .append(record.hasScope(BearerTokenManager.SCOPE_ADB_WIRELESS_ENDPOINT) ? "allowed" : "not allowed");
        sb.append("\nAPK delivery: ")
                .append(record.hasScope(BearerTokenManager.SCOPE_DELIVERY) ? "allowed" : "not allowed");
        sb.append("\nCreated: ").append(BearerTokenManager.instant(record.createdAt));
        if (record.lastUsedAt > 0) sb.append("\nLast used: ").append(BearerTokenManager.instant(record.lastUsedAt));
        if (!record.lastSourceAddress.isEmpty()) sb.append("\nLast source: ").append(record.lastSourceAddress);
        if (record.revokedAt > 0) sb.append("\nRevoked: ").append(BearerTokenManager.instant(record.revokedAt));
        return sb.toString();
    }

    private void confirmSensitiveUiControl(BearerTokenManager.TokenRecord record) {
        new AlertDialog.Builder(this)
                .setTitle("Allow protected Android controls?")
                .setMessage("Allow " + record.name + " to interact with Android controls that the platform considers sensitive or protected. Only enable this for a client you trust.")
                .setPositiveButton("Allow", (dialog, which) -> {
                    BearerTokenManager manager = new BearerTokenManager(this);
                    if (!manager.setScope(record.id, BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL, true)) {
                        showMessage("Could not update protected control permission for " + record.name);
                    } else {
                        showMessage("Enabled protected Android controls for " + record.name);
                    }
                    updateStatus();
                })
                .setNegativeButton("Cancel", (dialog, which) -> updateStatus())
                .setOnCancelListener(dialog -> updateStatus())
                .show();
    }

    private TextView sectionTitle(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(22);
        view.setTextColor(COLOR_TEXT);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, dp(22), 0, dp(8));
        return view;
    }

    private TextView bodyText() {
        TextView view = new TextView(this);
        view.setTextSize(15);
        view.setTextColor(COLOR_TEXT);
        view.setPadding(0, dp(4), 0, dp(8));
        return view;
    }

    private TextView label(String text) {
        TextView view = bodyText();
        view.setText(text);
        return view;
    }

    private RadioButton radio(int id, String text) {
        RadioButton button = new RadioButton(this);
        button.setId(id);
        button.setText(text);
        return button;
    }

    private void stylePrimaryButton(Button button) {
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setBackgroundTintList(ColorStateList.valueOf(COLOR_ACCENT));
        button.setMinHeight(dp(48));
    }

    private void styleSecondaryButton(Button button) {
        button.setAllCaps(false);
        button.setTextColor(COLOR_ACCENT);
        button.setBackgroundTintList(ColorStateList.valueOf(Color.rgb(228, 234, 249)));
        button.setMinHeight(dp(48));
    }

    private void styleDangerButton(Button button) {
        button.setAllCaps(false);
        button.setTextColor(COLOR_DANGER);
        button.setBackgroundTintList(ColorStateList.valueOf(COLOR_DANGER_BACKGROUND));
        button.setMinHeight(dp(48));
    }

    private void stylePermissionSwitch(Switch toggle) {
        toggle.setTextColor(COLOR_TEXT);
        toggle.setMinHeight(dp(52));
        toggle.setPadding(0, dp(3), 0, dp(3));
    }

    private void addTopMargin(View view, int marginDp) {
        ViewGroup.LayoutParams raw = view.getLayoutParams();
        LinearLayout.LayoutParams params = raw instanceof LinearLayout.LayoutParams
                ? (LinearLayout.LayoutParams) raw
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(marginDp), 0, 0);
        view.setLayoutParams(params);
    }

    private GradientDrawable roundBackground(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(radius);
        return background;
    }

    private void setPairingDisplayVisible(boolean visible) {
        int state = visible ? View.VISIBLE : View.GONE;
        pairingCode.setVisibility(state);
        pairingRing.setVisibility(state);
        pairingNextCode.setVisibility(state);
        pairingDetails.setVisibility(state);
    }

    private static String formatPin(String pin) {
        if (pin == null) return "";
        String clean = pin.trim();
        if (clean.length() == 6) return clean.substring(0, 3) + " " + clean.substring(3);
        return clean;
    }

    private static String formatDuration(long seconds) {
        long safe = Math.max(0, seconds);
        long minutes = safe / 60;
        long rest = safe % 60;
        if (minutes <= 0) return rest + "s";
        return minutes + "m " + String.format(java.util.Locale.ROOT, "%02d", rest) + "s";
    }

    private static final class TargetingApp {
        final String label;
        final String packageName;

        TargetingApp(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    private void showMessage(String text) {
        if (message != null) message.setText(text);
    }

    private static List<String> parseCidrs(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String line : raw.split("\\n", -1)) {
            String value = line.trim();
            if (!value.isEmpty()) out.add(value);
        }
        return out;
    }

    private static String joinLines(List<String> values) {
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(value);
        }
        return sb.toString();
    }

    private static String joinComma(List<String> values) {
        StringBuilder sb = new StringBuilder();
        for (String value : values) {
            if (sb.length() > 0) sb.append(",");
            sb.append(value);
        }
        return sb.toString();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

}
