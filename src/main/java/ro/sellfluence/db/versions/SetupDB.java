package ro.sellfluence.db.versions;

import ch.claudio.db.DB;
import ro.sellfluence.db.ProductSaleEvents;

import java.sql.SQLException;

public class SetupDB {
    public static void setupAndUpdateDB(DB db) throws SQLException {
        db.prepareDB(EmagMirrorDBVersion1::version1,
                EmagMirrorDBVersion2::version2,
                EmagMirrorDBVersion3::version3,
                EmagMirrorDBVersion4::version4,
                EmagMirrorDBVersion5::version5,
                EmagMirrorDBVersion6::version6,
                EmagMirrorDBVersion7::version7,
                EmagMirrorDBVersion8::version8,
                EmagMirrorDBVersion9::version9,
                EmagMirrorDBVersion10::version10,
                EmagMirrorDBVersion11::version11,
                EmagMirrorDBVersion12::version12,
                EmagMirrorDBVersion13::version13,
                EmagMirrorDBVersion14::version14,
                EmagMirrorDBVersion15::version15,
                EmagMirrorDBVersion16::version16,
                EmagMirrorDBVersion17::version17,
                EmagMirrorDBVersion18::version18,
                EmagMirrorDBVersion19::version19,
                EmagMirrorDBVersion20::version20,
                EmagMirrorDBVersion21::version21,
                EmagMirrorDBVersion22::version22,
                EmagMirrorDBVersion23::version23,
                EmagMirrorDBVersion24::version24,
                EmagMirrorDBVersion25::version25,
                EmagMirrorDBVersion26::version26,
                EmagMirrorDBVersion27::version27,
                EmagMirrorDBVersion28::version28,
                EmagMirrorDBVersion29::version29,
                EmagMirrorDBVersion30::version30,
                EmagMirrorDBVersion31::version31,
                EmagMirrorDBVersion32::version32,
                EmagMirrorDBVersion33::version33,
                EmagMirrorDBVersion34::version34,
                EmagMirrorDBVersion35::version35,
                EmagMirrorDBVersion36::version36,
                EmagMirrorDBVersion37::version37,
                EmagMirrorDBVersion38::version38,
                EmagMirrorDBVersion39::version39,
                EmagMirrorDBVersion40::version40,
                EmagMirrorDBVersion41::version41,
                EmagMirrorDBVersion42::version42,
                EmagMirrorDBVersion43::version43,
                EmagMirrorDBVersion44::version44,
                EmagMirrorDBVersion45::version45,
                EmagMirrorDBVersion46::version46,
                EmagMirrorDBVersion47::version47,
                EmagMirrorDBVersion48::version48,
                EmagMirrorDBVersion49::version49,
                EmagMirrorDBVersion50::version50,
                EmagMirrorDBVersion51::version51,
                EmagMirrorDBVersion52::version52,
                EmagMirrorDBVersion53::version53,
                EmagMirrorDBVersion54::version54,
                EmagMirrorDBVersion55::version55,
                EmagMirrorDBVersion56::version56,
                EmagMirrorDBVersion57::version57,
                EmagMirrorDBVersion58::version58,
                EmagMirrorDBVersion59::version59,
                EmagMirrorDBVersion60::version60,
                EmagMirrorDBVersion61::version61,
                EmagMirrorDBVersion62::version62,
                EmagMirrorDBVersion63::version63,
                EmagMirrorDBVersion64::version64,
                EmagMirrorDBVersion65::version65,
                EmagMirrorDBVersion66::version66,
                EmagMirrorDBVersion67::version67,
                EmagMirrorDBVersion68::version68,
                EmagMirrorDBVersion69::version69,
                EmagMirrorDBVersion70::version70,
                EmagMirrorDBVersion71::version71,
                EmagMirrorDBVersion72::version72,
                EmagMirrorDBVersion73::version73,
                EmagMirrorDBVersion74::version74);
        db.writeTX(connection -> {
            // A second application starting concurrently must see the first installation after locking.
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_READ_COMMITTED);
            ProductSaleEvents.install(connection);
            return true;
        });
    }
}
