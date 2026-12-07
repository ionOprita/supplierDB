package ro.sellfluence.tracking;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import ro.sellfluence.tracking.ImportTrackingProviders.ProviderException;
import ro.sellfluence.tracking.ImportTrackingProviders.Registration;
import ro.sellfluence.tracking.ImportTrackingProviders.Snapshot;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static ro.sellfluence.tracking.TrackingHttp.*;

/** Carrier codes and v2.4 status definitions: https://api.17track.net/en/doc */
final class Track17Client {
    private static final String API = "https://api.17track.net/track/v2.4/";
    private static final Set<String> STATUSES = Set.of("NotFound", "InfoReceived", "InTransit", "Expired",
            "AvailableForPickup", "OutForDelivery", "DeliveryFailure", "Delivered", "Exception");
    private static final String AUTO = "AUTO";
    private final TrackingHttp http;
    private final String token;

    Track17Client(TrackingHttp http, String token) {
        this.http = http;
        this.token = token;
    }

    private static void validate(String kind, String number) throws ProviderException {
        if (!"AWB".equals(kind) || number == null || !number.matches("[A-Za-z0-9-]{5,50}"))
            throw new ProviderException("INVALID_PARCEL_REFERENCE", false);
    }

    private static String carrierCode(String hint) throws ProviderException {
        // The resolver only knows the DHL group. Let 17TRACK identify the actual DHL service.
        return switch (hint) {
            case null -> null;
            case "", "DHL" -> null;
            case "UPS" -> "100002";
            case "FEDEX" -> "100003";
            case "GLS" -> "100005";
            default -> {
                if (!validCarrier(hint)) throw new ProviderException("INVALID_CARRIER", false);
                yield hint;
            }
        };
    }

    private static boolean validCarrier(String carrier) {
        return carrier != null && carrier.matches("[1-9][0-9]{0,8}");
    }

    Registration register(String kind, String number, String hint) throws IOException, InterruptedException {
        validate(kind, number);
        String carrier = carrierCode(hint);
        var row = request("register", number, carrier);
        String resolved = field(row, "carrier");
        if (validCarrier(resolved)) return new Registration(resolved);
        // A duplicate rejection need not echo the carrier. gettrackinfo without a carrier must return
        // one unambiguous registration before any delivery evidence is accepted.
        return new Registration(carrier == null ? AUTO : carrier);
    }

    Snapshot refresh(String kind, String number, String externalId, String hint) throws IOException, InterruptedException {
        validate(kind, number);
        String carrier = AUTO.equals(externalId) ? carrierCode(hint) : externalId;
        if (!AUTO.equals(externalId) && !validCarrier(carrier)) throw new ProviderException("INVALID_CARRIER_ID", false);
        var row = request("gettrackinfo", number, carrier);
        if (!validCarrier(field(row, "carrier"))) throw invalidResponse();
        var info = object(row, "track_info");
        if (info == null) throw new ProviderException("AWAITING_TRACKING", true);
        var latestStatus = object(info, "latest_status");
        String status = field(latestStatus, "status");
        if (status == null || !STATUSES.contains(status)) throw invalidResponse();
        String subStatus = field(latestStatus, "sub_status");
        var latest = object(info, "latest_event");
        var milestones = optionalArray(info, "milestone");
        var history = carrierHistory(info);
        boolean returned = "Exception_Returned".equals(subStatus) || "Exception_Returned".equals(field(latest, "sub_status"))
                || milestoneDate(milestones, "Returned") != null || history.returned();
        boolean returning = "Exception_Returning".equals(subStatus) || "Exception_Returning".equals(field(latest, "sub_status"))
                || milestoneDate(milestones, "Returning") != null || history.returning();
        LocalDate deliveredOn = null;
        String latestStage = field(latest, "stage");
        String latestSub = field(latest, "sub_status");
        boolean consistentEvent = (latestStage == null || "Delivered".equals(latestStage))
                && (latestSub == null || "Delivered_Other".equals(latestSub));
        if ("Delivered".equals(status) && !returned && !returning && consistentEvent
                && (subStatus == null || "Delivered_Other".equals(subStatus))) {
            deliveredOn = milestoneDate(milestones, "Delivered");
            if (deliveredOn == null && ("Delivered".equals(latestStage) || "Delivered_Other".equals(latestSub)))
                deliveredOn = eventDate(latest);
            if (deliveredOn == null) deliveredOn = history.deliveryDate();
        }
        var estimate = object(object(info, "time_metrics"), "estimated_delivery_date");
        LocalDate from = date(field(estimate, "from"));
        LocalDate to = date(field(estimate, "to"));
        if (from != null && to != null && to.isBefore(from)) throw invalidResponse();
        boolean terminal = returned || deliveredOn != null || "Expired".equals(status);
        if (returned) status = "Exception_Returned";
        else if (returning) status = "Exception_Returning";
        String url = "https://t.17track.net/?nums=" + URLEncoder.encode(number, StandardCharsets.UTF_8)
                + "&fc=" + field(row, "carrier");
        LocalDate lastEvent = deliveredOn != null ? deliveredOn : eventDate(latest);
        if (lastEvent == null && (returning || returned)) lastEvent = milestoneDate(milestones, returned ? "Returned" : "Returning");
        return new Snapshot(status, from, to, deliveredOn, url, null, terminal, lastEvent);
    }

    /** A dated Delivered milestone specifically denotes signature by the recipient in the carrier API. */
    private static LocalDate milestoneDate(JsonArray milestones, String stage) throws ProviderException {
        for (var entry : milestones) {
            if (!entry.isJsonObject()) throw invalidResponse();
            var milestone = entry.getAsJsonObject();
            if (stage.equals(field(milestone, "key_stage"))) {
                LocalDate date = eventDate(milestone);
                if (date != null) return date;
            }
        }
        return null;
    }

    private static LocalDate eventDate(JsonObject event) throws ProviderException {
        LocalDate local = date(field(event, "time_iso"));
        if (local == null) local = date(field(object(event, "time_raw"), "date"));
        return local == null ? date(field(event, "time_utc")) : local;
    }

    private record History(LocalDate deliveryDate, boolean returning, boolean returned) {}

    private static History carrierHistory(JsonObject info) throws ProviderException {
        Set<LocalDate> deliveryDates = new HashSet<>();
        boolean returning = false;
        boolean returned = false;
        for (var provider : optionalArray(object(info, "tracking"), "providers")) {
            if (!provider.isJsonObject()) throw invalidResponse();
            for (var element : optionalArray(provider.getAsJsonObject(), "events")) {
                if (!element.isJsonObject()) throw invalidResponse();
                var event = element.getAsJsonObject();
                String sub = field(event, "sub_status");
                if ("Exception_Returned".equals(sub)) returned = true;
                if ("Exception_Returning".equals(sub)) returning = true;
                if ("Delivered_Other".equals(sub)) {
                    LocalDate day = eventDate(event);
                    if (day != null) deliveryDates.add(day);
                }
            }
        }
        // Different delivery days from different legs require a dated final milestone or latest event.
        return new History(deliveryDates.size() == 1 ? deliveryDates.iterator().next() : null, returning, returned);
    }

    private JsonObject request(String method, String number, String carrier) throws IOException, InterruptedException {
        var item = new JsonObject();
        item.addProperty("number", number);
        if (carrier != null) item.addProperty("carrier", Integer.parseInt(carrier));
        var payload = new JsonArray();
        payload.add(item);
        var response = http.exchange(URI.create(API + method), "17token", token, payload);
        requireSuccess(response);
        var root = parse(response);
        var data = object(root, "data");
        var errors = optionalArray(data, "errors");
        if (!errors.isEmpty()) {
            var error = errors.get(0);
            if (!error.isJsonObject()) throw invalidResponse();
            throw rejection(errorCode(error.getAsJsonObject()));
        }
        int topCode = errorCode(root);
        if (topCode != 0) throw rejection(topCode);
        var accepted = array(data, "accepted");
        var rejected = array(data, "rejected");
        if (accepted.isEmpty() && rejected.isEmpty()) throw invalidResponse();
        if (accepted.size() + rejected.size() > 1) throw new ProviderException("AMBIGUOUS_RESPONSE", false);
        var entry = accepted.isEmpty() ? rejected.get(0) : accepted.get(0);
        if (!entry.isJsonObject()) throw invalidResponse();
        var row = entry.getAsJsonObject();
        if (!number.equalsIgnoreCase(field(row, "number"))) throw invalidResponse();
        String resolved = field(row, "carrier");
        if (resolved != null && !"0".equals(resolved) && !validCarrier(resolved)) throw invalidResponse();
        if (carrier != null && validCarrier(resolved) && !carrier.equals(resolved))
            throw new ProviderException("CARRIER_MISMATCH", false);
        if (!rejected.isEmpty()) {
            int code = errorCode(object(row, "error"));
            if (code != -18019901 || !"register".equals(method)) throw rejection(code);
        }
        return row;
    }

    private static int errorCode(JsonObject row) throws ProviderException {
        try {
            return Integer.parseInt(field(row, "code"));
        } catch (NumberFormatException e) {
            throw invalidResponse();
        }
    }

    private static ProviderException rejection(int code) {
        boolean retry = switch (code) {
            case 429, 500, 503, -18010003, -18019907, -18019909, -18019911, -18019808 -> true;
            default -> false;
        };
        return new ProviderException("TRACK17_" + code, retry);
    }
}
