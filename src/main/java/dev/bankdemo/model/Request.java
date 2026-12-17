package dev.bankdemo.model;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Normalized banking transaction request. */
public record Request(String id, String operation, String source, String destination, String amount, String channel) {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Set<String> CHANNELS = Set.of("ATM", "MOBILE", "WEB", "BRANCH");

    public Request {
        id = id == null ? "" : id.strip();
        operation = token(operation);
        channel = token(channel);
        source = reference(source);
        destination = reference(destination);
        amount = normalizeAmount(amount);
    }

    public boolean hasValidId() {
        return IDENTIFIER.matcher(id).matches();
    }

    public String validationError() {
        if (!CHANNELS.contains(channel)) return "INVALID_CHANNEL";
        if (money() == null) return "INVALID_AMOUNT";
        return switch (operation) {
            case "DEPOSIT" -> source == null && safeReference(destination) ? null : "INVALID_ACCOUNT_REFERENCE";
            case "WITHDRAWAL" -> safeReference(source) && destination == null ? null : "INVALID_ACCOUNT_REFERENCE";
            case "TRANSFER" -> {
                if (!safeReference(source) || !safeReference(destination)) yield "INVALID_ACCOUNT_REFERENCE";
                yield source.equals(destination) ? "SAME_ACCOUNT" : null;
            }
            default -> "INVALID_OPERATION";
        };
    }

    public BigDecimal money() {
        BigDecimal value = decimal(amount);
        if (value == null || value.signum() <= 0 || value.scale() > 2
                || (long) value.precision() - value.scale() > 17) return null;
        return value;
    }

    private static String normalizeAmount(String value) {
        if (value == null || value.isBlank()) return "";
        String clean = value.strip();
        if (clean.length() > 128) return clean;
        BigDecimal decimal = decimal(clean);
        return decimal == null ? clean : decimal.toString();
    }

    private static BigDecimal decimal(String value) {
        if (value.length() > 128) return null;
        try {
            return new BigDecimal(value).stripTrailingZeros();
        } catch (NumberFormatException | ArithmeticException ignored) {
            return null;
        }
    }

    private static String token(String value) {
        return value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
    }

    private static String reference(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static boolean safeReference(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }
}
