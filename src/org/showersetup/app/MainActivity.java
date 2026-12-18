package org.showersetup.app;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PatternMatcher;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A short guided setup. Home Assistant opens the app with a one-use invitation
 * and its own address. The person picks the home Wi-Fi network, types its
 * password and the controller's PIN, and watches the progress screen. The PIN
 * and password go only to the controller.
 */
public class MainActivity extends Activity {
    private static final String SSID_PREFIX = "Moen_";   // stock setup network name
    private static final int JOIN_TIMEOUT_MS = 45000;
    private static final int LOCATION_REQUEST = 1;
    // Debug log. It may name networks, the serial and addresses. It never holds
    // the PIN, the Wi-Fi password or the invitation.
    private static final String TAG = "ShowerSetup";

    private enum Screen { WELCOME, WIFI, CONTROLLER, PROGRESS }
    private enum Mark { WAITING, ACTIVE, DONE, FAILED }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final StringBuilder record = new StringBuilder();
    private final Map<String, ScanResult> seen = new HashMap<>();
    private Screen screen = Screen.WELCOME;
    private Screen retryTo = Screen.CONTROLLER;

    private LinearLayout welcome, wifiStep, controllerStep, progress;
    private EditText pin, ssid, password, name, serial, pasted;
    private TextView serialLabel, wifiNote, controllerNote, headline, outcome, details;
    private TextView[] stages;
    private ProgressBar spinner;
    private RadioGroup networks;
    private RadioButton other;
    private Button go, retry, showDetails, copyDetails;

    private String invitation, server, controller;  // controller is set only by a test link
    private SetupClient.Legacy legacy = SetupClient.Legacy.PLAIN;
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback joined;
    private WifiManager wifi;
    private boolean asked, spaceWarned, localOnly;
    private long joinStarted;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        buildWelcome(root);
        buildWifi(root);
        buildController(root);
        buildProgress(root);

        String version = "?";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) { }
        log("app " + version + " on Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                + Build.MANUFACTURER + " " + Build.MODEL);
        readLink(getIntent());
    }

    // ---- screens ----

    private void buildWelcome(LinearLayout root) {
        welcome = section(root);
        title(welcome, R.string.welcome_title);
        text(welcome, getString(R.string.welcome_steps), 17);
        text(welcome, getString(R.string.paste), 14);
        pasted = input(welcome, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 400);
        pasted.setContentDescription("link");
        pasted.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }

            @Override
            public void afterTextChanged(android.text.Editable text) {
                String value = text.toString().trim();
                if (!value.startsWith("showersetup://setup?")) return;
                // Wait for the whole link. The invitation is its last part: 64 hex characters.
                Uri link = Uri.parse(value);
                String invite = link.getQueryParameter("invite");
                if (invite != null && invite.matches("[0-9a-f]{64}") && link.getQueryParameter("server") != null) {
                    log("link pasted by hand");
                    readLink(new Intent(Intent.ACTION_VIEW, link));
                }
            }
        });
        // A shower that already runs local firmware finishes setup by itself and ignores
        // the service address and invitation. Stock firmware would fail to register.
        text(welcome, getString(R.string.local_note), 14);
        Button local = button(welcome, R.string.local_go, "local", false);
        local.setOnClickListener(v -> {
            byte[] random = new byte[32];
            new java.security.SecureRandom().nextBytes(random);
            StringBuilder filler = new StringBuilder();
            for (byte b : random) filler.append(String.format("%02x", b));
            invitation = filler.toString();
            server = "https://none.invalid";
            controller = null;
            localOnly = true;
            log("local firmware setup chosen: no Home Assistant link");
            show(Screen.WIFI);
        });
    }

    private void buildWifi(LinearLayout root) {
        wifiStep = section(root);
        text(wifiStep, getString(R.string.step_wifi), 14);
        title(wifiStep, R.string.wifi_title);
        wifiNote = text(wifiStep, getString(R.string.wifi_intro), 16);
        wifiNote.setContentDescription("wifi-note");
        networks = new RadioGroup(this);
        networks.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listed = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listed.topMargin = dp(12);
        wifiStep.addView(networks, listed);
        other = new RadioButton(this);
        other.setId(View.generateViewId());
        other.setText(R.string.other_network);
        other.setContentDescription("other");
        other.setMinHeight(dp(48));
        other.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        networks.addView(other);
        networks.setOnCheckedChangeListener((group, id) -> {
            ssid.setVisibility(id == other.getId() ? View.VISIBLE : View.GONE);
            spaceWarned = false;
        });
        ssid = input(wifiStep, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 32);
        ssid.setHint(R.string.ssid);
        ssid.setContentDescription("ssid");
        ssid.setVisibility(View.GONE);
        Button rescan = button(wifiStep, R.string.rescan, "rescan", false);
        rescan.setOnClickListener(v -> scan(true));
        // Shown as typed on purpose: a hidden typo costs a whole new attempt.
        password = field(wifiStep, R.string.password,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, 64);
        password.setContentDescription("password");
        Button next = button(wifiStep, R.string.next, "next", true);
        next.setOnClickListener(v -> leaveWifi());
    }

    private void buildController(LinearLayout root) {
        controllerStep = section(root);
        text(controllerStep, getString(R.string.step_controller), 14);
        title(controllerStep, R.string.controller_title);
        controllerNote = text(controllerStep, getString(R.string.controller_intro), 16);
        controllerNote.setContentDescription("controller-note");
        pin = field(controllerStep, R.string.pin, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 6);
        pin.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        pin.setLetterSpacing(0.3f);
        pin.setContentDescription("pin");
        name = field(controllerStep, R.string.name, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, 30);
        name.setText("Shower");
        name.setContentDescription("name");
        serialLabel = text(controllerStep, getString(R.string.serial), 14);
        serial = input(controllerStep, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 16);
        serial.setContentDescription("serial");
        serialLabel.setVisibility(View.GONE);
        serial.setVisibility(View.GONE);
        go = button(controllerStep, R.string.go, "go", true);
        go.setOnClickListener(v -> start());
        Button back = button(controllerStep, R.string.back, "back", false);
        back.setOnClickListener(v -> show(Screen.WIFI));
    }

    private void buildProgress(LinearLayout root) {
        progress = section(root);
        progress.setGravity(Gravity.CENTER_HORIZONTAL);
        progress.setMinimumHeight(dp(420));
        spinner = new ProgressBar(this);
        LinearLayout.LayoutParams spin = new LinearLayout.LayoutParams(dp(56), dp(56));
        spin.topMargin = dp(32);
        progress.addView(spinner, spin);
        headline = text(progress, "", 22);
        headline.setGravity(Gravity.CENTER_HORIZONTAL);
        headline.setContentDescription("headline");
        ((LinearLayout.LayoutParams) headline.getLayoutParams()).topMargin = dp(16);
        int[] labels = {R.string.stage_join, R.string.stage_serial, R.string.stage_send, R.string.stage_wifi};
        stages = new TextView[labels.length];
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrap.topMargin = dp(20);
        progress.addView(list, wrap);
        for (int i = 0; i < labels.length; i++) {
            stages[i] = text(list, getString(labels[i]), 17);
            stages[i].setTag(getString(labels[i]));
            stages[i].setContentDescription("stage" + (i + 1));
            ((LinearLayout.LayoutParams) stages[i].getLayoutParams()).topMargin = dp(8);
        }
        outcome = text(progress, "", 17);
        outcome.setGravity(Gravity.CENTER_HORIZONTAL);
        outcome.setContentDescription("status");
        ((LinearLayout.LayoutParams) outcome.getLayoutParams()).topMargin = dp(24);
        retry = button(progress, R.string.retry, "retry", true);
        retry.setOnClickListener(v -> show(retryTo));
        showDetails = button(progress, R.string.show_details, "details-toggle", false);
        showDetails.setOnClickListener(v -> {
            boolean open = details.getVisibility() != View.VISIBLE;
            details.setVisibility(open ? View.VISIBLE : View.GONE);
            copyDetails.setVisibility(open ? View.VISIBLE : View.GONE);
            showDetails.setText(open ? R.string.hide_details : R.string.show_details);
        });
        copyDetails = button(progress, R.string.copy_details, "details-copy", false);
        copyDetails.setVisibility(View.GONE);
        copyDetails.setOnClickListener(v -> ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                .setPrimaryClip(ClipData.newPlainText("U by Moen Local setup log", record.toString())));
        details = text(progress, "", 12);
        details.setTypeface(android.graphics.Typeface.MONOSPACE);
        details.setTextIsSelectable(true);
        details.setContentDescription("details");
        details.setVisibility(View.GONE);
    }

    private void show(Screen next) {
        screen = next;
        welcome.setVisibility(next == Screen.WELCOME ? View.VISIBLE : View.GONE);
        wifiStep.setVisibility(next == Screen.WIFI ? View.VISIBLE : View.GONE);
        controllerStep.setVisibility(next == Screen.CONTROLLER ? View.VISIBLE : View.GONE);
        progress.setVisibility(next == Screen.PROGRESS ? View.VISIBLE : View.GONE);
        log("screen " + next.name().toLowerCase(Locale.ROOT));
        if (next == Screen.WIFI) enterWifi();
        if (next == Screen.CONTROLLER) go.setEnabled(invitation != null);
    }

    @Override
    public void onBackPressed() {
        if (screen == Screen.CONTROLLER) show(Screen.WIFI);
        else if (screen == Screen.PROGRESS && retry.getVisibility() == View.VISIBLE) show(retryTo);
        else if (screen == Screen.PROGRESS && spinner.getVisibility() == View.VISIBLE) return;  // mid-exchange
        else super.onBackPressed();
    }

    // ---- link from Home Assistant ----

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        readLink(intent);
    }

    private void readLink(Intent intent) {
        Uri link = intent == null ? null : intent.getData();
        if (link != null && "showersetup".equals(link.getScheme())) {
            invitation = link.getQueryParameter("invite");
            server = link.getQueryParameter("server");
            // Test links only: a simulated controller on this computer and its serial.
            String test = link.getQueryParameter("controller");
            controller = test != null && test.startsWith("http://10.0.2.2:") ? test : null;
            legacy = "aes".equals(link.getQueryParameter("legacy")) ? SetupClient.Legacy.AES : SetupClient.Legacy.PLAIN;
            localOnly = false;
            String known = link.getQueryParameter("serial");
            if (known != null) serial.setText(known);
            log("link: server " + server + ", invitation " + (invitation == null ? "missing" : invitation.length()
                    + " characters") + (controller != null ? ", test controller " + controller : "")
                    + (known != null ? ", serial " + known : "")
                    + (legacy == SetupClient.Legacy.AES ? ", legacy AES" : ""));
        }
        boolean ready = invitation != null && server != null;
        log("link " + (ready ? "accepted" : "missing"));
        // A new link while the form is open keeps what was typed.
        if (!ready) show(Screen.WELCOME);
        else if (screen == Screen.WELCOME || screen == Screen.PROGRESS) show(Screen.WIFI);
        else go.setEnabled(true);
    }

    // ---- step 1: the home Wi-Fi network ----

    private void enterWifi() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            scan(true);
        } else if (!asked) {
            log("asking for the location permission, which Android requires to list Wi-Fi networks");
            asked = true;  // ask once
            requestPermissions(new String[] {Manifest.permission.ACCESS_FINE_LOCATION}, LOCATION_REQUEST);
        } else {
            manualOnly(R.string.wifi_no_permission);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (request != LOCATION_REQUEST) return;
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        log("location permission " + (granted ? "granted" : "refused"));
        if (granted) scan(true);
        else manualOnly(R.string.wifi_no_permission);
    }

    private void manualOnly(int reason) {
        wifiNote.setText(reason);
        if (networks.getChildCount() == 1) networks.check(other.getId());
    }

    private final BroadcastReceiver scans = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            listNetworks();
        }
    };
    private boolean receiving;

    @SuppressWarnings("deprecation")
    private void scan(boolean fresh) {
        if (!receiving) {
            IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(scans, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(scans, filter);
            receiving = true;
        }
        if (!wifi.isWifiEnabled()) {
            log("Wi-Fi is off on this phone");
            manualOnly(R.string.wifi_off);
            return;
        }
        if (fresh) {
            boolean started = false;
            try { started = wifi.startScan(); } catch (SecurityException ignored) { }
            log("Wi-Fi scan " + (started ? "started" : "not started, using the phone's last results"));
        }
        listNetworks();
    }

    /** Lists nearby networks once per name, 2.4 GHz first, then by signal. */
    @SuppressWarnings("deprecation")
    private void listNetworks() {
        List<ScanResult> results;
        try {
            results = wifi.getScanResults();
        } catch (SecurityException refused) {
            results = new ArrayList<>();
        }
        seen.clear();
        for (ScanResult result : results) {
            String label = result.SSID;
            if (label == null || label.isEmpty() || label.startsWith(SSID_PREFIX)) continue;
            ScanResult kept = seen.get(label);
            boolean low = result.frequency < 3000, keptLow = kept != null && kept.frequency < 3000;
            if (kept == null || (low && !keptLow) || (low == keptLow && result.level > kept.level)) seen.put(label, result);
        }
        List<ScanResult> order = new ArrayList<>(seen.values());
        order.sort((a, b) -> {
            boolean lowA = a.frequency < 3000, lowB = b.frequency < 3000;
            return lowA != lowB ? (lowA ? -1 : 1) : Integer.compare(b.level, a.level);
        });
        String keep = chosen();
        if (keep == null) keep = current();
        networks.setOnCheckedChangeListener(null);
        networks.clearCheck();
        networks.removeViews(0, networks.getChildCount() - 1);  // all but "other"
        int at = 0;
        boolean kept = false;
        for (ScanResult result : order) {
            RadioButton row = new RadioButton(this);
            row.setId(View.generateViewId());
            row.setTag(result.SSID);
            row.setText(result.frequency < 3000 ? result.SSID : result.SSID + getString(R.string.five_only));
            row.setContentDescription("net:" + result.SSID);
            row.setMinHeight(dp(48));
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            networks.addView(row, at++);
            if (result.SSID.equals(keep)) {
                row.setChecked(true);
                kept = true;
            }
        }
        boolean manual = !kept && (!text(ssid).isEmpty() || order.isEmpty());
        if (manual) other.setChecked(true);
        ssid.setVisibility(manual ? View.VISIBLE : View.GONE);
        networks.setOnCheckedChangeListener((group, id) -> {
            ssid.setVisibility(id == other.getId() ? View.VISIBLE : View.GONE);
            spaceWarned = false;
        });
        wifiNote.setText(order.isEmpty() ? R.string.wifi_none : R.string.wifi_intro);
        log("Wi-Fi list: " + order.size() + " networks" + (current() != null ? ", phone is on " + current() : ""));
    }

    /** The name picked in the list, or null when "other" or nothing is picked. */
    private String chosen() {
        View row = networks.findViewById(networks.getCheckedRadioButtonId());
        return row == null || row == other ? null : (String) row.getTag();
    }

    /** The network this phone is on, when Android will say. */
    @SuppressWarnings("deprecation")
    private String current() {
        try {
            WifiInfo info = wifi.getConnectionInfo();
            String label = info == null ? null : info.getSSID();
            if (label == null || label.length() < 3 || !label.startsWith("\"")) return null;
            return label.substring(1, label.length() - 1);
        } catch (SecurityException refused) {
            return null;
        }
    }

    private String network() {
        String picked = chosen();
        return picked != null ? picked : text(ssid);
    }

    private void leaveWifi() {
        String target = network(), secret = text(password);
        if (networks.getCheckedRadioButtonId() == -1 || target.isEmpty()) {
            wifiNote.setText(R.string.wifi_pick);
            return;
        }
        if (secret.isEmpty()) {
            wifiNote.setText(R.string.wifi_need_password);
            return;
        }
        boolean spaced = !secret.equals(secret.trim()) || !target.equals(target.trim());
        if (spaced && !spaceWarned) {
            spaceWarned = true;
            wifiNote.setText(R.string.wifi_spaces);
            return;
        }
        ScanResult found = seen.get(target);
        log("network chosen: \"" + target + "\" " + (chosen() != null ? "from the list" : "typed by hand")
                + (found == null ? ", not in the scan"
                : ", " + found.frequency + " MHz, " + found.level + " dBm, " + found.capabilities)
                + "; password " + secret.length() + " characters"
                + (spaced ? ", name or password starts or ends with a space" : ""));
        show(Screen.CONTROLLER);
    }

    // ---- step 2: the controller ----

    private void start() {
        try {
            SetupClient.validate(text(pin), network(), text(password), text(name), invitation, server);
        } catch (SetupClient.SetupException problem) {
            log("not sent: " + problem.getMessage());
            controllerNote.setText(problem.getMessage());
            return;
        }
        controllerNote.setText(R.string.controller_intro);
        retryTo = Screen.CONTROLLER;
        for (int i = 0; i < stages.length; i++) mark(i, Mark.WAITING);
        stages[3].setText("○  " + getString(R.string.stage_wifi_named, network()));
        stages[3].setTag(getString(R.string.stage_wifi_named, network()));
        headline.setText(R.string.working);
        outcome.setText("");
        spinner.setVisibility(View.VISIBLE);
        retry.setVisibility(View.GONE);
        show(Screen.PROGRESS);
        log("starting: PIN " + text(pin).trim().length() + " characters, shower name \"" + text(name)
                + "\", network \"" + network() + "\", server " + server);
        if (controller != null) {
            mark(0, Mark.DONE);
            mark(1, Mark.DONE);
            exchange(url -> (HttpURLConnection) url.openConnection(), controller, null);
            return;
        }
        mark(0, Mark.ACTIVE);
        outcome.setText(R.string.joining);
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(new WifiNetworkSpecifier.Builder()
                        .setSsidPattern(new PatternMatcher(SSID_PREFIX, PatternMatcher.PATTERN_PREFIX)).build())
                .build();
        joinStarted = SystemClock.elapsedRealtime();
        final boolean[] once = {false};
        joined = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                main.post(() -> {
                    if (once[0]) return;
                    once[0] = true;
                    onJoined(network);
                });
            }

            @Override
            public void onLost(Network network) {
                log("setup network lost " + (SystemClock.elapsedRealtime() - joinStarted) / 1000 + " s after the request");
            }

            @Override
            public void onUnavailable() {
                log("no setup network joined within " + JOIN_TIMEOUT_MS / 1000 + " s, or the prompt was dismissed");
                main.post(() -> fail(0, getString(R.string.no_controller)));
            }
        };
        log("asking Android to join a network named " + SSID_PREFIX + "...");
        connectivity.requestNetwork(request, joined, JOIN_TIMEOUT_MS);
    }

    private void onJoined(Network network) {
        String address = gateway(network);
        LinkProperties link = connectivity.getLinkProperties(network);
        StringBuilder own = new StringBuilder();
        if (link != null) for (LinkAddress each : link.getLinkAddresses())
            if (each.getAddress() instanceof Inet4Address) own.append(each.getAddress().getHostAddress()).append(' ');
        String label = null;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
        if (Build.VERSION.SDK_INT >= 29 && caps != null && caps.getTransportInfo() instanceof WifiInfo)
            label = ((WifiInfo) caps.getTransportInfo()).getSSID();
        log("joined setup network" + (label != null ? " " + label : "") + " after "
                + (SystemClock.elapsedRealtime() - joinStarted) / 1000 + " s; phone address " + own.toString().trim()
                + ", controller address " + (address == null ? "missing" : address));
        if (address == null) {
            fail(0, getString(R.string.no_controller));
            return;
        }
        mark(0, Mark.DONE);
        String base = "http://" + address;
        if (!text(serial).isEmpty()) {
            log("serial " + text(serial) + " given, skipping discovery");
            mark(1, Mark.DONE);
            exchange(url -> (HttpURLConnection) network.openConnection(url), base, network);
            return;
        }
        mark(1, Mark.ACTIVE);
        outcome.setText(R.string.finding);
        findSerial(network, found -> {
            log("serial " + (found == null ? "not announced within 8 s" : "announced: " + found));
            if (found == null) {
                serialLabel.setVisibility(View.VISIBLE);
                serial.setVisibility(View.VISIBLE);
                fail(1, getString(R.string.need_serial));
            } else {
                serial.setText(found);
                mark(1, Mark.DONE);
                exchange(url -> (HttpURLConnection) network.openConnection(url), base, network);
            }
        });
    }

    /** The controller is the gateway of its own setup network. */
    private String gateway(Network network) {
        LinkProperties link = connectivity.getLinkProperties(network);
        if (link == null) return null;
        for (RouteInfo route : link.getRoutes())
            if (route.isDefaultRoute() && route.getGateway() instanceof Inet4Address)
                return route.getGateway().getHostAddress();
        return null;
    }

    private interface Found { void accept(String serial); }

    /** The controller announces an HTTP service named moen-dolphin whose text record carries sn. */
    private void findSerial(Network network, Found done) {
        NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        final boolean[] over = {false};
        final NsdManager.DiscoveryListener[] listener = new NsdManager.DiscoveryListener[1];
        Runnable stop = () -> {
            try { nsd.stopServiceDiscovery(listener[0]); } catch (IllegalArgumentException ignored) { }
        };
        Runnable giveUp = () -> {
            if (!over[0]) { over[0] = true; stop.run(); done.accept(null); }
        };
        listener[0] = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String type, int code) {
                log("service discovery did not start, code " + code);
                main.post(giveUp);
            }
            @Override public void onStopDiscoveryFailed(String type, int code) { }
            @Override public void onDiscoveryStarted(String type) { }
            @Override public void onDiscoveryStopped(String type) { }
            @Override public void onServiceLost(NsdServiceInfo info) { }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                log("service announced: " + info.getServiceName());
                if (!info.getServiceName().startsWith("moen-dolphin")) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo failed, int code) {
                        log("service did not resolve, code " + code);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo resolved) {
                        StringBuilder txt = new StringBuilder();
                        for (Map.Entry<String, byte[]> each : resolved.getAttributes().entrySet())
                            txt.append(each.getKey()).append('=').append(each.getValue() == null ? ""
                                    : new String(each.getValue(), StandardCharsets.UTF_8)).append(' ');
                        log("service resolved: port " + resolved.getPort() + ", text " + txt.toString().trim());
                        byte[] sn = resolved.getAttributes().get("sn");
                        if (sn == null) return;
                        String value = new String(sn, StandardCharsets.UTF_8);
                        main.post(() -> {
                            if (!over[0]) { over[0] = true; stop.run(); done.accept(value); }
                        });
                    }
                });
            }
        };
        if (Build.VERSION.SDK_INT >= 33)
            nsd.discoverServices("_http._tcp", NsdManager.PROTOCOL_DNS_SD, network, getMainExecutor(), listener[0]);
        else
            nsd.discoverServices("_http._tcp", NsdManager.PROTOCOL_DNS_SD, listener[0]);
        main.postDelayed(giveUp, 8000);
    }

    private void exchange(SetupClient.Opener opener, String base, Network network) {
        mark(2, Mark.ACTIVE);
        outcome.setText(R.string.sending);
        final String p = text(pin), s = network(), w = text(password), n = text(name), sn = text(serial);
        final long began = SystemClock.elapsedRealtime();
        new Thread(() -> {
            String problem = null;
            try {
                SetupClient.run(opener, base, sn, p, s, w, n, invitation, server, legacy, this::log);
            } catch (SetupClient.SetupException error) {
                problem = error.getMessage();
            }
            final String shown = problem;
            log("exchange " + (shown == null ? "accepted" : "failed: " + shown) + " after "
                    + (SystemClock.elapsedRealtime() - began) + " ms");
            main.post(() -> {
                if (shown != null) {
                    fail(2, shown);
                    return;
                }
                password.setText("");
                pin.setText("");
                invitation = null;  // one use
                mark(2, Mark.DONE);
                mark(3, Mark.ACTIVE);
                spinner.setVisibility(View.GONE);
                headline.setText(R.string.sent_title);
                outcome.setText(getString(localOnly ? R.string.done_local : R.string.done, s));
                release();
            });
        }).start();
    }

    private void fail(int stage, String message) {
        mark(stage, Mark.FAILED);
        spinner.setVisibility(View.GONE);
        headline.setText(R.string.failed_title);
        outcome.setText(message);
        retry.setVisibility(invitation != null ? View.VISIBLE : View.GONE);
        release();
    }

    /** Lets the phone go back to its normal network. */
    private void release() {
        if (joined == null) return;
        try { connectivity.unregisterNetworkCallback(joined); } catch (IllegalArgumentException ignored) { }
        joined = null;
        log("released the setup network");
    }

    private void mark(int stage, Mark mark) {
        String sign = mark == Mark.DONE ? "✓" : mark == Mark.FAILED ? "✕" : mark == Mark.ACTIVE ? "…" : "○";
        stages[stage].setText(sign + "  " + stages[stage].getTag());
        stages[stage].setAlpha(mark == Mark.WAITING ? 0.55f : 1f);
    }

    @Override
    protected void onDestroy() {
        release();
        if (receiving) unregisterReceiver(scans);
        super.onDestroy();
    }

    // ---- log ----

    private void log(String line) {
        android.util.Log.i(TAG, line);
        String stamped = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + line + "\n";
        main.post(() -> {
            record.append(stamped);
            if (details != null) details.setText(record);
        });
    }

    // ---- small view helpers ----

    private static String text(EditText field) {
        return field.getText().toString();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout section(LinearLayout root) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setVisibility(View.GONE);
        root.addView(column, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return column;
    }

    private TextView title(LinearLayout column, int value) {
        TextView view = text(column, getString(value), 24);
        ((LinearLayout.LayoutParams) view.getLayoutParams()).bottomMargin = dp(12);
        return view;
    }

    private TextView text(LinearLayout column, String value, int sp) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(sp > 14 ? 0 : 16);
        column.addView(view, params);
        return view;
    }

    private EditText input(LinearLayout column, int type, int max) {
        EditText view = new EditText(this);
        view.setInputType(type);
        view.setSingleLine(true);
        view.setFilters(new InputFilter[] {new InputFilter.LengthFilter(max)});
        view.setMinHeight(dp(48));
        column.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return view;
    }

    private EditText field(LinearLayout column, int label, int type, int max) {
        text(column, getString(label), 14);
        return input(column, type, max);
    }

    private Button button(LinearLayout column, int label, String description, boolean primary) {
        Button view = new Button(this);
        view.setText(label);
        view.setContentDescription(description);
        LinearLayout.LayoutParams wide = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(primary ? 56 : 48));
        wide.topMargin = dp(primary ? 24 : 8);
        column.addView(view, wide);
        return view;
    }
}
