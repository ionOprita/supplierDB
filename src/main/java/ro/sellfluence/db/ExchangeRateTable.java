package ro.sellfluence.db;

import ch.claudio.db.DB;
import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** Stores BNR rates as Romanian lei per unit of the quoted currency. */
public final class ExchangeRateTable {
    private final DB db;

    ExchangeRateTable(DB db) {
        this.db = db;
    }

    public record Rate(LocalDate date, String currency, BigDecimal rate) {}

    /** Saves the whole batch in one transaction and retains previously captured dates. */
    public void upsertRates(List<Rate> rates) throws SQLException {
        db.writeTX(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO exchange_rate (date, currency, rate) VALUES (?, ?, ?)
                    ON CONFLICT (currency, date) DO UPDATE SET rate = EXCLUDED.rate
                    WHERE exchange_rate.rate <> EXCLUDED.rate
                    """)) {
                for (var rate : rates) {
                    statement.setObject(1, rate.date());
                    statement.setString(2, rate.currency().toUpperCase(Locale.ROOT));
                    statement.setBigDecimal(3, rate.rate());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            return true;
        });
    }

    /** Converts to RON using the latest rate, or returns empty if no rate is available. */
    public Optional<BigDecimal> convertToRon(BigDecimal amount, String currency) throws SQLException {
        return convert(amount, currency, null, true);
    }

    /** Converts to RON using the latest rate on or before the requested date. */
    public Optional<BigDecimal> convertToRon(BigDecimal amount, String currency, LocalDate throughDate)
            throws SQLException {
        return convert(amount, currency, Objects.requireNonNull(throughDate), true);
    }

    /** Converts from RON using the latest rate, or returns empty if no rate is available. */
    public Optional<BigDecimal> convertFromRon(BigDecimal amount, String currency) throws SQLException {
        return convert(amount, currency, null, false);
    }

    /** Converts from RON using the latest rate on or before the requested date. */
    public Optional<BigDecimal> convertFromRon(BigDecimal amount, String currency, LocalDate throughDate)
            throws SQLException {
        return convert(amount, currency, Objects.requireNonNull(throughDate), false);
    }

    private Optional<BigDecimal> convert(BigDecimal amount, String currency, @Nullable LocalDate throughDate,
                                         boolean toRon) throws SQLException {
        Objects.requireNonNull(amount);
        String code = currency.toUpperCase(Locale.ROOT);
        if (code.equals("RON")) return Optional.of(amount);
        return db.readTX(connection -> findRate(connection, code, throughDate))
                .map(rate -> toRon ? amount.multiply(rate) : amount.divide(rate, MathContext.DECIMAL128));
    }

    private static Optional<BigDecimal> findRate(Connection connection, String currency, @Nullable LocalDate throughDate)
            throws SQLException {
        String dateCondition = throughDate == null ? "" : "AND date <= ?";
        try (var statement = connection.prepareStatement("""
                SELECT rate FROM exchange_rate
                WHERE currency = ? %s
                ORDER BY date DESC
                LIMIT 1
                """.formatted(dateCondition))) {
            statement.setString(1, currency);
            if (throughDate != null) statement.setObject(2, throughDate);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(rows.getBigDecimal(1)) : Optional.empty();
            }
        }
    }
}
