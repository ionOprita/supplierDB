package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** Reconciles the two version 68 schemas and adds optional workbook metrics. */
public final class EmagMirrorDBVersion69 {
    private EmagMirrorDBVersion69() {}

    public static void version69(Connection db) throws SQLException {
        boolean marketReportsPresent;
        boolean profitSimulationPresent;
        try (var statement = db.createStatement(); var tables = statement.executeQuery("""
                SELECT to_regclass('market_report_revision') IS NOT NULL,
                       to_regclass('profit_calculator_simulation') IS NOT NULL
                """)) {
            tables.next();
            marketReportsPresent = tables.getBoolean(1);
            profitSimulationPresent = tables.getBoolean(2);
        }
        if (!profitSimulationPresent) EmagMirrorDBVersion68.version68(db);
        if (!marketReportsPresent) installMarketReports(db);
        executeStatement(db, """
                ALTER TABLE market_report_product
                    ADD COLUMN average_price NUMERIC,
                    ADD COLUMN units_per_order NUMERIC,
                    ADD COLUMN monthly_gmv NUMERIC;
                """);
    }

    private static void installMarketReports(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE market_report_revision (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    file_id TEXT NOT NULL, version TEXT NOT NULL, file_name TEXT NOT NULL, folder_path TEXT NOT NULL,
                    category TEXT NOT NULL CHECK (btrim(category) <> ''), is_update BOOLEAN NOT NULL,
                    modified_at TIMESTAMPTZ NOT NULL, imported_at TIMESTAMPTZ NOT NULL DEFAULT current_timestamp,
                    UNIQUE (file_id, version)
                );
                CREATE VIEW market_report_current_revision AS
                    SELECT DISTINCT ON (file_id) * FROM market_report_revision ORDER BY file_id,modified_at DESC,id DESC;
                CREATE TABLE market_report_sheet (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    revision_id BIGINT NOT NULL REFERENCES market_report_revision,
                    source_sheet_id INT NOT NULL, title TEXT NOT NULL, country TEXT NOT NULL,
                    warnings TEXT[] NOT NULL, UNIQUE(revision_id,source_sheet_id)
                );
                CREATE TABLE market_report_month (
                    sheet_id BIGINT NOT NULL REFERENCES market_report_sheet, month DATE NOT NULL,
                    units BIGINT, source_cell TEXT,
                    CHECK (EXTRACT(DAY FROM month)=1), CHECK ((units IS NULL)=(source_cell IS NULL)),
                    PRIMARY KEY(sheet_id,month)
                );
                CREATE TABLE market_report_product (
                    sheet_id BIGINT NOT NULL REFERENCES market_report_sheet, pnk TEXT NOT NULL,
                    name TEXT, link TEXT, source_row INT NOT NULL, PRIMARY KEY(sheet_id,pnk)
                );
                CREATE TABLE market_report_product_month (
                    sheet_id BIGINT NOT NULL, month DATE NOT NULL, pnk TEXT NOT NULL,
                    units BIGINT NOT NULL, source_cell TEXT NOT NULL,
                    PRIMARY KEY(sheet_id,month,pnk),
                    FOREIGN KEY(sheet_id,pnk) REFERENCES market_report_product,
                    FOREIGN KEY(sheet_id,month) REFERENCES market_report_month
                );
                CREATE VIEW market_report_selected_month AS
                    SELECT DISTINCT ON (r.category,s.country,m.month)
                        r.category,s.country,m.month,m.units,m.source_cell,s.id AS sheet_id,r.id AS revision_id
                    FROM market_report_current_revision r JOIN market_report_sheet s ON s.revision_id=r.id
                    JOIN market_report_month m ON m.sheet_id=s.id
                    ORDER BY r.category,s.country,m.month,(m.units IS NOT NULL) DESC,r.is_update DESC,
                        r.modified_at DESC,r.file_id,s.source_sheet_id;
                CREATE VIEW market_category_month AS
                    SELECT m.*, CASE WHEN p.units>0 THEN m.units-p.units END AS mom_units,
                        CASE WHEN p.units>0 THEN (m.units-p.units)::numeric/p.units END AS mom_growth
                    FROM market_report_selected_month m LEFT JOIN market_report_selected_month p
                      ON (m.category,m.country)=(p.category,p.country)
                     AND p.month=(m.month-interval '1 month')::date;
                CREATE VIEW market_product_month AS
                    WITH selected AS (
                        SELECT m.category,m.country,m.month,q.pnk,d.name,d.link,q.units,q.source_cell,m.sheet_id,m.revision_id
                        FROM market_report_selected_month m
                        JOIN market_report_product_month q ON (q.sheet_id,q.month)=(m.sheet_id,m.month)
                        JOIN market_report_product d ON (d.sheet_id,d.pnk)=(q.sheet_id,q.pnk)
                    )
                    SELECT s.*, CASE WHEN prev_month=(month-interval '1 month')::date AND prev_units>0
                                    THEN units-prev_units END AS mom_units,
                        CASE WHEN prev_month=(month-interval '1 month')::date AND prev_units>0
                                    THEN (units-prev_units)::numeric/prev_units END AS mom_growth
                    FROM (SELECT selected.*, lag(units) OVER series AS prev_units,
                                      lag(month) OVER series AS prev_month
                          FROM selected WINDOW series AS (PARTITION BY category,country,pnk ORDER BY month)) s;
                CREATE VIEW market_report_month_audit AS
                    SELECT m.sheet_id,m.month,m.units AS reported_units, sum(q.units) AS product_units,
                        m.units-sum(q.units) AS difference, count(q.pnk) AS product_count
                    FROM market_report_month m LEFT JOIN market_report_product_month q
                      ON (q.sheet_id,q.month)=(m.sheet_id,m.month) GROUP BY m.sheet_id,m.month;
                CREATE VIEW market_report_overlap AS
                    SELECT m.category,m.country,m.month,m.units AS selected_units,other_month.units AS other_units,
                        chosen.file_id AS selected_file,chosen_sheet.source_sheet_id AS selected_tab,
                        m.source_cell AS selected_cell,other.file_id AS other_file,
                        other_sheet.source_sheet_id AS other_tab,other_month.source_cell AS other_cell
                    FROM market_report_selected_month m JOIN market_report_revision chosen ON chosen.id=m.revision_id
                    JOIN market_report_sheet chosen_sheet ON chosen_sheet.id=m.sheet_id
                    JOIN market_report_current_revision other ON other.category=m.category
                    JOIN market_report_sheet other_sheet ON other_sheet.revision_id=other.id
                        AND other_sheet.country=m.country AND other_sheet.id<>m.sheet_id
                    JOIN market_report_month other_month ON other_month.sheet_id=other_sheet.id
                        AND other_month.month=m.month AND other_month.units<>m.units;
                """);
    }
}
