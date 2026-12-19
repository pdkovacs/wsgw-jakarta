package io.github.pdkovacs.wsgw.e2e.driver;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Parses duration request parameters, in either the Go style ({@code 5m}, {@code 1h30m}, {@code 1.5s}, {@code 250ms};
 * what the old Go client took) or ISO-8601 ({@code PT5M}).
 */
final class DurationParam {

    private static final Pattern GO_STYLE = Pattern.compile("(?:\\d+(?:\\.\\d+)?(?:ms|h|m|s))+");
    private static final Pattern GO_PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|h|m|s)");

    private DurationParam() {
    }

    /** @throws IllegalArgumentException if {@code value} is in neither format */
    static Duration parse(String value) {
        if (GO_STYLE.matcher(value).matches()) {
            long nanos = 0;
            var parts = GO_PART.matcher(value);
            while (parts.find()) {
                long unitNanos = switch (parts.group(2)) {
                    case "h" -> 3_600_000_000_000L;
                    case "m" -> 60_000_000_000L;
                    case "s" -> 1_000_000_000L;
                    default -> 1_000_000L; // ms
                };
                nanos += new BigDecimal(parts.group(1)).multiply(BigDecimal.valueOf(unitNanos)).longValue();
            }
            return Duration.ofNanos(nanos);
        }
        try {
            return Duration.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Not a duration: " + value, e);
        }
    }
}
