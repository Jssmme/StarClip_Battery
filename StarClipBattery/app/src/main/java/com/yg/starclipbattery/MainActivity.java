package com.yg.starclipbattery;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Foreground-only StarClip battery viewer.
 *
 * The app deliberately has no INTERNET permission, account code, vendor SDK,
 * or cloud dependency. See Protocol.java for the recovered local GATT frames.
 */
public class MainActivity extends Activity {
    private static final int REQ_BLE_PERMISSIONS = 41;
    private static final int REQ_ENABLE_BLUETOOTH = 42;

    private static final long SCAN_DURATION_MS = 9_000L;
    private static final long CONNECT_TIMEOUT_MS = 9_000L;
    private static final long RESPONSE_TIMEOUT_MS = 1_500L;
    private static final long REFRESH_INTERVAL_MS = 10_000L;
    private static final long RETRY_INTERVAL_MS = 1_200L;
    private static final int MAX_LOG_LINES = 400;
    private static final String LOG_TAG = "StarClipBattery";

    private static final int COLOR_BG = Color.rgb(8, 17, 31);
    private static final int COLOR_CARD = Color.rgb(19, 34, 56);
    private static final int COLOR_CARD_DEEP = Color.rgb(13, 27, 45);
    private static final int COLOR_TEXT = Color.rgb(244, 247, 251);
    private static final int COLOR_MUTED = Color.rgb(142, 163, 191);
    private static final int COLOR_ACCENT = Color.rgb(74, 222, 222);
    private static final int COLOR_BLUE = Color.rgb(109, 184, 255);
    private static final int COLOR_WARN = Color.rgb(255, 180, 84);
    private static final int COLOR_GOOD = Color.rgb(67, 211, 158);
    private static final int COLOR_BAD = Color.rgb(255, 112, 124);
    private static final int COLOR_TRACK = Color.rgb(38, 54, 77);
    private static final int COLOR_BUTTON = Color.rgb(28, 49, 75);

    // Main-thread views.
    private TextView statusTitle;
    private TextView statusDetail;
    private TextView refreshButton;
    private TextView rescanButton;
    private final BatteryPanel leftPanel = new BatteryPanel();
    private final BatteryPanel rightPanel = new BatteryPanel();
    private final BatteryPanel casePanel = new BatteryPanel();
    private final ArrayDeque<String> logs = new ArrayDeque<>();
    private final SimpleDateFormat logTime = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final SimpleDateFormat clockTime = new SimpleDateFormat("HH:mm:ss", Locale.US);

    // Lifecycle / worker.
    private HandlerThread workerThread;
    private Handler worker;
    private volatile boolean lifecycleActive;
    private boolean workerActive;
    private boolean enableRequested;
    private SharedPreferences prefs;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;

    // BLE worker-thread state.
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private boolean scanning;
    private boolean connecting;
    private boolean discovering;
    private boolean ready;
    private boolean autoConnectTriggered;
    private String targetAddress = "";
    private String targetName = "";
    private int retryCount;
    private int connectGeneration;
    private int scanGeneration;
    private final Set<String> loggedScanDevices = new HashSet<>();

    private Runnable scanTimeout;
    private Runnable connectTimeout;
    private Runnable retryRunnable;
    private Runnable refreshRunnable;

    // Query state, worker thread only.
    private int preferredVariant = Protocol.VARIANT_FIT;
    private int firstVariant = Protocol.VARIANT_FIT;
    private int currentVariant = Protocol.VARIANT_FIT;
    private int queryGeneration;
    private boolean queryInFlight;
    private boolean waitingForNotification;
    private boolean triedOtherVariant;
    private Runnable responseTimeout;
    private long queryStartedAt;
    private final ByteArrayOutputStream notificationAssembly = new ByteArrayOutputStream();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().setNavigationBarColor(COLOR_BG);
        prefs = getSharedPreferences("starclip_battery", MODE_PRIVATE);
        preferredVariant = Protocol.variantFromKey(prefs.getString("variant", "A"));
        BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = manager == null ? null : manager.getAdapter();
        buildUi();

        workerThread = new HandlerThread("StarClip-BLE");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());

        addLog("StarClip 电量 0.1.1 已启动 · 本地 BLE，无网络权限 · Logcat 标签 " + LOG_TAG);
        addLog("测试前请先强行停止 MOJAWA 和 MOJAWAFit，避免争抢 GATT 连接");
        setStatus("准备查询", "独立电量查看器 · 无需注册登录", COLOR_ACCENT);
    }

    @Override
    protected void onStart() {
        super.onStart();
        lifecycleActive = true;
        if (worker == null) {
            return;
        }
        if (!hasRuntimePermissions()) {
            requestBlePermissions();
            return;
        }
        if (adapter != null && !adapter.isEnabled()) {
            requestEnableBluetooth();
            return;
        }
        worker.post(() -> {
            workerActive = true;
            startFlow(false);
        });
    }

    @Override
    protected void onStop() {
        super.onStop();
        lifecycleActive = false;
        if (worker != null) {
            worker.post(() -> {
                workerActive = false;
                pauseQueries();
            });
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        lifecycleActive = false;
        if (worker != null) {
            worker.post(() -> {
                workerActive = false;
                pauseQueries();
                stopScanInternal();
                closeGattInternal();
                cancelAllTimers();
            });
            workerThread.quitSafely();
        }
    }

    // ---------------------------------------------------------------------
    // UI
    // ---------------------------------------------------------------------

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp((int) radiusDp));
        return drawable;
    }

    private GradientDrawable roundedOutline(int fill, int stroke, float radiusDp) {
        GradientDrawable drawable = rounded(fill, radiusDp);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private TextView textView(String text, float sp, int color, Typeface typeface) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(typeface);
        view.setIncludeFontPadding(false);
        return view;
    }

    private LinearLayout.LayoutParams lpMatchWrap(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        return params;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(rounded(COLOR_CARD, 22));
        return card;
    }

    private TextView actionButton(String label, boolean primary) {
        TextView button = textView(label, 15,
                primary ? Color.rgb(7, 27, 36) : Color.rgb(216, 245, 252),
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(8), dp(15), dp(8), dp(15));
        button.setBackground(primary ? rounded(COLOR_ACCENT, 16) : rounded(COLOR_BUTTON, 16));
        button.setClickable(true);
        button.setFocusable(true);
        button.setMinHeight(dp(48));
        return button;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(28), dp(20), dp(36));
        scroll.addView(page, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            int topInset;
            int bottomInset;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = windowInsets.getInsets(WindowInsets.Type.systemBars());
                topInset = bars.top;
                bottomInset = bars.bottom;
            } else {
                topInset = windowInsets.getSystemWindowInsetTop();
                bottomInset = windowInsets.getSystemWindowInsetBottom();
            }
            page.setPadding(dp(20), dp(28) + topInset, dp(20), dp(36) + bottomInset);
            return windowInsets;
        });

        TextView eyebrow = textView("STARCLIP  /  BATTERY MONITOR", 11, COLOR_ACCENT,
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        eyebrow.setLetterSpacing(0.12f);
        page.addView(eyebrow);

        TextView title = textView("耳机与电池仓电量", 29, COLOR_TEXT,
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        page.addView(title, lpMatchWrap(9));

        TextView subtitle = textView("只做一件事：连上耳机的本地 BLE 通道，读取三个电量。", 13, COLOR_MUTED,
                Typeface.create("sans-serif", Typeface.NORMAL));
        subtitle.setLineSpacing(dp(3), 1f);
        page.addView(subtitle, lpMatchWrap(9));

        LinearLayout statusCard = card();
        statusCard.setBackground(roundedOutline(COLOR_CARD_DEEP, Color.rgb(32, 67, 91), 22));
        statusTitle = textView("准备查询", 18, COLOR_ACCENT,
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        statusDetail = textView("独立电量查看器 · 无需注册登录", 13, COLOR_MUTED,
                Typeface.create("sans-serif", Typeface.NORMAL));
        statusDetail.setLineSpacing(dp(3), 1f);
        statusCard.addView(statusTitle);
        statusCard.addView(statusDetail, lpMatchWrap(7));
        page.addView(statusCard, lpMatchWrap(22));

        page.addView(createBatteryCard("左耳 · LEFT", leftPanel, COLOR_ACCENT), lpMatchWrap(13));
        page.addView(createBatteryCard("右耳 · RIGHT", rightPanel, COLOR_BLUE), lpMatchWrap(12));
        page.addView(createBatteryCard("充电仓 · CASE", casePanel, COLOR_GOOD), lpMatchWrap(12));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        refreshButton = actionButton("刷新电量", true);
        rescanButton = actionButton("重新扫描", false);
        refreshButton.setOnClickListener(view -> onRefreshClicked());
        rescanButton.setOnClickListener(view -> onRescanClicked());
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        first.rightMargin = dp(6);
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        second.leftMargin = dp(6);
        actions.addView(refreshButton, first);
        actions.addView(rescanButton, second);
        page.addView(actions, lpMatchWrap(20));

        TextView copyButton = actionButton("复制调试日志", false);
        copyButton.setOnClickListener(view -> copyLogs());
        page.addView(copyButton, lpMatchWrap(10));

        TextView footer = textView("调试记录只输出到 Logcat（标签 StarClipBattery）。“复制调试日志”可取得最近 400 行，用于排查连接或电量回复问题。",
                11, Color.rgb(112, 133, 162), Typeface.create("sans-serif", Typeface.NORMAL));
        footer.setLineSpacing(dp(3), 1f);
        page.addView(footer, lpMatchWrap(16));

        setContentView(scroll);
        leftPanel.raw.setText("原始 0x--");
        rightPanel.raw.setText("原始 0x--");
        casePanel.raw.setText("原始 0x--");
    }

    private View createBatteryCard(String labelText, BatteryPanel panel, int accent) {
        LinearLayout card = card();

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout labelBlock = new LinearLayout(this);
        labelBlock.setOrientation(LinearLayout.VERTICAL);
        TextView label = textView(labelText, 13, Color.rgb(190, 211, 230),
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setLetterSpacing(0.05f);
        panel.raw = textView("原始 0x--", 11, COLOR_MUTED, Typeface.create("monospace", Typeface.NORMAL));
        labelBlock.addView(label);
        labelBlock.addView(panel.raw, lpMatchWrap(7));
        topRow.addView(labelBlock, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        panel.value = textView("--", 32, COLOR_MUTED,
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        panel.value.setGravity(Gravity.END);
        topRow.addView(panel.value);
        card.addView(topRow);

        panel.bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        panel.bar.setMax(100);
        panel.bar.setProgress(0);
        panel.bar.setProgressTintList(ColorStateList.valueOf(accent));
        panel.bar.setProgressBackgroundTintList(ColorStateList.valueOf(COLOR_TRACK));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        barParams.topMargin = dp(13);
        card.addView(panel.bar, barParams);
        return card;
    }

    private void setStatus(String title, String detail, int titleColor) {
        final String finalTitle = title;
        final String finalDetail = detail;
        final int finalColor = titleColor;
        runOnUiThread(() -> {
            if (statusTitle == null) {
                return;
            }
            statusTitle.setText(finalTitle);
            statusTitle.setTextColor(finalColor);
            statusDetail.setText(finalDetail);
            if (detail == null || detail.isEmpty()) {
                statusDetail.setVisibility(View.GONE);
            } else {
                statusDetail.setVisibility(View.VISIBLE);
            }
        });
    }

    private void postStatus(String title, String detail, int titleColor) {
        setStatus(title, detail, titleColor);
    }

    private void addLog(String message) {
        final String line;
        synchronized (logTime) {
            line = logTime.format(new Date()) + "  " + message;
        }
        Log.i(LOG_TAG, message);
        runOnUiThread(() -> {
            logs.addLast(line);
            while (logs.size() > MAX_LOG_LINES) {
                logs.removeFirst();
            }
        });
    }

    private static String joinLines(Iterable<String> lines) {
        StringBuilder result = new StringBuilder();
        for (String line : lines) {
            if (result.length() > 0) {
                result.append('\n');
            }
            result.append(line);
        }
        return result.toString();
    }

    private void updateBatteryUi(Protocol.Reading reading) {
        runOnUiThread(() -> {
            applyBattery(leftPanel, reading.left, reading.leftPercent(), reading.leftText(), COLOR_ACCENT);
            applyBattery(rightPanel, reading.right, reading.rightPercent(), reading.rightText(), COLOR_BLUE);
            applyBattery(casePanel, reading.chargingCase, reading.casePercent(), reading.caseText(), COLOR_GOOD);
        });
    }

    private void applyBattery(BatteryPanel panel, int raw, int percent, String valueText, int accent) {
        panel.value.setText(valueText);
        boolean known = raw >= 1 && raw <= 100;
        panel.value.setTextColor(known ? COLOR_TEXT : COLOR_MUTED);
        panel.bar.setProgress(percent);
        int barColor = !known ? COLOR_TRACK : (percent <= 20 ? COLOR_WARN : accent);
        panel.bar.setProgressTintList(ColorStateList.valueOf(barColor));
        String rawHex = String.format(Locale.US, "%02X", raw & 0xFF);
        panel.raw.setText(known
                ? "原始 0x" + rawHex + " · " + raw + "%"
                : "原始 0x" + rawHex + " · " + (raw & 0xFF) + "（未知）");
    }

    private void copyLogs() {
        String content = logs.isEmpty() ? "暂无调试日志" : joinLines(logs);
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            Toast.makeText(this, "剪贴板不可用", Toast.LENGTH_SHORT).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("StarClip BLE log", content));
        Toast.makeText(this, "最近 " + logs.size() + " 行调试日志已复制", Toast.LENGTH_SHORT).show();
    }

    private void onRefreshClicked() {
        if (!hasRuntimePermissions()) {
            requestBlePermissions();
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            requestEnableBluetooth();
            return;
        }
        worker.post(() -> {
            if (ready && gatt != null) {
                beginQueryCycle(true);
            } else if (connecting) {
                addLog("正在连接，请稍候");
            } else {
                retryCount = 0;
                startFlow(false);
            }
        });
    }

    private void onRescanClicked() {
        if (!hasRuntimePermissions()) {
            requestBlePermissions();
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            requestEnableBluetooth();
            return;
        }
        worker.post(() -> {
            workerActive = lifecycleActive;
            retryCount = 0;
            stopScanInternal();
            cancelAllTimers();
            closeGattInternal();
            startScanInternal();
        });
    }

    // ---------------------------------------------------------------------
    // Runtime permissions / adapter state
    // ---------------------------------------------------------------------

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBlePermissions() {
        if (!hasRuntimePermissions()) {
            setStatus("需要“附近设备”权限", "仅用于扫描并连接 StarClip；本应用没有网络权限。", COLOR_WARN);
            addLog("请求蓝牙权限: " + String.join(", ", requiredPermissions()));
            requestPermissions(requiredPermissions(), REQ_BLE_PERMISSIONS);
        }
    }

    @SuppressLint("MissingPermission")
    private void requestEnableBluetooth() {
        if (adapter == null) {
            setStatus("这台设备没有蓝牙适配器", "BLE 电量查询依赖手机蓝牙。", COLOR_BAD);
            return;
        }
        if (adapter.isEnabled()) {
            worker.post(() -> {
                workerActive = lifecycleActive;
                startFlow(false);
            });
            return;
        }
        setStatus("蓝牙已关闭", "请打开蓝牙后返回本页。", COLOR_WARN);
        if (!enableRequested) {
            enableRequested = true;
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BLUETOOTH);
            } catch (Exception error) {
                enableRequested = false;
                addLog("打开蓝牙请求失败: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_BLE_PERMISSIONS) {
            return;
        }
        if (hasRuntimePermissions()) {
            addLog("蓝牙权限已授予");
            if (adapter != null && !adapter.isEnabled()) {
                requestEnableBluetooth();
            } else {
                worker.post(() -> {
                    workerActive = lifecycleActive;
                    startFlow(false);
                });
            }
        } else {
            setStatus("尚未授予附近设备权限", "点“刷新电量”可再次请求；也可在系统应用设置中手动允许。", COLOR_WARN);
            addLog("蓝牙权限被拒绝");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_ENABLE_BLUETOOTH) {
            return;
        }
        enableRequested = false;
        if (adapter != null && adapter.isEnabled()) {
            addLog("蓝牙已开启");
            worker.post(() -> {
                workerActive = lifecycleActive;
                startFlow(false);
            });
        } else {
            setStatus("蓝牙仍处于关闭状态", "点“刷新电量”重新尝试打开蓝牙。", COLOR_WARN);
        }
    }

    // ---------------------------------------------------------------------
    // Connection / scan orchestration (worker thread)
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private void startFlow(boolean forceScan) {
        if (!workerActive || adapter == null) {
            return;
        }
        if (!adapter.isEnabled()) {
            postStatus("蓝牙已关闭", "请打开蓝牙后点“刷新电量”。", COLOR_WARN);
            return;
        }
        if (ready && gatt != null) {
            beginQueryCycle(true);
            return;
        }
        if (connecting) {
            return;
        }
        String savedAddress = prefs.getString("address", "");
        String savedName = prefs.getString("name", "");
        if (!forceScan && !savedAddress.isEmpty()) {
            retryCount = 0;
            connectToAddress(savedAddress, savedName, true);
        } else {
            retryCount = 0;
            startScanInternal();
        }
    }

    private boolean isStarClipName(String name) {
        if (name == null) {
            return false;
        }
        String compact = name.toUpperCase(Locale.US).replace(" ", "").replace("-", "").replace("_", "");
        return compact.contains("SC01") || compact.contains("MS7369") || compact.contains("STARCLIP");
    }

    @SuppressLint("MissingPermission")
    private void startScanInternal() {
        if (!workerActive || adapter == null || !adapter.isEnabled() || scanning) {
            if (!workerActive) {
                return;
            }
            if (adapter == null || !adapter.isEnabled()) {
                postStatus("蓝牙已关闭", "打开蓝牙后点“重新扫描”。", COLOR_WARN);
            }
            return;
        }
        cancelRefresh();
        cancelResponseTimeout();
        cancelRetry();
        closeGattInternal();
        ready = false;
        connecting = false;
        discovering = false;
        queryInFlight = false;
        waitingForNotification = false;
        queryGeneration++;
        loggedScanDevices.clear();
        autoConnectTriggered = false;
        try {
            scanner = adapter.getBluetoothLeScanner();
        } catch (Exception error) {
            scanner = null;
        }
        if (scanner == null) {
            postStatus("扫描器尚未就绪", "请确认蓝牙已开启，然后点“重新扫描”。", COLOR_WARN);
            return;
        }
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanning = true;
            final int generation = ++scanGeneration;
            scanner.startScan(null, settings, scanCallback);
            addLog("开始 BLE 扫描（9 秒，低延迟）");
            postStatus("正在扫描耳机", "请让耳机处在可连接状态；发现 SC01 / StarClip / AC00 后会自动连接。", COLOR_ACCENT);
            scanTimeout = () -> {
                if (generation != scanGeneration || !scanning) {
                    return;
                }
                stopScanInternal();
                addLog("BLE 扫描结束，共记录 " + loggedScanDevices.size() + " 个广播设备");
                if (!connecting && gatt == null) {
                    postStatus("尚未发现 StarClip", "点“重新扫描”再试一次；请确认官方 App 已停止占用，耳机处于可连接状态。", COLOR_WARN);
                }
            };
            worker.postDelayed(scanTimeout, SCAN_DURATION_MS);
        } catch (Exception error) {
            scanning = false;
            addLog("启动扫描失败: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            postStatus("启动扫描失败", "请确认系统蓝牙已开启并已授予“附近设备”权限。", COLOR_BAD);
        }
    }

    @SuppressLint("MissingPermission")
    private void stopScanInternal() {
        if (scanTimeout != null) {
            worker.removeCallbacks(scanTimeout);
            scanTimeout = null;
        }
        if (!scanning) {
            return;
        }
        scanning = false;
        try {
            if (scanner != null && adapter != null && adapter.isEnabled()) {
                scanner.stopScan(scanCallback);
            }
        } catch (Exception ignored) {
            // The adapter can turn off between isEnabled() and stopScan().
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            worker.post(() -> handleScanResult(result));
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) {
                worker.post(() -> handleScanResult(result));
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            worker.post(() -> {
                if (!scanning) {
                    return;
                }
                stopScanInternal();
                addLog("BLE 扫描回调失败 errorCode=" + errorCode);
                postStatus("BLE 扫描未成功", "扫描失败码 " + errorCode + "；可点“重新扫描”或重启系统蓝牙。", COLOR_BAD);
            });
        }
    };

    @SuppressLint("MissingPermission")
    private void handleScanResult(ScanResult result) {
        if (!scanning || result == null || result.getDevice() == null) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        String address;
        try {
            address = device.getAddress();
        } catch (Exception error) {
            return;
        }
        if (address == null || address.isEmpty()) {
            return;
        }
        ScanRecord record = result.getScanRecord();
        String name = record == null ? null : record.getDeviceName();
        if (name == null || name.trim().isEmpty()) {
            try {
                name = device.getName();
            } catch (Exception ignored) {
                name = null;
            }
        }
        boolean advertisesService = false;
        if (record != null && record.getServiceUuids() != null) {
            for (android.os.ParcelUuid parcelUuid : record.getServiceUuids()) {
                if (Protocol.SERVICE.equals(parcelUuid.getUuid())) {
                    advertisesService = true;
                    break;
                }
            }
        }
        boolean starName = isStarClipName(name);
        boolean strongMatch = starName || advertisesService;
        if (loggedScanDevices.add(address)) {
            addLog("扫描到 " + (name == null || name.isEmpty() ? "(无名称)" : name)
                    + " / " + address + " / RSSI " + result.getRssi()
                    + (advertisesService ? " / 广播 AC00" : ""));
        }
        if (!autoConnectTriggered && strongMatch) {
            autoConnectTriggered = true;
            addLog("自动选中 " + (name == null || name.isEmpty() ? "(无名称)" : name)
                    + (advertisesService ? "（广播 AC00）" : "（名称 " + (starName ? "匹配" : "未知") + "）"));
            String selectedName = name == null ? "" : name;
            stopScanInternal();
            connectToAddress(address, selectedName, true);
        }
    }

    @SuppressLint("MissingPermission")
    private void connectToAddress(String address, String name, boolean resetRetries) {
        if (!workerActive || adapter == null || !adapter.isEnabled()) {
            return;
        }
        if (resetRetries) {
            retryCount = 0;
        }
        cancelRetry();
        cancelRefresh();
        cancelResponseTimeout();
        pauseQueryState();
        targetAddress = address;
        targetName = name == null ? "" : name;
        prefs.edit().putString("address", targetAddress).putString("name", targetName).apply();
        closeGattInternal();
        final int generation = ++connectGeneration;
        connecting = true;
        discovering = false;
        ready = false;
        addLog("连接 GATT " + targetAddress + (targetName.isEmpty() ? "" : " (" + targetName + ")"));
        postStatus("正在连接 GATT", targetAddress + " · 直接连接已保存的 BLE 地址", COLOR_ACCENT);
        try {
            gatt = adapter.getRemoteDevice(targetAddress).connectGatt(
                    this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Exception error) {
            gatt = null;
            connecting = false;
            addLog("connectGatt 异常: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            handleConnectionLost("GATT 启动异常");
            return;
        }
        if (gatt == null) {
            connecting = false;
            addLog("connectGatt 返回 null");
            handleConnectionLost("connectGatt 返回 null");
            return;
        }
        connectTimeout = () -> {
            if (generation != connectGeneration || !connecting || gatt == null) {
                return;
            }
            addLog("连接超时（" + CONNECT_TIMEOUT_MS + " ms）");
            connecting = false;
            closeGattInternal();
            handleConnectionLost("连接超时");
        };
        worker.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS);
    }

    private void handleConnectionLost(String reason) {
        if (!workerActive) {
            postStatus("连接已断开", "返回页面后会自动重连。", COLOR_MUTED);
            return;
        }
        retryCount++;
        if (retryCount <= 2 && !targetAddress.isEmpty()) {
            final int thisRetry = retryCount;
            postStatus("连接中断，正在重试", reason + " · 第 " + thisRetry + " 次重试", COLOR_WARN);
            cancelRetry();
            retryRunnable = () -> {
                if (workerActive && !ready && !connecting && gatt == null) {
                    addLog("重连第 " + thisRetry + " 次: " + targetAddress);
                    connectToAddress(targetAddress, targetName, false);
                }
            };
            worker.postDelayed(retryRunnable, RETRY_INTERVAL_MS);
        } else {
            addLog("多次重连未成功（" + reason + "），回到扫描");
            retryCount = 0;
            startScanInternal();
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGattInternal() {
        cancelConnectTimeout();
        BluetoothGatt old = gatt;
        gatt = null;
        writeCharacteristic = null;
        notifyCharacteristic = null;
        notificationAssembly.reset();
        if (old != null) {
            try {
                old.disconnect();
            } catch (Exception ignored) {
            }
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------------------------------------------------------------
    // GATT callbacks
    // ---------------------------------------------------------------------

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt callbackGatt, int status, int newState) {
            worker.post(() -> handleConnectionState(callbackGatt, status, newState));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt callbackGatt, int status) {
            worker.post(() -> handleServicesDiscovered(callbackGatt, status));
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt callbackGatt, BluetoothGattDescriptor descriptor, int status) {
            worker.post(() -> handleDescriptorWrite(callbackGatt, descriptor, status));
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, int status) {
            worker.post(() -> handleCharacteristicWrite(callbackGatt, characteristic, status));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic) {
            byte[] value = characteristic == null ? null : characteristic.getValue();
            worker.post(() -> handleNotification(callbackGatt, characteristic, value));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            worker.post(() -> handleNotification(callbackGatt, characteristic, value));
        }
    };

    @SuppressLint("MissingPermission")
    private void handleConnectionState(BluetoothGatt callbackGatt, int status, int newState) {
        if (callbackGatt == null || callbackGatt != gatt) {
            return;
        }
        addLog("GATT 状态: " + connectionStateName(newState) + " status=" + status);
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            connecting = false;
            discovering = true;
            cancelConnectTimeout();
            postStatus("已连接 GATT", "正在发现 AC00 电量服务…", COLOR_ACCENT);
            boolean requested;
            try {
                requested = callbackGatt.discoverServices();
            } catch (Exception error) {
                requested = false;
                addLog("discoverServices 异常: " + error.getMessage());
            }
            if (!requested) {
                addLog("discoverServices 请求未被接受");
                closeGattInternal();
                handleConnectionLost("服务发现启动失败");
            }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            boolean wasReady = ready;
            boolean wasConnecting = connecting;
            ready = false;
            connecting = false;
            discovering = false;
            pauseQueryState();
            closeGattInternal();
            if (workerActive && (wasReady || wasConnecting || status != BluetoothGatt.GATT_SUCCESS)) {
                handleConnectionLost("GATT 断开 status=" + status);
            }
        }
    }

    private String connectionStateName(int state) {
        if (state == BluetoothProfile.STATE_CONNECTED) {
            return "CONNECTED";
        }
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            return "DISCONNECTED";
        }
        if (state == BluetoothProfile.STATE_CONNECTING) {
            return "CONNECTING";
        }
        if (state == BluetoothProfile.STATE_DISCONNECTING) {
            return "DISCONNECTING";
        }
        return "state=" + state;
    }

    @SuppressLint("MissingPermission")
    private void handleServicesDiscovered(BluetoothGatt callbackGatt, int status) {
        if (callbackGatt == null || callbackGatt != gatt) {
            return;
        }
        discovering = false;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            addLog("发现服务失败 status=" + status);
            handleGattFailure("服务发现失败 status=" + status);
            return;
        }
        StringBuilder found = new StringBuilder();
        for (BluetoothGattService service : callbackGatt.getServices()) {
            if (found.length() > 0) {
                found.append(", ");
            }
            String uuid = service.getUuid().toString();
            found.append(uuid.length() >= 8 ? uuid.substring(0, 8) : uuid);
        }
        addLog("发现 GATT 服务: " + found);
        BluetoothGattService starService = callbackGatt.getService(Protocol.SERVICE);
        if (starService == null) {
            addLog("设备没有 StarClip 的 AC00 服务；可能选到了其他 BLE 设备");
            closeGattInternal();
            ready = false;
            connecting = false;
            postStatus("缺少 AC00 服务", "已连接，但这不是可查询的 StarClip BLE 通道。请关闭官方 App 后点“重新扫描”。", COLOR_WARN);
            return;
        }
        writeCharacteristic = starService.getCharacteristic(Protocol.WRITE);
        notifyCharacteristic = starService.getCharacteristic(Protocol.NOTIFY);
        if (writeCharacteristic == null || notifyCharacteristic == null) {
            addLog("AC00 内缺少 AC01 写特征或 AC02 通知特征");
            handleGattFailure("缺少 AC01/AC02 特征");
            return;
        }
        addLog("AC01 properties=0x" + Integer.toHexString(writeCharacteristic.getProperties())
                + " · AC02 properties=0x" + Integer.toHexString(notifyCharacteristic.getProperties()));
        try {
            boolean enabled = callbackGatt.setCharacteristicNotification(notifyCharacteristic, true);
            addLog("启用 AC02 本地通知: " + (enabled ? "true" : "false"));
        } catch (Exception error) {
            addLog("setCharacteristicNotification 异常: " + error.getMessage());
        }
        BluetoothGattDescriptor descriptor = notifyCharacteristic.getDescriptor(Protocol.CCCD);
        if (descriptor == null) {
            addLog("AC02 没有 CCCD 描述符 2902");
            handleGattFailure("AC02 缺少 CCCD");
            return;
        }
        boolean requested;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requested = callbackGatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        == BluetoothStatusCodes.SUCCESS;
            } else {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                requested = callbackGatt.writeDescriptor(descriptor);
            }
        } catch (Exception error) {
            requested = false;
            addLog("writeDescriptor 异常: " + error.getMessage());
        }
        if (!requested) {
            addLog("写 CCCD 请求未被接受");
            handleGattFailure("开启通知请求失败");
        } else {
            postStatus("已连接 GATT", "正在开启 AC02 电量通知…", COLOR_ACCENT);
        }
    }

    private void handleGattFailure(String reason) {
        ready = false;
        connecting = false;
        discovering = false;
        pauseQueryState();
        if (gatt != null) {
            try {
                gatt.disconnect();
            } catch (Exception ignored) {
            }
        }
        closeGattInternal();
        handleConnectionLost(reason);
    }

    private void handleDescriptorWrite(BluetoothGatt callbackGatt, BluetoothGattDescriptor descriptor, int status) {
        if (callbackGatt == null || callbackGatt != gatt || descriptor == null) {
            return;
        }
        if (!Protocol.CCCD.equals(descriptor.getUuid())) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            addLog("开启 AC02 通知失败: CCCD 写入 status=" + status);
            handleGattFailure("CCCD status=" + status);
            return;
        }
        ready = true;
        connecting = false;
        discovering = false;
        retryCount = 0;
        addLog("AC02 电量通知已开启，GATT 就绪");
        postStatus("已连接，准备查询", "AC01 写入 → AC02 通知 · 无需账号或网络", COLOR_GOOD);
        worker.postDelayed(() -> {
            if (workerActive && ready) {
                beginQueryCycle(true);
            }
        }, 220L);
    }

    private void handleCharacteristicWrite(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, int status) {
        if (callbackGatt == null || characteristic == null || callbackGatt != gatt) {
            return;
        }
        if (!Protocol.WRITE.equals(characteristic.getUuid())) {
            return;
        }
        addLog("AC01 写入完成 status=" + status
                + (queryInFlight ? " · 当前帧 " + Protocol.variantKey(currentVariant) : ""));
        if (queryInFlight && waitingForNotification && status != BluetoothGatt.GATT_SUCCESS) {
            variantFailed(queryGeneration, "写入回调 status=" + status);
        }
    }

    // ---------------------------------------------------------------------
    // Query state machine
    // ---------------------------------------------------------------------

    private void beginQueryCycle(boolean manual) {
        if (!workerActive || !ready || gatt == null || writeCharacteristic == null) {
            return;
        }
        if (queryInFlight) {
            if (manual) {
                addLog("上一轮电量查询仍在等待回复");
            }
            return;
        }
        cancelRefresh();
        queryInFlight = true;
        waitingForNotification = false;
        triedOtherVariant = false;
        firstVariant = preferredVariant;
        addLog((manual ? "手动查询" : "自动刷新") + "，优先帧 " + Protocol.variantKey(firstVariant));
        postStatus("已连接 · 正在查询", manual ? "手动刷新 · 等待 AC02 电量通知" : "定时刷新 · 等待 AC02 电量通知", COLOR_ACCENT);
        startVariant(firstVariant);
    }

    @SuppressLint("MissingPermission")
    private void startVariant(int variant) {
        if (!queryInFlight || gatt == null || writeCharacteristic == null) {
            return;
        }
        cancelResponseTimeout();
        currentVariant = variant;
        waitingForNotification = true;
        final int generation = ++queryGeneration;
        byte[] frame = Protocol.frameForVariant(variant);
        addLog("TX 帧 " + Protocol.variantKey(variant) + " (" + frame.length + "B): " + Protocol.hex(frame));
        boolean requested;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = gatt.writeCharacteristic(writeCharacteristic, frame,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                requested = result == BluetoothStatusCodes.SUCCESS;
                if (!requested) {
                    addLog("writeCharacteristic 返回 " + result);
                }
            } else {
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                writeCharacteristic.setValue(frame);
                requested = gatt.writeCharacteristic(writeCharacteristic);
            }
        } catch (Exception error) {
            requested = false;
            addLog("写 AC01 异常: " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
        if (!requested) {
            worker.postDelayed(() -> variantFailed(generation, "写入请求未被接受"), 120L);
            return;
        }
        queryStartedAt = SystemClock.elapsedRealtime();
        responseTimeout = () -> variantFailed(generation, "等待通知超时（" + RESPONSE_TIMEOUT_MS + " ms）");
        worker.postDelayed(responseTimeout, RESPONSE_TIMEOUT_MS);
    }

    private void variantFailed(int generation, String reason) {
        if (generation != queryGeneration || !queryInFlight || !waitingForNotification) {
            return;
        }
        cancelResponseTimeout();
        waitingForNotification = false;
        addLog("帧 " + Protocol.variantKey(currentVariant) + " 未获得有效电量回复: " + reason);
        if (!triedOtherVariant) {
            triedOtherVariant = true;
            final int next = currentVariant == Protocol.VARIANT_FIT ? Protocol.VARIANT_MUSIC : Protocol.VARIANT_FIT;
            worker.postDelayed(() -> {
                if (queryInFlight && ready) {
                    addLog("自动切换另一个请求帧再试一次");
                    startVariant(next);
                }
            }, 280L);
        } else {
            queryInFlight = false;
            queryGeneration++;
            postStatus("已连接，未收到电量回复", "帧 A 与帧 B 均未匹配。可展开下方日志并点“复制调试日志”；确认官方 App 已停止占用连接。", COLOR_WARN);
            scheduleNextQuery(8_000L);
        }
    }

    private void handleNotification(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, byte[] value) {
        if (callbackGatt == null || callbackGatt != gatt || characteristic == null || value == null) {
            return;
        }
        boolean onNotifyCharacteristic = Protocol.NOTIFY.equals(characteristic.getUuid());
        String channel = onNotifyCharacteristic ? "AC02"
                : (Protocol.WRITE.equals(characteristic.getUuid()) ? "AC01" : characteristic.getUuid().toString());
        addLog("RX " + channel + " (" + value.length + "B): " + Protocol.hex(value));
        Protocol.Reading reading = Protocol.parseBattery(value);
        if (reading != null) {
            notificationAssembly.reset();
        } else if (onNotifyCharacteristic) {
            try {
                notificationAssembly.write(value, 0, value.length);
                if (notificationAssembly.size() > 256) {
                    notificationAssembly.reset();
                }
                byte[] combined = notificationAssembly.toByteArray();
                reading = Protocol.parseBattery(combined);
                if (reading != null) {
                    notificationAssembly.reset();
                    addLog("从累计 " + combined.length + " 字节重组出完整电量帧");
                }
            } catch (Exception error) {
                notificationAssembly.reset();
                addLog("通知重组异常: " + error.getMessage());
            }
        }
        if (reading == null) {
            return;
        }
        int elapsed = queryInFlight ? (int) (SystemClock.elapsedRealtime() - queryStartedAt) : 0;
        addLog("解析成功: 左=" + reading.left + " 右=" + reading.right + " 仓=" + reading.chargingCase
                + (queryInFlight ? " · 帧 " + Protocol.variantKey(currentVariant) + " · " + elapsed + " ms" : " · 主动通知"));
        if (queryInFlight) {
            cancelResponseTimeout();
            queryGeneration++;
            queryInFlight = false;
            waitingForNotification = false;
            preferredVariant = currentVariant;
            prefs.edit().putString("variant", Protocol.variantKey(preferredVariant)).apply();
            updateBatteryUi(reading);
            String key = Protocol.variantKey(currentVariant);
            postStatus("已更新 " + clockTime.format(new Date()),
                    "左 " + reading.leftText() + " · 右 " + reading.rightText() + " · 仓 " + reading.caseText()
                            + "\n协议 " + key + " · 往返 " + elapsed + " ms · 每 10 秒自动刷新", COLOR_GOOD);
            if (workerActive && ready) {
                scheduleNextQuery(REFRESH_INTERVAL_MS);
            }
        } else if (onNotifyCharacteristic) {
            updateBatteryUi(reading);
            postStatus("已从通知更新 " + clockTime.format(new Date()),
                    "左 " + reading.leftText() + " · 右 " + reading.rightText() + " · 仓 " + reading.caseText(), COLOR_GOOD);
        }
    }

    private void scheduleNextQuery(long delayMs) {
        cancelRefresh();
        if (!workerActive || !ready) {
            return;
        }
        refreshRunnable = () -> {
            if (workerActive && ready) {
                beginQueryCycle(false);
            }
        };
        worker.postDelayed(refreshRunnable, delayMs);
    }

    private void pauseQueries() {
        cancelRefresh();
        cancelResponseTimeout();
        cancelRetry();
        pauseQueryState();
    }

    private void pauseQueryState() {
        queryInFlight = false;
        waitingForNotification = false;
        queryGeneration++;
    }

    private void cancelResponseTimeout() {
        if (responseTimeout != null) {
            worker.removeCallbacks(responseTimeout);
            responseTimeout = null;
        }
    }

    private void cancelRefresh() {
        if (refreshRunnable != null) {
            worker.removeCallbacks(refreshRunnable);
            refreshRunnable = null;
        }
    }

    private void cancelRetry() {
        if (retryRunnable != null) {
            worker.removeCallbacks(retryRunnable);
            retryRunnable = null;
        }
    }

    private void cancelConnectTimeout() {
        if (connectTimeout != null) {
            worker.removeCallbacks(connectTimeout);
            connectTimeout = null;
        }
    }

    private void cancelAllTimers() {
        cancelRefresh();
        cancelResponseTimeout();
        cancelRetry();
        cancelConnectTimeout();
        if (scanTimeout != null) {
            worker.removeCallbacks(scanTimeout);
            scanTimeout = null;
        }
    }

    // ---------------------------------------------------------------------
    // Small data holders
    // ---------------------------------------------------------------------

    private static final class BatteryPanel {
        TextView value;
        TextView raw;
        ProgressBar bar;
    }
}
