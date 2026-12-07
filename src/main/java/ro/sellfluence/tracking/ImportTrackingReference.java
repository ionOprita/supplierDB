package ro.sellfluence.tracking;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Identifies the single shipment an employee explicitly selected for provider tracking. */
public record ImportTrackingReference(String provider, String kind, String number, String carrierHint) {
    private static final Pattern CONTAINER = Pattern.compile("([A-Z]{3}[UJZ])[ -]?(\\d{6})[ -]?(\\d)");
    private static final Pattern UPS = Pattern.compile("1Z[A-Z0-9]{16}");
    private static final Pattern NUMBER = Pattern.compile("(?=.*[0-9])(?=.{5,50}$)[A-Z0-9]+(?:-[A-Z0-9]+)*");
    private static final Pattern OCEAN_NUMBER = Pattern.compile("(?=.*[0-9])(?=.{4,50}$)[A-Z0-9]+(?:[/-][A-Z0-9]+)*");
    private static final Pattern HOUSE = Pattern.compile("^(?:H[ ./-]*B[ ./-]*L|HOUSE[ ./-]*(?:B[ ./-]*L|BILL)).*");
    private static final Pattern VOYAGE = Pattern.compile("^(?:VESSEL|VOYAGE|VOIAJ|NAVA|NAVĂ)(?:[^A-Z].*|$)");
    private static final Pattern CARRIER = Pattern.compile("\\b(DHL|FEDEX|FEDERAL EXPRESS|GLS|UPS)\\b");
    private static final Pattern SHIPPING_LINE = Pattern.compile("(?:SG_)?[A-Z0-9]{4}");

    public static boolean enrolled(Map<String,String> fields) {
        return "true".equals(fields.get("trackingPilot"));
    }

    public static ImportTrackingReference from(Map<String,String> fields) {
        String number = upper(fields, "tracking");
        if (number.isEmpty()) throw new IllegalArgumentException("Completează numărul de urmărire pentru pilot.");
        if (HOUSE.matcher(number).matches())
            throw new IllegalArgumentException("Pentru un House B/L, cere expeditorului numărul containerului, Master B/L sau bookingul liniei maritime.");
        if (VOYAGE.matcher(number).matches())
            throw new IllegalArgumentException("Pentru acest transport, cere numărul containerului, Master B/L sau bookingul liniei maritime.");

        String kind = upper(fields, "trackingType");
        var container = CONTAINER.matcher(number);
        var parcelCarrier = CARRIER.matcher(upper(fields, "carrier"));
        String carrier = parcelCarrier.find() ? parcelCarrier.group() : "";
        if ("FEDERAL EXPRESS".equals(carrier)) carrier = "FEDEX";
        if (UPS.matcher(number).matches()) carrier = "UPS";
        if (kind.isEmpty()) {
            if (container.matches()) kind = "CONTAINER";
            else if (!carrier.isEmpty()) kind = "AWB";
            else throw new IllegalArgumentException("Alege tipul numărului de urmărire pentru pilot.");
        }
        if ("CONTAINER".equals(kind)) {
            if (!container.matches()) throw invalidContainer();
            number = container.group(1) + container.group(2) + container.group(3);
            if (!validCheckDigit(number)) throw invalidContainer();
        } else if (container.matches()) {
            throw new IllegalArgumentException("Acest număr are formatul unui container. Verifică tipul ales pentru pilot.");
        } else if (!("AWB".equals(kind) ? NUMBER : OCEAN_NUMBER).matcher(number).matches()) {
            throw new IllegalArgumentException("Introdu un singur număr de urmărire, fără denumirea navei sau numărul voiajului.");
        }
        if ("AWB".equals(kind)) return new ImportTrackingReference("17TRACK", kind, number, carrier);
        if (!"CONTAINER".equals(kind) && !"MBL".equals(kind) && !"BOOKING".equals(kind))
            throw new IllegalArgumentException("Tipul numărului de urmărire este necunoscut.");
        String line = upper(fields, "trackingShippingLine");
        if (!line.isEmpty() && !SHIPPING_LINE.matcher(line).matches())
            throw new IllegalArgumentException("Verifică identificatorul SCAC al liniei maritime.");
        return new ImportTrackingReference("SHIPSGO", kind, number, line);
    }

    private static IllegalArgumentException invalidContainer() {
        return new IllegalArgumentException("Verifică cele patru litere și cele șapte cifre ale containerului, inclusiv cifra de control.");
    }

    private static String upper(Map<String,String> fields, String key) {
        return fields.getOrDefault(key, "").strip().toUpperCase(Locale.ROOT);
    }

    private static boolean validCheckDigit(String number) {
        int sum = 0;
        for (int i = 0; i < 10; i++) {
            char ch = number.charAt(i);
            int value = ch - '0';
            if (i < 4) {
                int letter = ch - 'A' + 10;
                value = letter + (letter - 1) / 10; // ISO 6346 skips multiples of 11.
            }
            sum += value << i;
        }
        return sum % 11 % 10 == number.charAt(10) - '0';
    }
}
