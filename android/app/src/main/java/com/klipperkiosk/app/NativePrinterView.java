package com.klipperkiosk.app;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Android KlipperScreen-style UI talking directly to Moonraker's REST API.
 * Designed for 60fps scrolling and low RAM on Android 6 tablets.
 */
public class NativePrinterView extends LinearLayout {

    private static final int BG_MAIN = Color.parseColor("#0B0D11");
    private static final int BG_RAIL = Color.parseColor("#13161D");
    private static final int BG_CARD = Color.parseColor("#181C25");
    private static final int BG_BTN = Color.parseColor("#232936");
    private static final int BG_BTN_ACTIVE = Color.parseColor("#2D3A4F");
    private static final int BORDER = Color.parseColor("#2A303E");
    private static final int TEXT_PRIMARY = Color.parseColor("#F3F4F6");
    private static final int TEXT_MUTED = Color.parseColor("#9CA3AF");
    private static final int ACCENT = Color.parseColor("#38BDF8");
    private static final int ORANGE = Color.parseColor("#F97316");
    private static final int BLUE = Color.parseColor("#60A5FA");
    private static final int GREEN = Color.parseColor("#22C55E");
    private static final int RED = Color.parseColor("#DC2626");
    private static final int AMBER = Color.parseColor("#F59E0B");

    private enum Section {
        DASHBOARD, MOVE, FILES, MACROS, CAMERA
    }

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService pollPool = Executors.newSingleThreadExecutor();
    private final ExecutorService cmdPool = Executors.newSingleThreadExecutor();

    private volatile String currentBaseUrl = "";
    private volatile String currentTitle = "";
    private volatile String snapshotUrl = "";
    private volatile boolean paused = false;

    private Section activeSection = Section.DASHBOARD;
    private double jogStepMm = 10.0;

    // Navigation rail buttons
    private final List<Button> navButtons = new ArrayList<>();
    private final Section[] navOrder = {
        Section.DASHBOARD, Section.MOVE, Section.FILES, Section.MACROS, Section.CAMERA
    };

    // Content panels
    private FrameLayout contentHost;
    private ScrollView dashboardPanel;
    private ScrollView movePanel;
    private ScrollView filesPanel;
    private LinearLayout macrosPanel;
    private FrameLayout cameraPanel;

    // Dashboard widgets
    private TextView statusTitleView;
    private TextView statusSubView;
    private LinearLayout shutdownActionsRow;
    private LinearLayout printCard;
    private TextView printFilenameView;
    private TextView printMetaView;
    private ProgressBar printProgressBar;
    private Button pauseResumeBtn;
    private TextView extTempView;
    private TextView bedTempView;
    private TextView fanSpeedView;

    // Move widgets
    private TextView posReadoutView;
    private final List<Button> stepButtons = new ArrayList<>();

    // Files widgets
    private LinearLayout filesListContainer;
    private TextView filesHeaderView;

    // Macros & console widgets
    private LinearLayout macrosContainer;
    private TextView consoleLogView;
    private EditText consoleInput;

    // Camera widgets
    private ImageView cameraImageView;
    private TextView cameraStatusView;

    private MoonrakerClient.PrinterStatus lastStatus = new MoonrakerClient.PrinterStatus();

    private final Runnable pollStatusTask = new Runnable() {
        @Override
        public void run() {
            if (paused) return;
            final String url = currentBaseUrl;
            if (url != null && !url.isEmpty()) {
                pollPool.execute(() -> {
                    MoonrakerClient.PrinterStatus status = MoonrakerClient.fetchStatus(url);
                    uiHandler.post(() -> {
                        if (url.equals(currentBaseUrl)) {
                            applyStatus(status);
                        }
                    });
                });
            }
            uiHandler.postDelayed(this, 1500);
        }
    };

    private final Runnable pollCameraTask = new Runnable() {
        @Override
        public void run() {
            if (paused || activeSection != Section.CAMERA) return;
            final String base = currentBaseUrl;
            if (base != null && !base.isEmpty()) {
                pollPool.execute(() -> {
                    if (snapshotUrl.isEmpty()) {
                        snapshotUrl = MoonrakerClient.resolveSnapshotUrl(base);
                    }
                    Bitmap bmp = MoonrakerClient.fetchSnapshot(snapshotUrl);
                    uiHandler.post(() -> {
                        if (activeSection != Section.CAMERA || !base.equals(currentBaseUrl)) return;
                        if (bmp != null) {
                            cameraImageView.setImageBitmap(bmp);
                            cameraStatusView.setVisibility(View.GONE);
                        } else {
                            cameraStatusView.setText("No webcam snapshot at " + snapshotUrl);
                            cameraStatusView.setVisibility(View.VISIBLE);
                        }
                    });
                });
            }
            uiHandler.postDelayed(this, 800);
        }
    };

    public NativePrinterView(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setBackgroundColor(BG_MAIN);
        setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        buildRail();
        buildContentHost();
        switchSection(Section.DASHBOARD);
    }

    public void setPrinter(String title, String resolvedBaseUrl) {
        this.currentTitle = title != null ? title : "";
        this.currentBaseUrl = MoonrakerClient.normalizeBaseUrl(resolvedBaseUrl);
        this.snapshotUrl = "";
        this.lastStatus = new MoonrakerClient.PrinterStatus();
        statusTitleView.setText(currentTitle + " - Connecting...");
        statusSubView.setText(currentBaseUrl);
        cameraImageView.setImageBitmap(null);
        filesListContainer.removeAllViews();
        macrosContainer.removeAllViews();
        consoleLogView.setText("");

        refreshNow();
    }

    public void refreshNow() {
        uiHandler.removeCallbacks(pollStatusTask);
        if (!paused) {
            uiHandler.post(pollStatusTask);
            if (activeSection == Section.FILES) loadFiles();
            if (activeSection == Section.MACROS) loadMacrosAndConsole();
            if (activeSection == Section.CAMERA) {
                uiHandler.removeCallbacks(pollCameraTask);
                uiHandler.post(pollCameraTask);
            }
        }
    }

    public void setPaused(boolean isPaused) {
        this.paused = isPaused;
        uiHandler.removeCallbacks(pollStatusTask);
        uiHandler.removeCallbacks(pollCameraTask);
        if (!isPaused && !currentBaseUrl.isEmpty()) {
            uiHandler.post(pollStatusTask);
            if (activeSection == Section.CAMERA) {
                uiHandler.post(pollCameraTask);
            }
        }
    }

    public void destroy() {
        paused = true;
        uiHandler.removeCallbacksAndMessages(null);
        pollPool.shutdownNow();
        cmdPool.shutdownNow();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        ));
    }

    private GradientDrawable roundedBox(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) {
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private Button makeButton(String text, int bg, int textColor, OnClickListener listener) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedBox(bg, BORDER, 8));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setMinimumHeight(dp(48));
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout makeCard(String heading) {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(VERTICAL);
        card.setBackground(roundedBox(BG_CARD, BORDER, 10));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        if (heading != null && !heading.isEmpty()) {
            TextView h = new TextView(getContext());
            h.setText(heading);
            h.setTextColor(TEXT_MUTED);
            h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            h.setTypeface(Typeface.DEFAULT_BOLD);
            h.setPadding(0, 0, 0, dp(8));
            card.addView(h);
        }
        return card;
    }

    private void buildRail() {
        LinearLayout rail = new LinearLayout(getContext());
        rail.setOrientation(VERTICAL);
        rail.setBackgroundColor(BG_RAIL);
        rail.setPadding(dp(8), dp(8), dp(8), dp(8));
        rail.setLayoutParams(new LayoutParams(dp(116), ViewGroup.LayoutParams.MATCH_PARENT));

        String[] labels = {"Dashboard", "Move", "Files", "Macros", "Camera"};
        for (int i = 0; i < labels.length; i++) {
            final Section sec = navOrder[i];
            Button btn = makeButton(labels[i], BG_BTN, TEXT_PRIMARY, v -> switchSection(sec));
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            lp.bottomMargin = dp(8);
            btn.setLayoutParams(lp);
            navButtons.add(btn);
            rail.addView(btn);
        }

        View spacer = new View(getContext());
        spacer.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        rail.addView(spacer);

        Button estop = makeButton("E-STOP", RED, Color.WHITE, v -> runAction("/printer/emergency_stop", "Emergency Stop sent!"));
        estop.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        rail.addView(estop);

        addView(rail);

        View divider = new View(getContext());
        divider.setBackgroundColor(BORDER);
        divider.setLayoutParams(new LayoutParams(Math.max(1, dp(1)), ViewGroup.LayoutParams.MATCH_PARENT));
        addView(divider);
    }

    private void buildContentHost() {
        contentHost = new FrameLayout(getContext());
        contentHost.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        buildDashboardPanel();
        buildMovePanel();
        buildFilesPanel();
        buildMacrosPanel();
        buildCameraPanel();

        contentHost.addView(dashboardPanel);
        contentHost.addView(movePanel);
        contentHost.addView(filesPanel);
        contentHost.addView(macrosPanel);
        contentHost.addView(cameraPanel);
        addView(contentHost);
    }

    private void buildDashboardPanel() {
        dashboardPanel = new ScrollView(getContext());
        dashboardPanel.setFillViewport(true);
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        body.setPadding(dp(16), dp(14), dp(16), dp(16));
        dashboardPanel.addView(body);

        // Status Card
        LinearLayout statusCard = makeCard("PRINTER STATUS");
        statusTitleView = new TextView(getContext());
        statusTitleView.setText("Connecting...");
        statusTitleView.setTextColor(TEXT_PRIMARY);
        statusTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        statusTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        statusCard.addView(statusTitleView);

        statusSubView = new TextView(getContext());
        statusSubView.setTextColor(TEXT_MUTED);
        statusSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusSubView.setPadding(0, dp(4), 0, 0);
        statusCard.addView(statusSubView);

        shutdownActionsRow = new LinearLayout(getContext());
        shutdownActionsRow.setOrientation(HORIZONTAL);
        shutdownActionsRow.setPadding(0, dp(10), 0, 0);
        shutdownActionsRow.setVisibility(View.GONE);
        Button restartBtn = makeButton("Restart Klipper", BG_BTN, AMBER, v -> runAction("/printer/restart", "Restarting Klipper..."));
        Button fwRestartBtn = makeButton("Firmware Restart", BG_BTN, AMBER, v -> runAction("/printer/firmware_restart", "Firmware restarting..."));
        LayoutParams rlp = new LayoutParams(0, dp(48), 1f);
        rlp.rightMargin = dp(8);
        restartBtn.setLayoutParams(rlp);
        fwRestartBtn.setLayoutParams(new LayoutParams(0, dp(48), 1f));
        shutdownActionsRow.addView(restartBtn);
        shutdownActionsRow.addView(fwRestartBtn);
        statusCard.addView(shutdownActionsRow);
        body.addView(statusCard);

        // Print Progress Card (shown during print/pause)
        printCard = makeCard("ACTIVE PRINT");
        printCard.setVisibility(View.GONE);
        printFilenameView = new TextView(getContext());
        printFilenameView.setTextColor(TEXT_PRIMARY);
        printFilenameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        printFilenameView.setTypeface(Typeface.DEFAULT_BOLD);
        printFilenameView.setSingleLine(true);
        printFilenameView.setEllipsize(TextUtils.TruncateAt.END);
        printCard.addView(printFilenameView);

        printMetaView = new TextView(getContext());
        printMetaView.setTextColor(TEXT_MUTED);
        printMetaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        printMetaView.setPadding(0, dp(4), 0, dp(8));
        printCard.addView(printMetaView);

        printProgressBar = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleHorizontal);
        printProgressBar.setMax(100);
        printProgressBar.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)));
        printCard.addView(printProgressBar);

        LinearLayout printBtns = new LinearLayout(getContext());
        printBtns.setOrientation(HORIZONTAL);
        printBtns.setPadding(0, dp(10), 0, 0);
        pauseResumeBtn = makeButton("Pause", BG_BTN, ACCENT, v -> {
            if ("paused".equalsIgnoreCase(lastStatus.printState)) {
                runAction("/printer/print/resume", "Resuming print...");
            } else {
                runAction("/printer/print/pause", "Pausing print...");
            }
        });
        Button cancelBtn = makeButton("Cancel Print", BG_BTN, RED, v -> confirmCancelPrint());
        LayoutParams plp = new LayoutParams(0, dp(50), 1f);
        plp.rightMargin = dp(8);
        pauseResumeBtn.setLayoutParams(plp);
        cancelBtn.setLayoutParams(new LayoutParams(0, dp(50), 1f));
        printBtns.addView(pauseResumeBtn);
        printBtns.addView(cancelBtn);
        printCard.addView(printBtns);
        body.addView(printCard);

        // Temperatures Card
        LinearLayout tempCard = makeCard("TEMPERATURES");
        LinearLayout tempRow = new LinearLayout(getContext());
        tempRow.setOrientation(HORIZONTAL);

        extTempView = createTempTile("Extruder", ORANGE, v -> promptTargetTemp("Extruder Target (°C)", "M104 S"));
        bedTempView = createTempTile("Heater Bed", BLUE, v -> promptTargetTemp("Bed Target (°C)", "M140 S"));
        fanSpeedView = createTempTile("Part Fan", ACCENT, v -> promptFanSpeed());

        LayoutParams tlp1 = new LayoutParams(0, dp(88), 1f);
        tlp1.rightMargin = dp(8);
        extTempView.setLayoutParams(tlp1);
        LayoutParams tlp2 = new LayoutParams(0, dp(88), 1f);
        tlp2.rightMargin = dp(8);
        bedTempView.setLayoutParams(tlp2);
        fanSpeedView.setLayoutParams(new LayoutParams(0, dp(88), 1f));

        tempRow.addView(extTempView);
        tempRow.addView(bedTempView);
        tempRow.addView(fanSpeedView);
        tempCard.addView(tempRow);

        LinearLayout presets = new LinearLayout(getContext());
        presets.setOrientation(HORIZONTAL);
        presets.setPadding(0, dp(10), 0, 0);
        addPresetBtn(presets, "Cooldown", TEXT_PRIMARY, "TURN_OFF_HEATERS", true);
        addPresetBtn(presets, "PLA 200/60", ORANGE, "M104 S200\nM140 S60", true);
        addPresetBtn(presets, "PETG 235/80", ORANGE, "M104 S235\nM140 S80", true);
        addPresetBtn(presets, "Home All", GREEN, "G28", false);
        tempCard.addView(presets);
        body.addView(tempCard);
    }

    private TextView createTempTile(String label, int color, OnClickListener onClick) {
        TextView tv = new TextView(getContext());
        tv.setText(label + "\n--.-°C");
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(roundedBox(BG_BTN, BORDER, 8));
        tv.setPadding(dp(8), dp(8), dp(8), dp(8));
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void addPresetBtn(LinearLayout parent, String label, int color, String gcode, boolean marginRight) {
        Button b = makeButton(label, BG_BTN, color, v -> runGcode(gcode, label));
        LayoutParams lp = new LayoutParams(0, dp(48), 1f);
        if (marginRight) lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        parent.addView(b);
    }

    private void buildMovePanel() {
        movePanel = new ScrollView(getContext());
        movePanel.setFillViewport(true);
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        body.setPadding(dp(16), dp(14), dp(16), dp(16));
        movePanel.addView(body);

        LinearLayout card = makeCard("TOOLHEAD & JOG");
        posReadoutView = new TextView(getContext());
        posReadoutView.setText("X: 0.0   Y: 0.0   Z: 0.0");
        posReadoutView.setTextColor(TEXT_PRIMARY);
        posReadoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        posReadoutView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        posReadoutView.setPadding(0, 0, 0, dp(10));
        card.addView(posReadoutView);

        // Step selector
        LinearLayout stepRow = new LinearLayout(getContext());
        stepRow.setOrientation(HORIZONTAL);
        stepRow.setPadding(0, 0, 0, dp(10));
        double[] steps = {0.1, 1, 10, 50, 100};
        for (int i = 0; i < steps.length; i++) {
            final double step = steps[i];
            String lbl = (step == (long) step ? String.valueOf((long) step) : String.valueOf(step)) + " mm";
            Button b = makeButton(lbl, step == jogStepMm ? BG_BTN_ACTIVE : BG_BTN, TEXT_PRIMARY, v -> {
                jogStepMm = step;
                updateStepButtons();
            });
            LayoutParams lp = new LayoutParams(0, dp(46), 1f);
            if (i < steps.length - 1) lp.rightMargin = dp(6);
            b.setLayoutParams(lp);
            stepButtons.add(b);
            stepRow.addView(b);
        }
        card.addView(stepRow);

        // XY + Z jog grid
        LinearLayout row1 = new LinearLayout(getContext());
        row1.setOrientation(HORIZONTAL);
        row1.setPadding(0, 0, 0, dp(8));
        addJogBtn(row1, "Home All", GREEN, v -> runGcode("G28", "Homing All"), true);
        addJogBtn(row1, "Y +", ACCENT, v -> jogAxis("Y", 1, 3000), true);
        addJogBtn(row1, "Home XY", GREEN, v -> runGcode("G28 X Y", "Homing XY"), true);
        addJogBtn(row1, "Z +", BLUE, v -> jogAxis("Z", 1, 900), false);
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(getContext());
        row2.setOrientation(HORIZONTAL);
        row2.setPadding(0, 0, 0, dp(8));
        addJogBtn(row2, "X -", ACCENT, v -> jogAxis("X", -1, 3000), true);
        addJogBtn(row2, "Home Z", GREEN, v -> runGcode("G28 Z", "Homing Z"), true);
        addJogBtn(row2, "X +", ACCENT, v -> jogAxis("X", 1, 3000), true);
        addJogBtn(row2, "Z -", BLUE, v -> jogAxis("Z", -1, 900), false);
        card.addView(row2);

        LinearLayout row3 = new LinearLayout(getContext());
        row3.setOrientation(HORIZONTAL);
        addJogBtn(row3, "Retract 10mm", ORANGE, v -> runGcode("M83\nG1 E-10 F300", "Retracting 10mm"), true);
        addJogBtn(row3, "Y -", ACCENT, v -> jogAxis("Y", -1, 3000), true);
        addJogBtn(row3, "Extrude 10mm", ORANGE, v -> runGcode("M83\nG1 E10 F300", "Extruding 10mm"), true);
        addJogBtn(row3, "Motors Off", AMBER, v -> runGcode("M84", "Motors disabled"), false);
        card.addView(row3);

        body.addView(card);
        updateStepButtons();
    }

    private void addJogBtn(LinearLayout row, String label, int color, OnClickListener click, boolean rightMargin) {
        Button b = makeButton(label, BG_BTN, color, click);
        LayoutParams lp = new LayoutParams(0, dp(62), 1f);
        if (rightMargin) lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        row.addView(b);
    }

    private void updateStepButtons() {
        double[] steps = {0.1, 1, 10, 50, 100};
        for (int i = 0; i < stepButtons.size() && i < steps.length; i++) {
            boolean active = Math.abs(steps[i] - jogStepMm) < 0.001;
            stepButtons.get(i).setBackground(roundedBox(active ? BG_BTN_ACTIVE : BG_BTN, active ? ACCENT : BORDER, 8));
        }
    }

    private void jogAxis(String axis, int dir, int feedrate) {
        double delta = jogStepMm * dir;
        String cmd = String.format(Locale.US, "G91\nG0 %s%.2f F%d\nG90", axis, delta, feedrate);
        runGcode(cmd, axis + (dir > 0 ? "+" : "-") + jogStepMm + "mm");
    }

    private void buildFilesPanel() {
        filesPanel = new ScrollView(getContext());
        filesPanel.setFillViewport(true);
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        body.setPadding(dp(16), dp(14), dp(16), dp(16));
        filesPanel.addView(body);

        LinearLayout headerRow = new LinearLayout(getContext());
        headerRow.setOrientation(HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(0, 0, 0, dp(10));

        filesHeaderView = new TextView(getContext());
        filesHeaderView.setText("G-CODE FILES");
        filesHeaderView.setTextColor(TEXT_MUTED);
        filesHeaderView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        filesHeaderView.setTypeface(Typeface.DEFAULT_BOLD);
        filesHeaderView.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        headerRow.addView(filesHeaderView);

        Button refreshFilesBtn = makeButton("Refresh", BG_BTN, ACCENT, v -> loadFiles());
        refreshFilesBtn.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        headerRow.addView(refreshFilesBtn);
        body.addView(headerRow);

        filesListContainer = new LinearLayout(getContext());
        filesListContainer.setOrientation(VERTICAL);
        body.addView(filesListContainer);
    }

    private void buildMacrosPanel() {
        macrosPanel = new LinearLayout(getContext());
        macrosPanel.setOrientation(VERTICAL);
        macrosPanel.setPadding(dp(16), dp(14), dp(16), dp(14));
        macrosPanel.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        ScrollView macroScroll = new ScrollView(getContext());
        macroScroll.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        macrosContainer = new LinearLayout(getContext());
        macrosContainer.setOrientation(VERTICAL);
        macroScroll.addView(macrosContainer);
        macrosPanel.addView(macroScroll);

        // Console card at bottom
        LinearLayout consoleCard = makeCard("CONSOLE");
        consoleCard.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)));

        ScrollView logScroll = new ScrollView(getContext());
        logScroll.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        consoleLogView = new TextView(getContext());
        consoleLogView.setTextColor(TEXT_MUTED);
        consoleLogView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        consoleLogView.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(consoleLogView);
        consoleCard.addView(logScroll);

        LinearLayout inputRow = new LinearLayout(getContext());
        inputRow.setOrientation(HORIZONTAL);
        inputRow.setPadding(0, dp(8), 0, 0);
        consoleInput = new EditText(getContext());
        consoleInput.setHint("Send G-code (e.g. G28, M105)...");
        consoleInput.setHintTextColor(TEXT_MUTED);
        consoleInput.setTextColor(TEXT_PRIMARY);
        consoleInput.setBackground(roundedBox(BG_MAIN, BORDER, 8));
        consoleInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        consoleInput.setSingleLine(true);
        LayoutParams ilp = new LayoutParams(0, dp(46), 1f);
        ilp.rightMargin = dp(8);
        consoleInput.setLayoutParams(ilp);

        Button sendBtn = makeButton("Send", ACCENT, Color.parseColor("#081018"), v -> {
            String cmd = consoleInput.getText().toString().trim();
            if (!cmd.isEmpty()) {
                consoleInput.setText("");
                runGcode(cmd, "Sent: " + cmd);
                uiHandler.postDelayed(this::loadConsoleOnly, 500);
            }
        });
        sendBtn.setLayoutParams(new LayoutParams(dp(90), dp(46)));
        inputRow.addView(consoleInput);
        inputRow.addView(sendBtn);
        consoleCard.addView(inputRow);
        macrosPanel.addView(consoleCard);
    }

    private void buildCameraPanel() {
        cameraPanel = new FrameLayout(getContext());
        cameraPanel.setBackgroundColor(Color.BLACK);
        cameraPanel.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        cameraImageView = new ImageView(getContext());
        cameraImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        cameraPanel.addView(cameraImageView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        cameraStatusView = new TextView(getContext());
        cameraStatusView.setText("Loading webcam...");
        cameraStatusView.setTextColor(TEXT_MUTED);
        cameraStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        cameraPanel.addView(cameraStatusView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ));
    }

    private void switchSection(Section section) {
        activeSection = section;
        dashboardPanel.setVisibility(section == Section.DASHBOARD ? View.VISIBLE : View.GONE);
        movePanel.setVisibility(section == Section.MOVE ? View.VISIBLE : View.GONE);
        filesPanel.setVisibility(section == Section.FILES ? View.VISIBLE : View.GONE);
        macrosPanel.setVisibility(section == Section.MACROS ? View.VISIBLE : View.GONE);
        cameraPanel.setVisibility(section == Section.CAMERA ? View.VISIBLE : View.GONE);

        for (int i = 0; i < navButtons.size(); i++) {
            boolean active = navOrder[i] == section;
            navButtons.get(i).setBackground(roundedBox(active ? BG_BTN_ACTIVE : BG_BTN, active ? ACCENT : BORDER, 8));
            navButtons.get(i).setTextColor(active ? ACCENT : TEXT_PRIMARY);
        }

        uiHandler.removeCallbacks(pollCameraTask);
        if (section == Section.FILES) {
            loadFiles();
        } else if (section == Section.MACROS) {
            loadMacrosAndConsole();
        } else if (section == Section.CAMERA && !paused) {
            uiHandler.post(pollCameraTask);
        }
    }

    private void applyStatus(MoonrakerClient.PrinterStatus s) {
        lastStatus = s;

        if (!s.connected) {
            statusTitleView.setText(currentTitle + " - Offline");
            statusTitleView.setTextColor(RED);
            statusSubView.setText(s.errorMessage.isEmpty() ? currentBaseUrl : s.errorMessage);
            shutdownActionsRow.setVisibility(View.GONE);
            printCard.setVisibility(View.GONE);
            return;
        }

        boolean isReady = "ready".equalsIgnoreCase(s.klippyState);
        statusTitleView.setText(currentTitle + " - " + s.klippyState.toUpperCase(Locale.US));
        statusTitleView.setTextColor(isReady ? GREEN : AMBER);
        statusSubView.setText(isReady
            ? ("State: " + s.printState + "   |   Homed: " + (s.homedAxes.isEmpty() ? "none" : s.homedAxes.toUpperCase(Locale.US)))
            : s.klippyMessage);
        shutdownActionsRow.setVisibility(isReady ? View.GONE : View.VISIBLE);

        boolean activePrint = "printing".equalsIgnoreCase(s.printState) || "paused".equalsIgnoreCase(s.printState);
        printCard.setVisibility(activePrint ? View.VISIBLE : View.GONE);
        if (activePrint) {
            int pct = (int) Math.round(s.progress * 100.0);
            printFilenameView.setText(s.filename.isEmpty() ? "Printing..." : s.filename);
            printMetaView.setText(String.format(Locale.US, "%d%%   |   Elapsed: %s   |   %s",
                pct, formatDuration((long) s.printDuration), s.printState.toUpperCase(Locale.US)));
            printProgressBar.setProgress(pct);
            pauseResumeBtn.setText("paused".equalsIgnoreCase(s.printState) ? "Resume" : "Pause");
        }

        extTempView.setText(String.format(Locale.US, "Extruder\n%.1f°C / %.0f°C", s.extruderTemp, s.extruderTarget));
        bedTempView.setText(String.format(Locale.US, "Heater Bed\n%.1f°C / %.0f°C", s.bedTemp, s.bedTarget));
        fanSpeedView.setText(String.format(Locale.US, "Part Fan\n%d%%", (int) Math.round(s.fanSpeed * 100.0)));
        posReadoutView.setText(String.format(Locale.US, "X: %.2f   Y: %.2f   Z: %.2f   (Homed: %s)",
            s.posX, s.posY, s.posZ, s.homedAxes.isEmpty() ? "none" : s.homedAxes.toUpperCase(Locale.US)));
    }

    private void loadFiles() {
        final String base = currentBaseUrl;
        if (base.isEmpty()) return;
        filesHeaderView.setText("G-CODE FILES (Loading...)");
        pollPool.execute(() -> {
            try {
                List<MoonrakerClient.GcodeFile> files = MoonrakerClient.listGcodeFiles(base);
                uiHandler.post(() -> {
                    if (!base.equals(currentBaseUrl)) return;
                    filesHeaderView.setText("G-CODE FILES (" + files.size() + ")");
                    filesListContainer.removeAllViews();
                    if (files.isEmpty()) {
                        TextView empty = new TextView(getContext());
                        empty.setText("No G-code files found on printer.");
                        empty.setTextColor(TEXT_MUTED);
                        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                        empty.setPadding(dp(4), dp(12), dp(4), dp(12));
                        filesListContainer.addView(empty);
                        return;
                    }
                    int limit = Math.min(files.size(), 60);
                    for (int i = 0; i < limit; i++) {
                        final MoonrakerClient.GcodeFile f = files.get(i);
                        LinearLayout row = new LinearLayout(getContext());
                        row.setOrientation(HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setBackground(roundedBox(BG_CARD, BORDER, 8));
                        row.setPadding(dp(14), dp(12), dp(14), dp(12));
                        LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.bottomMargin = dp(8);
                        row.setLayoutParams(rlp);

                        TextView name = new TextView(getContext());
                        name.setText(f.path + "\n" + String.format(Locale.US, "%.2f MB", f.size / (1024.0 * 1024.0)));
                        name.setTextColor(TEXT_PRIMARY);
                        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                        name.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        row.addView(name);

                        Button printBtn = makeButton("Print", BG_BTN_ACTIVE, ACCENT, v -> confirmStartPrint(f.path));
                        printBtn.setLayoutParams(new LayoutParams(dp(96), dp(46)));
                        row.addView(printBtn);
                        filesListContainer.addView(row);
                    }
                });
            } catch (Exception e) {
                uiHandler.post(() -> filesHeaderView.setText("G-CODE FILES (Error loading)"));
            }
        });
    }

    private void loadMacrosAndConsole() {
        final String base = currentBaseUrl;
        if (base.isEmpty()) return;
        pollPool.execute(() -> {
            try {
                List<String> macros = MoonrakerClient.listMacros(base);
                List<String> lines = MoonrakerClient.fetchConsoleLines(base, 25);
                uiHandler.post(() -> {
                    if (!base.equals(currentBaseUrl)) return;
                    macrosContainer.removeAllViews();
                    if (macros.isEmpty()) {
                        TextView empty = new TextView(getContext());
                        empty.setText("No public macros found.");
                        empty.setTextColor(TEXT_MUTED);
                        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                        empty.setPadding(dp(4), dp(8), dp(4), dp(8));
                        macrosContainer.addView(empty);
                    }
                    LinearLayout row = null;
                    for (int i = 0; i < macros.size(); i++) {
                        if (i % 3 == 0) {
                            row = new LinearLayout(getContext());
                            row.setOrientation(HORIZONTAL);
                            row.setPadding(0, 0, 0, dp(8));
                            macrosContainer.addView(row);
                        }
                        final String macro = macros.get(i);
                        Button b = makeButton(macro, BG_BTN, TEXT_PRIMARY, v -> runGcode(macro, "Macro: " + macro));
                        LayoutParams lp = new LayoutParams(0, dp(48), 1f);
                        if (i % 3 != 2) lp.rightMargin = dp(8);
                        b.setLayoutParams(lp);
                        row.addView(b);
                    }
                    updateConsoleText(lines);
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void loadConsoleOnly() {
        final String base = currentBaseUrl;
        if (base.isEmpty()) return;
        pollPool.execute(() -> {
            try {
                List<String> lines = MoonrakerClient.fetchConsoleLines(base, 25);
                uiHandler.post(() -> updateConsoleText(lines));
            } catch (Exception ignored) {
            }
        });
    }

    private void updateConsoleText(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = lines.size() - 1; i >= 0; i--) {
            sb.append(lines.get(i)).append('\n');
        }
        consoleLogView.setText(sb.toString());
    }

    private void runGcode(String gcode, String toastMsg) {
        final String base = currentBaseUrl;
        if (base.isEmpty()) return;
        Toast.makeText(getContext(), toastMsg, Toast.LENGTH_SHORT).show();
        cmdPool.execute(() -> {
            try {
                MoonrakerClient.sendGcode(base, gcode);
            } catch (Exception e) {
                uiHandler.post(() -> Toast.makeText(getContext(), "Failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void runAction(String endpoint, String toastMsg) {
        final String base = currentBaseUrl;
        if (base.isEmpty()) return;
        Toast.makeText(getContext(), toastMsg, Toast.LENGTH_SHORT).show();
        cmdPool.execute(() -> {
            try {
                MoonrakerClient.postAction(base, endpoint);
            } catch (Exception e) {
                uiHandler.post(() -> Toast.makeText(getContext(), "Failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void promptTargetTemp(String title, String gcodePrefix) {
        EditText input = new EditText(getContext());
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("e.g. 200 or 0 to turn off");
        new AlertDialog.Builder(getContext())
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Set", (d, w) -> {
                String val = input.getText().toString().trim();
                if (!val.isEmpty()) {
                    runGcode(gcodePrefix + val, title + ": " + val + "°C");
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void promptFanSpeed() {
        EditText input = new EditText(getContext());
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("0 to 100 (%)");
        new AlertDialog.Builder(getContext())
            .setTitle("Part Fan Speed (%)")
            .setView(input)
            .setPositiveButton("Set", (d, w) -> {
                try {
                    int pct = Math.max(0, Math.min(100, Integer.parseInt(input.getText().toString().trim())));
                    int pwm = (int) Math.round(pct * 2.55);
                    runGcode("M106 S" + pwm, "Fan: " + pct + "%");
                } catch (Exception ignored) {
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void confirmStartPrint(String filename) {
        new AlertDialog.Builder(getContext())
            .setTitle("Start Print?")
            .setMessage(filename)
            .setPositiveButton("Print", (d, w) -> {
                final String base = currentBaseUrl;
                cmdPool.execute(() -> {
                    try {
                        MoonrakerClient.startPrint(base, filename);
                        uiHandler.post(() -> {
                            Toast.makeText(getContext(), "Starting " + filename, Toast.LENGTH_SHORT).show();
                            switchSection(Section.DASHBOARD);
                        });
                    } catch (Exception e) {
                        uiHandler.post(() -> Toast.makeText(getContext(), "Print failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                    }
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void confirmCancelPrint() {
        new AlertDialog.Builder(getContext())
            .setTitle("Cancel Print?")
            .setMessage("Are you sure you want to cancel the active print?")
            .setPositiveButton("Cancel Print", (d, w) -> runAction("/printer/print/cancel", "Cancelling print..."))
            .setNegativeButton("Keep Printing", null)
            .show();
    }

    private static String formatDuration(long sec) {
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        return h > 0
            ? String.format(Locale.US, "%dh %02dm", h, m)
            : String.format(Locale.US, "%dm %02ds", m, s);
    }
}
