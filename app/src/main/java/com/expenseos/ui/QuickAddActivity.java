package com.expenseos.ui;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.expenseos.R;
import com.expenseos.dao.CashBookDao;
import com.expenseos.dao.CategoryDao;
import com.expenseos.dao.TransactionDao;
import com.expenseos.db.LocalDB;
import com.expenseos.model.CashBook;
import com.expenseos.model.Category;
import com.expenseos.model.Transaction;
import com.expenseos.util.AppConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Popup opened from the home-screen widget: adds one transaction without opening the full app.
 */
public class QuickAddActivity extends AppCompatActivity {

    public static final String EXTRA_TYPE = "type";
    public static final String TYPE_EXPENSE = "EXPENSE";
    public static final String TYPE_INCOME = "INCOME";

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("hh:mm a");

    private SharedPreferences prefs;
    private RadioGroup rgType;
    private Spinner spBook, spPayment, spCategory, spSub;
    private TextView tvDate, tvTime;
    private EditText etAmount, etNote;
    private View llSub;

    private List<CashBook> books = new ArrayList<>();
    private List<Category> cats = new ArrayList<>();
    private final List<Integer> subIds = new ArrayList<>();
    private LocalDate date = LocalDate.now();
    private LocalTime time = LocalTime.now().withSecond(0).withNano(0);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_quick_add);
        setFinishOnTouchOutside(false);          // don't lose a half-typed entry by tapping outside
        prefs = getSharedPreferences("expenseos_quickadd", MODE_PRIVATE);

        rgType = findViewById(R.id.rgQaType);
        spBook = findViewById(R.id.spQaBook);
        spPayment = findViewById(R.id.spQaPayment);
        spCategory = findViewById(R.id.spQaCategory);
        spSub = findViewById(R.id.spQaSub);
        tvDate = findViewById(R.id.tvQaDate);
        tvTime = findViewById(R.id.tvQaTime);
        etAmount = findViewById(R.id.etQaAmount);
        etNote = findViewById(R.id.etQaNote);
        llSub = findViewById(R.id.llQaSub);

        books = new CashBookDao(this).findAll();
        if (books.isEmpty()) {
            Toast.makeText(this, "Create a cash book first", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        applyTypeFromIntent(getIntent());
        loadBooks();
        loadPaymentTypes();
        showDateTime();

        tvDate.setOnClickListener(v -> new DatePickerDialog(this, (dp, y, m, d) -> {
            date = LocalDate.of(y, m + 1, d);
            showDateTime();
        }, date.getYear(), date.getMonthValue() - 1, date.getDayOfMonth()).show());
        tvTime.setOnClickListener(v -> new TimePickerDialog(this, (tp, h, min) -> {
            time = LocalTime.of(h, min);
            showDateTime();
        }, time.getHour(), time.getMinute(), false).show());

        rgType.setOnCheckedChangeListener((g, id) -> reloadCategories());
        spBook.setOnItemSelectedListener(new Simple(this::reloadCategories));
        spCategory.setOnItemSelectedListener(new Simple(this::reloadSubs));

        findViewById(R.id.btnQaCancel).setOnClickListener(v -> finish());
        findViewById(R.id.btnQaSave).setOnClickListener(v -> save(false));
        findViewById(R.id.btnQaSaveNew).setOnClickListener(v -> save(true));
        etAmount.requestFocus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyTypeFromIntent(intent);              // widget tapped again while the popup is open
    }

    private void applyTypeFromIntent(Intent i) {
        boolean income = TYPE_INCOME.equals(i.getStringExtra(EXTRA_TYPE));
        rgType.check(income ? R.id.rbQaIncome : R.id.rbQaExpense);
    }

    private boolean isIncome() {
        return rgType.getCheckedRadioButtonId() == R.id.rbQaIncome;
    }

    private void showDateTime() {
        tvDate.setText(date.format(DATE_FMT));
        tvTime.setText(time.format(TIME_FMT));
    }

    // ── spinners ──
    private void loadBooks() {
        // Same order as the main page (CashBookDao.findAll()); the FIRST book is always preselected, the user can change it.
        List<String> names = new ArrayList<>();
        for (CashBook b : books) names.add(b.getName());
        spBook.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        spBook.setSelection(0);
    }

    private void loadPaymentTypes() {
        List<String> names = new ArrayList<>();
        String def = null;
        try (Cursor c = LocalDB.getInstance(this).getReadableDatabase()
                .rawQuery("SELECT name, is_default FROM payment_types ORDER BY name", null)) {
            while (c.moveToNext()) {
                names.add(c.getString(0));
                if (c.getInt(1) == 1 && def == null) def = c.getString(0);
            }
        }
        spPayment.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        String wanted = prefs.getString("pay", def);
        int idx = wanted == null ? -1 : names.indexOf(wanted);
        if (idx >= 0) spPayment.setSelection(idx);
    }

    private void reloadCategories() {
        int bp = spBook.getSelectedItemPosition();
        if (bp < 0 || bp >= books.size()) return;
        CashBook book = books.get(bp);
        String type = isIncome() ? TYPE_INCOME : TYPE_EXPENSE;
        cats = new CategoryDao(this).findByType(type, book.getId());
        List<String> names = new ArrayList<>();
        int sel = 0;
        int wanted = prefs.getInt("cat_" + book.getId() + "_" + type, -1);
        for (int i = 0; i < cats.size(); i++) {
            names.add(cats.get(i).getName());
            if (cats.get(i).getId() == wanted) sel = i;
        }
        spCategory.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        if (!cats.isEmpty()) spCategory.setSelection(sel);
        reloadSubs();
    }

    private void reloadSubs() {
        subIds.clear();
        List<String> names = new ArrayList<>();
        int cp = spCategory.getSelectedItemPosition();
        if (cp >= 0 && cp < cats.size()) {
            try (Cursor c = LocalDB.getInstance(this).getReadableDatabase().rawQuery(
                    "SELECT id, name FROM sub_categories WHERE category_id=? ORDER BY name",
                    new String[]{String.valueOf(cats.get(cp).getId())})) {
                while (c.moveToNext()) {
                    subIds.add(c.getInt(0));
                    names.add(c.getString(1));
                }
            }
        }
        llSub.setVisibility(names.isEmpty() ? View.GONE : View.VISIBLE);
        spSub.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
    }

    // ── save ──
    private void save(boolean addAnother) {
        BigDecimal amount;
        try {
            amount = new BigDecimal(etAmount.getText().toString().trim());
        } catch (Exception e) {
            etAmount.setError("Enter an amount");
            return;
        }
        if (amount.signum() <= 0) {
            etAmount.setError("Amount must be greater than 0");
            return;
        }
        int bp = spBook.getSelectedItemPosition();
        int cp = spCategory.getSelectedItemPosition();
        if (cats.isEmpty() || cp < 0 || cp >= cats.size()) {
            Toast.makeText(this, "No " + (isIncome() ? "income" : "expense")
                    + " category in this book yet — add one in the app first", Toast.LENGTH_LONG).show();
            return;
        }
        String pay = (String) spPayment.getSelectedItem();
        if (pay == null) {
            Toast.makeText(this, "Pick a payment type", Toast.LENGTH_SHORT).show();
            return;
        }
        CashBook book = books.get(bp);
        String err = AppConfig.validatePaymentTypeForBook(book.getName(), pay);
        if (err != null) {
            Toast.makeText(this, err, Toast.LENGTH_LONG).show();
            return;
        }
        int subId = 0;
        if (llSub.getVisibility() == View.VISIBLE) {
            int sp = spSub.getSelectedItemPosition();
            if (sp < 0 || sp >= subIds.size()) {
                Toast.makeText(this, "Pick a sub-category", Toast.LENGTH_SHORT).show();
                return;
            }
            subId = subIds.get(sp);
        }
        Category cat = cats.get(cp);
        Transaction.Type type = isIncome() ? Transaction.Type.INCOME : Transaction.Type.EXPENSE;

        Transaction t = new Transaction();
        t.setType(type);
        t.setDateTime(LocalDateTime.of(date, time));
        t.setAmount(amount);
        t.setCategoryId(cat.getId());
        t.setSubCategoryId(subId);
        t.setNote(etNote.getText().toString().trim());
        t.setBookId(book.getId());
        t.setPaymentType(pay);
        try {
            new TransactionDao(this).insert(t);
        } catch (Exception e) {
            Toast.makeText(this, "Could not save: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        prefs.edit().putString("pay", pay)
                .putInt("cat_" + book.getId() + "_" + type.name(), cat.getId()).apply();
        Toast.makeText(this, "Saved ₹" + amount.toPlainString() + " → " + book.getName(), Toast.LENGTH_SHORT).show();
        if (addAnother) {
            etAmount.setText("");
            etNote.setText("");
            etAmount.requestFocus();
        } else {
            finish();
        }
    }

    /**
     * OnItemSelectedListener that only cares about "something was selected".
     */
    private record Simple(Runnable r) implements AdapterView.OnItemSelectedListener {

        @Override
        public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
            r.run();
        }

        @Override
        public void onNothingSelected(AdapterView<?> p) {
        }
    }
}