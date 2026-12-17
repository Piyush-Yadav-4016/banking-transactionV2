package dev.bankdemo.model;

import java.math.BigDecimal;

/** Customer account state. */
public record Account(
        String id,
        String customerId,
        String customerName,
        String customerContact,
        BigDecimal balance,
        boolean active) {

    public Account(String id, BigDecimal balance, boolean active) {
        this(id, null, null, null, balance, active);
    }
}
