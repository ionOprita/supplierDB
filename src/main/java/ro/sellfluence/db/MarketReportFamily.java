package ro.sellfluence.db;

import org.jspecify.annotations.Nullable;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Source identity used to compare different workbooks that describe the same report. */
record MarketReportFamily(String code, String label) {
    private static final Pattern TITLE = Pattern.compile("^\\s*([0-9]+)\\s*\\.\\s*(.+?)\\s*$");
    private static final Pattern CODE = Pattern.compile("[0-9]+");
    private static final Pattern LEADING_ZEROES = Pattern.compile("^0+(?=[0-9])");
    private static final Pattern COUNTRY_PREFIX = Pattern.compile("^(?:ro|hu|bg)\\s*[-–—]\\s*");
    private static final Pattern NEW_SUFFIX = Pattern.compile("\\s*[-–—]\\s*n$");
    private static final Pattern COUNTRY_SUFFIX = Pattern.compile(
            "\\s*[-–—]\\s*(?:ro|hu|bg)(?:\\s*[-–—]\\s*(?:ro|hu|bg))*(?:[-–—\\s]+n)?$");
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");
    private static final Pattern WORD_SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");

    static @Nullable MarketReportFamily of(String fileName, String category) {
        var title = TITLE.matcher(fileName);
        if (!title.matches() || !CODE.matcher(category).matches()) return null;
        var code = LEADING_ZEROES.matcher(category).replaceFirst("");
        if (!code.equals(LEADING_ZEROES.matcher(title.group(1)).replaceFirst(""))) return null;

        var label = Normalizer.normalize(title.group(2).toLowerCase(Locale.ROOT), Normalizer.Form.NFKD).strip();
        label = ACCENTS.matcher(label).replaceAll("");
        label = COUNTRY_PREFIX.matcher(label).replaceFirst("");
        label = NEW_SUFFIX.matcher(label).replaceFirst("");
        label = COUNTRY_SUFFIX.matcher(label).replaceFirst("");
        label = WORD_SEPARATORS.matcher(label).replaceAll(" ").strip();
        if (label.isEmpty()) return null;

        // The archive uses the singular English spelling for the same category.
        if (code.equals("38") && label.equals("perii trimmer si clesti animale")) {
            label = "perii trimere si clesti animale";
        }
        return new MarketReportFamily(code, label);
    }
}
