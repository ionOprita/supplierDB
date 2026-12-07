package ro.sellfluence.tracking;

import com.google.gson.JsonObject;
import ro.sellfluence.tracking.ImportTrackingProviders.ProviderException;
import ro.sellfluence.tracking.ImportTrackingProviders.Registration;
import ro.sellfluence.tracking.ImportTrackingProviders.Snapshot;

import java.io.IOException;
import java.net.URI;
import java.time.LocalDate;
import java.util.Set;

import static ro.sellfluence.tracking.TrackingHttp.*;

/** ShipsGo v2 contract: https://api.shipsgo.com/docs/v2/specs/openapi.json */
final class ShipsGoClient {
    private static final String SHIPMENTS = "https://api.shipsgo.com/v2/ocean/shipments";
    private static final String HEADER = "X-Shipsgo-User-Token";
    private static final Set<String> STATUSES = Set.of("NEW", "INPROGRESS", "BOOKED", "LOADED", "SAILING",
            "ARRIVED", "DISCHARGED", "UNTRACKED");
    private final TrackingHttp http;
    private final String token;

    ShipsGoClient(TrackingHttp http, String token) {
        this.http = http;
        this.token = token;
    }

    private static String referenceField(String kind, String number) throws ProviderException {
        if (number != null) {
            if ("CONTAINER".equals(kind) && number.matches("[A-Z]{4}[0-9]{7}")) return "container_number";
            if (("MBL".equals(kind) || "BOOKING".equals(kind)) && number.matches("[A-Za-z0-9/-]{1,128}"))
                return "booking_number";
        }
        throw new ProviderException("INVALID_OCEAN_REFERENCE", false);
    }

    Registration register(String kind, String number, String carrier) throws IOException, InterruptedException {
        String key = referenceField(kind, number);
        var payload = new JsonObject();
        payload.addProperty(key, number);
        if (carrier != null && !carrier.isBlank()) {
            if (!carrier.matches("(SG_)?[A-Z0-9]{4}")) throw new ProviderException("INVALID_SCAC", false);
            payload.addProperty("carrier", carrier);
        }
        // ShipsGo serializes creation per account and deduplicates this exact reference at no extra charge.
        // Never introduce a per-attempt reference here.
        var response = http.exchange(URI.create(SHIPMENTS), HEADER, token, payload);
        boolean duplicate = response.status() == 409;
        if (!duplicate) requireSuccess(response);
        var result = parse(response);
        if (duplicate && !"ALREADY_EXISTS".equals(field(result, "message"))) throw invalidResponse();
        var shipment = object(result, "shipment");
        String id = field(shipment, "id");
        if (!validId(id) || !number.equalsIgnoreCase(field(shipment, key))) throw invalidResponse();
        return new Registration(id);
    }

    Snapshot refresh(String kind, String number, String id) throws IOException, InterruptedException {
        String key = referenceField(kind, number);
        if (!validId(id)) throw new ProviderException("INVALID_SHIPMENT_ID", false);
        var response = http.exchange(URI.create(SHIPMENTS + "/" + id), HEADER, token, null);
        requireSuccess(response);
        var shipment = object(parse(response), "shipment");
        if (!id.equals(field(shipment, "id")) || !number.equalsIgnoreCase(field(shipment, key))) throw invalidResponse();
        String status = field(shipment, "status");
        if (status == null || !STATUSES.contains(status)) throw invalidResponse();
        var discharge = object(object(shipment, "route"), "port_of_discharge");
        String port = field(object(discharge, "location"), "name");
        if (port != null && (port.length() > 200 || port.chars().anyMatch(Character::isISOControl))) throw invalidResponse();
        boolean terminal = "DISCHARGED".equals(status) || "UNTRACKED".equals(status);
        var estimate = terminal ? null : date(field(discharge, "date_of_discharge_predicted"));
        if (!terminal && estimate == null) estimate = date(field(discharge, "date_of_discharge"));

        String map = field(object(shipment, "tokens"), "map");
        String url = null;
        if (map != null && map.matches("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            url = "https://map.shipsgo.com/ocean/shipments/" + id + "?token=" + map;
        }
        LocalDate event = "DISCHARGED".equals(status) ? actualDischarge(shipment, kind, number,
                field(object(discharge, "location"), "code")) : null;
        return new Snapshot(status, estimate, estimate, null, url, port, terminal, event);
    }

    // ShipsGo labels the route-level discharge date as expected. Actual movements distinguish
    // a final discharge from a planned port call or a transshipment discharge.
    private static LocalDate actualDischarge(JsonObject shipment, String kind, String number, String portCode)
            throws ProviderException {
        if (portCode == null || portCode.isBlank()) return null;
        LocalDate latest = null;
        for (var entry : optionalArray(shipment, "containers")) {
            if (!entry.isJsonObject()) throw invalidResponse();
            var container = entry.getAsJsonObject();
            if ("CONTAINER".equals(kind) && !number.equalsIgnoreCase(field(container, "number"))) continue;
            for (var item : optionalArray(container, "movements")) {
                if (!item.isJsonObject()) throw invalidResponse();
                var movement = item.getAsJsonObject();
                if (!"ACT".equals(field(movement, "status")) || !"DISC".equals(field(movement, "event"))
                        || !portCode.equals(field(object(movement, "location"), "code"))) continue;
                var day = date(field(movement, "timestamp"));
                if (day != null && (latest == null || day.isAfter(latest))) latest = day;
            }
        }
        return latest;
    }

    private static boolean validId(String id) { return id != null && id.matches("[1-9][0-9]{0,18}"); }
}
