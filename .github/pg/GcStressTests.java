package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.space.*;
import peergos.server.sql.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.asymmetric.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;
import peergos.shared.storage.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Writers that keep going back to the same few blocks, each committed before its transaction is closed, while the gc
 *  runs without a pause. No block of a committed root may ever go missing, and no write may fail. */
public class GcStressTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final boolean PG = System.getenv("GC_TEST_PG") != null;
    private static final long MILLIS = Long.parseLong(Optional.ofNullable(System.getenv("GC_TEST_MILLIS")).orElse("40000"));

    private static class LostRace extends RuntimeException {}

    private static Supplier<Connection> db() throws Exception {
        if (PG)
            return PgTestDb.pool();
        Connection c = new Sqlite.UncloseableConnection(Sqlite.build(":memory:"));
        return () -> c;
    }

    private static String why(Throwable t) {
        StringBuilder res = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            if (c instanceof SQLException s)
                res.append(s.getSQLState()).append(' ').append(String.valueOf(s.getMessage()).lines().findFirst().orElse(""));
        while (t.getCause() != null) t = t.getCause();
        return res.length() > 0 ? res.toString() : t.toString();
    }

    @Test
    public void committedBlocksStay() throws Exception {
        if (PG)
            PgTestDb.fresh();
        SqlSupplier cmds = PG ? new PostgresCommands() : new SqliteCommands();
        Path dir = Files.createTempDirectory("gc-stress");
        Map<PublicKeyHash, String> names = new ConcurrentHashMap<>();
        RamPki pki = new RamPki() {
            @Override
            public CompletableFuture<String> getUsername(PublicKeyHash key) {
                return Futures.of(names.get(key));
            }
        };
        JdbcIpnsAndSocial pointers = new JdbcIpnsAndSocial(db(), cmds);
        JdbcUsageStore usage = new JdbcUsageStore(db(), cmds);
        BlockMetadataStore metadb = new JdbcBlockMetadataStore(db(), cmds);
        Cid ourId = new Cid(1, Cid.Codec.LibP2pKey, Multihash.Type.sha2_256, crypto.random.randomBytes(32));
        FileContentAddressedStorage files = new FileContentAddressedStorage(dir.resolve("blocks"), ourId,
                JdbcTransactionStore.build(db(), cmds), (b, d, s, auth) -> Futures.of(true), new PartitionStatus() {
                    public boolean isDone() { return true; }
                    public void complete() {}
                }, crypto.hasher, "localhost");
        files.setPki(pki);
        DeletableContentAddressedStorage storage = new MetadataCachingStorage(files, metadb, usage, crypto.hasher);
        int users = 4;
        List<SigningKeyPair> signers = new ArrayList<>();
        for (int u = 0; u < users; u++) {
            SigningKeyPair s = SigningKeyPair.random(crypto.random, crypto.signer);
            PublicKeyHash owner = ContentAddressedStorage.hashKey(s.publicSigningKey);
            signers.add(s);
            names.put(owner, "user" + u);
            usage.addUserIfAbsent("user" + u);
            usage.addWriter("user" + u, owner);
        }
        GarbageCollector gc = new GarbageCollector(storage, pointers, usage, pki, dir, (a, b, c, d) -> Futures.of(true), u -> Futures.of(true), true);

        long end = System.currentTimeMillis() + MILLIS;
        AtomicLong commits = new AtomicLong(), lost = new AtomicLong(), refused = new AtomicLong(), gcs = new AtomicLong();
        Map<String, AtomicLong> writeErrors = new ConcurrentHashMap<>(), gcErrors = new ConcurrentHashMap<>();
        List<Thread> threads = new ArrayList<>();
        AtomicLong slowest = new AtomicLong();
        for (SigningKeyPair signer : signers) {
            PublicKeyHash owner = ContentAddressedStorage.hashKey(signer.publicSigningKey);
            threads.add(Thread.ofPlatform().start(() -> {
                Random r = new Random(names.get(owner).hashCode());
                List<byte[]> leaves = new ArrayList<>();
                for (int i = 0; i < 8; i++)
                    leaves.add((names.get(owner) + " leaf " + i).getBytes());
                List<byte[]> none = List.of(new byte[0]);
                MaybeMultihash current = MaybeMultihash.empty();
                Optional<byte[]> currentRaw = Optional.empty();
                long seq = 1;
                while (System.currentTimeMillis() < end) {
                    long t0 = System.nanoTime();
                    try {
                        TransactionId tid = storage.startTransaction(owner).join();
                        List<CborObject.CborMerkleLink> links = new ArrayList<>();
                        List<Cid> blocks = new ArrayList<>();
                        for (int i = 0; i < 3; i++) {
                            Cid c = storage.putRaw(owner, owner, none, List.of(leaves.get(r.nextInt(leaves.size()))), tid, x -> {}).join().get(0);
                            blocks.add(c);
                            links.add(new CborObject.CborMerkleLink(c));
                        }
                        Cid root = storage.put(owner, owner, none, List.of(new CborObject.CborList(links).serialize()), tid).join().get(0);
                        blocks.add(root);
                        if (! MaybeMultihash.of(root).equals(current)) {
                            byte[] cas = signer.signMessage(new PointerUpdate(current, MaybeMultihash.of(root), Optional.of(seq)).serialize(), SigningDomain.POINTER).join();
                            if (! pointers.setPointer(owner, currentRaw, cas).join())
                                throw new LostRace();
                            seq++;
                            current = MaybeMultihash.of(root);
                            currentRaw = Optional.of(cas);
                        }
                        storage.closeTransaction(owner, tid).join();
                        slowest.accumulateAndGet((System.nanoTime() - t0) / 1_000_000, Math::max);
                        commits.incrementAndGet();
                        // the gc may be about to delete them
                        Threads.sleep(r.nextInt(12));
                        for (Cid c : blocks)
                            if (! files.hasBlock(owner, c)) {
                                lost.incrementAndGet();
                                break;
                            }
                    } catch (LostRace e) { // a client tries again
                        refused.incrementAndGet();
                    } catch (Throwable t) {
                        writeErrors.computeIfAbsent(why(t), k -> new AtomicLong()).incrementAndGet();
                    }
                }
            }));
        }
        while (System.currentTimeMillis() < end) {
            try {
                gc.collect(x -> Futures.of(true));
                gcs.incrementAndGet();
            } catch (Throwable t) {
                gcErrors.computeIfAbsent(why(t), k -> new AtomicLong()).incrementAndGet();
            }
        }
        for (Thread t : threads)
            t.join();
        String res = (PG ? "Postgres" : "SQLite") + ": commits " + commits + ", gcs " + gcs + ", commits with a missing block " + lost
                + ", pointer updates to retry " + refused + ", failed writes " + writeErrors + ", failed gcs " + gcErrors + ", slowest write " + slowest + " ms";
        if (PG)
            try (Connection c = PgTestDb.connect(); Statement st = c.createStatement(); ResultSet r = st.executeQuery(
                    "SELECT (SELECT count(*) FROM gc_deleting), (SELECT count(*) FROM gc_collecting), (SELECT count(*) FROM transactions WHERE closed IS NOT NULL)")) {
                r.next();
                res += ", left behind: marks " + r.getInt(1) + ", collecting " + r.getInt(2) + ", closed rows " + r.getInt(3);
            }
        System.out.println("MEASURED stress " + res);
        Assert.assertEquals(res, 0, lost.get());
        Assert.assertEquals(res, Map.of().toString(), writeErrors.toString());
    }

    /** The marks alone, many at once, as several delete threads and many writers use them */
    @Test
    public void marksDontFailWrites() throws Exception {
        if (PG)
            PgTestDb.fresh();
        TransactionStore store = JdbcTransactionStore.build(db(), PG ? new PostgresCommands() : new SqliteCommands());
        Random random = new Random(3);
        List<Cid> universe = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) {
            byte[] b = new byte[32];
            random.nextBytes(b);
            universe.add(new Cid(1, Cid.Codec.DagCbor, Multihash.Type.sha2_256, b));
        }
        long end = System.currentTimeMillis() + MILLIS / 2;
        AtomicLong writes = new AtomicLong(), batches = new AtomicLong();
        Map<String, AtomicLong> errors = new ConcurrentHashMap<>();
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < 6; w++) {
            PublicKeyHash owner = new PublicKeyHash(universe.get(w));
            Random r = new Random(w);
            threads.add(Thread.ofPlatform().start(() -> {
                while (System.currentTimeMillis() < end)
                    try {
                        TransactionId tid = store.startTransaction(owner);
                        List<Multihash> mine = new ArrayList<>();
                        for (int i = 0; i < 10; i++)
                            mine.add(universe.get(r.nextInt(universe.size())));
                        store.addBlocks(mine, tid, owner);
                        store.addBlock(mine.get(0), tid, owner);
                        store.closeTransaction(owner, tid);
                        writes.incrementAndGet();
                    } catch (Throwable t) {
                        errors.computeIfAbsent("write: " + why(t), k -> new AtomicLong()).incrementAndGet();
                    }
            }));
        }
        for (int g = 0; g < 4; g++) {
            Random r = new Random(100 + g);
            threads.add(Thread.ofPlatform().start(() -> {
                while (System.currentTimeMillis() < end) {
                    String batch = UUID.randomUUID().toString();
                    try {
                        List<Cid> some = new ArrayList<>(new HashSet<>(r.ints(300, 0, universe.size()).mapToObj(universe::get).toList()));
                        try {
                            store.startDeleting(batch, some);
                            Threads.sleep(20);
                        } finally {
                            store.finishDeleting(batch);
                        }
                        batches.incrementAndGet();
                    } catch (Throwable t) {
                        errors.computeIfAbsent("gc: " + why(t), k -> new AtomicLong()).incrementAndGet();
                    }
                }
            }));
        }
        for (Thread t : threads)
            t.join();
        String res = (PG ? "Postgres" : "SQLite") + ": writes " + writes + ", batches " + batches + ", errors " + errors;
        System.out.println("MEASURED marks " + res);
        Assert.assertEquals(res, Map.of().toString(), errors.toString());
    }
}
