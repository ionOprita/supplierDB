package ro.sellfluence.tracking;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ImportTrackingReferenceTest {
    @Test
    void identifiesOneContainerByItsCheckDigitAndUsesOnlyTheShippingLineHint() {
        var ref = ImportTrackingReference.from(Map.of("tracking"," csqu 305438-3 ", "carrier","Europrim",
                "trackingShippingLine","mscu"));
        assertEquals(new ImportTrackingReference("SHIPSGO","CONTAINER","CSQU3054383","MSCU"), ref);
        assertThrows(IllegalArgumentException.class, () -> ImportTrackingReference.from(Map.of("tracking","CSQU3054384")));
    }

    @Test
    void preservesLeadingZerosAndDoesNotGuessANumericBookingOrForwarderReference() {
        var ref = ImportTrackingReference.from(Map.of("tracking","00001234","trackingType","AWB"));
        assertEquals(new ImportTrackingReference("17TRACK","AWB","00001234",""),ref);
        assertEquals("UPS",ImportTrackingReference.from(Map.of("tracking","1z999aa10123456784")).carrierHint());
        assertEquals("FEDEX",ImportTrackingReference.from(Map.of("tracking","00001234","carrier","FedEx Express")).carrierHint());
        assertThrows(IllegalArgumentException.class, () -> ImportTrackingReference.from(Map.of("tracking","00001234","carrier","Europrim")));
        assertFalse(ImportTrackingReference.enrolled(Map.of("tracking","00001234","carrier","GLS")));
    }

    @Test
    void acceptsExplicitOceanReferencesAndRejectsHouseBillsVoyageDescriptionsAndLists() {
        for (String kind : new String[]{"MBL","BOOKING"}) {
            assertEquals(kind,ImportTrackingReference.from(Map.of("tracking","MSCU123/456","trackingType",kind)).kind());
            for (String ref : new String[]{"HBL123456", "House B/L 12345", "MSC KAYLEY QX634W", "VOYAGE123", "ABC123,DEF456", "CSQU3054383"})
                assertThrows(IllegalArgumentException.class, () -> ImportTrackingReference.from(Map.of("tracking",ref,"trackingType",kind)));
            assertThrows(IllegalArgumentException.class, () -> ImportTrackingReference.from(Map.of("tracking","ABC123",
                    "trackingType",kind, "trackingShippingLine","Europrim")));
        }
    }
}
