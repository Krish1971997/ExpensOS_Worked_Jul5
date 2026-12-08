package com.expenseos.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * One bucket of expense data for the charts screen.
 * date   → the calendar day the bucket represents
 * amount → total EXPENSE amount booked on that day
 * count  → how many expense transactions were booked on that day
 */
public class DailyExpense {

    private final LocalDate date;
    private final BigDecimal amount;
    private final int count;

    public DailyExpense(LocalDate date, BigDecimal amount, int count) {
        this.date = date;
        this.amount = amount != null ? amount : BigDecimal.ZERO;
        this.count = count;
    }

    public LocalDate getDate() {
        return date;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public int getCount() {
        return count;
    }
}
