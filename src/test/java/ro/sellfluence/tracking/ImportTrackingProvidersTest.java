package ro.sellfluence.tracking;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import ro.sellfluence.tracking.ImportTrackingProviders.ProviderException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ImportTrackingProvidersTest {
    private static final String CONTAINER = "TSTU0000000";
    private static final String AWB = "PILOT0001";
    private static final String MAP_UUID = "00000000-0000-4000-8000-000000000001";

    private static ImportTrackingProviders client(TrackingHttp.Transport transport) {
        return new ImportTrackingProviders(key -> "test-token", transport);
    }

    private static TrackingHttp.Response ok(String body) { return new TrackingHttp.Response(200, body); }

    private static String batch(String accepted, String rejected) {
        return """
                {"code":0,"data":{"accepted":[%s],"rejected":[%s]}}
                """.formatted(accepted, rejected);
    }

    private static String parcel(String status, String sub, String latest, String milestones) {
        return batch("""
                {"number":"PILOT0001","carrier":100002,"track_info":{
                   "latest_status":{"status":"%s","sub_status":"%s"},"latest_event":%s,
                   "milestone":%s,"time_metrics":{"estimated_delivery_date":{
                   "from":"2026-03-01T22:00:00-05:00","to":"2026-03-05T05:30:00+02:00"}}}}
                """.formatted(status, sub, latest, milestones), "");
    }

    private static ImportTrackingProviders.Snapshot readParcel(String body) throws Exception {
        return client((uri, header, token, payload) -> {
            assertEquals("https://api.17track.net/track/v2.4/gettrackinfo",uri.toString());
            assertEquals("17token", header);
            assertEquals("test-token", token);
            assertEquals("""
                    {"number":"PILOT0001","carrier":100002}""",
                    JsonParser.parseString(payload).getAsJsonArray().get(0).toString());
            return ok(body);
        }).refresh("17TRACK","AWB",AWB,"100002","FEDEX");
    }

    @Test void configurationChecksAreIndependentAndObserveChangedCredentials() {
        var ocean = new AtomicReference<String>();
        var clients = new ImportTrackingProviders(alias -> switch (alias) {
            case "SHIPSGO_API_TOKEN" -> ocean.get();
            case "TRACK17_API_TOKEN" -> "  ";
            default -> throw new AssertionError(alias);
        }, (uri, header, token, body) -> { throw new AssertionError("Unexpected transport request"); });
        assertFalse(clients.configured("SHIPSGO"));
        assertFalse(clients.configured("17TRACK"));
        assertFalse(clients.configured("unknown"));
        ocean.set("test");
        assertTrue(clients.configured("SHIPSGO"));
        var error = assertThrows(ProviderException.class, () -> clients.register("17TRACK","AWB",AWB,null));
        assertFalse(error.retryable());
        assertEquals("NOT_CONFIGURED",error.code());
    }

    @Test void registersBookingAndMasterBillUsingDocumentedJsonAndReusesExistingShipment() throws Exception {
        for (String kind : new String[]{"BOOKING","MBL"}) {
            for (int status : new int[]{200,409}) {
                var clients = client((uri, header, token, payload) -> {
                    assertEquals("https://api.shipsgo.com/v2/ocean/shipments",uri.toString());
                    assertEquals("X-Shipsgo-User-Token",header);
                    assertEquals("test-token",token);
                    assertEquals("""
                            {"booking_number":"TEST/01","carrier":"TEST"}""",payload);
                    return new TrackingHttp.Response(status, """
                            {"message":"%s","shipment":{"id":17,"booking_number":"TEST/01","container_number":null}}
                            """.formatted(status == 200 ? "SUCCESS" : "ALREADY_EXISTS"));
                });
                assertEquals("17", clients.register("SHIPSGO",kind,"TEST/01","TEST").externalId());
            }
        }
    }

    @Test void shipsGoRetryAfterLostRegistrationReplyUsesTheSameReference() throws Exception {
        assertLostRegistrationReplyRecovered("SHIPSGO", "CONTAINER", CONTAINER, null, "17",
                new TrackingHttp.Response(409, """
                        {"message":"ALREADY_EXISTS","shipment":{"id":17,"container_number":"TSTU0000000"}}
                        """));
    }

    @Test void track17RetryAfterLostRegistrationReplyUsesTheSameReferenceAndCarrier() throws Exception {
        assertLostRegistrationReplyRecovered("17TRACK", "AWB", AWB, "FEDEX", "100003", ok(batch("", """
                {"number":"PILOT0001","error":{"code":-18019901,"message":"synthetic data"}}
                """)));
    }

    private static void assertLostRegistrationReplyRecovered(String provider, String kind, String reference,
                                                              String carrier, String expectedId,
                                                              TrackingHttp.Response duplicateResponse)
            throws Exception {
        var requests = new ArrayList<List<String>>();
        var clients = client((uri, header, token, payload) -> {
            requests.add(List.of(uri.toString(), header, token, payload));
            if (requests.size() == 1) throw new IOException("Provider registered the shipment but the reply was lost");
            return duplicateResponse;
        });

        var error = assertThrows(ProviderException.class, () -> clients.register(provider, kind, reference, carrier));
        assertEquals("TRANSPORT_ERROR", error.code());
        assertTrue(error.retryable());
        assertEquals(expectedId, clients.register(provider, kind, reference, carrier).externalId());
        assertEquals(2, requests.size());
        assertEquals(requests.getFirst(), requests.getLast());
    }

    @Test void malformedCredentialsStayLocalAndCanBeRepaired() {
        var clients = new ImportTrackingProviders(alias -> { throw new IllegalArgumentException("bad key entry"); },
                (uri, header, token, body) -> { throw new AssertionError("Unexpected transport request"); });
        assertFalse(clients.configured("SHIPSGO"));
        var ex = assertThrows(ProviderException.class, () -> clients.register("SHIPSGO","CONTAINER",CONTAINER,""));
        assertEquals("NOT_CONFIGURED",ex.code());
    }

    @Test void neverAdoptsDifferentReferenceOrUnidentifiedConflict() {
        for (String response : new String[]{
                """
                {"message":"ALREADY_EXISTS","shipment":{"id":19,"container_number":"TSTU0000001"}}""",
                """
                {"other":"irrelevant","shipment":{"id":19,"container_number":"TSTU0000000"}}"""}) {
            var clients = client((uri, header, token, payload) -> new TrackingHttp.Response(409,response));
            assertThrows(ProviderException.class, () -> clients.register("SHIPSGO","CONTAINER",CONTAINER,""));
        }
    }

    @Test void oceanPortPredictionAndMapUseOnlyValidatedProviderFields() throws Exception {
        var clients = client((uri, header, token, payload) -> {
            assertNull(payload);
            assertEquals("https://api.shipsgo.com/v2/ocean/shipments/17",uri.toString());
            return ok("""
                    {"shipment":{"id":17,"container_number":"TSTU0000000","status":"SAILING",
                    "route":{"port_of_discharge":{"location":{"name":"Test Port"},
                    "date_of_discharge_predicted":"2026-03-02T23:00:00-04:00",
                    "date_of_discharge":"2026-03-03T08:30:00+01:00"}},
                    "tokens":{"map":"%s"}}}
                    """.formatted(MAP_UUID));
        });
        var result = clients.refresh("SHIPSGO","CONTAINER",CONTAINER,"17","");
        assertEquals("Test Port",result.port());
        assertEquals(LocalDate.of(2026,3,2),result.etaFrom());
        assertEquals(result.etaFrom(),result.etaTo());
        assertEquals("https://map.shipsgo.com/ocean/shipments/17?token=" + MAP_UUID, result.trackingUrl());
        assertNull(result.deliveredOn());
        assertFalse(result.terminal());
    }

    @Test void dischargeClosesOceanPollingWithoutMarkingDeliveryOrUsingOtherLinks() throws Exception {
        var clients = client((uri, header, token, payload) -> ok("""
                {"shipment":{"id":17,"container_number":"TSTU0000000","status":"DISCHARGED",
                "route":{"port_of_discharge":{"date_of_discharge":"2026-03-01T02:00:00Z"}},
                "tokens":{"map":"https://other.invalid/example"}}}"""));
        var result = clients.refresh("SHIPSGO","CONTAINER",CONTAINER,"17",null);
        assertTrue(result.terminal());
        assertNull(result.deliveredOn());
        assertNull(result.trackingUrl());
        assertNull(result.etaFrom());
        assertNull(result.lastEventOn());
    }

    @Test void oceanFreshnessRequiresActualDischargeOfTheRightContainerAtTheFinalPort() throws Exception {
        var clients = client((uri, header, token, payload) -> ok("""
                {"shipment":{"id":17,"container_number":"TSTU0000000","status":"DISCHARGED",
                "route":{"port_of_discharge":{"location":{"code":"TEST2"},"date_of_discharge":"2026-03-08T02:00:00Z"}},
                "containers":[{"number":"TSTU0000000","movements":[
                    {"status":"ACT","event":"DISC","location":{"code":"TEST1"},"timestamp":"2026-03-05T02:00:00Z"},
                    {"status":"EST","event":"DISC","location":{"code":"TEST2"},"timestamp":"2026-03-06T02:00:00Z"},
                    {"status":"ACT","event":"ARRV","location":{"code":"TEST2"},"timestamp":"2026-03-04T02:00:00Z"},
                    {"status":"ACT","event":"DISC","location":{"code":"TEST2"},"timestamp":"2026-03-03T22:00:00-05:00"}
                ]},{"number":"TSTU0000001","movements":[
                    {"status":"ACT","event":"DISC","location":{"code":"TEST2"},"timestamp":"2026-03-07T02:00:00Z"}
                ]}]}}"""));
        var result = clients.refresh("SHIPSGO","CONTAINER",CONTAINER,"17","");
        assertEquals(LocalDate.of(2026,3,3),result.lastEventOn());
        assertNull(result.deliveredOn());
        assertNull(result.etaFrom());
    }

    @Test void parcelRegistrationPinsActualCarrierAndRecoversAfterDuplicateRejection() throws Exception {
        var clients = client((uri, header, token, payload) -> {
            assertEquals("https://api.17track.net/track/v2.4/register",uri.toString());
            assertEquals("17token",header);
            assertEquals("test-token",token);
            assertEquals("[{\"number\":\"PILOT0001\"}]",payload);
            return ok(batch("{\"number\":\"PILOT0001\",\"carrier\":100003}",""));
        });
        assertEquals("100003",clients.register("17TRACK","AWB",AWB,"DHL").externalId());

        var duplicate = client((uri, header, token, payload) -> ok(batch("", """
                {"number":"PILOT0001","error":{"code":-18019901,"message":"synthetic data"}}""")));
        assertEquals("AUTO",duplicate.register("17TRACK","AWB",AWB,"").externalId());
        assertEquals("100003",duplicate.register("17TRACK","AWB",AWB,"FEDEX").externalId());
    }

    @Test void onlyRecipientDeliveryEvidenceSetsActualDateAndPreservesLocalDay() throws Exception {
        String delivered = """
                [{"key_stage":"Delivered","time_iso":"2026-03-03T23:55:00-05:00","time_utc":"2026-03-04T04:55:00Z"},
                 {"key_stage":"Returned","time_iso":null}]""";
        var snapshot = readParcel(parcel("Delivered","Delivered_Other","null",delivered));
        assertEquals(LocalDate.of(2026,3,3),snapshot.deliveredOn());
        assertEquals(snapshot.deliveredOn(),snapshot.lastEventOn());
        assertTrue(snapshot.terminal());
        assertEquals(LocalDate.of(2026,3,1),snapshot.etaFrom());
        assertEquals(LocalDate.of(2026,3,5),snapshot.etaTo());
        assertEquals("https://t.17track.net/?nums=PILOT0001&fc=100002",snapshot.trackingUrl());
        assertNull(snapshot.port());

        var noDate = readParcel(parcel("Delivered","Delivered_Other","null","[]"));
        assertNull(noDate.deliveredOn());
        assertFalse(noDate.terminal());

        String event = """
                {"stage":"Delivered","sub_status":"Delivered_Other","time_raw":{"date":"2026-03-04"}}""";
        assertEquals(LocalDate.of(2026,3,4),readParcel(parcel("Delivered","Delivered_Other",event,"[]")).deliveredOn());
    }

    @Test void arrivalPickupAndDatedReturnNeverCompleteTheImport() throws Exception {
        String events = """
                [{"key_stage":"Delivered","time_iso":"2026-03-04T10:00:00Z"}]""";
        assertNull(readParcel(parcel("InTransit","InTransit_Arrival","null",events)).deliveredOn());
        assertNull(readParcel(parcel("OutForDelivery","OutForDelivery_Other","null",events)).deliveredOn());
        var returned = readParcel(parcel("Delivered","Delivered_Other","null", """
                [{"key_stage":"Delivered","time_iso":"2026-03-04T10:00:00Z"},
                 {"key_stage":"Returned","time_iso":"2026-03-04T10:00:00Z"}]"""));
        assertNull(returned.deliveredOn());
        assertEquals(LocalDate.of(2026,3,4),returned.lastEventOn());
        assertTrue(returned.terminal());
        assertEquals("Exception_Returned",returned.status());
        var returning = readParcel(parcel("Exception","Exception_Returning","null",events));
        assertNull(returning.deliveredOn());
        assertFalse(returning.terminal());
    }

    @Test void acceptsDocumentedCarrierDeliveryEventOnlyWithConsistentCurrentStatus() throws Exception {
        String delivered = """
                {"sub_status":"Delivered_Other","time_raw":{"date":"2026-03-03"}}""";
        String eventList = "\"tracking\":{\"providers\":[{\"events\":[%s]}]},\"milestone\"";
        String response = parcel("Delivered","Delivered_Other","null","[]");
        var result = readParcel(response.replace("\"milestone\"",eventList.formatted(delivered)));
        assertEquals(LocalDate.of(2026,3,3),result.deliveredOn());
        var returned = readParcel(response.replace("\"milestone\"",eventList.formatted(
                delivered + ",{\"sub_status\":\"Exception_Returned\"}")));
        assertEquals("Exception_Returned",returned.status());
        assertNull(returned.deliveredOn());
        var conflicting = readParcel(response.replace("\"milestone\"",eventList.formatted(
                delivered + ",{\"sub_status\":\"Delivered_Other\",\"time_raw\":{\"date\":\"2026-03-04\"}}")));
        assertNull(conflicting.deliveredOn());
        var wrongLatest = readParcel(parcel("Delivered","Delivered_Other","{\"stage\":\"InTransit\"}","[]")
                .replace("\"milestone\"",eventList.formatted(delivered)));
        assertNull(wrongLatest.deliveredOn());
    }

    @Test void handlesDocumentedErrorsEnvelopeWithoutLoggingProviderText() {
        var clients = client((uri, header, token, payload) -> ok("""
                {"code":0,"data":{"errors":[{"code":-18010002,"message":"sensitive test value"}]}}"""));
        var ex = assertThrows(ProviderException.class, () -> clients.register("17TRACK","AWB",AWB,"FEDEX"));
        assertEquals("TRACK17_-18010002",ex.code());
        assertFalse(ex.retryable());
    }

    @Test void ambiguousAndMismatchedCarrierDoNotYieldDeliveryEvidence() {
        var rows = """
                {"number":"PILOT0001","carrier":100002},{"number":"PILOT0001","carrier":100003}""";
        var clients = client((uri, header, token, payload) -> ok(batch(rows,"")));
        var ambiguous = assertThrows(ProviderException.class, () -> clients.refresh("17TRACK","AWB",AWB,"AUTO",""));
        assertFalse(ambiguous.retryable());
        assertEquals("AMBIGUOUS_RESPONSE",ambiguous.code());
        var different = assertThrows(ProviderException.class, () -> readParcel(batch(
                "{\"number\":\"PILOT0001\",\"carrier\":100003}","")));
        assertEquals("CARRIER_MISMATCH",different.code());
    }

    @Test void providerAndTransportErrorsExposeOnlySafeCodesAndRetryClassification() {
        var busy = client((uri, header, token, payload) -> new TrackingHttp.Response(429,"sensitive response text"));
        assertTrue(assertThrows(ProviderException.class, () -> busy.register("17TRACK","AWB",AWB,null)).retryable());
        var noCredits = client((uri, header, token, payload) -> new TrackingHttp.Response(402,"sensitive response text"));
        var quota = assertThrows(ProviderException.class, () -> noCredits.register("SHIPSGO","CONTAINER",CONTAINER,null));
        assertFalse(quota.retryable());
        assertEquals("HTTP_402",quota.getMessage());
        var failed = client((uri, header, token, payload) -> { throw new IOException("private response"); });
        var error = assertThrows(ProviderException.class, () -> failed.register("17TRACK","AWB",AWB,null));
        assertTrue(error.retryable());
        assertEquals("TRANSPORT_ERROR",error.code());
        assertNull(error.getCause());
    }
}
