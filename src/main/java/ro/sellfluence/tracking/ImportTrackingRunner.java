package ro.sellfluence.tracking;

import ro.sellfluence.db.ImportTrackingTable;

import java.io.IOException;
import java.sql.SQLException;

/** Network requests are made between committed transactions; registration is recorded before the first poll. */
public final class ImportTrackingRunner {
    private static final int BATCH_SIZE = 12;

    private ImportTrackingRunner() {}

    public static void run(ImportTrackingTable table, ImportTrackingProviders providers) throws SQLException, InterruptedException {
        run(table, providers, () -> {});
    }

    public static void run(ImportTrackingTable table, ImportTrackingProviders providers, Runnable checkpoint)
            throws SQLException, InterruptedException {
        for (int i = 0; i < BATCH_SIZE; i++) {
            checkpoint.run();
            var next = table.claim();
            if (next.isEmpty()) return;
            var claim = next.get();
            var ref = claim.reference();
            try {
                if (!providers.configured(ref.provider())) {
                    table.failed(claim,"UNCONFIGURED","Integrarea cu furnizorul nu este configurată.");
                } else if (claim.externalId() == null) {
                    var registration = providers.register(ref.provider(),ref.kind(),ref.number(),ref.carrierHint());
                    table.registered(claim,registration.externalId());
                } else {
                    var snapshot = providers.refresh(ref.provider(),ref.kind(),ref.number(),claim.externalId(),ref.carrierHint());
                    table.refreshed(claim,snapshot);
                }
            } catch (ImportTrackingProviders.ProviderException e) {
                String code = e.code();
                if (accountRequiresAttention(code)) {
                    table.failed(claim,"UNCONFIGURED","Verificați accesul la contul furnizorului și creditele disponibile.");
                } else {
                    table.failed(claim,e.retryable()?"RETRY":"ERROR","Furnizorul a raportat: " + code);
                }
            } catch (IOException e) {
                // HTTP exceptions can include tokens or tracking IDs in their text.
                table.failed(claim,"RETRY","Conexiunea cu furnizorul a eșuat. Se va reîncerca automat.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            // Once a shipment is claimed, record its outcome before observing a stop.
            checkpoint.run();
        }
    }

    static boolean accountRequiresAttention(String code) {
        return switch (code) {
            case "NOT_CONFIGURED", "INVALID_CONFIGURATION", "HTTP_401", "HTTP_402", "HTTP_403",
                 "TRACK17_-18010001", "TRACK17_-18010002", "TRACK17_-18010004", "TRACK17_-18010005",
                 "TRACK17_-18019908" -> true;
            default -> false;
        };
    }
}
