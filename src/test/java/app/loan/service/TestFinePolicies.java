package app.loan.service;

import app.loan.config.FineProperties;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Fine policies with fixed settings for tests that build loan services or mappers by hand. */
public final class TestFinePolicies {

    /** Daily rate used by {@link #standard()}. */
    public static final BigDecimal DAILY_RATE = new BigDecimal("5.00");

    /** Effective date used by {@link #standard()}, well before the fixed test clocks. */
    public static final LocalDate EFFECTIVE_FROM = LocalDate.of(2026, 1, 1);

    private TestFinePolicies() {
    }

    /** Returns the default ₱5-per-day policy in effect since 1 January 2026. */
    public static FinePolicy standard() {
        return new FinePolicy(new FineProperties(DAILY_RATE, EFFECTIVE_FROM));
    }
}
