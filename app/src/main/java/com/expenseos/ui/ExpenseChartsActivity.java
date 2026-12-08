package com.expenseos.ui;

import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.expenseos.R;
import com.expenseos.dao.TransactionDao;
import com.expenseos.model.DailyExpense;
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
 *
 * Three ranges, all fed from the real transactions table (EXPENSE rows only):
 *
 *  • Daily  → last 30 days, one bar per day (₹) + orange running-total line on a
 *             secondary axis (the combo style of the reference chart).
 *  • Week   → this week (Mon–Sun) vs last week, day-by-day grouped bars.
 *  • Month  → this month vs last month, day-of-month grouped bars.
 *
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
    private String curPeriodName = "last 30 days";
    private String prevPeriodName = "previous 30 days";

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

        setupChart();
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Transactions may have been added/edited while this screen was in the back stack.
        reload();
    }

    private void setMode(int m) {
        if (mode == m) return;
        mode = m;
        reload();
    }

    private void reload() {
        styleChips();
        loadData();
        render();
        tvSelected.setText("Tap a bar to see that day's details");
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
        LocalDate today = LocalDate.now();
        TransactionDao dao = new TransactionDao(this);
        axisLabels.clear();
        fullLabels.clear();
        comparing = false;
        DateTimeFormatter f = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

        if (mode == MODE_DAILY) {
            LocalDate start = today.minusDays(29);
            Map<LocalDate, DailyExpense> mc = toMap(dao.dailyExpenseBetween(start, today));
            Map<LocalDate, DailyExpense> mp = toMap(
                    dao.dailyExpenseBetween(today.minusDays(59), today.minusDays(30)));

            cur = new double[30];
            curCount = new int[30];
            for (int i = 0; i < 30; i++) {
                LocalDate d = start.plusDays(i);
                String lbl = d.format(f);
                fullLabels.add(lbl);
                axisLabels.add((i % 3 == 0 || i == 29) ? lbl : "");
                DailyExpense de = mc.get(d);
                if (de != null) {
                    cur[i] = de.getAmount().doubleValue();
                    curCount[i] = de.getCount();
                }
            }
            double pt = 0;
            for (DailyExpense de : mp.values()) pt += de.getAmount().doubleValue();
            prevTotalForDelta = pt;

            curPeriodName = "last 30 days";
            prevPeriodName = "previous 30 days";
            tvRangeSub.setText("Last 30 days · all cash books");
            tvSummaryLabel.setText("Last 30 days spend");
            tvChartTitle.setText("Daily expenses");
            tvChartSub.setText("Bars = day spend · Orange line = running total");

        } else if (mode == MODE_WEEK) {
            LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate sunday = monday.plusDays(6);
            Map<LocalDate, DailyExpense> mc = toMap(dao.dailyExpenseBetween(monday, sunday));
            Map<LocalDate, DailyExpense> mp = toMap(
                    dao.dailyExpenseBetween(monday.minusDays(7), monday.minusDays(1)));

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

            curPeriodName = "this week";
            prevPeriodName = "last week";
            tvRangeSub.setText(monday.format(f) + " – " + sunday.format(f) + " · all cash books");
            tvSummaryLabel.setText("This week spend");
            tvChartTitle.setText("This week vs last week");
            tvChartSub.setText("Blue = this week · Light blue = same day last week");

        } else {
            YearMonth ym = YearMonth.from(today);
            YearMonth pym = ym.minusMonths(1);
            Map<LocalDate, DailyExpense> mc = toMap(dao.dailyExpenseBetween(ym.atDay(1), ym.atEndOfMonth()));
            Map<LocalDate, DailyExpense> mp = toMap(dao.dailyExpenseBetween(pym.atDay(1), pym.atEndOfMonth()));

            int len = ym.lengthOfMonth();
            cur = new double[len];
            prev = new double[len];
            curCount = new int[len];
            for (int i = 0; i < len; i++) {
                int day = i + 1;
                String lbl = String.valueOf(day);
                fullLabels.add(ym.atDay(day).format(f));
                axisLabels.add((day == 1 || day % 5 == 0 || day == len) ? lbl : "");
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

            DateTimeFormatter mf = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
            curPeriodName = "this month";
            prevPeriodName = "last month";
            tvRangeSub.setText(ym.format(mf) + " · all cash books");
            tvSummaryLabel.setText("This month spend");
            tvChartTitle.setText("This month vs last month");
            tvChartSub.setText("Blue = " + ym.format(DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH))
                    + " · Light blue = " + pym.format(DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH)));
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
            for (int i = 0; i < prev.length; i++) prevBars.add(new BarEntry(i + off, (float) prev[i]));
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

        chart.clear();
        chart.setData(data);
        chart.notifyDataSetChanged();
        chart.invalidate();
    }

    private String barLabel(boolean current) {
        if (mode == MODE_WEEK) return current ? "This week" : "Last week";
        if (mode == MODE_MONTH) return current ? "This month" : "Last month";
        return "Daily spend";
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
        LocalDate today = LocalDate.now();
        if (mode == MODE_DAILY) return 30;
        if (mode == MODE_MONTH) return Math.min(today.getDayOfMonth(), Math.max(1, cur.length));
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return (int) (java.time.temporal.ChronoUnit.DAYS.between(monday, today) + 1);
    }

    // ── Chart setup ─────────────────────────────────────────
    private void setupChart() {
        chart.getDescription().setEnabled(false);
        chart.setDrawGridBackground(false);
        chart.setDrawBorders(false);
        chart.setScaleEnabled(false);
        chart.setPinchZoom(false);
        chart.setDragEnabled(false);
        chart.setDoubleTapToZoomEnabled(false);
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
                StringBuilder sb = new StringBuilder();
                sb.append(fullLabels.get(i))
                        .append("  ·  ").append(money(cur[i]))
                        .append("  ·  ").append(curCount[i]).append(" txn");
                if (comparing) sb.append("     |     prev: ").append(money(prev[i]));
                tvSelected.setText(sb.toString());
            }

            @Override
            public void onNothingSelected() {
                tvSelected.setText("Tap a bar to see that day's details");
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
}
