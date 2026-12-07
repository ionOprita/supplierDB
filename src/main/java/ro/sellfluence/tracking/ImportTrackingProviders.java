package ro.sellfluence.tracking;

import ro.sellfluence.support.ApiKey;

import java.io.IOException;
import java.time.LocalDate;
import java.util.function.Function;

/** One registration or read per call. The caller persists the returned registration before polling. */
public class ImportTrackingProviders {
    public record Registration(String externalId) {}

    /** Ocean estimates refer to the port of discharge. Parcel estimates refer to final delivery. */
    public record Snapshot(String status, LocalDate etaFrom, LocalDate etaTo, LocalDate deliveredOn,
                           String trackingUrl, String port, boolean terminal, LocalDate lastEventOn) {
        public Snapshot(String status, LocalDate etaFrom, LocalDate etaTo, LocalDate deliveredOn,
                        String trackingUrl, String port, boolean terminal) {
            this(status, etaFrom, etaTo, deliveredOn, trackingUrl, port, terminal, deliveredOn);
        }
    }

    public static final class ProviderException extends IOException {
        private final boolean retryable;

        ProviderException(String code, boolean retryable) {
            super(code);
            this.retryable = retryable;
        }

        public String code() { return getMessage(); }
        public boolean retryable() { return retryable; }
    }

    private final Function<String, String> credentials;
    private final TrackingHttp http;

    public ImportTrackingProviders() {
        this(alias -> {
            String value = System.getenv(alias);
            return value == null || value.isBlank() ? ApiKey.getKey(alias) : value;
        }, TrackingHttp::send);
    }

    ImportTrackingProviders(Function<String, String> credentials, TrackingHttp.Transport transport) {
        this.credentials = credentials;
        this.http = new TrackingHttp(transport);
    }

    public boolean configured(String provider) {
        return token(provider) != null;
    }

    private String token(String provider) {
        String alias = switch (provider) {
            case "SHIPSGO" -> "SHIPSGO_API_TOKEN";
            case "17TRACK" -> "TRACK17_API_TOKEN";
            case null, default -> null;
        };
        if (alias == null) return null;
        try {
            String token = credentials.apply(alias);
            return token == null || token.isBlank() ? null : token.strip();
        } catch (RuntimeException e) {
            // Shared ApiKey parsing can fail on malformed entries or duplicate aliases.
            return null;
        }
    }

    private String requireToken(String provider) throws ProviderException {
        String token = token(provider);
        if (token == null) throw new ProviderException("NOT_CONFIGURED", false);
        return token;
    }

    public Registration register(String provider, String kind, String number, String carrierHint)
            throws IOException, InterruptedException {
        String token = requireToken(provider);
        return "SHIPSGO".equals(provider)
                ? new ShipsGoClient(http, token).register(kind, number, carrierHint)
                : new Track17Client(http, token).register(kind, number, carrierHint);
    }

    public Snapshot refresh(String provider, String kind, String number, String externalId, String carrierHint)
            throws IOException, InterruptedException {
        String token = requireToken(provider);
        return "SHIPSGO".equals(provider)
                ? new ShipsGoClient(http, token).refresh(kind, number, externalId)
                : new Track17Client(http, token).refresh(kind, number, externalId, carrierHint);
    }
}
