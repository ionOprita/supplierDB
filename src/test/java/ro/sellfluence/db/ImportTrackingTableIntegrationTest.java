package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;
import ro.sellfluence.tracking.ImportTrackingProviders;
import ro.sellfluence.tracking.ImportTrackingReference;
import ro.sellfluence.tracking.ImportTrackingRunner;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ImportTrackingTableIntegrationTest {
    private static final ImportTrackingReference PARCEL = new ImportTrackingReference("17TRACK","AWB","TEST00001","UPS");
    private static final ImportTrackingReference OCEAN = new ImportTrackingReference("SHIPSGO","CONTAINER","CSQU3054383","");
    private static final LocalDate ARRIVAL = LocalDate.of(2026,5,11);
    private static final ImportTrackingProviders.Snapshot DELIVERED =
            new ImportTrackingProviders.Snapshot("Delivered",null,null,ARRIVAL,null,null,true);

    private final String schema = "tracking_test_" + UUID.randomUUID().toString().replace("-","");
    private Connection sql;
    private HikariDataSource pool;
    private ImportTrackingTable jobs;

    @BeforeEach
    void createSchema() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        for (String key : new String[]{"user","password"}) {
            var value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(java.util.Locale.ROOT));
            if (value != null) credentials.setProperty(key,value);
        }
        sql = DriverManager.getConnection(url,credentials);
        try (var s = sql.createStatement()) { s.execute("CREATE SCHEMA " + schema); }
        sql.setSchema(schema);
        sql.setAutoCommit(false);
        EmagMirrorDBVersion55.version55(sql);
        EmagMirrorDBVersion56.version56(sql);
        insert("historical","{\"tracking\":\"TEST00000\"}");
        EmagMirrorDBVersion59.version59(sql);
        EmagMirrorDBVersion57.version57(sql);
        EmagMirrorDBVersion62.version62(sql);
        EmagMirrorDBVersion63.version63(sql);
        EmagMirrorDBVersion67.version67(sql);
        sql.commit();
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(credentials);
        config.setSchema(schema);
        config.setMaximumPoolSize(2);
        pool = new HikariDataSource(config);
        jobs = new ImportTrackingTable(new DB(pool));
        assertTrue(jobs.claim().isEmpty());
    }

    @AfterEach
    void dropSchema() throws SQLException {
        if (pool != null) pool.close();
        if (sql != null) {
            try (var connection = sql; var s = connection.createStatement()) {
                connection.rollback();
                connection.setAutoCommit(true);
                s.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void oneRegistrationAcrossGroupsOnlyFillsEligibleDrafts() throws Exception {
        var auto = enrolled("A","{\"shipDate\":\"2026-04-15\"}",PARCEL);
        var manual = enrolled("A","{\"arrivalDate\":\"2026-05-10\"}",PARCEL);
        var twoStops = enrolled("B","{\"twoStop\":\"Da\",\"orderDate\":\"2026-03-01\"}",PARCEL);
        var finalized = enrolled("B","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        update("UPDATE stock_import SET finalized_by='employee',finalized_at=now() WHERE id=?",finalized);
        var laterShipment = enrolled("B","{\"orderDate\":\"2026-06-02\"}",PARCEL);
        sql.commit();

        var provider = new TestProvider(DELIVERED);
        ImportTrackingRunner.run(jobs,provider);
        ImportTrackingRunner.run(jobs,provider);
        assertEquals(1,provider.registrations);
        assertEquals(1,provider.reads);
        assertEquals("2026-05-11",arrival(auto));
        assertEquals("2026-05-10",arrival(manual));
        assertNull(arrival(twoStops));
        assertNull(arrival(finalized));
        assertNull(arrival(laterShipment));
        assertEquals("REVIEW",ImportTrackingTable.view(sql,laterShipment).state());
        assertNull(ImportTrackingTable.view(sql,laterShipment).deliveredOn());
        assertEquals(java.util.Set.of(auto,manual),ImportTrackingTable.views(sql,"A").keySet());
        assertEquals("COMPLETE",ImportTrackingTable.view(sql,auto).state());
        assertEquals("2",scalar("SELECT revision FROM stock_import WHERE id=?",auto));
        assertNull(scalar("SELECT finalized_at FROM stock_import WHERE id=?",auto));
        assertEquals("1",scalar("SELECT revision FROM stock_import WHERE id=?",manual));

        var reused = enrolled("B","{}",PARCEL);
        assertEquals("REVIEW",ImportTrackingTable.view(sql,reused).state());
        assertNull(arrival(reused));

        update("UPDATE stock_import SET fields=fields || '{\"twoStop\":\"Da\"}'::jsonb WHERE id=?",auto);
        assertTrue(ImportTrackingTable.bind(sql,auto,PARCEL));
        assertNull(arrival(auto));
        update("UPDATE stock_import SET fields=fields-'twoStop' WHERE id=?",auto);
        assertTrue(ImportTrackingTable.bind(sql,auto,PARCEL));
        assertEquals("2026-05-11",arrival(auto));

        update("UPDATE stock_import SET fields=fields || '{\"shipDate\":\"2026-07-01\"}'::jsonb WHERE id=?",auto);
        assertTrue(ImportTrackingTable.bind(sql,auto,PARCEL));
        assertNull(arrival(auto));
        assertEquals("REVIEW",ImportTrackingTable.view(sql,auto).state());
        update("UPDATE stock_import SET fields=fields || '{\"shipDate\":\"2026-04-15\"}'::jsonb WHERE id=?",auto);
        assertTrue(ImportTrackingTable.bind(sql,auto,PARCEL));

        update("UPDATE stock_import SET fields=fields-'arrivalDate' WHERE id=?",auto);
        ImportTrackingTable.noteArrivalEdit(sql,auto,ARRIVAL.toString(),"");
        assertFalse(ImportTrackingTable.bind(sql,auto,PARCEL));
        assertNull(arrival(auto));
        assertFalse(ImportTrackingTable.bind(sql,manual,null));
        assertEquals("2026-05-10",arrival(manual));
    }

    @Test
    void deletedImportsPausePollingAndResumeSharedDeliveries() throws Exception {
        var first = enrolled("A","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        sql.commit();
        var trash = new StockImportTrash(new DB(pool));
        var removed = trash.delete("A", first, 1, "Ana");
        assertTrue(jobs.claim().isEmpty());
        assertNull(ImportTrackingTable.view(sql,first));

        var shared = enrolled("B","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        sql.commit();
        var provider = new TestProvider(DELIVERED);
        ImportTrackingRunner.run(jobs,provider);
        ImportTrackingRunner.run(jobs,provider);
        assertEquals(ARRIVAL.toString(), arrival(shared));
        assertNull(arrival(first));
        assertEquals(ARRIVAL.toString(), trash.restore("A", first, removed.revision()).document().fields().get("arrivalDate"));
        assertEquals(1, provider.registrations);

        removed = trash.delete("A", first, removed.revision() + 1, "Ana");
        expire(removed.id());
        assertEquals(1, trash.purgeExpired());
        assertEquals("COMPLETE", ImportTrackingTable.view(sql,shared).state());
        var remaining = trash.delete("B", shared, 2, "Ana");
        expire(remaining.id());
        assertEquals(1, trash.purgeExpired());
        try (var s = sql.createStatement(); var rows = s.executeQuery("SELECT count(*) FROM stock_tracking_reference")) {
            assertTrue(rows.next());
            assertEquals(0,rows.getInt(1));
        }
    }

    private void expire(UUID importId) throws SQLException {
        update("UPDATE stock_import SET deleted_at=now()-interval '4 months', expires_at=now()-interval '1 month' WHERE id=?", importId);
        sql.commit();
    }

    @Test
    void expiredLeaseAndChangedReferenceCannotOverwriteCurrentShipment() throws Exception {
        var id = enrolled("A","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        sql.commit();
        var expired = jobs.claim().orElseThrow();
        assertTrue(jobs.claim().isEmpty());
        update("UPDATE stock_tracking_reference SET lease_until=now()-interval '1 minute' WHERE id=?",expired.id());
        sql.commit();
        var current = jobs.claim().orElseThrow();
        assertNotEquals(expired.token(),current.token());
        assertFalse(ImportTrackingTable.registered(sql,expired,"ignored"));
        assertTrue(ImportTrackingTable.registered(sql,current,"parcel-registration"));
        sql.commit();

        var inFlight = jobs.claim().orElseThrow();
        assertEquals("parcel-registration",inFlight.externalId());
        ImportTrackingTable.bind(sql,id,OCEAN);
        sql.commit();
        jobs.refreshed(inFlight,DELIVERED);
        assertNull(arrival(id));
        assertEquals("PENDING",ImportTrackingTable.view(sql,id).state());

        var portDate = LocalDate.of(2026,5,18);
        var port = new TestProvider(new ImportTrackingProviders.Snapshot("SAILING",portDate,portDate,portDate,
                null,"Constanța",false));
        ImportTrackingRunner.run(jobs,port);
        assertEquals(1,port.registrations);
        assertEquals(1,port.reads);
        var view = ImportTrackingTable.view(sql,id);
        assertEquals("Constanța",view.port());
        assertEquals("2026-05-18",view.etaTo());
        assertNull(view.deliveredOn());
        assertNull(arrival(id));
    }

    @Test
    void retriesPendingCredentialsAndLostProviderReplyWithoutImmediateRepeats() throws Exception {
        var id = enrolled("A","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        sql.commit();
        var provider = new TestProvider(DELIVERED);
        provider.configured = false;
        ImportTrackingRunner.run(jobs,provider);
        assertEquals("UNCONFIGURED",ImportTrackingTable.view(sql,id).state());
        assertEquals(0,provider.registrations);
        assertTrue(jobs.claim().isEmpty());

        provider.configured = true;
        provider.loseReply = true;
        makeDue();
        ImportTrackingRunner.run(jobs,provider);
        assertEquals("RETRY",ImportTrackingTable.view(sql,id).state());
        assertFalse(ImportTrackingTable.view(sql,id).message().contains("PRIVATE"));
        assertEquals(1,provider.registrations);
        assertTrue(jobs.claim().isEmpty());

        provider.loseReply = false;
        makeDue();
        ImportTrackingRunner.run(jobs,provider);
        assertEquals(2,provider.registrations);
        assertEquals(1,provider.reads);
        assertEquals("2026-05-11",arrival(id));
    }

    @Test
    void stoppingBeforeTheFirstClaimLeavesTheReferenceAvailableForRetry() throws Exception {
        var id = enrolled("A","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        sql.commit();
        var provider = new TestProvider(DELIVERED);
        var stopped = new CancellationException("Stop before claiming");

        assertSame(stopped, assertThrows(CancellationException.class,
                () -> ImportTrackingRunner.run(jobs, provider, () -> { throw stopped; })));

        assertEquals("PENDING", ImportTrackingTable.view(sql, id).state());
        assertEquals(0, provider.registrations);
        assertEquals(0, provider.reads);
        ImportTrackingRunner.run(jobs, provider);
        assertEquals(1, provider.registrations);
        assertEquals(1, provider.reads);
        assertEquals(ARRIVAL.toString(), arrival(id));
    }

    @Test
    void savesInFlightRegistrationAndDeliveryBeforeStoppingAndResumesWithoutRepeats() throws Exception {
        var first = enrolled("A","{\"orderDate\":\"2026-03-01\"}",PARCEL);
        var secondReference = new ImportTrackingReference("17TRACK", "AWB", "TEST00002", "UPS");
        var second = enrolled("B","{\"orderDate\":\"2026-03-01\"}",secondReference);
        prioritizeTrackingReference(first);
        var provider = new TestProvider(DELIVERED);
        var stopped = new CancellationException("Stop after the active shipment");

        assertSame(stopped, assertThrows(CancellationException.class,
                () -> ImportTrackingRunner.run(jobs, provider, () -> {
                    if (provider.registrations == 1) throw stopped;
                })));

        assertEquals(1, provider.registrations);
        assertEquals(0, provider.reads);
        assertEquals("ACTIVE", ImportTrackingTable.view(sql, first).state());
        assertEquals("PENDING", ImportTrackingTable.view(sql, second).state());
        assertNull(arrival(first));
        assertNull(arrival(second));

        prioritizeTrackingReference(first);
        assertSame(stopped, assertThrows(CancellationException.class,
                () -> ImportTrackingRunner.run(jobs, provider, () -> {
                    if (provider.reads == 1) throw stopped;
                })));

        assertEquals(1, provider.registrations);
        assertEquals(1, provider.reads);
        assertEquals("COMPLETE", ImportTrackingTable.view(sql, first).state());
        assertEquals(ARRIVAL.toString(), arrival(first));
        assertEquals("2", scalar("SELECT revision FROM stock_import WHERE id=?", first));
        assertEquals("PENDING", ImportTrackingTable.view(sql, second).state());
        assertNull(arrival(second));

        ImportTrackingRunner.run(jobs, provider);
        assertEquals(2, provider.registrations);
        assertEquals(2, provider.reads);
        assertEquals("COMPLETE", ImportTrackingTable.view(sql, second).state());
        assertEquals(ARRIVAL.toString(), arrival(second));
        assertEquals("2", scalar("SELECT revision FROM stock_import WHERE id=?", first));
        assertEquals("2", scalar("SELECT revision FROM stock_import WHERE id=?", second));
    }

    @Test
    void undatedImportsUseEnrollmentDayAndRejectFutureDeliveryAndOldPortEvents() throws Exception {
        var oldParcel = enrolled("A","{}",PARCEL);
        var oldContainer = enrolled("A","{}",OCEAN);
        sql.commit();

        // Simulate a provider returning a historical shipment which was unknown to this database.
        var parcel = new TestProvider(DELIVERED);
        var sea = new TestProvider(new ImportTrackingProviders.Snapshot("DISCHARGED",null,null,null,null,"Constanța",true,ARRIVAL));
        for (int i = 0; i < 4; i++) {
            var claim = jobs.claim().orElseThrow();
            if (claim.externalId() == null) jobs.registered(claim,"provider-id");
            else jobs.refreshed(claim,claim.reference().provider().equals("SHIPSGO") ? sea.snapshot : parcel.snapshot);
        }
        assertEquals("REVIEW",ImportTrackingTable.view(sql,oldParcel).state());
        assertNull(arrival(oldParcel));
        assertEquals("REVIEW",ImportTrackingTable.view(sql,oldContainer).state());
        assertNull(ImportTrackingTable.view(sql,oldContainer).port());
        update("UPDATE stock_import SET fields='{\"orderDate\":\"2026-02-01\"}'::jsonb WHERE id=?",oldParcel);
        assertTrue(ImportTrackingTable.bind(sql,oldParcel,PARCEL));
        assertEquals("2026-05-11",arrival(oldParcel));

        var fresh = new ImportTrackingReference("17TRACK","AWB","TEST99999","UPS");
        var futureReceipt = enrolled("A","{}",fresh);
        sql.commit();
        var future = LocalDate.now(java.time.ZoneId.of("Europe/Bucharest")).plusDays(4);
        ImportTrackingRunner.run(jobs,new TestProvider(new ImportTrackingProviders.Snapshot("Delivered",null,null,
                future,null,null,true)));
        assertEquals("RETRY",ImportTrackingTable.view(sql,futureReceipt).state());
        assertNull(arrival(futureReceipt));
    }

    private static final class TestProvider extends ImportTrackingProviders {
        private final Snapshot snapshot;
        private int registrations, reads;
        private boolean configured = true, loseReply;

        private TestProvider(Snapshot snapshot) { this.snapshot = snapshot; }
        @Override public boolean configured(String provider) { return configured; }
        @Override public Registration register(String provider,String kind,String number,String carrier) throws IOException {
            registrations++;
            if (loseReply) throw new IOException("PRIVATE reply was lost");
            return new Registration("provider-id");
        }
        @Override public Snapshot refresh(String provider,String kind,String number,String externalId,String carrier) {
            assertEquals("provider-id",externalId);
            reads++;
            return snapshot;
        }
    }

    private UUID insert(String group, String fields) throws SQLException {
        var id = UUID.randomUUID();
        try (var s = sql.prepareStatement("INSERT INTO stock_import(id,vendor_group,revision,fields) VALUES (?,?,1,?::jsonb)")) {
            s.setObject(1,id); s.setString(2,group); s.setString(3,fields); s.executeUpdate();
        }
        return id;
    }

    private UUID enrolled(String group, String fields, ImportTrackingReference reference) throws SQLException {
        var id = insert(group,fields);
        ImportTrackingTable.bind(sql,id,reference);
        return id;
    }

    private void update(String statement, UUID id) throws SQLException {
        try (var s = sql.prepareStatement(statement)) {
            s.setObject(1,id); assertEquals(1,s.executeUpdate());
        }
    }

    private String scalar(String statement, UUID id) throws SQLException {
        try (var s = sql.prepareStatement(statement)) {
            s.setObject(1,id);
            try (var rows = s.executeQuery()) { assertTrue(rows.next()); return rows.getString(1); }
        }
    }

    private String arrival(UUID id) throws SQLException {
        return scalar("SELECT fields->>'arrivalDate' FROM stock_import WHERE id=?",id);
    }

    private void makeDue() throws SQLException {
        try (var s = sql.createStatement()) { s.executeUpdate("UPDATE stock_tracking_reference SET next_check=now()"); }
        sql.commit();
    }

    private void prioritizeTrackingReference(UUID importId) throws SQLException {
        update("""
                UPDATE stock_tracking_reference SET next_check=now()-interval '1 hour'
                WHERE id=(SELECT tracking_reference_id FROM stock_import WHERE id=?)
                """, importId);
        sql.commit();
    }
}
