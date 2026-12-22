package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion70 {
    private EmagMirrorDBVersion70() {}

    public static void version70(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE system_usage_sample (
                    hour_start TIMESTAMPTZ PRIMARY KEY,
                    sampled_at TIMESTAMPTZ NOT NULL,
                    load_1 DOUBLE PRECISION CHECK (load_1 >= 0 AND load_1 < 'Infinity'::double precision),
                    ram_used_ratio DOUBLE PRECISION CHECK (ram_used_ratio BETWEEN 0 AND 1),
                    disk_used_ratio DOUBLE PRECISION CHECK (disk_used_ratio BETWEEN 0 AND 1),
                    java_ram_bytes BIGINT CHECK (java_ram_bytes >= 0),
                    postgres_ram_bytes BIGINT CHECK (postgres_ram_bytes >= 0),
                    ads_json_bytes BIGINT CHECK (ads_json_bytes >= 0),
                    releases_bytes BIGINT CHECK (releases_bytes >= 0),
                    tmp_bytes BIGINT CHECK (tmp_bytes >= 0),
                    supplierdb_bytes BIGINT CHECK (supplierdb_bytes >= 0),
                    postgres_directory_bytes BIGINT CHECK (postgres_directory_bytes >= 0),
                    CHECK (hour_start = date_trunc('hour', sampled_at, 'UTC')),
                    CHECK (num_nonnulls(load_1, ram_used_ratio, disk_used_ratio, java_ram_bytes,
                          postgres_ram_bytes, ads_json_bytes, releases_bytes, tmp_bytes,
                          supplierdb_bytes, postgres_directory_bytes) > 0)
                );
                CREATE INDEX system_usage_sample_sampled_at_idx ON system_usage_sample (sampled_at);
                """);
    }
}
