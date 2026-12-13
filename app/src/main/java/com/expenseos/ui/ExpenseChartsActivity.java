package com.expenseos.ui;

import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.expenseos.R;
import com.expenseos.adapter.TransactionAdapter;
import com.expenseos.dao.CashBookDao;
import com.expenseos.dao.TransactionDao;
import com.expenseos.model.CashBook;
import com.expenseos.model.DailyExpense;
import com.expenseos.model.Transaction;
import com.github.mikephil.charting.charts.CombinedChart;
import com.github.mikephil.charting.components.Legend;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.BarData;
import com.github.mikephil.charting.data.BarDataSet;
import com.github.mikephil.charting.data.BarEntry;
import com.github.mikephil.charting.data.CombinedData;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.github.mikephil.charting.formatter.ValueFormatter;
import com.github.mikephil.charting.highlight.Highlight;
import com.github.mikephil.charting.listener.OnChartValueSelectedListener;

import java.text.NumberFormat;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Expense Charts — day-wise expense tracking with period comparison.
 * <p>
 * Three ranges, all fed from the real transactions table (EXPENSE rows only):
 * <p>
 * • Daily  → last 30 days, one bar per day (₹) + orange running-total line on a
 * secondary axis (the combo style of the reference chart).
 * • Week   → this week (Mon–Sun) vs last week, day-by-day grouped bars.
 * • Month  → this month vs last month, day-of-month grouped bars.
 * <p>
 * Totals + % change vs the previous period are shown in the summary card.
 */
public class ExpenseChartsActivity extends AppCompatActivity {

    private static final int MODE_DAILY = 0;
    private static final int MODE_WEEK = 1;
    private static final int MODE_MONTH = 2;

    private int mode = MODE_DAILY;

    private CombinedChart chart;
    private TextView chipDaily, chipWeek, chipMonth;
    private TextView tvRangeSub, tvSummaryLabel, tvPeriodTotal, tvChangeBadge, tvChangeCaption;
    private TextView tvAvg, tvPeak, tvPeakLabel, tvTxnCount, tvChartTitle, tvChartSub, tvSelected;

    private final List<String> axisLabels = new ArrayList<>();
    private final List<String> fullLabels = new ArrayList<>();

    private double[] cur = new double[0];
    private double[] prev = new double[0];
    private int[] curCount = new int[0];

    private boolean comparing = false;
    private double prevTotalForDelta = 0d;
    private final String curPeriodName = "last 30 days";
    private String prevPeriodName = "previous 30 days";

    private TextView tvPeriodTitle;
    private LocalDate anchor;          // any date inside the period being viewed
    private LocalDate periodStart;
    private List<CashBook> allBooks = new ArrayList<>();
    private String curLegend = "";
    private String prevLegend = "";

    // Credit Card book is named 2 months after the spend month
    // (August spend lives in "October 2026 Credit Card").
    private static final int CC_MONTH_OFFSET = 2;
    private String BOOKS_NOTE = "Main books";
    private String bookSuffix = "";   // "" (main) | "Expense" | "Food" | "Credit Card"
    private LocalDate baseAnchor;     // period of the opened cashbook
    private TextView chipThis, chipLast, chipPick, tvFooterNote;
    private View cardDayTxns;
    private TextView tvDayTxnsTitle;
    private RecyclerView rvDayTxns;
    private TransactionAdapter dayAdapter;
    private LocalDate selectedDay;   // day whose transactions are currently listed
    private ScrollView scrollCharts;

    private int cPrimary, cPrimaryLight, cOrange, cText, cMuted, cGrid, cDanger, cSuccess;

    // ────────────────────────────────────────────────────────
    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        setContentView(R.layout.activity_expense_charts);
        com.expenseos.util.UiUtils.styleStatusBar(getWindow(), this);
        getWindow().setBackgroundDrawableResource(R.drawable.aurora_bg);

        cPrimary = ContextCompat.getColor(this, R.color.primary);
        cPrimaryLight = ContextCompat.getColor(this, R.color.primary_light);
        cOrange = ContextCompat.getColor(this, R.color.chart_4);
        cText = ContextCompat.getColor(this, R.color.text);
        cMuted = ContextCompat.getColor(this, R.color.text_muted);
        cGrid = ContextCompat.getColor(this, R.color.chart_grid);
        cDanger = ContextCompat.getColor(this, R.color.danger);
        cSuccess = ContextCompat.getColor(this, R.color.success);

        chart = findViewById(R.id.chartExpense);
        chipDaily = findViewById(R.id.chipDaily);
        chipWeek = findViewById(R.id.chipWeek);
        chipMonth = findViewById(R.id.chipMonth);
        tvRangeSub = findViewById(R.id.tvRangeSub);
        tvSummaryLabel = findViewById(R.id.tvSummaryLabel);
        tvPeriodTotal = findViewById(R.id.tvPeriodTotal);
        tvChangeBadge = findViewById(R.id.tvChangeBadge);
        tvChangeCaption = findViewById(R.id.tvChangeCaption);
        tvAvg = findViewById(R.id.tvAvg);
        tvPeak = findViewById(R.id.tvPeak);
        tvPeakLabel = findViewById(R.id.tvPeakLabel);
        tvTxnCount = findViewById(R.id.tvTxnCount);
        tvChartTitle = findViewById(R.id.tvChartTitle);
        tvChartSub = findViewById(R.id.tvChartSub);
        tvSelected = findViewById(R.id.tvSelected);

        View back = findViewById(R.id.btnChartsBack);
        if (back != null) back.setOnClickListener(v -> finish());

        chipDaily.setOnClickListener(v -> setMode(MODE_DAILY));
        chipWeek.setOnClickListener(v -> setMode(MODE_WEEK));
        chipMonth.setOnClickListener(v -> setMode(MODE_MONTH));

        tvPeriodTitle = findViewById(R.id.tvPeriodTitle);
        findViewById(R.id.btnPrevPeriod).setOnClickListener(v -> shift(-1));
        findViewById(R.id.btnNextPeriod).setOnClickListener(v -> shift(1));
        tvPeriodTitle.setOnClickListener(v -> pickDate());
        anchor = initialAnchor();
        baseAnchor = anchor;

        chipThis = findViewById(R.id.chipThis);
        chipLast = findViewById(R.id.chipLast);
        chipPick = findViewById(R.id.chipPick);
        tvFooterNote = findViewById(R.id.tvFooterNote);
        cardDayTxns = findViewById(R.id.cardDayTxns);
        tvDayTxnsTitle = findViewById(R.id.tvDayTxnsTitle);
        rvDayTxns = findViewById(R.id.rvDayTxns);
        rvDayTxns.setLayoutManager(new LinearLayoutManager(this));
        rvDayTxns.setNestedScrollingEnabled(false);   // outer ScrollView handles scrolling
        dayAdapter = new TransactionAdapter(this, new ArrayList<>(),
                txn -> {                       // long press -> options
                    dayAdapter.clearSelection();
                    showTxnOptions(txn);
                },
                this::openTransaction);        // tap -> details
        rvDayTxns.setAdapter(dayAdapter);
        scrollCharts = findViewById(R.id.scrollCharts);
        chipThis.setOnClickListener(v -> {
            anchor = baseAnchor;
            reload();
        });
        chipLast.setOnClickListener(v -> {
            anchor = stepBack(baseAnchor);
            reload();
        });
        chipPick.setOnClickListener(v -> pickDate());

        setupChart();
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Transactions may have been added/edited while this screen was in the back stack.
        reloadKeepingDay();
    }

    private void setMode(int m) {
        if (mode == m) return;
        mode = m;
        reload();
    }

    // Anchor = month of the OPEN cashbook ("August 2026", "August 2026 Food" -> Aug 2026).
    private LocalDate initialAnchor() {
        YearMonth bm = YearMonth.now();
        bookSuffix = "";
        try {
            String n = com.expenseos.util.AppConfig.get(this).getActiveBookName();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^\\s*([A-Za-z]+\\s+\\d{4})\\s*(.*?)\\s*$").matcher(n == null ? "" : n);
            if (m.find()) {
                bm = YearMonth.parse(m.group(1).replaceAll("\\s+", " "),
                        DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH));
                bookSuffix = m.group(2) == null ? "" : m.group(2).trim();
            }
        } catch (Exception e) {
            bm = YearMonth.now();
            bookSuffix = "";
        }
        // Credit Card book month = spend month + 2, so go back 2 months to the spend month
        bm = bm.minusMonths(monthOffset());
        BOOKS_NOTE = bookSuffix.isEmpty() ? "Main books"
                : bookSuffix + " books" + (monthOffset() > 0 ? " (month - " + monthOffset() + ")" : "");
        LocalDate t = LocalDate.now();
        YearMonth nowYm = YearMonth.from(t);
        if (bm.equals(nowYm)) return t;                       // current month -> today based
        return bm.isBefore(nowYm) ? bm.atEndOfMonth() : bm.atDay(1);
    }

    private void shift(int dir) {
        if (mode == MODE_DAILY) anchor = anchor.plusWeeks(dir);
        else if (mode == MODE_WEEK) anchor = anchor.plusWeeks(dir);
        else anchor = anchor.plusMonths(dir);
        reload();
    }

    private void pickDate() {
        new DatePickerDialog(this, (v, y, m, d) -> {
            anchor = LocalDate.of(y, m + 1, d);
            reload();
        }, anchor.getYear(), anchor.getMonthValue() - 1, anchor.getDayOfMonth()).show();
    }

    // Only the 4 cashbook series, for every month the range touches.
    private List<Integer> bookIdsFor(LocalDate from, LocalDate to) {
        DateTimeFormatter mf = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
        List<String> names = new ArrayList<>();
        for (YearMonth m = YearMonth.from(from); !m.isAfter(YearMonth.from(to)); m = m.plusMonths(1)) {
            // Only the SAME book type as the opened cashbook (Credit Card: month + 2)
            String base = m.plusMonths(monthOffset()).format(mf);
            names.add(bookSuffix.isEmpty() ? base : base + " " + bookSuffix);
        }
        List<Integer> ids = new ArrayList<>();
        for (CashBook b : allBooks) {
            if (b.getName() == null) continue;
            String bn = b.getName().trim().replaceAll("\\s+", " ");
            for (String n : names) {
                if (n.equalsIgnoreCase(bn)) {
                    ids.add(b.getId());
                    break;
                }
            }
        }
        return ids;
    }

    private Map<LocalDate, DailyExpense> fetch(TransactionDao dao, LocalDate from, LocalDate to) {
        return toMap(dao.dailyExpenseBetween(from, to, bookIdsFor(from, to)));
    }

    private void reload() {
        styleChips();
        styleQuickChips();
        loadData();
        tvFooterNote.setText("Expenses only · " + BOOKS_NOTE + " of the opened cashbook");
        render();
        tvSelected.setText("Tap a bar to see that day's details");
        cardDayTxns.setVisibility(View.GONE);
        selectedDay = null;
    }

    // Reloads the chart and re-lists the day that was open (after edit/delete/duplicate).
    private void reloadKeepingDay() {
        LocalDate keep = selectedDay;
        reload();
        if (keep != null) showDayTransactions(keep);
    }

    private void styleChips() {
        TextView[] chips = {chipDaily, chipWeek, chipMonth};
        int[] modes = {MODE_DAILY, MODE_WEEK, MODE_MONTH};
        for (int i = 0; i < chips.length; i++) {
            boolean active = modes[i] == mode;
            chips[i].setBackgroundResource(active
                    ? R.drawable.bg_filter_chip_active : R.drawable.bg_filter_chip);
            chips[i].setTextColor(active ? Color.WHITE : cMuted);
        }
    }

    // ── Data ────────────────────────────────────────────────
    private void loadData() {
        TransactionDao dao = new TransactionDao(this);
        allBooks = new CashBookDao(this).findAll();
        axisLabels.clear();
        fullLabels.clear();
        comparing = false;
        DateTimeFormatter f = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
        DateTimeFormatter mf = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);

        if (mode == MODE_DAILY) {
            LocalDate start = anchor.minusDays(29);
            periodStart = start;
            Map<LocalDate, DailyExpense> mc = fetch(dao, start, anchor);
            Map<LocalDate, DailyExpense> mp = fetch(dao, anchor.minusDays(59), anchor.minusDays(30));

            cur = new double[30];
            curCount = new int[30];
            for (int i = 0; i < 30; i++) {
                LocalDate d = start.plusDays(i);
                String lbl = d.format(f);
                fullLabels.add(lbl);
                axisLabels.add(lbl);
                DailyExpense de = mc.get(d);
                if (de != null) {
                    cur[i] = de.getAmount().doubleValue();
                    curCount[i] = de.getCount();
                }
            }
            double pt = 0;
            for (DailyExpense de : mp.values()) pt += de.getAmount().doubleValue();
            prevTotalForDelta = pt;

            prevPeriodName = anchor.minusDays(59).format(f) + " – " + anchor.minusDays(30).format(f);
            tvPeriodTitle.setText(start.format(f) + " – " + anchor.format(f) + " " + anchor.getYear());
            tvRangeSub.setText("30 days · " + BOOKS_NOTE);
            tvSummaryLabel.setText("30-day spend");
            tvChartTitle.setText("Daily expenses");
            tvChartSub.setText("Latest week shown · swipe left for earlier days · Orange line = running total");

        } else if (mode == MODE_WEEK) {
            LocalDate monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate sunday = monday.plusDays(6);
            LocalDate pMon = monday.minusDays(7);
            periodStart = monday;
            Map<LocalDate, DailyExpense> mc = fetch(dao, monday, sunday);
            Map<LocalDate, DailyExpense> mp = fetch(dao, pMon, monday.minusDays(1));

            cur = new double[7];
            prev = new double[7];
            curCount = new int[7];
            String[] names = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
            for (int i = 0; i < 7; i++) {
                LocalDate d = monday.plusDays(i);
                axisLabels.add(names[i]);
                fullLabels.add(names[i] + " " + d.format(f));
                DailyExpense a = mc.get(d);
                if (a != null) {
                    cur[i] = a.getAmount().doubleValue();
                    curCount[i] = a.getCount();
                }
                DailyExpense b = mp.get(d.minusDays(7));
                if (b != null) prev[i] = b.getAmount().doubleValue();
            }
            double pt = 0;
            for (DailyExpense de : mp.values()) pt += de.getAmount().doubleValue();
            prevTotalForDelta = pt;
            comparing = true;

            LocalDate ref = monday.plusDays(3);                 // Thursday decides which month the week belongs to
            int wk = (ref.getDayOfMonth() - 1) / 7 + 1;         // Week 1..5 of that month
            String rng = monday.format(f) + " – " + sunday.format(f);
            String prng = pMon.format(f) + " – " + monday.minusDays(1).format(f);
            curLegend = rng;
            prevLegend = prng;
            prevPeriodName = prng;
            tvPeriodTitle.setText("Week " + wk + " · " + ref.format(mf));
            tvRangeSub.setText(rng + " · " + BOOKS_NOTE);
            tvSummaryLabel.setText("Week " + wk + " spend");
            tvChartTitle.setText("Week " + wk + " vs previous week");
            tvChartSub.setText("Blue = " + rng + " · Light blue = " + prng);

        } else {
            YearMonth ym = YearMonth.from(anchor);
            YearMonth pym = ym.minusMonths(1);
            periodStart = ym.atDay(1);
            Map<LocalDate, DailyExpense> mc = fetch(dao, ym.atDay(1), ym.atEndOfMonth());
            Map<LocalDate, DailyExpense> mp = fetch(dao, pym.atDay(1), pym.atEndOfMonth());

            int len = ym.lengthOfMonth();
            cur = new double[len];
            prev = new double[len];
            curCount = new int[len];
            for (int i = 0; i < len; i++) {
                int day = i + 1;
                fullLabels.add(ym.atDay(day).format(f));
                axisLabels.add(String.valueOf(day));
                DailyExpense a = mc.get(ym.atDay(day));
                if (a != null) {
                    cur[i] = a.getAmount().doubleValue();
                    curCount[i] = a.getCount();
                }
                if (day <= pym.lengthOfMonth()) {
                    DailyExpense b = mp.get(pym.atDay(day));
                    if (b != null) prev[i] = b.getAmount().doubleValue();
                }
            }
            double pt = 0;
            for (DailyExpense de : mp.values()) pt += de.getAmount().doubleValue();
            prevTotalForDelta = pt;
            comparing = true;

            curLegend = ym.format(mf);
            prevLegend = pym.format(mf);
            prevPeriodName = prevLegend;
            tvPeriodTitle.setText(ym.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)));
            tvRangeSub.setText(curLegend + " · " + BOOKS_NOTE);
            tvSummaryLabel.setText(curLegend + " spend");
            tvChartTitle.setText(curLegend + " vs " + prevLegend);
            tvChartSub.setText("Blue = " + curLegend + " · Light blue = " + prevLegend);
        }
    }

    private Map<LocalDate, DailyExpense> toMap(List<DailyExpense> rows) {
        Map<LocalDate, DailyExpense> m = new LinkedHashMap<>();
        if (rows != null) {
            for (DailyExpense d : rows) {
                if (d != null && d.getDate() != null) m.put(d.getDate(), d);
            }
        }
        return m;
    }

    // ── Rendering ───────────────────────────────────────────
    private void render() {
        double total = 0, peak = 0;
        int peakIdx = -1, txn = 0;
        for (int i = 0; i < cur.length; i++) {
            total += cur[i];
            txn += curCount[i];
            if (cur[i] > peak) {
                peak = cur[i];
                peakIdx = i;
            }
        }

        tvPeriodTotal.setText(money(total));
        tvChangeCaption.setText("vs " + prevPeriodName);
        bindDelta(total);

        int elapsed = Math.max(1, elapsedBuckets());
        tvAvg.setText(money(total / elapsed));
        if (peak > 0 && peakIdx >= 0) {
            tvPeak.setText(money(peak));
            tvPeakLabel.setText(fullLabels.get(peakIdx));
        } else {
            tvPeak.setText("—");
            tvPeakLabel.setText("Highest day");
        }
        tvTxnCount.setText(String.valueOf(txn));

        // ── Bars ──
        float off = comparing ? 0.19f : 0f;
        List<BarEntry> curBars = new ArrayList<>();
        for (int i = 0; i < cur.length; i++) curBars.add(new BarEntry(i - off, (float) cur[i]));

        BarDataSet curSet = new BarDataSet(curBars, barLabel(true));
        curSet.setColor(cPrimary);
        curSet.setDrawValues(false);
        curSet.setHighLightAlpha(70);

        BarData barData;
        if (comparing) {
            List<BarEntry> prevBars = new ArrayList<>();
            for (int i = 0; i < prev.length; i++)
                prevBars.add(new BarEntry(i + off, (float) prev[i]));
            BarDataSet prevSet = new BarDataSet(prevBars, barLabel(false));
            prevSet.setColor(cPrimaryLight);
            prevSet.setDrawValues(false);
            prevSet.setHighLightAlpha(70);
            barData = new BarData(curSet, prevSet);
        } else {
            barData = new BarData(curSet);
        }
        barData.setBarWidth(comparing ? 0.34f : 0.6f);

        CombinedData data = new CombinedData();
        data.setData(barData);

        // ── Line: running total (daily view only) ──
        if (!comparing) {
            double cum = 0;
            List<Entry> lineEntries = new ArrayList<>();
            for (int i = 0; i < cur.length; i++) {
                cum += cur[i];
                lineEntries.add(new Entry(i, (float) cum));
            }
            LineDataSet lineSet = new LineDataSet(lineEntries, "Running total");
            lineSet.setColor(cOrange);
            lineSet.setLineWidth(2.2f);
            lineSet.setDrawCircles(true);
            lineSet.setCircleRadius(2.8f);
            lineSet.setCircleColor(cOrange);
            lineSet.setDrawCircleHole(false);
            lineSet.setMode(LineDataSet.Mode.LINEAR);
            lineSet.setDrawValues(false);
            lineSet.setHighlightEnabled(false);
            lineSet.setAxisDependency(YAxis.AxisDependency.RIGHT);
            data.setData(new LineData(lineSet));
        }

        chart.getAxisRight().setEnabled(!comparing);

        chart.fitScreen();
        chart.clear();
        chart.setData(data);
        chart.notifyDataSetChanged();
        applyDefaultZoom();
        chart.invalidate();
    }

    private String barLabel(boolean current) {
        if (mode == MODE_DAILY) return "Daily spend";
        return current ? curLegend : prevLegend;
    }

    private void bindDelta(double curTotal) {
        double prevT = prevTotalForDelta;
        if (prevT <= 0.5d) {
            tvChangeBadge.setText(curTotal > 0.5d ? "NEW" : "—");
            tvChangeBadge.setTextColor(cMuted);
            tvChangeBadge.setBackgroundResource(R.drawable.bg_badge_neutral);
            return;
        }
        double pct = (curTotal - prevT) / prevT * 100d;
        String arrow = pct >= 0 ? "▲ " : "▼ ";
        tvChangeBadge.setText(arrow + String.format(Locale.US, "%.0f%%", Math.abs(pct)));
        if (pct > 2d) {
            tvChangeBadge.setTextColor(ContextCompat.getColor(this, R.color.expense_badge_text));
            tvChangeBadge.setBackgroundResource(R.drawable.bg_badge_expense);
        } else if (pct < -2d) {
            tvChangeBadge.setTextColor(ContextCompat.getColor(this, R.color.income_badge_text));
            tvChangeBadge.setBackgroundResource(R.drawable.bg_badge_income);
        } else {
            tvChangeBadge.setTextColor(cMuted);
            tvChangeBadge.setBackgroundResource(R.drawable.bg_badge_neutral);
        }
    }

    private int elapsedBuckets() {
        // Days of the viewed period that have already happened (all of them for a past period).
        long d = java.time.temporal.ChronoUnit.DAYS.between(periodStart, LocalDate.now()) + 1;
        return (int) Math.max(1, Math.min(d, cur.length));
    }

    // ── Chart setup ─────────────────────────────────────────
    private void setupChart() {
        chart.getDescription().setEnabled(false);
        chart.setDrawGridBackground(false);
        chart.setDrawBorders(false);
        chart.setScaleXEnabled(true);
        chart.setScaleYEnabled(false);
        chart.setPinchZoom(false);
        chart.setDragEnabled(true);
        chart.setDoubleTapToZoomEnabled(true);
        chart.setExtraOffsets(6f, 12f, 6f, 6f);
        chart.setNoDataText("No expenses recorded for this period");
        chart.setNoDataTextColor(cMuted);
        chart.setDrawOrder(new CombinedChart.DrawOrder[]{
                CombinedChart.DrawOrder.BAR, CombinedChart.DrawOrder.LINE});

        XAxis x = chart.getXAxis();
        x.setPosition(XAxis.XAxisPosition.BOTTOM);
        x.setDrawGridLines(false);
        x.setDrawAxisLine(true);
        x.setAxisLineColor(cMuted);
        x.setGranularity(1f);
        x.setGranularityEnabled(true);
        x.setLabelCount(7, false);
        x.setAxisMinimum(-0.6f);
        x.setTextColor(cMuted);
        x.setTextSize(9f);
        x.setValueFormatter(new ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                int i = Math.round(value);
                if (i < 0 || i >= axisLabels.size()) return "";
                return axisLabels.get(i);
            }
        });

        YAxis left = chart.getAxisLeft();
        left.setAxisMinimum(0f);
        left.setDrawAxisLine(false);
        left.setTextColor(cMuted);
        left.setTextSize(9f);
        left.setGridColor(cGrid);
        left.setGridLineWidth(0.9f);
        left.setValueFormatter(new ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                return shortMoney(value);
            }
        });

        YAxis right = chart.getAxisRight();
        right.setAxisMinimum(0f);
        right.setDrawAxisLine(false);
        right.setDrawGridLines(false);
        right.setTextColor(cMuted);
        right.setTextSize(9f);
        right.setValueFormatter(new ValueFormatter() {
            @Override
            public String getFormattedValue(float value) {
                return shortMoney(value);
            }
        });

        Legend legend = chart.getLegend();
        legend.setVerticalAlignment(Legend.LegendVerticalAlignment.BOTTOM);
        legend.setHorizontalAlignment(Legend.LegendHorizontalAlignment.CENTER);
        legend.setOrientation(Legend.LegendOrientation.HORIZONTAL);
        legend.setDrawInside(false);
        legend.setWordWrapEnabled(true);
        legend.setYOffset(6f);
        legend.setTextColor(cText);
        legend.setTextSize(10f);
        legend.setForm(Legend.LegendForm.SQUARE);

        chart.setOnChartValueSelectedListener(new OnChartValueSelectedListener() {
            @Override
            public void onValueSelected(Entry e, Highlight h) {
                if (e == null) return;
                int i = Math.round(e.getX());
                if (i < 0 || i >= cur.length || i >= fullLabels.size()) return;
                // dataset 1 = previous-period bar (light blue)
                boolean isPrev = comparing && h != null && h.getDataSetIndex() == 1;
                LocalDate day = dateFor(i, isPrev);
                StringBuilder sb = new StringBuilder();
                if (isPrev) {
                    sb.append(day == null ? "—" : day.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)))
                            .append("  ·  ").append(money(prev[i])).append("  ·  previous period");
                } else {
                    sb.append(fullLabels.get(i))
                            .append("  ·  ").append(money(cur[i]))
                            .append("  ·  ").append(curCount[i]).append(" txn");
                    if (comparing) sb.append("     |     prev: ").append(money(prev[i]));
                }
                tvSelected.setText(sb.toString());
                showDayTransactions(day);
            }

            @Override
            public void onNothingSelected() {
                tvSelected.setText("Tap a bar to see that day's details");
                cardDayTxns.setVisibility(View.GONE);
                selectedDay = null;
            }
        });
    }

    // ── Formatting ──────────────────────────────────────────
    private String money(double v) {
        NumberFormat nf = NumberFormat.getNumberInstance(new Locale("en", "IN"));
        nf.setMinimumFractionDigits(0);
        nf.setMaximumFractionDigits(0);
        return "₹" + nf.format(v);
    }

    private String shortMoney(float v) {
        double d = Math.abs(v);
        if (d >= 100000d) return "₹" + trim(v / 100000d) + "L";
        if (d >= 1000d) return "₹" + trim(v / 1000d) + "k";
        return "₹" + (int) v;
    }

    private String trim(double d) {
        String s = String.format(Locale.US, "%.1f", d);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    private LocalDate stepBack(LocalDate d) {
        return mode == MODE_MONTH ? d.minusMonths(1) : d.minusWeeks(1);
    }

    // Credit Card books are named (spend month + 2); other types use the same month.
    private int monthOffset() {
        return "credit card".equalsIgnoreCase(bookSuffix) ? CC_MONTH_OFFSET : 0;
    }

    private void styleQuickChips() {
        boolean m = mode == MODE_MONTH;
        chipThis.setText(m ? "This month" : "This week");
        chipLast.setText(m ? "Last month" : "Last week");
        chipPick.setText("📅 Pick date");
    }

    // Daily view: show the latest 7 days zoomed in; swipe left for earlier days.
    private void applyDefaultZoom() {
        int n = cur.length;
        if (mode != MODE_DAILY || n <= 7) return;
        float range = chart.getXAxis().mAxisRange;
        if (range <= 0f) return;
        chart.zoom(range / 7.2f, 1f, n - 1, 0f);
        chart.moveViewToX(n);
    }

    // Date of bar i (current or previous period).
    private LocalDate dateFor(int i, boolean previous) {
        if (periodStart == null) return null;
        if (!previous) return periodStart.plusDays(i);
        if (mode == MODE_WEEK) return periodStart.minusDays(7).plusDays(i);
        if (mode == MODE_MONTH) {
            YearMonth pym = YearMonth.from(periodStart).minusMonths(1);
            return i < pym.lengthOfMonth() ? pym.atDay(i + 1) : null;
        }
        return null;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // Lists every expense of the tapped day (same cashbook type only).
    // Lists every expense of the tapped day (same cashbook type only).
    private void showDayTransactions(LocalDate day) {
        if (day == null) {
            selectedDay = null;
            cardDayTxns.setVisibility(View.GONE);
            return;
        }
        selectedDay = day;
        List<Transaction> list = new TransactionDao(this).expensesOnDate(day, bookIdsFor(day, day));
        double total = 0;
        for (Transaction t : list) {
            if (t.getAmount() != null) total += t.getAmount().doubleValue();
        }
        tvDayTxnsTitle.setText(day.format(DateTimeFormatter.ofPattern("EEEE, d MMM yyyy", Locale.ENGLISH))
                + "  ·  " + list.size() + " txn  ·  " + money(total));
        dayAdapter.clearSelection();
        dayAdapter.setData(list);
        cardDayTxns.setVisibility(View.VISIBLE);
        scrollCharts.post(() -> scrollCharts.smoothScrollTo(0, cardDayTxns.getTop()));
    }

    private void openTransaction(Transaction txn) {
        Intent i = new Intent(this, EntryDetailActivity.class);
        i.putExtra("txnId", txn.getId());
        startActivity(i);
    }

    // Long press: Edit / Duplicate / Delete (same as the Transactions screen)
    private void showTxnOptions(Transaction txn) {
        String[] opts = {"✏ Edit", "📋 Duplicate", "🗑 Delete"};
        new AlertDialog.Builder(this)
                .setTitle("Transaction #" + txn.getId())
                .setItems(opts, (d, which) -> {
                    switch (which) {
                        case 0 -> {
                            Intent i = new Intent(this, TransactionEntryActivity.class);
                            i.putExtra("txnId", txn.getId());
                            startActivity(i);
                        }
                        case 1 -> showDuplicateDialog(txn);
                        case 2 -> confirmDelete(txn);
                    }
                })
                .show();
    }

    private void showDuplicateDialog(Transaction txn) {
        String[] opts = {"Copy with today's date", "Copy with original date"};
        new AlertDialog.Builder(this)
                .setTitle("📋 Duplicate")
                .setItems(opts, (d, which) -> {
                    Transaction dup = new Transaction();
                    dup.setType(txn.getType());
                    dup.setDateTime(which == 0 ? LocalDateTime.now() : txn.getDateTime());
                    dup.setAmount(txn.getAmount());
                    dup.setCategoryId(txn.getCategoryId());
                    dup.setSubCategoryId(txn.getSubCategoryId());
                    dup.setNote(txn.getNote());
                    dup.setBookId(txn.getBookId());
                    long newId = new TransactionDao(this).insert(dup);
                    Toast.makeText(this, "Duplicated! #" + newId, Toast.LENGTH_SHORT).show();
                    reloadKeepingDay();
                })
                .show();
    }

    private void confirmDelete(Transaction txn) {
        new AlertDialog.Builder(this)
                .setTitle("Delete Transaction")
                .setMessage("Delete ₹" + txn.getAmount() + " " + txn.getType().name() + "?")
                .setPositiveButton("Delete", (d, w) -> {
                    new TransactionDao(this).delete(txn.getId());
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
                    reloadKeepingDay();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private View buildTxnRow(Transaction t) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(10), dp(4), dp(10));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        row.addView(left, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        String cat = t.getCategoryName() == null ? "Uncategorised" : t.getCategoryName();
        String sub = t.getSubCategoryName();
        if (sub != null && !sub.isEmpty()) cat += " · " + sub;
        TextView tvCat = new TextView(this);
        tvCat.setText(cat);
        tvCat.setTextColor(cText);
        tvCat.setTextSize(13f);
        tvCat.setTypeface(null, android.graphics.Typeface.BOLD);
        left.addView(tvCat);

        String note = t.getNote();
        if (note != null && !note.trim().isEmpty()) {
            TextView tvNote = new TextView(this);
            tvNote.setText(note.trim());
            tvNote.setTextColor(cMuted);
            tvNote.setTextSize(11f);
            tvNote.setMaxLines(2);
            left.addView(tvNote);
        }

        StringBuilder meta = new StringBuilder();
        if (t.getDateTime() != null) {
            meta.append(t.getDateTime().format(DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH)));
        }
        String pay = t.getPaymentType();
        if (pay != null && !pay.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append(pay);
        TextView tvMeta = new TextView(this);
        tvMeta.setText(meta.toString());
        tvMeta.setTextColor(cMuted);
        tvMeta.setTextSize(10f);
        left.addView(tvMeta);

        TextView tvAmt = new TextView(this);
        tvAmt.setText(money(t.getAmount() == null ? 0 : t.getAmount().doubleValue()));
        tvAmt.setTextColor(cText);
        tvAmt.setTextSize(14f);
        tvAmt.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(tvAmt);
        return row;
    }
}
