package ro.sellfluence.app;

import com.google.gson.Gson;
import ro.sellfluence.googleapi.StockCategorySheetReader;
import ro.sellfluence.googleapi.StockCategorySheetReader.Capture;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Export a private Google Sheets snapshot for ImportStockCategoriesFromSnapshot. */
public final class ExportStockCategoriesFromSheets {
    private ExportStockCategoriesFromSheets() {}

    public static void main(String[] args) throws Exception {
        String group = null;
        Path output = null;
        for (String arg : args) {
            if (group == null && arg.matches("--group=[A-Z]")) group = arg.substring(8);
            else if (output == null && arg.startsWith("--output=") && !arg.substring(9).isBlank())
                output = Path.of(arg.substring(9));
            else throw usage();
        }
        if (group == null || output == null) throw usage();
        var capture = StockCategorySheetReader.read(group, LocalDate.now(ZoneId.of("Europe/Bucharest")));
        save(output, capture);
        System.out.printf("%s. Stocuri: %d category tabs saved to %s%n", group, capture.categories().size(), output);
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("ExportStockCategoriesFromSheets --group=S --output=/path/S-categories.json");
    }

    static void save(Path output, Capture capture) throws java.io.IOException {
        if (Files.exists(output)) {
            var previous = ImportStockCategoriesFromSnapshot.readSnapshot(output);
            if (!previous.group().equals(capture.group()) || !previous.spreadsheetId().equals(capture.spreadsheetId()))
                throw new IllegalArgumentException("Existing snapshot belongs to a different group or Google workbook: " + output);
        }
        var temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".category-", ".json");
        try {
            try (var writer = Files.newBufferedWriter(temp)) { new Gson().toJson(capture, writer); }
            ImportStockCategoriesFromSnapshot.readSnapshot(temp);
            Files.move(temp, output, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
