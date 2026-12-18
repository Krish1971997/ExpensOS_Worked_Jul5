package com.expenseos.ui;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.expenseos.R;
import com.expenseos.cache.MasterCache;
import com.expenseos.cache.SuggestionCache;
import com.expenseos.dao.CashBookDao;
import com.expenseos.dao.TransactionDao;
import com.expenseos.model.Transaction;
import com.expenseos.util.AppConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private List<MasterCache.Book> books = new ArrayList<>();
    private List<MasterCache.Cat> cats = new ArrayList<>();
    private int wantSubId = 0;                       // sub-category to select after a keyword pick
    private ListPopupWindow suggestPopup;
    private ArrayAdapter<String> suggestAdapter;
    private SuggestionCache.KeywordHit pendingHit;
    private boolean suppressSuggest;
    private boolean masterRetried;             // empty category list -> rebuild the cache once
    private TextView tvKw;                     // "💡 Category ▸ Sub — tap to apply" chip
    private static final int REQ_SPEECH = 1002;
    private LinearLayout customContainer;      // per-type custom fields, same as the entry screen
    private final Map<String, EditText> customInputs = new LinkedHashMap<>();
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
        tvKw = findViewById(R.id.tvQaKwSuggestion);
        SuggestionCache.get(this).invalidateKeywords();   // background refresh of keyword + master cache
        tvKw.setOnClickListener(v -> {
            if (pendingHit != null) applyHit(pendingHit);
            tvKw.setVisibility(View.GONE);
        });
        // Custom fields go right under the suggestion chip (same parent as the description box)
        customContainer = new LinearLayout(this);
        customContainer.setOrientation(LinearLayout.VERTICAL);
        ViewGroup chipParent = (ViewGroup) tvKw.getParent();
        chipParent.addView(customContainer, chipParent.indexOfChild(tvKw) + 1,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        llSub = findViewById(R.id.llQaSub);

        MasterCache master = MasterCache.get(this);
        books = master.books();
        if (books.isEmpty()) {          // only possible on a brand-new install / empty cache
            master.reloadNow();
            books = master.books();
        }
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

        rgType.setOnCheckedChangeListener((g, id) -> {
            applyTypeColors();
            loadCustomFields();                 // fields differ per type
            reloadCategories();
        });
        loadCustomFields();
        spBook.setOnItemSelectedListener(new Simple(this::reloadCategories));
        spCategory.setOnItemSelectedListener(new Simple(this::reloadSubs));
        spSub.setOnItemSelectedListener(new Simple(this::refreshKeywordChip));

        findViewById(R.id.btnQaCancel).setOnClickListener(v -> finish());
        findViewById(R.id.btnQaSave).setOnClickListener(v -> save(false));
        findViewById(R.id.btnQaSaveNew).setOnClickListener(v -> save(true));
        etAmount.requestFocus();
        wireSuggestions();
        wireVoiceInput();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (suggestPopup != null) suggestPopup.dismiss();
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
        applyTypeColors();
    }

    // Same look as the entry screen: green for Income, red for Expense (colors only).
    private void applyTypeColors() {
        boolean income = isIncome();
        int green = getColor(R.color.green), red = getColor(R.color.red);
        RadioButton rbI = findViewById(R.id.rbQaIncome);
        RadioButton rbE = findViewById(R.id.rbQaExpense);
        rbI.setTextColor(getColor(income ? R.color.green : R.color.text_secondary));
        rbI.setTypeface(null, income ? Typeface.BOLD : Typeface.NORMAL);
        rbI.setButtonTintList(ColorStateList.valueOf(green));
        rbE.setTextColor(getColor(!income ? R.color.red : R.color.text_secondary));
        rbE.setTypeface(null, !income ? Typeface.BOLD : Typeface.NORMAL);
        rbE.setButtonTintList(ColorStateList.valueOf(red));

        int color = income ? green : red;
        etAmount.setTextColor(color);
        Object bg = etAmount.getBackground();
        if (bg instanceof GradientDrawable) {
            GradientDrawable gd = (GradientDrawable) ((GradientDrawable) bg).mutate();
            gd.setStroke((int) (1.5f * getResources().getDisplayMetrics().density), color);
            etAmount.setBackground(gd);
        }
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
        for (MasterCache.Book b : books) names.add(b.name());
        spBook.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        spBook.setSelection(0);
    }

    private void loadPaymentTypes() {
        List<String> names = MasterCache.get(this).paymentTypes();
        String def = MasterCache.get(this).defaultPaymentType();
        spPayment.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        String wanted = prefs.getString("pay", def);
        int idx = wanted == null ? -1 : names.indexOf(wanted);
        if (idx >= 0) spPayment.setSelection(idx);
    }

    private void reloadCategories() {
        int bp = spBook.getSelectedItemPosition();
        if (bp < 0 || bp >= books.size()) return;
        MasterCache.Book book = books.get(bp);
        String type = isIncome() ? TYPE_INCOME : TYPE_EXPENSE;
        cats = new ArrayList<>();
        cats.add(new MasterCache.Cat(0, "Select category"));      // no default: the user must choose
        List<MasterCache.Cat> loaded = MasterCache.get(this).categories(type, book.id());
        if (loaded.isEmpty() && !masterRetried) {     // an empty list can't be right: rebuild once from SQLite
            masterRetried = true;
            MasterCache.get(this).reloadNow();
            loaded = MasterCache.get(this).categories(type, book.id());
        }
        cats.addAll(loaded);
        List<String> names = new ArrayList<>();
        for (MasterCache.Cat c : cats) names.add(c.name());
        spCategory.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        spCategory.setSelection(0);
        reloadSubs();
    }

    private void reloadSubs() {
        subIds.clear();
        List<String> names = new ArrayList<>();
        int cp = spCategory.getSelectedItemPosition();
        if (cp >= 0 && cp < cats.size()) {
            List<MasterCache.Sub> subs = MasterCache.get(this).subs(cats.get(cp).id());
            if (!subs.isEmpty()) {
                subIds.add(0);                         // placeholder: user must choose, same as the entry screen
                names.add("Select sub-category");
                for (MasterCache.Sub s : subs) {
                    subIds.add(s.id());
                    names.add(s.name());
                }
            }
        }
        llSub.setVisibility(names.isEmpty() ? View.GONE : View.VISIBLE);
        spSub.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        // keyword pick wins; otherwise the sub-category used last time for this category
        int want = wantSubId > 0 ? wantSubId
                : (cp >= 0 && cp < cats.size() ? prefs.getInt("sub_" + cats.get(cp).id(), 0) : 0);
        if (want > 0) {
            int i = subIds.indexOf(want);
            if (i >= 0) spSub.setSelection(i);
        }
        wantSubId = 0;
        refreshKeywordChip();
    }

    // ── Custom fields for the current type (from cache) ──
    private void loadCustomFields() {
        customContainer.removeAllViews();
        customInputs.clear();
        String type = isIncome() ? TYPE_INCOME : TYPE_EXPENSE;
        float d = getResources().getDisplayMetrics().density;
        for (MasterCache.Field f : MasterCache.get(this).customFields(type)) {
            TextView label = new TextView(this);
            label.setText(f.name());
            label.setTextColor(getColor(R.color.primary));
            label.setTextSize(13);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.topMargin = (int) (12 * d);
            customContainer.addView(label, llp);

            EditText input = new EditText(this);
            input.setBackgroundResource(R.drawable.bg_input_box);
            input.setSingleLine(true);
            input.setPadding((int) (12 * d), 0, (int) (12 * d), 0);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (int) (48 * d));
            ilp.topMargin = (int) (4 * d);
            customContainer.addView(input, ilp);
            customInputs.put(f.key(), input);
        }
    }

    // ── Voice input for the description: mic icon at the end of the field ──
    private void wireVoiceInput() {
        etNote.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.ic_btn_speak_now, 0);
        etNote.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP) {
                android.graphics.drawable.Drawable mic = etNote.getCompoundDrawablesRelative()[2];
                if (mic != null && ev.getX() >= v.getWidth() - v.getPaddingRight() - mic.getIntrinsicWidth() - 24) {
                    startVoiceInput();
                    return true;
                }
            }
            return false;
        });
    }

    private void startVoiceInput() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak remark…");
        try {
            startActivityForResult(intent, REQ_SPEECH);
        } catch (Exception e) {
            Toast.makeText(this, "Voice input not available on this device", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SPEECH && resultCode == RESULT_OK && data != null) {
            ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (results != null && !results.isEmpty()) {
                String current = etNote.getText().toString().trim();
                etNote.setText(current.isEmpty() ? results.get(0) : current + " " + results.get(0));
                etNote.setSelection(etNote.length());
            }
        }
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
        if (cats.size() <= 1) {                       // only the "Select category" placeholder
            Toast.makeText(this, "No " + (isIncome() ? "income" : "expense")
                    + " category in this book yet — add one in the app first", Toast.LENGTH_LONG).show();
            return;
        }
        if (cp <= 0 || cp >= cats.size()) {
            Toast.makeText(this, "Please select a category", Toast.LENGTH_SHORT).show();
            return;
        }
        String pay = (String) spPayment.getSelectedItem();
        if (pay == null) {
            Toast.makeText(this, "Select a payment type", Toast.LENGTH_SHORT).show();
            return;
        }
        MasterCache.Book book = books.get(bp);
        String err = AppConfig.validatePaymentTypeForBook(book.name(), pay);
        if (err != null) {
            Toast.makeText(this, err, Toast.LENGTH_LONG).show();
            return;
        }
        int subId = 0;
        if (llSub.getVisibility() == View.VISIBLE) {
            int sp = spSub.getSelectedItemPosition();
            subId = sp >= 0 && sp < subIds.size() ? subIds.get(sp) : 0;
            if (subId == 0) {
                Toast.makeText(this, "Please select a subcategory", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        MasterCache.Cat cat = cats.get(cp);
        Transaction.Type type = isIncome() ? Transaction.Type.INCOME : Transaction.Type.EXPENSE;

        Transaction t = new Transaction();
        t.setType(type);
        t.setDateTime(LocalDateTime.of(date, time));
        t.setAmount(amount);
        t.setCategoryId(cat.id());
        t.setSubCategoryId(subId);
        t.setNote(etNote.getText().toString().trim());
        t.setBookId(book.id());
        t.setPaymentType(pay);

        Map<String, String> customValues = new LinkedHashMap<>();
        for (Map.Entry<String, EditText> e : customInputs.entrySet())
            customValues.put(e.getKey(), e.getValue().getText().toString().trim());
        t.setCustomValues(customValues);

        if (!new CashBookDao(this).isBookActive(book.id())) {
            Toast.makeText(this, "This cash book is inactive", Toast.LENGTH_LONG).show();
            return;
        }
        long newId;
        try {
            newId = new TransactionDao(this).insert(t);
        } catch (Exception e) {
            Toast.makeText(this, "Could not save: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        if (newId == -1) {
            Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show();
            return;
        }

        prefs.edit().putString("pay", pay).apply();
        Toast.makeText(this, "Saved ₹" + amount.toPlainString() + " → " + book.name(), Toast.LENGTH_SHORT).show();
        if (addAnother) {
            etAmount.setText("");
            etNote.setText("");
            loadCustomFields();                 // empty fields for the next entry
            etAmount.requestFocus();            // date / time stay as they were (same as the entry screen)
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

    // ── Description suggestions: 💡 keyword -> category (row 0) + past descriptions, all from cache ──
    private void wireSuggestions() {
        suggestAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        suggestPopup = new ListPopupWindow(this);
        suggestPopup.setAnchorView(etNote);
        suggestPopup.setAdapter(suggestAdapter);
        suggestPopup.setModal(false);                       // keep typing while the list is open
        suggestPopup.setHeight(ListPopupWindow.WRAP_CONTENT);
        suggestPopup.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NEEDED);
        suggestPopup.setOnItemClickListener((p, v, pos, id) -> {
            String row = suggestAdapter.getItem(pos);
            if (row != null) {
                suppressSuggest = true;           // don't re-open the list for the picked text
                etNote.setText(row);
                etNote.setSelection(row.length());
            }
            suggestPopup.dismiss();
        });
        etNote.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {
            }

            public void onTextChanged(CharSequence c, int a, int b, int d) {
            }

            public void afterTextChanged(Editable e) {
                refreshKeywordChip();                  // chip follows every text change
                if (suppressSuggest) {
                    suppressSuggest = false;
                    return;
                }
                showSuggestions(e.toString());
            }
        });
        etNote.setOnFocusChangeListener((v, has) -> {
            if (!has) suggestPopup.dismiss();
        });
    }

    // Popup = saved descriptions only (newest first, from cache).
    private void showSuggestions(String text) {
        String q = text == null ? "" : text.trim();
        if (q.isEmpty()) {
            suggestPopup.dismiss();
            return;
        }
        List<String> rows = SuggestionCache.get(this).suggestNotes(q, 5);
        if (rows.isEmpty()) {
            suggestPopup.dismiss();
            return;
        }
        suggestAdapter.clear();
        suggestAdapter.addAll(rows);
        suggestAdapter.notifyDataSetChanged();
        suggestPopup.setWidth(etNote.getWidth());
        suggestPopup.show();
    }

    // Category / sub-category suggestion chip under the description (same as the app's entry screen).
    // Hidden when there is no keyword match or the match is already selected.
    private void refreshKeywordChip() {
        if (tvKw == null) return;
        pendingHit = null;
        String q = etNote.getText().toString().trim();
        int bp = spBook.getSelectedItemPosition();
        if (q.length() < 3 || bp < 0 || bp >= books.size()) {
            tvKw.setVisibility(View.GONE);
            return;
        }
        SuggestionCache.KeywordHit hit = SuggestionCache.get(this)
                .suggestKeyword(q, isIncome() ? TYPE_INCOME : TYPE_EXPENSE, books.get(bp).id());
        if (hit == null || indexOfCategory(hit.categoryId) < 0 || matchesSelection(hit)) {
            tvKw.setVisibility(View.GONE);
            return;
        }
        pendingHit = hit;
        tvKw.setText("💡 " + hit.categoryName
                + (hit.subCategoryName == null || hit.subCategoryName.isEmpty() ? "" : " ▸ " + hit.subCategoryName)
                + " — tap to apply [" + hit.keyword + "]");   // TEMP debug: remove after checking
        tvKw.setVisibility(View.VISIBLE);
    }

    private int indexOfCategory(int categoryId) {
        for (int i = 0; i < cats.size(); i++) if (cats.get(i).id() == categoryId) return i;
        return -1;
    }

    private boolean matchesSelection(SuggestionCache.KeywordHit hit) {
        int cp = spCategory.getSelectedItemPosition();
        if (cp < 0 || cp >= cats.size() || cats.get(cp).id() != hit.categoryId) return false;
        int sp = spSub.getSelectedItemPosition();
        int curSub = llSub.getVisibility() == View.VISIBLE && sp >= 0 && sp < subIds.size() ? subIds.get(sp) : 0;
        return curSub == hit.subCategoryId;
    }

    private void applyHit(SuggestionCache.KeywordHit hit) {
        int idx = indexOfCategory(hit.categoryId);
        if (idx < 0) return;
        wantSubId = hit.subCategoryId;
        if (spCategory.getSelectedItemPosition() == idx) reloadSubs();   // listener would not fire
        else spCategory.setSelection(idx);                               // listener -> reloadSubs()
    }
}