package ro.sellfluence.db;

import ro.sellfluence.db.StockCategoryReport.ForecastMarket;
import ro.sellfluence.db.StockCategoryReport.MarketLink;
import ro.sellfluence.db.StockCategoryReport.MarketProduct;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Observed market signals for an exact Miki workbook and country, within one imported revision. */
final class StockCategoryMarket {
    private StockCategoryMarket() {}

    private static final String SIGNALS = """
            WITH requested AS (
                SELECT refs.file_id, refs.country, CAST(? AS date) AS current_month
                FROM unnest(?::text[], ?::text[]) AS refs(file_id,country)
            ), pinned AS MATERIALIZED (
                SELECT r.file_id,r.country,r.current_month,min(s.id) AS sheet_id
                FROM requested r JOIN market_report_current_revision b ON b.file_id=r.file_id
                JOIN market_report_sheet s ON s.revision_id=b.id AND s.country=r.country
                GROUP BY r.file_id,r.country,r.current_month HAVING count(*)=1
            ), observed AS (
                SELECT m.sheet_id,m.month,m.units,lag(m.month,2) OVER series AS first_month,
                       sum(m.units) OVER series AS running_three_units
                FROM market_report_month m JOIN pinned p ON p.sheet_id=m.sheet_id
                WHERE m.month<p.current_month AND m.units>=0
                WINDOW series AS (PARTITION BY m.sheet_id ORDER BY m.month ROWS BETWEEN 2 PRECEDING AND CURRENT ROW)
            ), latest AS (
                SELECT p.file_id,p.country,p.sheet_id,max(o.month) AS latest_month,
                       max(o.month) FILTER (WHERE o.first_month=(o.month-interval '2 months')::date
                                           AND o.running_three_units>0) AS ranking_month
                FROM pinned p LEFT JOIN observed o ON o.sheet_id=p.sheet_id
                GROUP BY p.file_id,p.country,p.sheet_id
            ), cohort_months AS (
                SELECT l.sheet_id,c.kind,c.required_months,m.month,m.units
                FROM latest l CROSS JOIN LATERAL (VALUES
                    ('recent', 3, l.ranking_month-interval '2 months', l.ranking_month),
                    ('prior', 3, l.ranking_month-interval '14 months', l.ranking_month-interval '12 months'),
                    ('rank', CASE WHEN l.ranking_month IS NULL THEN 1 ELSE 3 END,
                        coalesce(l.ranking_month-interval '2 months',l.latest_month),
                        coalesce(l.ranking_month,l.latest_month))
                ) c(kind,required_months,start_month,end_month)
                JOIN observed m ON m.sheet_id=l.sheet_id AND m.month BETWEEN c.start_month AND c.end_month
            ), market_cohorts AS (
                SELECT sheet_id,kind,sum(units) AS units
                FROM cohort_months GROUP BY sheet_id,kind HAVING count(*)=max(required_months) AND sum(units)>0
            ), market AS (
                SELECT sheet_id,max(units) FILTER (WHERE kind='recent') AS recent,
                       max(units) FILTER (WHERE kind='prior') AS prior,
                       max(units) FILTER (WHERE kind='rank') AS rank_units
                FROM market_cohorts GROUP BY sheet_id
            ), product_cohorts AS (
                SELECT q.sheet_id,q.pnk,m.kind,sum(q.units) AS units,count(*) AS observed_months
                FROM cohort_months m JOIN market_cohorts v ON (v.sheet_id,v.kind)=(m.sheet_id,m.kind)
                JOIN market_report_product_month q ON (q.sheet_id,q.month)=(m.sheet_id,m.month)
                GROUP BY q.sheet_id,q.pnk,m.kind
            ), products AS (
                SELECT sheet_id,pnk,max(units) FILTER (WHERE kind='recent' AND observed_months=3) AS recent,
                       max(units) FILTER (WHERE kind='prior' AND observed_months=3) AS prior,
                       max(units) FILTER (WHERE kind='rank') AS rank_units
                FROM product_cohorts GROUP BY sheet_id,pnk
            ), ranked AS (
                SELECT *,CASE WHEN rank_units>0 THEN
                    (rank() OVER (PARTITION BY sheet_id ORDER BY rank_units DESC NULLS LAST))::integer END AS position
                FROM products
            )
            SELECT l.file_id,l.country,coalesce(l.ranking_month,l.latest_month) AS market_as_of,
                   m.recent,m.prior,m.rank_units,p.pnk,p.position,
                   p.recent AS recent_product,p.prior AS prior_product,p.rank_units AS ranked_product
            FROM latest l LEFT JOIN market m ON m.sheet_id=l.sheet_id
            LEFT JOIN ranked p ON p.sheet_id=l.sheet_id AND p.pnk=ANY(?::text[])
            """;

    private record Signals(BigDecimal recent, BigDecimal prior, YearMonth asOf, Map<String, MarketProduct> products) {}

    static Map<MarketLink, ForecastMarket> load(Connection db, Collection<MarketLink> links, List<String> pnks,
                                               YearMonth current) throws SQLException {
        if (links.isEmpty()) return Map.of();
        var requested = links.stream().distinct().toList();
        var files = db.createArrayOf("text", requested.stream().map(MarketLink::fileId).toArray(String[]::new));
        var countries = db.createArrayOf("text", requested.stream().map(MarketLink::country).toArray(String[]::new));
        var products = db.createArrayOf("text", pnks.toArray(String[]::new));
        var signals = new HashMap<MarketLink, Signals>();
        try (var s = db.prepareStatement(SIGNALS)) {
            s.setObject(1, current.atDay(1));
            s.setArray(2, files);
            s.setArray(3, countries);
            s.setArray(4, products);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var link = new MarketLink(r.getString("file_id"), r.getString("country"));
                    var asOf = r.getObject("market_as_of", LocalDate.class);
                    var recent = r.getBigDecimal("recent");
                    var prior = r.getBigDecimal("prior");
                    var market = signals.computeIfAbsent(link, _ -> new Signals(recent, prior,
                            asOf == null ? null : YearMonth.from(asOf), new HashMap<>()));
                    String pnk = r.getString("pnk");
                    if (pnk == null) continue;
                    var share = share(r.getBigDecimal("ranked_product"), r.getBigDecimal("rank_units"));
                    var recentShare = share(r.getBigDecimal("recent_product"), recent);
                    var priorShare = share(r.getBigDecimal("prior_product"), prior);
                    var factor = !current.minusMonths(1).equals(market.asOf()) || recentShare == null || priorShare == null ? null
                            : recentShare.divide(priorShare, MathContext.DECIMAL128);
                    Integer rank = r.getObject("position", Integer.class);
                    market.products().put(pnk, new MarketProduct(rank, share, factor));
                }
            }
        } finally {
            files.free();
            countries.free();
            products.free();
        }
        var result = new HashMap<MarketLink, ForecastMarket>();
        signals.forEach((link, value) -> result.put(link, new ForecastMarket(value.recent(), value.prior(),
                Map.copyOf(value.products()), value.asOf())));
        return Map.copyOf(result);
    }

    private static BigDecimal share(BigDecimal product, BigDecimal market) {
        if (product == null || market == null || product.signum() <= 0 || product.compareTo(market) > 0) return null;
        return product.divide(market, MathContext.DECIMAL128);
    }
}
