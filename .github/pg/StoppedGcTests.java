package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;

import java.sql.*;
import java.util.*;
import java.util.function.*;

/** A gc that ended before it finished leaves its row; the next gc a day later clears it, and not that of a running one */
public class StoppedGcTests {
    private static final boolean PG = System.getenv("GC_TEST_PG") != null;
    private static final Crypto crypto = Main.initCrypto();

    private static Cid random() {
        return new Cid(1, Cid.Codec.Raw, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
    }

    @Test
    public void rowIsClearedAfterADay() throws Exception {
        if (PG)
            PgTestDb.fresh();
        Connection one = PG ? null : new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
        Supplier<Connection> db = PG ? PgTestDb.pool() : () -> one;
        TransactionStore store = JdbcTransactionStore.build(db, PG ? new PostgresCommands() : new SqliteCommands());
        PublicKeyHash owner = new PublicKeyHash(random()), other = new PublicKeyHash(random());
        long day = 24 * 3600_000L;
        store.startCollecting(owner, "stopped");
        store.startCollecting(other, "running");
        write(store, owner);
        write(store, other);
        int kept = store.getOpenTransactionBlocks(owner).size();
        store.clearOldTransactions(owner, System.currentTimeMillis() - day); // the next gc, soon after
        int soon = store.getOpenTransactionBlocks(owner).size();
        try (Connection c = db.get(); Statement s = c.createStatement()) { // a day later
            c.setAutoCommit(true);
            s.executeUpdate("UPDATE gc_collecting SET time = time - " + (day + 1000) + " WHERE owner = '" + owner + "'");
        }
        store.clearOldTransactions(owner, System.currentTimeMillis() - day);
        store.startCollecting(owner, "next");
        int cleared = store.getOpenTransactionBlocks(owner).size();
        store.finishCollecting(owner, "next");
        write(store, owner);
        int after = store.getOpenTransactionBlocks(owner).size(), others = store.getOpenTransactionBlocks(other).size();
        String res = "kept while collecting " + kept + ", after the next gc " + soon + ", after the first gc a day later " + cleared
                + ", of a write after that " + after + ", another user's, being collected, " + others;
        System.out.println("MEASURED stopped gc " + (PG ? "Postgres" : "SQLite") + ": closed rows " + res);
        Assert.assertEquals(res, List.of(1, 1, 0, 0, 1), List.of(kept, soon, cleared, after, others));
    }

    private static void write(TransactionStore store, PublicKeyHash owner) {
        TransactionId tid = store.startTransaction(owner);
        store.addBlock(random(), tid, owner);
        store.closeTransaction(owner, tid);
    }
}
