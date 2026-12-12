package com.expenseos.recharge;

import android.os.Bundle;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.expenseos.R;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RechargePlansActivity extends AppCompatActivity {

    private static final String ALL_OPERATORS = "All operators";
    private static final String ALL_CATEGORIES = "All categories";
    private static final String ANY_VALIDITY = "Any validity";
    private static final String[] OPERATORS = {"AIRTEL", "JIO", "BSNL", "VI"};
    private static final String[] SORTS = {
            "Price: low to high", "Price: high to low",
            "Per day: low to high", "Validity: long to short"};


    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final PlanAdapter adapter = new PlanAdapter();

    private List<RechargePlansRepo.Plan> allPlans = new ArrayList<>();

    private MultiSelectDropdown ddOperator, ddCategory, ddValidity;
    private Spinner spSort;
    private TextView tvLastSync, tvEmpty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recharge_plans);

        ddOperator = new MultiSelectDropdown(findViewById(R.id.ddOperator), ALL_OPERATORS, "Operator");
        ddCategory = new MultiSelectDropdown(findViewById(R.id.ddCategory), ALL_CATEGORIES, "Category");
        ddValidity = new MultiSelectDropdown(findViewById(R.id.ddValidity), ANY_VALIDITY, "Validity");
        spSort = findViewById(R.id.spSort);
        tvLastSync = findViewById(R.id.tvLastSync);
        tvEmpty = findViewById(R.id.tvEmpty);

        RecyclerView rv = findViewById(R.id.rvPlans);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(adapter);

        ddOperator.setOptions(Arrays.asList(OPERATORS));  // fixed list; category and validity options come from the data
        spSort.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, SORTS));

        // Any change in a dropdown just re-filters the in-memory list
        ddOperator.setOnChange(this::applyFilters);
        ddCategory.setOnChange(this::applyFilters);
        ddValidity.setOnChange(this::applyFilters);
        spSort.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                applyFilters();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnRefresh).setOnClickListener(v -> syncNow());

        loadLocal();  // the listener no longer loads data, so load once here

        // First open (nothing synced yet): fetch right away instead of showing an empty screen
        if (RechargePlansRepo.getLastSyncMillis(this) == 0) syncNow();
    }

    private void loadLocal() {
        allPlans = RechargePlansRepo.getPlans(this, null);

        // Category and validity options come from the synced data;
        // the current selection is kept when it still exists
        TreeSet<String> categories = new TreeSet<>();
        TreeSet<Integer> validities = new TreeSet<>();
        for (RechargePlansRepo.Plan p : allPlans) {
            if (p.category != null && !p.category.isEmpty()) categories.add(p.category);
            if (p.validityDays > 0) validities.add(p.validityDays);
        }
        List<String> validityLabels = new ArrayList<>();
        for (int d : validities) validityLabels.add(validityLabel(d));

        ddCategory.setOptions(new ArrayList<>(categories));
        ddValidity.setOptions(validityLabels);
        applyFilters();

        long last = RechargePlansRepo.getLastSyncMillis(this);
        tvLastSync.setText(last == 0
                ? "Not synced yet"
                : "Last synced " + DateUtils.getRelativeTimeSpanString(last));
    }

    private void applyFilters() {
        // An empty selection means "no filter" for that dropdown
        Set<String> ops = ddOperator.getSelected();
        Set<String> cats = ddCategory.getSelected();
        Set<String> vals = ddValidity.getSelected();

        List<RechargePlansRepo.Plan> out = new ArrayList<>();
        for (RechargePlansRepo.Plan p : allPlans) {
            if (!ops.isEmpty() && !ops.contains(p.operator)) continue;
            if (!cats.isEmpty() && !cats.contains(p.category)) continue;
            if (!vals.isEmpty() && !vals.contains(validityLabel(p.validityDays))) continue;
            out.add(p);
        }
        Collections.sort(out, comparatorFor(spSort.getSelectedItemPosition()));

        adapter.submit(out);
        tvEmpty.setText(allPlans.isEmpty()
                ? "No plans yet. Tap 🔄 to sync."
                : "No plans match these filters");
        tvEmpty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private static Comparator<RechargePlansRepo.Plan> comparatorFor(int sort) {
        switch (sort) {
            case 1:
                return (a, b) -> Integer.compare(b.price, a.price);
            case 2:
                return (a, b) -> Double.compare(perDay(a), perDay(b));
            case 3:
                return (a, b) -> a.validityDays != b.validityDays
                        ? Integer.compare(b.validityDays, a.validityDays)
                        : Integer.compare(a.price, b.price);
            default:
                return (a, b) -> Integer.compare(a.price, b.price);
        }
    }

    // Price per day; plans without a validity (top-ups) sort last
    private static double perDay(RechargePlansRepo.Plan p) {
        return p.validityDays > 0 ? (double) p.price / p.validityDays : Double.MAX_VALUE;
    }

    // e.g. 489 for 77 days -> "₹6.35/Day", 3999 for 365 days -> "₹10.96/Day", 11 per day -> "₹11/Day"
    private static String perDayText(RechargePlansRepo.Plan p) {
        if (p.validityDays <= 0) return "";
        String s = String.format(Locale.US, "%.2f", (double) p.price / p.validityDays);
        if (s.endsWith(".00")) s = s.substring(0, s.length() - 3);
        else if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return "₹" + s + "/Day";
    }

    private static String validityLabel(int days) {
        if (days <= 0) return "—";
        return days + (days == 1 ? " day" : " days");
    }

    private void syncNow() {
        Toast.makeText(this, "Syncing plans…", Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            RechargePlansRepo.SyncResult r = RechargePlansRepo.syncFromSupabase(getApplicationContext());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, r.message, Toast.LENGTH_SHORT).show();
                loadLocal();
            });
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdown();
    }

    // ── Adapter ─────────────────────────────────────────────────────────────
    private static class PlanAdapter extends RecyclerView.Adapter<PlanAdapter.VH> {
        private final List<RechargePlansRepo.Plan> items = new ArrayList<>();
        // Ids of the cards whose "Plan Details" are open (survives filtering and sorting)
        private final Set<Long> expanded = new HashSet<>();

        void submit(List<RechargePlansRepo.Plan> plans) {
            items.clear();
            items.addAll(plans);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new VH(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_recharge_plan, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            RechargePlansRepo.Plan p = items.get(pos);

            boolean hasCategory = p.category != null && !p.category.isEmpty();
            h.tag.setText(hasCategory ? p.operator + " · " + p.category : p.operator);
            h.price.setText(String.format(Locale.US, "₹%,d", p.price));
            h.perDay.setText(perDayText(p));
            h.perDay.setVisibility(p.validityDays > 0 ? View.VISIBLE : View.GONE);
            h.validity.setText(validityLabel(p.validityDays));
            h.data.setText(p.dataInfo == null || p.dataInfo.isEmpty() ? "—" : p.dataInfo);

            boolean open = expanded.contains(p.id);
            h.benefits.setText(p.benefits == null ? "" : p.benefits);
            h.benefits.setVisibility(open ? View.VISIBLE : View.GONE);
            h.details.setText(open ? "Hide details" : "Plan Details");

            View.OnClickListener toggle = v -> {
                if (!expanded.remove(p.id)) expanded.add(p.id);
                int at = h.getAdapterPosition();
                if (at != RecyclerView.NO_POSITION) notifyItemChanged(at);
            };
            h.details.setOnClickListener(toggle);
            h.itemView.setOnClickListener(toggle);
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        static class VH extends RecyclerView.ViewHolder {
            final TextView tag, price, perDay, validity, data, benefits, details;

            VH(@NonNull View v) {
                super(v);
                tag = v.findViewById(R.id.tvTag);
                price = v.findViewById(R.id.tvPrice);
                perDay = v.findViewById(R.id.tvPerDay);
                validity = v.findViewById(R.id.tvValidity);
                data = v.findViewById(R.id.tvData);
                benefits = v.findViewById(R.id.tvBenefits);
                details = v.findViewById(R.id.tvDetails);
            }
        }
    }
}