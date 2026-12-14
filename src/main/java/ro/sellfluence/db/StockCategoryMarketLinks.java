package ro.sellfluence.db;

import org.jspecify.annotations.Nullable;
import ro.sellfluence.db.StockCategoryReport.MarketLink;

import java.util.Map;

/** Verified source links from the stock workbooks' category-summary IMPORTRANGEs. */
public final class StockCategoryMarketLinks {
    private StockCategoryMarketLinks() {}

    private static final String S_BOOK = "1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng";
    private static final String K_BOOK = "1tu6Nxet4U-Rbf4ycZxXYrnF1pNjQDg1Zu2TVXjz8OlI";
    private static final String Z_BOOK = "1T88Bm926sXL0yRDm5hgrClWVeCYTWt-a_X9BB4rdSb4";
    private record CategoryKey(String stockWorkbook, int sourceTab, String title) {}

    // The audited stock formulas select the first `Est. Categorie` row for each title, which is RO.
    // Key by workbook, numeric sheet ID and title so another workbook or a repurposed tab cannot inherit a link.
    private static final Map<CategoryKey, MarketLink> VERIFIED = Map.ofEntries(
            Map.entry(new CategoryKey(S_BOOK, 2004844448, "Epilators"),
                    new MarketLink("1jTOeusbL4w4Y4oH_xvJzjDowZur_sQkRSxCChE_uTBA", "RO")),
            Map.entry(new CategoryKey(S_BOOK, 738816649, "Trimmers"),
                    new MarketLink("1h1j3HvdbPg5w2dhJ9IsLN1mrPKJO35apV6E8rEMYGZs", "RO")),
            Map.entry(new CategoryKey(S_BOOK, 150572697, "Chain saws"),
                    new MarketLink("1rFMDd5RGyToWCKlZ7xju41qAyELu6zLWLYoRaj5yB1E", "RO")),
            Map.entry(new CategoryKey(S_BOOK, 1275205919, "Electric generators"),
                    new MarketLink("11naqFh6cVrBfzIgf_HacI_6XTmbq3fThX7A-F9bNCMg", "RO")),
            Map.entry(new CategoryKey(S_BOOK, 2102387792, "Drills and Screwdriver"),
                    new MarketLink("1UOgJtQPQN6oVloFwvWwwyCxxIZmfBUNCNoqdA0PXZ6c", "RO")),
            Map.entry(new CategoryKey(S_BOOK, 730414227, "Children rugs"),
                    new MarketLink("1bLTcVYdhTxo2-Bw1DjIks0_5iL0Ggce0ZsTNCXi-rZY", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 2004844448, "Smartwatch"),
                    new MarketLink("17_JS1QXzerwR0ZUoQaQP86hi7srgo7CauWtC3rF2eug", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 738816649, "Wireless Headphones"),
                    new MarketLink("1XTE9xM44BQqkTBBEjjmPQ-Ot5pzJGxzy11HA7XD79cU", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 123743175, "Surveillance cameras"),
                    new MarketLink("1RtJFKiE-2jZgD09ccQVicX_bQTyPkQ1qbe0Xar6xZt8", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 150572697, "Car camera DVR"),
                    new MarketLink("19M6aR3qu4eAlhthw3Y0CKmKoOl0X037CvjqvZ5xHIkA", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 61936373, "Auto Electronics & Accessories"),
                    new MarketLink("1tuxW-WHoY-h3fB_cec1HnFNlaiK36q0_kGlG62Vtxh8", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 1275205919, "Vacuum cleaners"),
                    new MarketLink("1mh86fq-5J_167XuV1LHB3ZZdep6WGbQmG2EroTtRN8I", "RO")),
            Map.entry(new CategoryKey(K_BOOK, 730414227, "Money counting machines"),
                    new MarketLink("1eoiw0NVyOBXbGn3KgcUavz3KPII9sBCj1r9EJXP4ZR0", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 2004844448, "Electric doorbells"),
                    new MarketLink("1eJ3VNdQLvGZHdq2S2UTkcbuqFDyu8UA3yRLfrhPhw_Y", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 738816649, "Wireless Headphones"),
                    new MarketLink("1XTE9xM44BQqkTBBEjjmPQ-Ot5pzJGxzy11HA7XD79cU", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 123743175, "Tablet keyboards"),
                    new MarketLink("1fTKyW_clk05BFOKsZybvxaI6A2bfHTPgzIGoNrFvyXU", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 150572697, "Electric toothbrush and irrigator accessories"),
                    new MarketLink("1B1pUtY7GJ-GF1bf6MQzMU7GVwn5Gsw44UkKo7KLMjzc", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 61936373, "Oral irrigators"),
                    new MarketLink("19wr1kD7TzzL5ueEmGwzbpfWmMShLmVz-bTs20t4THCw", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 1275205919, "Money counting machines"),
                    new MarketLink("1eoiw0NVyOBXbGn3KgcUavz3KPII9sBCj1r9EJXP4ZR0", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 2102387792, "Pet brushes, trimmers and pliers"),
                    new MarketLink("1LUmZXUsjx5tdQRPjasP7OVS-XnAXI0mC9wJsW-TtWxY", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 730414227, "Electrical toothbrushes"),
                    new MarketLink("1Vc_iS_zOjg5nzTcFJEG4LVfbHlst6T3-WdTkIfxT3Ko", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 706643801, "Other Tablet accessories"),
                    new MarketLink("1J-RD8nT9vWwLeFxl4EGH-TEpCOvI6cfdohNbIcTamuA", "RO")),
            Map.entry(new CategoryKey(Z_BOOK, 2052626399, "Smartwatch"),
                    new MarketLink("17_JS1QXzerwR0ZUoQaQP86hi7srgo7CauWtC3rF2eug", "RO"))
    );

    public static @Nullable MarketLink verified(@Nullable String stockWorkbook, int sourceTab, String title) {
        return VERIFIED.get(new CategoryKey(stockWorkbook, sourceTab, title));
    }
}
