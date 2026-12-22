package ro.sellfluence.db;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class SystemUsage {
    private SystemUsage() {}

    private static final Map<String, String> METRIC_COLUMNS = Map.of(
            "load1", "load_1", "ramUsedRatio", "ram_used_ratio", "diskUsedRatio", "disk_used_ratio",
            "javaRamBytes", "java_ram_bytes", "postgresRamBytes", "postgres_ram_bytes",
            "adsJsonBytes", "ads_json_bytes", "releasesBytes", "releases_bytes", "tmpBytes", "tmp_bytes",
            "supplierdbBytes", "supplierdb_bytes", "postgresDirectoryBytes", "postgres_directory_bytes"
    );

    public record Sample(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant sampledAt,
                         @Nullable Double load1, @Nullable Double ramUsedRatio, @Nullable Double diskUsedRatio,
                         @Nullable Long javaRamBytes, @Nullable Long postgresRamBytes, @Nullable Long adsJsonBytes,
                         @Nullable Long releasesBytes, @Nullable Long tmpBytes, @Nullable Long supplierdbBytes,
                         @Nullable Long postgresDirectoryBytes) {
        public Sample {
            Objects.requireNonNull(sampledAt, "sampledAt");
        }

        public boolean hasMeasurements() {
            return load1 != null || ramUsedRatio != null || diskUsedRatio != null || javaRamBytes != null
                    || postgresRamBytes != null || adsJsonBytes != null || releasesBytes != null
                    || tmpBytes != null || supplierdbBytes != null || postgresDirectoryBytes != null;
        }
    }

    public record Reading(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant sampledAt, Number value) {}

    public record Report(Map<String, Reading> latest, List<Sample> samples) {
        public Report {
            latest = Map.copyOf(latest);
            samples = List.copyOf(samples);
        }
    }

    static boolean exists(Connection db, Instant at) throws SQLException {
        try (var statement = db.prepareStatement("SELECT 1 FROM system_usage_sample WHERE hour_start = ?")) {
            statement.setObject(1, at.truncatedTo(ChronoUnit.HOURS).atOffset(ZoneOffset.UTC));
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    static boolean insert(Connection db, Sample sample) throws SQLException {
        if (!sample.hasMeasurements()) throw new IllegalArgumentException("System usage sample is empty.");
        try (var statement = db.prepareStatement("""
                INSERT INTO system_usage_sample (hour_start, sampled_at, load_1, ram_used_ratio, disk_used_ratio,
                    java_ram_bytes, postgres_ram_bytes, ads_json_bytes, releases_bytes, tmp_bytes,
                    supplierdb_bytes, postgres_directory_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (hour_start) DO NOTHING
                """)) {
            statement.setObject(1, sample.sampledAt().truncatedTo(ChronoUnit.HOURS).atOffset(ZoneOffset.UTC));
            statement.setObject(2, sample.sampledAt().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC));
            statement.setObject(3, sample.load1(), Types.DOUBLE);
            statement.setObject(4, sample.ramUsedRatio(), Types.DOUBLE);
            statement.setObject(5, sample.diskUsedRatio(), Types.DOUBLE);
            statement.setObject(6, sample.javaRamBytes(), Types.BIGINT);
            statement.setObject(7, sample.postgresRamBytes(), Types.BIGINT);
            statement.setObject(8, sample.adsJsonBytes(), Types.BIGINT);
            statement.setObject(9, sample.releasesBytes(), Types.BIGINT);
            statement.setObject(10, sample.tmpBytes(), Types.BIGINT);
            statement.setObject(11, sample.supplierdbBytes(), Types.BIGINT);
            statement.setObject(12, sample.postgresDirectoryBytes(), Types.BIGINT);
            return statement.executeUpdate() == 1;
        }
    }

    static Report read(Connection db, Instant fromInclusive, Instant toExclusive) throws SQLException {
        if (!fromInclusive.isBefore(toExclusive)) throw new IllegalArgumentException("System usage range is empty.");
        var samples = new ArrayList<Sample>();
        try (var statement = db.prepareStatement("""
                SELECT sampled_at, load_1, ram_used_ratio, disk_used_ratio, java_ram_bytes, postgres_ram_bytes,
                       ads_json_bytes, releases_bytes, tmp_bytes, supplierdb_bytes, postgres_directory_bytes
                FROM system_usage_sample WHERE sampled_at >= ? AND sampled_at < ? ORDER BY sampled_at
                """)) {
            statement.setObject(1, fromInclusive.atOffset(ZoneOffset.UTC));
            statement.setObject(2, toExclusive.atOffset(ZoneOffset.UTC));
            try (var rows = statement.executeQuery()) {
                while (rows.next()) samples.add(readSample(rows));
            }
        }

        var latest = new HashMap<String, Reading>();
        for (var metric : METRIC_COLUMNS.entrySet()) {
            // Column names come from the fixed metric list. Each lookup can read backward on the timestamp index.
            try (var statement = db.prepareStatement("""
                    SELECT sampled_at, %1$s FROM system_usage_sample
                    WHERE %1$s IS NOT NULL ORDER BY sampled_at DESC LIMIT 1
                    """.formatted(metric.getValue())); var row = statement.executeQuery()) {
                if (row.next()) latest.put(metric.getKey(), new Reading(sampleTime(row), (Number) row.getObject(2)));
            }
        }
        return new Report(latest, samples);
    }

    private static Sample readSample(ResultSet row) throws SQLException {
        return new Sample(sampleTime(row),
                row.getObject("load_1", Double.class), row.getObject("ram_used_ratio", Double.class),
                row.getObject("disk_used_ratio", Double.class), row.getObject("java_ram_bytes", Long.class),
                row.getObject("postgres_ram_bytes", Long.class), row.getObject("ads_json_bytes", Long.class),
                row.getObject("releases_bytes", Long.class), row.getObject("tmp_bytes", Long.class),
                row.getObject("supplierdb_bytes", Long.class), row.getObject("postgres_directory_bytes", Long.class));
    }

    private static Instant sampleTime(ResultSet row) throws SQLException {
        return row.getObject("sampled_at", OffsetDateTime.class).toInstant();
    }
}
