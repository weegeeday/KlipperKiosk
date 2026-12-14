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
 * Native Android KlipperScreen UI talking directly to Moonraker's REST API.
 * Palette: warm charcoal neutral ramp + Safety Amber (#F59E0B) accent + Safety Red (#DC2626) for E-Stop/faults.
 */
public class NativePrinterView extends LinearLayout {

    // Neutral surface ramp (warm charcoal, WCAG AA verified)
    private static final int BG_MAIN = Color.parseColor("#0E1014");
    private static final int BG_RAIL = Color.parseColor("#13161C");
    private static final int BG_CARD = Color.parseColor("#161920");
    private static final int BG_SURFACE = Color.parseColor("#202530");
    private static final int BG_SURFACE_ACTIVE = Color.parseColor("#2A3140");
    private static final int BORDER = Color.parseColor("#2E3544");
    private static final int TEXT_PRIMARY = Color.parseColor("#F4F5F7");
    private static final int TEXT_MUTED = Color.parseColor("#A6AEBE");

    // 1 deliberate accent + 1 safety color
    private static final int ACCENT = Color.parseColor("#F59E0B");
    private static final int ON_ACCENT = Color.parseColor("#0E1014");
    private static final int DANGER = Color.parseColor("#DC2626");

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
    private Runnable onConnectionLostListener;
    private int consecutiveFailures = 0;
    private long lastReResolveRequestMs = 0;

    private Section activeSection = Section.DASHBOARD;
    private double jogStepMm = 10.0;

    private final List<Button> navButtons = new ArrayList<>();
    private final Section[] navOrder = {
        Section.DASHBOARD, Section.MOVE, Section.FILES, Section.MACROS, Section.CAMERA
    };

    private FrameLayout contentHost;
    private ScrollView dashboardPanel;
    private ScrollView movePanel;
    private ScrollView filesPanel;
    private LinearLayout macrosPanel;
    private FrameLayout cameraPanel;

    // Dashboard widgets
    private TextView extActualView;
    private TextView extTargetView;
    private TextView bedActualView;
    private TextView bedTargetView;
    private TextView fanValueView;
    private TextView statusTitleView;
    private TextView statusSubView;
    private LinearLayout shutdownActionsRow;
    private LinearLayout printCard;
    private TextView printFilenameView;
    private TextView printMetaView;
    private ProgressBar printProgressBar;
    private Button pauseResumeBtn;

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
                            cameraStatusView.setText("No webcam snapshot available at " + snapshotUrl);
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

    public void setOnConnectionLostListener(Runnable listener) {
        this.onConnectionLostListener = listener;
    }

    public void setPrinter(String title, String resolvedBaseUrl) {
        this.currentTitle = title != null ? title : "";
        this.currentBaseUrl = MoonrakerClient.normalizeBaseUrl(resolvedBaseUrl);
        this.snapshotUrl = "";
        this.consecutiveFailures = 0;
        this.lastStatus = new MoonrakerClient.PrinterStatus();
        statusTitleView.setText(currentTitle + ": Connecting...");
        statusTitleView.setTextColor(TEXT_PRIMARY);
        statusSubView.setText(currentBaseUrl);
        extActualView.setText("--.-°");
        extTargetView.setText("Target --°");
        bedActualView.setText("--.-°");
        bedTargetView.setText("Target --°");
        fanValueView.setText("--%");
        cameraImageView.setImageBitmap(null);
        cameraStatusView.setText("Loading webcam snapshot...");
        cameraStatusView.setVisibility(View.VISIBLE);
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

    private GradientDrawable box(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) {
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private Button makeButton(String text, int bg, int textColor, int borderColor, OnClickListener listener) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(box(bg, borderColor, 6));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setMinimumHeight(dp(48));
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout makePanel(String heading) {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(VERTICAL);
        card.setBackground(box(BG_CARD, BORDER, 4));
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
            h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            h.setTypeface(Typeface.DEFAULT_BOLD);
            h.setPadding(0, 0, 0, dp(10));
            card.addView(h);
        }
        return card;
    }

    private void buildRail() {
        LinearLayout rail = new LinearLayout(getContext());
        rail.setOrientation(VERTICAL);
        rail.setBackgroundColor(BG_RAIL);
        rail.setPadding(dp(8), dp(10), dp(8), dp(10));
        rail.setLayoutParams(new LayoutParams(dp(124), ViewGroup.LayoutParams.MATCH_PARENT));

        String[] labels = {"Dashboard", "Move", "Files", "Macros", "Camera"};
        for (int i = 0; i < labels.length; i++) {
            final Section sec = navOrder[i];
            Button btn = makeButton(labels[i], BG_SURFACE, TEXT_PRIMARY, BORDER, v -> switchSection(sec));
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            lp.bottomMargin = dp(8);
            btn.setLayoutParams(lp);
            navButtons.add(btn);
            rail.addView(btn);
        }

        View spacer = new View(getContext());
        spacer.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        rail.addView(spacer);

        Button estop = makeButton("E-STOP", DANGER, Color.WHITE, DANGER,
            v -> runAction("/printer/emergency_stop", "Emergency Stop sent"));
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

        LinearLayout outer = new LinearLayout(getContext());
        outer.setOrientation(VERTICAL);
        outer.setPadding(dp(16), dp(14), dp(16), dp(16));
        dashboardPanel.addView(outer);

        // Two-column asymmetric instrument grid (58% Thermal focal point / 42% Machine & Print)
        LinearLayout columns = new LinearLayout(getContext());
        columns.setOrientation(HORIZONTAL);
        columns.setLayoutParams(new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        LinearLayout leftCol = new LinearLayout(getContext());
        leftCol.setOrientation(VERTICAL);
        LayoutParams leftLp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 58f);
        leftLp.rightMargin = dp(12);
        leftCol.setLayoutParams(leftLp);

        LinearLayout rightCol = new LinearLayout(getContext());
        rightCol.setOrientation(VERTICAL);
        rightCol.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 42f));

        // Left Focal Card: Thermal Telemetry
        LinearLayout tempCard = makePanel("THERMAL TELEMETRY");
        LinearLayout tempRow = new LinearLayout(getContext());
        tempRow.setOrientation(HORIZONTAL);

        LinearLayout extTile = createThermalTile("EXTRUDER", v -> promptTargetTemp("Extruder Target (°C)", "M104 S"));
        extActualView = (TextView) extTile.getChildAt(1);
        extTargetView = (TextView) extTile.getChildAt(2);
        LayoutParams etLp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        etLp.rightMargin = dp(10);
        extTile.setLayoutParams(etLp);

        LinearLayout bedTile = createThermalTile("HEATER BED", v -> promptTargetTemp("Bed Target (°C)", "M140 S"));
        bedActualView = (TextView) bedTile.getChildAt(1);
        bedTargetView = (TextView) bedTile.getChildAt(2);
        bedTile.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tempRow.addView(extTile);
        tempRow.addView(bedTile);
        tempCard.addView(tempRow);

        // Part fan strip
        LinearLayout fanRow = new LinearLayout(getContext());
        fanRow.setOrientation(HORIZONTAL);
        fanRow.setGravity(Gravity.CENTER_VERTICAL);
        fanRow.setBackground(box(BG_SURFACE, BORDER, 4));
        fanRow.setPadding(dp(14), dp(12), dp(14), dp(12));
        LayoutParams flp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(10);
        fanRow.setLayoutParams(flp);
        fanRow.setOnClickListener(v -> promptFanSpeed());

        TextView fanLabel = new TextView(getContext());
        fanLabel.setText("PART COOLING FAN (TAP TO SET)");
        fanLabel.setTextColor(TEXT_MUTED);
        fanLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fanLabel.setTypeface(Typeface.DEFAULT_BOLD);
        fanLabel.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        fanValueView = new TextView(getContext());
        fanValueView.setText("--%");
        fanValueView.setTextColor(TEXT_PRIMARY);
        fanValueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        fanValueView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);

        fanRow.addView(fanLabel);
        fanRow.addView(fanValueView);
        tempCard.addView(fanRow);

        // Presets row
        LinearLayout presets = new LinearLayout(getContext());
        presets.setOrientation(HORIZONTAL);
        presets.setPadding(0, dp(12), 0, 0);
        addPresetBtn(presets, "Cooldown", BG_SURFACE, TEXT_PRIMARY, "TURN_OFF_HEATERS", true);
        addPresetBtn(presets, "PLA 200/60", BG_SURFACE, TEXT_PRIMARY, "M104 S200\nM140 S60", true);
        addPresetBtn(presets, "PETG 235/80", BG_SURFACE, TEXT_PRIMARY, "M104 S235\nM140 S80", false);
        tempCard.addView(presets);
        leftCol.addView(tempCard);

        // Right Column: Machine Status & Quick Actions
        LinearLayout statusCard = makePanel("MACHINE STATE");
        statusTitleView = new TextView(getContext());
        statusTitleView.setText("Connecting...");
        statusTitleView.setTextColor(TEXT_PRIMARY);
        statusTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        statusTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        statusCard.addView(statusTitleView);

        statusSubView = new TextView(getContext());
        statusSubView.setTextColor(TEXT_MUTED);
        statusSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusSubView.setPadding(0, dp(6), 0, 0);
        statusCard.addView(statusSubView);

        shutdownActionsRow = new LinearLayout(getContext());
        shutdownActionsRow.setOrientation(HORIZONTAL);
        shutdownActionsRow.setPadding(0, dp(12), 0, 0);
        shutdownActionsRow.setVisibility(View.GONE);
        Button restartBtn = makeButton("Restart", BG_SURFACE, ACCENT, ACCENT,
            v -> runAction("/printer/restart", "Restarting Klipper..."));
        Button fwRestartBtn = makeButton("Firmware Restart", ACCENT, ON_ACCENT, ACCENT,
            v -> runAction("/printer/firmware_restart", "Firmware restarting..."));
        LayoutParams rlp = new LayoutParams(0, dp(48), 1f);
        rlp.rightMargin = dp(8);
        restartBtn.setLayoutParams(rlp);
        fwRestartBtn.setLayoutParams(new LayoutParams(0, dp(48), 1f));
        shutdownActionsRow.addView(restartBtn);
        shutdownActionsRow.addView(fwRestartBtn);
        statusCard.addView(shutdownActionsRow);

        LinearLayout quickRow = new LinearLayout(getContext());
        quickRow.setOrientation(HORIZONTAL);
        quickRow.setPadding(0, dp(12), 0, 0);
        Button homeBtn = makeButton("Home All", ACCENT, ON_ACCENT, ACCENT, v -> runGcode("G28", "Homing all axes..."));
        Button motorsBtn = makeButton("Motors Off", BG_SURFACE, TEXT_PRIMARY, BORDER, v -> runGcode("M84", "Motors disabled"));
        LayoutParams qlp = new LayoutParams(0, dp(48), 1f);
        qlp.rightMargin = dp(8);
        homeBtn.setLayoutParams(qlp);
        motorsBtn.setLayoutParams(new LayoutParams(0, dp(48), 1f));
        quickRow.addView(homeBtn);
        quickRow.addView(motorsBtn);
        statusCard.addView(quickRow);
        rightCol.addView(statusCard);

        // Active Print Card
        printCard = makePanel("ACTIVE PRINT");
        printCard.setVisibility(View.GONE);
        printFilenameView = new TextView(getContext());
        printFilenameView.setTextColor(TEXT_PRIMARY);
        printFilenameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        printFilenameView.setTypeface(Typeface.DEFAULT_BOLD);
        printFilenameView.setSingleLine(true);
        printFilenameView.setEllipsize(TextUtils.TruncateAt.END);
        printCard.addView(printFilenameView);

        printMetaView = new TextView(getContext());
        printMetaView.setTextColor(TEXT_MUTED);
        printMetaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        printMetaView.setTypeface(Typeface.MONOSPACE);
        printMetaView.setPadding(0, dp(4), 0, dp(8));
        printCard.addView(printMetaView);

        printProgressBar = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleHorizontal);
        printProgressBar.setMax(100);
        printProgressBar.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));
        printCard.addView(printProgressBar);

        LinearLayout printBtns = new LinearLayout(getContext());
        printBtns.setOrientation(HORIZONTAL);
        printBtns.setPadding(0, dp(12), 0, 0);
        pauseResumeBtn = makeButton("Pause", BG_SURFACE, TEXT_PRIMARY, BORDER, v -> {
            if ("paused".equalsIgnoreCase(lastStatus.printState)) {
                runAction("/printer/print/resume", "Resuming print...");
            } else {
                runAction("/printer/print/pause", "Pausing print...");
            }
        });
        Button cancelBtn = makeButton("Cancel Print", DANGER, Color.WHITE, DANGER, v -> confirmCancelPrint());
        LayoutParams plp = new LayoutParams(0, dp(48), 1f);
        plp.rightMargin = dp(8);
        pauseResumeBtn.setLayoutParams(plp);
        cancelBtn.setLayoutParams(new LayoutParams(0, dp(48), 1f));
        printBtns.addView(pauseResumeBtn);
        printBtns.addView(cancelBtn);
        printCard.addView(printBtns);
        rightCol.addView(printCard);

        columns.addView(leftCol);
        columns.addView(rightCol);
        outer.addView(columns);
    }

    private LinearLayout createThermalTile(String label, OnClickListener onClick) {
        LinearLayout tile = new LinearLayout(getContext());
        tile.setOrientation(VERTICAL);
        tile.setBackground(box(BG_SURFACE, BORDER, 4));
        tile.setPadding(dp(14), dp(14), dp(14), dp(14));
        tile.setOnClickListener(onClick);

        TextView head = new TextView(getContext());
        head.setText(label);
        head.setTextColor(TEXT_MUTED);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        head.setTypeface(Typeface.DEFAULT_BOLD);

        TextView actual = new TextView(getContext());
        actual.setText("--.-°");
        actual.setTextColor(TEXT_PRIMARY);
        actual.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        actual.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        actual.setPadding(0, dp(6), 0, dp(4));

        TextView target = new TextView(getContext());
        target.setText("Target --°");
        target.setTextColor(ACCENT);
        target.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        target.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);

        tile.addView(head);
        tile.addView(actual);
        tile.addView(target);
        return tile;
    }

    private void addPresetBtn(LinearLayout parent, String label, int bg, int color, String gcode, boolean marginRight) {
        Button b = makeButton(label, bg, color, BORDER, v -> runGcode(gcode, label));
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

        LinearLayout card = makePanel("TOOLHEAD POSITION & JOG");
        posReadoutView = new TextView(getContext());
        posReadoutView.setText("X: 0.00   Y: 0.00   Z: 0.00");
        posReadoutView.setTextColor(TEXT_PRIMARY);
        posReadoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        posReadoutView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        posReadoutView.setPadding(0, 0, 0, dp(12));
        card.addView(posReadoutView);

        LinearLayout stepRow = new LinearLayout(getContext());
        stepRow.setOrientation(HORIZONTAL);
        stepRow.setPadding(0, 0, 0, dp(12));
        double[] steps = {0.1, 1, 10, 50, 100};
        for (int i = 0; i < steps.length; i++) {
            final double step = steps[i];
            String lbl = (step == (long) step ? String.valueOf((long) step) : String.valueOf(step)) + " mm";
            Button b = makeButton(lbl, BG_SURFACE, TEXT_PRIMARY, BORDER, v -> {
                jogStepMm = step;
                updateStepButtons();
            });
            LayoutParams lp = new LayoutParams(0, dp(48), 1f);
            if (i < steps.length - 1) lp.rightMargin = dp(6);
            b.setLayoutParams(lp);
            stepButtons.add(b);
            stepRow.addView(b);
        }
        card.addView(stepRow);

        LinearLayout row1 = new LinearLayout(getContext());
        row1.setOrientation(HORIZONTAL);
        row1.setPadding(0, 0, 0, dp(8));
        addJogBtn(row1, "Home All", ACCENT, ON_ACCENT, v -> runGcode("G28", "Homing all axes..."), true);
        addJogBtn(row1, "Y +", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("Y", 1, 3000), true);
        addJogBtn(row1, "Home XY", BG_SURFACE, TEXT_PRIMARY, v -> runGcode("G28 X Y", "Homing XY..."), true);
        addJogBtn(row1, "Z +", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("Z", 1, 900), false);
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(getContext());
        row2.setOrientation(HORIZONTAL);
        row2.setPadding(0, 0, 0, dp(8));
        addJogBtn(row2, "X -", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("X", -1, 3000), true);
        addJogBtn(row2, "Home Z", BG_SURFACE, TEXT_PRIMARY, v -> runGcode("G28 Z", "Homing Z..."), true);
        addJogBtn(row2, "X +", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("X", 1, 3000), true);
        addJogBtn(row2, "Z -", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("Z", -1, 900), false);
        card.addView(row2);

        LinearLayout row3 = new LinearLayout(getContext());
        row3.setOrientation(HORIZONTAL);
        addJogBtn(row3, "Retract 10mm", BG_SURFACE, TEXT_PRIMARY, v -> runGcode("M83\nG1 E-10 F300", "Retracting 10mm"), true);
        addJogBtn(row3, "Y -", BG_SURFACE, TEXT_PRIMARY, v -> jogAxis("Y", -1, 3000), true);
        addJogBtn(row3, "Extrude 10mm", BG_SURFACE, TEXT_PRIMARY, v -> runGcode("M83\nG1 E10 F300", "Extruding 10mm"), true);
        addJogBtn(row3, "Motors Off", BG_SURFACE, TEXT_MUTED, v -> runGcode("M84", "Motors disabled"), false);
        card.addView(row3);

        body.addView(card);
        updateStepButtons();
    }

    private void addJogBtn(LinearLayout row, String label, int bg, int color, OnClickListener click, boolean rightMargin) {
        Button b = makeButton(label, bg, color, bg == ACCENT ? ACCENT : BORDER, click);
        LayoutParams lp = new LayoutParams(0, dp(64), 1f);
        if (rightMargin) lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        row.addView(b);
    }

    private void updateStepButtons() {
        double[] steps = {0.1, 1, 10, 50, 100};
        for (int i = 0; i < stepButtons.size() && i < steps.length; i++) {
            boolean active = Math.abs(steps[i] - jogStepMm) < 0.001;
            Button b = stepButtons.get(i);
            b.setBackground(box(active ? ACCENT : BG_SURFACE, active ? ACCENT : BORDER, 6));
            b.setTextColor(active ? ON_ACCENT : TEXT_PRIMARY);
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
        filesHeaderView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        filesHeaderView.setTypeface(Typeface.DEFAULT_BOLD);
        filesHeaderView.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        headerRow.addView(filesHeaderView);

        Button refreshFilesBtn = makeButton("Refresh", BG_SURFACE, TEXT_PRIMARY, BORDER, v -> loadFiles());
        refreshFilesBtn.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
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

        LinearLayout consoleCard = makePanel("CONSOLE");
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
        consoleInput.setBackground(box(BG_MAIN, BORDER, 4));
        consoleInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        consoleInput.setSingleLine(true);
        LayoutParams ilp = new LayoutParams(0, dp(48), 1f);
        ilp.rightMargin = dp(8);
        consoleInput.setLayoutParams(ilp);

        Button sendBtn = makeButton("Send", ACCENT, ON_ACCENT, ACCENT, v -> {
            String cmd = consoleInput.getText().toString().trim();
            if (!cmd.isEmpty()) {
                consoleInput.setText("");
                runGcode(cmd, "Sent: " + cmd);
                uiHandler.postDelayed(this::loadConsoleOnly, 500);
            }
        });
        sendBtn.setLayoutParams(new LayoutParams(dp(96), dp(48)));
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
        cameraStatusView.setText("Loading webcam snapshot...");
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
            navButtons.get(i).setBackground(box(active ? BG_SURFACE_ACTIVE : BG_SURFACE, active ? ACCENT : BORDER, 6));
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
            statusTitleView.setText(currentTitle + ": Offline");
            statusTitleView.setTextColor(DANGER);
            statusSubView.setText(s.errorMessage.isEmpty() ? currentBaseUrl : s.errorMessage);
            shutdownActionsRow.setVisibility(View.GONE);
            printCard.setVisibility(View.GONE);

            consecutiveFailures++;
            long now = System.currentTimeMillis();
            if (consecutiveFailures >= 2
                && (now - lastReResolveRequestMs) >= 6000L
                && onConnectionLostListener != null) {
                lastReResolveRequestMs = now;
                onConnectionLostListener.run();
            }
            return;
        }

        consecutiveFailures = 0;

        boolean isReady = "ready".equalsIgnoreCase(s.klippyState);
        statusTitleView.setText(currentTitle + ": " + s.klippyState.toUpperCase(Locale.US));
        statusTitleView.setTextColor(isReady ? TEXT_PRIMARY : ACCENT);
        statusSubView.setText(isReady
            ? ("Print state: " + s.printState + "   |   Homed: " + (s.homedAxes.isEmpty() ? "none" : s.homedAxes.toUpperCase(Locale.US)))
            : s.klippyMessage);
        shutdownActionsRow.setVisibility(isReady ? View.GONE : View.VISIBLE);

        boolean activePrint = "printing".equalsIgnoreCase(s.printState) || "paused".equalsIgnoreCase(s.printState);
        printCard.setVisibility(activePrint ? View.VISIBLE : View.GONE);
        if (activePrint) {
            int pct = (int) Math.round(s.progress * 100.0);
            printFilenameView.setText(s.filename.isEmpty() ? "Printing..." : s.filename);
            printMetaView.setText(String.format(Locale.US, "%d%%  |  %s  |  %s",
                pct, formatDuration((long) s.printDuration), s.printState.toUpperCase(Locale.US)));
            printProgressBar.setProgress(pct);
            pauseResumeBtn.setText("paused".equalsIgnoreCase(s.printState) ? "Resume" : "Pause");
        }

        extActualView.setText(String.format(Locale.US, "%.1f°", s.extruderTemp));
        extTargetView.setText(String.format(Locale.US, "Target %.0f°C", s.extruderTarget));
        bedActualView.setText(String.format(Locale.US, "%.1f°", s.bedTemp));
        bedTargetView.setText(String.format(Locale.US, "Target %.0f°C", s.bedTarget));
        fanValueView.setText(String.format(Locale.US, "%d%%", (int) Math.round(s.fanSpeed * 100.0)));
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
                        row.setBackground(box(BG_CARD, BORDER, 4));
                        row.setPadding(dp(14), dp(12), dp(14), dp(12));
                        LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.bottomMargin = dp(8);
                        row.setLayoutParams(rlp);

                        LinearLayout meta = new LinearLayout(getContext());
                        meta.setOrientation(VERTICAL);
                        meta.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        TextView name = new TextView(getContext());
                        name.setText(f.path);
                        name.setTextColor(TEXT_PRIMARY);
                        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                        name.setTypeface(Typeface.DEFAULT_BOLD);
                        name.setSingleLine(true);
                        name.setEllipsize(TextUtils.TruncateAt.END);

                        TextView size = new TextView(getContext());
                        size.setText(String.format(Locale.US, "%.2f MB", f.size / (1024.0 * 1024.0)));
                        size.setTextColor(TEXT_MUTED);
                        size.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        size.setTypeface(Typeface.MONOSPACE);

                        meta.addView(name);
                        meta.addView(size);
                        row.addView(meta);

                        Button printBtn = makeButton("Print", ACCENT, ON_ACCENT, ACCENT, v -> confirmStartPrint(f.path));
                        LayoutParams pLp = new LayoutParams(dp(96), dp(48));
                        pLp.leftMargin = dp(12);
                        printBtn.setLayoutParams(pLp);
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
                        Button b = makeButton(macro, BG_SURFACE, TEXT_PRIMARY, BORDER, v -> runGcode(macro, "Macro: " + macro));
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
                        uiHandler.post(() -> Toast.makeText(getContext(), "Print failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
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
