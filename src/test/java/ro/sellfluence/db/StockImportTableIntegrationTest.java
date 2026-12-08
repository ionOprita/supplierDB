package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockImport.Document;
import ro.sellfluence.db.StockImport.Invoice;
import ro.sellfluence.db.StockImport.Source;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** All schema and data writes are rolled back in an isolated, disposable test transaction. */
class StockImportTableIntegrationTest {
    private static Document doc(String reference, String title) {
        return new Document(null,0,Map.of("reference",reference,"title",title),List.of(),List.of(),List.of(),
                List.of(new Invoice("purchase","Invoice "+reference)));
    }
    private static Source src(String reference, int column, String fingerprint) {
        return new Source(reference,column,fingerprint,doc(reference,"From sheet "+fingerprint));
    }

    @Test
    void sourceRerunsEmployeeEditsIsolationAndBatchCollision() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank());
        var props = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) props.setProperty("user",System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) props.setProperty("password",System.getenv("ADS_TEST_DB_PASSWORD"));
        try (var db = DriverManager.getConnection(url,props)) {
            db.setAutoCommit(false);
            try (var s = db.createStatement()) {
                String schema = "importuri_test_"+UUID.randomUUID().toString().replace("-","");
                s.execute("CREATE SCHEMA "+schema);
                s.execute("SET LOCAL search_path TO "+schema);
                s.execute("CREATE TABLE vendor (vendor_group TEXT, company_name TEXT)");
                s.execute("INSERT INTO vendor VALUES ('S','Firm S'),('Z','Firm Z')");
            }
            EmagMirrorDBVersion55.version55(db);
            EmagMirrorDBVersion56.version56(db);
            EmagMirrorDBVersion57.version57(db);
            EmagMirrorDBVersion59.version59(db);
            EmagMirrorDBVersion62.version62(db);
            // A later worksheet column can continue at 77 after a historical "732".
            // Populate separate groups before upgrading so the existing register tests still start empty.
            try (var s = db.createStatement()) {
                s.execute("""
                        INSERT INTO stock_import(id,revision,vendor_group,fields,source_book,source_tab,source_key,
                            source_column,source_fingerprint,source_revision)
                        VALUES (gen_random_uuid(),1,'historicK','{"reference":"732"}','wb',1,'732',10,'v1',1),
                               (gen_random_uuid(),1,'historicK','{"reference":"77"}','wb',1,'77',20,'v1',1),
                               (gen_random_uuid(),1,'historicS','{"reference":"55"}','wb',1,'55',30,'v1',1);
                        INSERT INTO stock_import(id,revision,vendor_group,fields,units)
                        VALUES ('00000000-0000-0000-0000-000000000001',1,'historicS','{"title":"Trimmer 1.0"}',100)
                        """);
            }
            EmagMirrorDBVersion63.version63(db);
            EmagMirrorDBVersion67.version67(db);
            assertEquals("78", StockImportReferences.next(db,"historicK"));
            assertEquals("57", StockImportReferences.next(db,"historicS"));
            try (var s = db.createStatement(); var r = s.executeQuery("""
                    SELECT fields->>'reference',units FROM stock_import
                    WHERE id='00000000-0000-0000-0000-000000000001'
                    """)) {
                assertTrue(r.next());
                assertEquals("56",r.getString(1));
                assertEquals(100,r.getInt(2));
            }
            var input = List.of(src("49A",13,"v1"));
            var first = StockImportTable.reconcile(db,"S","wb",1,input,false);
            assertEquals(1,first.inserted());
            assertTrue(StockImportTable.list(db,"S").isEmpty());
            assertEquals(first,StockImportTable.reconcile(db,"S","wb",1,input,true));
            var id = StockImportTable.list(db,"S").getFirst().id();
            assertEquals(1, StockImportTable.reconcile(db,"S","wb",1,input,true).unchanged());
            var saved = StockImportTable.get(db,"S",id).document();
            assertEquals(1,saved.revision());
            assertEquals(1,saved.invoices().size());
            assertThrows(StockImportTable.NotFound.class,() -> StockImportTable.get(db,"Z",id));
            assertThrows(StockImportTable.NotFound.class,() -> StockImportTable.save(db,"Z",saved));
            var edit = doc("49A","manual edit").version(id,1);
            assertEquals(2,StockImportTable.save(db,"S",edit).document().revision());
            assertThrows(StockImportTable.Conflict.class,() -> StockImportTable.save(db,"S",edit));
            var replacement = StockImportTable.reconcile(db,"S","wb",1,input,false);
            assertEquals(1, replacement.updated());
            assertTrue(replacement.changes().getFirst().replacesLocalEdit());
            assertEquals(1, StockImportTable.reconcile(db,"S","wb",1,input,true,true).unchanged());
            assertEquals("manual edit", StockImportTable.get(db,"S",id).document().fields().get("title"));
            assertEquals(replacement, StockImportTable.reconcile(db,"S","wb",1,input,true));
            assertEquals("From sheet v1",StockImportTable.get(db,"S",id).document().fields().get("title"));
            assertEquals(1,StockImportTable.reconcile(db,"S","wb",1,List.of(src("49A",27,"v2")),true).updated());
            StockImportTable.save(db,"S",doc("manual","entered by employee"));
            var collides = List.of(src("49A",27,"v3"),src("manual",42,"v1"));
            var conflict = StockImportTable.reconcile(db,"S","wb",1,collides,true);
            assertFalse(conflict.conflicts().isEmpty());
            assertEquals("From sheet v2",StockImportTable.get(db,"S",id).document().fields().get("title"));
            assertEquals(List.of("49A"), StockImportTable.reconcile(db,"S","wb",1,List.of(),false).missing());
            var other = StockImportTable.save(db,"Z",doc("49A","Z group"));
            assertNotEquals(other.document().id(),id);
            assertTrue(StockImportTable.reconcile(db, "S", "wb", 1, collides, true, true).conflicts()
                    .getFirst().contains("S"));
            var draft = StockImportTable.save(db,"S",new Document(null,0,null,null,null,null,null));
            assertEquals("incomplete", draft.calculation().workflow().state());
            var refund = new StockImport.Transfer("purchase","2026-03-01",null,
                    new java.math.BigDecimal("-45"),new java.math.BigDecimal("-9"),new java.math.BigDecimal("5"));
            var corrected = StockImportTable.save(db,"S",
                    new Document(null,0,Map.of("reference","refund"),null,List.of(refund),null,null));
            assertEquals(refund, StockImportTable.get(db,"S",corrected.document().id()).document().transfers().getFirst());
            assertEquals(refund.ron(), corrected.calculation().totals().get("purchasePaidRon"));
            var delivered = new Source("D1", 50, "received", StockImportWorkflowTest.received("D1"));
            StockImportTable.reconcile(db, "S", "wb", 1, List.of(delivered), true, true);
            var ready = StockImportTable.list(db,"S").stream().filter(row -> "D1".equals(row.reference())).findFirst().orElseThrow();
            assertEquals("ready", ready.workflow().state());
            assertThrows(StockImportTable.NotFound.class,
                    () -> StockImportTable.setFinalized(db,"K",ready.id(),ready.revision(),"Ana",true));
            var closed = StockImportTable.setFinalized(db,"S",ready.id(),ready.revision(),"Ana",true);
            var workflow = closed.calculation().workflow();
            assertEquals("finalized", workflow.state());
            assertEquals("Ana", workflow.finalizedBy());
            assertNotNull(java.time.Instant.parse(workflow.finalizedAt()));
            assertEquals(workflow, StockImportTable.list(db,"S").stream()
                    .filter(row -> ready.id().equals(row.id())).findFirst().orElseThrow().workflow());
            assertThrows(StockImportTable.Conflict.class, () -> StockImportTable.save(db,"S",closed.document()));
            assertThrows(StockImportTable.Conflict.class,
                    () -> StockImportTable.setFinalized(db,"S",ready.id(),ready.revision(),"Ana",false));
            var altered = new Source("D1",61,"different",doc("D1","other"));
            assertEquals(1, StockImportTable.reconcile(db,"S","wb",1,List.of(altered),true,true).unchanged());
            assertFalse(StockImportTable.reconcile(db,"S","wb",1,List.of(altered),true).conflicts().isEmpty());
            assertEquals(closed, StockImportTable.get(db,"S",ready.id()));
            var reopened = StockImportTable.setFinalized(db,"S",ready.id(),closed.document().revision(),"Alex",false);
            assertEquals("ready", reopened.calculation().workflow().state());
            assertNull(reopened.calculation().workflow().finalizedAt());
            assertEquals(ready.revision()+2, reopened.document().revision());

            var sheetDoc = StockImportTable.get(db, "S", id).document();
            var fields = new java.util.HashMap<>(sheetDoc.fields());
            fields.put("tracking", "CSQU3054383");
            fields.put("trackingPilot", "true");
            var pilot = StockImportTable.save(db, "S", new Document(id, sheetDoc.revision(), fields, sheetDoc.lines(),
                    sheetDoc.transfers(), sheetDoc.taric(), sheetDoc.invoices()));
            assertEquals("SHIPSGO", pilot.tracking().provider());
            StockImportTable.reconcile(db, "S", "wb", 1, input, true, true);
            assertEquals(pilot.tracking(), ImportTrackingTable.view(db,id));
            StockImportTable.reconcile(db, "S", "wb", 1, input, true);
            assertNull(ImportTrackingTable.view(db,id));
            assertTrue(ImportTrackingTable.claim(db).isEmpty());

            var parcel = StockImportTable.save(db, "S", new Document(null,0,
                    Map.of("trackingPilot","true","trackingType","AWB","tracking","001234567890"),null,null,null,null));
            var parcelId = parcel.document().id();
            try (var s = db.prepareStatement("""
                    UPDATE stock_import SET fields=jsonb_set(fields,'{arrivalDate}','"2026-04-04"'::jsonb),
                        tracking_auto_arrival='2026-04-04',revision=revision+1 WHERE id=?
                    """)) {
                s.setObject(1,parcelId);
                s.executeUpdate();
            }
            var deliveredParcel = StockImportTable.get(db,"S",parcelId).document();
            var optOut = new java.util.HashMap<>(deliveredParcel.fields());
            optOut.remove("trackingPilot");
            var stopped = StockImportTable.save(db,"S",new Document(parcelId, deliveredParcel.revision(),optOut,null,null,null,null));
            assertNull(stopped.tracking());
            assertEquals("2026-04-04",stopped.document().fields().get("arrivalDate"));
            db.rollback();
        }
    }
}
