package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.sql.*;
import peergos.shared.*;
import peergos.shared.cbor.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.mutable.*;

import java.nio.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** JdbcIpnsAndSocial.setPointers against a real Postgres, through the server's own kind of pool */
public class PgPointerTests {
    private static final Crypto crypto = Main.initCrypto();
    private JdbcIpnsAndSocial db;

    @Before
    public void setup() {
        PgTestDb.fresh();
        db = new JdbcIpnsAndSocial(PgTestDb.pool(), new PostgresCommands());
    }

    private static PublicKeyHash key() {
        return new PublicKeyHash(Cid.buildCidV1(Cid.Codec.DagCbor, Multihash.Type.id, crypto.random.randomBytes(36)));
    }

    private static byte[] value(int i) {
        return ByteBuffer.allocate(4).putInt(i).array();
    }

    /** What another connection sees, so only what is committed */
    private static Map<String, String> committed() throws Exception {
        Map<String, String> res = new HashMap<>();
        try (Connection c = PgTestDb.connect(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT writingkey, hash FROM metadatablobs")) {
            while (r.next())
                res.put(r.getString(1), r.getString(2));
        }
        return res;
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    /** Batches of new, right, wrong and unchanged values: each lands whole when every expected value is right, else not at all */
    @Test
    public void batchesLandWholeOrNotAtAll() throws Exception {
        Random r = new Random(1684);
        List<PublicKeyHash> keys = new ArrayList<>();
        for (int i = 0; i < 12; i++)
            keys.add(key());
        Map<PublicKeyHash, byte[]> model = new HashMap<>();
        int landed = 0, refused = 0, newFirst = 0;
        for (int round = 0; round < 3000; round++) {
            Collections.shuffle(keys, r);
            int size = 1 + r.nextInt(6);
            List<Optional<byte[]>> expected = new ArrayList<>();
            List<SignedPointerUpdate> updates = new ArrayList<>();
            boolean ok = true, seenNew = false, mixed = false;
            for (PublicKeyHash k : keys.subList(0, size)) {
                Optional<byte[]> now = Optional.ofNullable(model.get(k));
                mixed |= seenNew && now.isPresent();
                seenNew |= now.isEmpty();
                boolean wrong = r.nextInt(10) == 0;
                expected.add(! wrong ? now : now.isPresent() && r.nextBoolean() ? Optional.empty() : Optional.of(value(-1 - round)));
                ok &= ! wrong;
                updates.add(new SignedPointerUpdate(k, now.isPresent() && r.nextInt(5) == 0 ? now.get() : value(round)));
            }
            Assert.assertEquals("round " + round, ok, db.setPointers(expected, updates).join());
            if (ok) {
                landed++;
                if (mixed) newFirst++;
                updates.forEach(u -> model.put(u.writer, u.signed));
            } else
                refused++;
            Map<String, String> want = new HashMap<>();
            model.forEach((k, v) -> want.put(b64(k.serialize()), b64(v)));
            Assert.assertEquals("round " + round, want, committed());
            if (round % 2 == 1) // so new and existing writers keep mixing
                for (PublicKeyHash k : new ArrayList<>(model.keySet()))
                    if (r.nextBoolean()) {
                        db.removePointer(k);
                        model.remove(k);
                    }
        }
        System.out.println("MEASURED batches: " + landed + " landed (" + newFirst + " with a new writer before an existing one), " + refused + " refused, all as expected");
    }

    /** Measured only: one writer twice in a batch */
    @Test
    public void sameWriterTwice() {
        PublicKeyHash k = key();
        for (int i = 0; i < 2; i++) {
            Optional<byte[]> now = db.getPointer(k).join();
            String res;
            try {
                res = "" + db.setPointers(List.of(now, now), List.of(new SignedPointerUpdate(k, value(10 * i + 1)), new SignedPointerUpdate(k, value(10 * i + 2)))).join();
            } catch (CompletionException e) {
                res = "error " + e.getMessage().split("\n")[0];
            }
            System.out.println("MEASURED same writer twice, " + (now.isPresent() ? "existing" : "new") + ": " + res + ", stored " + db.getPointer(k).join().map(b -> ByteBuffer.wrap(b).getInt()));
        }
    }

    @Test
    public void aBigBatch() throws Exception {
        List<Optional<byte[]>> none = new ArrayList<>(), first = new ArrayList<>();
        List<SignedPointerUpdate> updates = new ArrayList<>(), next = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            PublicKeyHash k = key();
            none.add(Optional.empty());
            first.add(Optional.of(value(i)));
            updates.add(new SignedPointerUpdate(k, value(i)));
            next.add(new SignedPointerUpdate(k, value(i + 1)));
        }
        Assert.assertTrue(db.setPointers(none, updates).join());
        Assert.assertEquals(2000, committed().size());
        Assert.assertTrue(db.setPointers(first, next).join());
        Assert.assertFalse(db.setPointers(first, next).join());
    }

    /** Many people at once, each with their own writers, by single and bulk updates: what is accepted is committed */
    @Test
    public void overlappingWritersAreCommitted() throws Exception {
        int threads = 16, each = 150;
        AtomicInteger refused = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Map<String, String> want = new ConcurrentHashMap<>();
        try {
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                boolean single = t % 2 == 0;
                all.add(pool.submit(() -> {
                    PublicKeyHash a = key(), b = key();
                    Optional<byte[]> now = Optional.empty();
                    for (int i = 0; i < each; i++) {
                        byte[] v = value(i);
                        boolean ok;
                        try {
                            ok = single ? db.setPointer(a, now, v).join() :
                                    db.setPointers(List.of(now, now), List.of(new SignedPointerUpdate(a, v), new SignedPointerUpdate(b, v))).join();
                        } catch (CompletionException e) {
                            // Postgres refuses some transactions that overlap: an error, so nothing may be stored
                            if (! String.valueOf(e.getMessage()).contains("could not serialize"))
                                throw e;
                            ok = false;
                        }
                        if (! ok) {
                            refused.incrementAndGet();
                            continue;
                        }
                        now = Optional.of(v);
                        want.put(b64(a.serialize()), b64(v));
                        if (! single)
                            want.put(b64(b.serialize()), b64(v));
                    }
                }));
            }
            for (Future<?> f : all)
                f.get();
        } finally {
            pool.shutdown();
        }
        PgTestDb.cutAll();
        System.out.println("MEASURED overlapping: " + threads * each + " updates, " + refused + " refused");
        Map<String, String> stored = committed();
        Assert.assertEquals(want, stored);
    }

    /** Measured only: how often Postgres refuses one of many overlapping updates of different writers, and which statement */
    @Test
    public void overlappingWritersManyTimes() throws Exception {
        int threads = 16, each = 150, rounds = 40;
        AtomicInteger single = new AtomicInteger(), create = new AtomicInteger(), batch = new AtomicInteger(), badRounds = new AtomicInteger();
        for (int round = 0; round < rounds; round++) {
            setup();
            int before = single.get() + create.get() + batch.get();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                boolean one = t % 2 == 0;
                all.add(pool.submit(() -> {
                    PublicKeyHash a = key(), b = key();
                    Optional<byte[]> now = Optional.empty();
                    for (int i = 0; i < each; i++) {
                        byte[] v = value(i);
                        boolean ok;
                        try {
                            ok = one ? db.setPointer(a, now, v).join() :
                                    db.setPointers(List.of(now, now), List.of(new SignedPointerUpdate(a, v), new SignedPointerUpdate(b, v))).join();
                        } catch (CompletionException e) {
                            ok = false;
                        }
                        if (ok)
                            now = Optional.of(v);
                        else
                            (one ? now.isPresent() ? single : create : batch).incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : all)
                f.get();
            pool.shutdown();
            if (single.get() + create.get() + batch.get() > before)
                badRounds.incrementAndGet();
        }
        System.out.println("MEASURED overlapping, " + rounds + " new databases: " + threads * each * rounds + " updates, refused: "
                + batch + " batches, " + single + " single updates, " + create + " single creations, in " + badRounds + " databases");
    }

    /** Devices saving to the same writer from the same old value: one may win. Measured, for old and new alike */
    @Test
    public void sameWriterRace() throws Exception {
        for (boolean pair : new boolean[] {false, true}) {
            int devices = 4, rounds = 500, several = 0, none = 0, errors = 0;
            String error = "";
            ExecutorService pool = Executors.newFixedThreadPool(devices);
            PublicKeyHash a = key(), b = key();
            Optional<byte[]> now = Optional.of(value(0));
            db.setPointers(List.of(Optional.empty(), Optional.empty()), List.of(new SignedPointerUpdate(a, value(0)), new SignedPointerUpdate(b, value(0)))).join();
            for (int i = 1; i <= rounds; i++) {
                CyclicBarrier start = new CyclicBarrier(devices);
                List<Future<Boolean>> all = new ArrayList<>();
                Optional<byte[]> old = now;
                for (int d = 0; d < devices; d++) {
                    byte[] v = value(i * devices + d);
                    all.add(pool.submit(() -> {
                        start.await();
                        return pair ?
                                db.setPointers(List.of(old, old), List.of(new SignedPointerUpdate(a, v), new SignedPointerUpdate(b, v))).join() :
                                db.setPointers(List.of(old), List.of(new SignedPointerUpdate(a, v))).join();
                    }));
                }
                int won = 0;
                for (Future<Boolean> f : all)
                    try {
                        if (f.get())
                            won++;
                    } catch (ExecutionException e) {
                        errors++;
                        Throwable t = e;
                        while (t.getCause() != null)
                            t = t.getCause();
                        error = t.toString().split("\n")[0];
                    }
                if (won > 1)
                    several++;
                if (won == 0)
                    none++;
                now = db.getPointer(a).join();
                if (pair)
                    Assert.assertArrayEquals("both of a batch land together", now.get(), db.getPointer(b).join().get());
            }
            pool.shutdown();
            System.out.println("MEASURED same writer race, " + (pair ? "two pointers" : "one pointer") + ": of " + rounds + " rounds, "
                    + several + " told more than one device it had saved, " + none + " told none, " + errors + " errors " + error);
        }
    }
}
