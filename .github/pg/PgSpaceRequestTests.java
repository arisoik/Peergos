package peergos.server.tests;

import org.junit.*;
import peergos.server.space.*;
import peergos.server.sql.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** JdbcSpaceRequests against a real Postgres, through the server's own kind of pool */
public class PgSpaceRequestTests {
    private final AtomicInteger asked = new AtomicInteger(), refused = new AtomicInteger(), reads = new AtomicInteger(), shortReads = new AtomicInteger();

    /** What another connection sees, so only what is committed */
    private static Map<String, String> committed() throws Exception {
        Map<String, String> res = new HashMap<>();
        try (Connection c = PgTestDb.connect(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT name, spacerequest FROM spacerequests")) {
            while (r.next())
                res.put(r.getString(1), new String(Base64.getDecoder().decode(r.getString(2))));
        }
        return res;
    }

    private JdbcSpaceRequests store() {
        PgTestDb.fresh();
        return JdbcSpaceRequests.build(PgTestDb.pool(), new PostgresCommands());
    }

    /** Several people ask, again and again, while the admin's page reads the list: what is accepted is committed */
    @Test
    public void overlappingRequestsAreKept() throws Exception {
        JdbcSpaceRequests db = store();
        int people = 3, each = 400;
        for (int p = 0; p < people; p++)
            Assert.assertTrue(db.replaceSpaceRequest("user" + p, "first".getBytes()));
        Map<String, String> want = new ConcurrentHashMap<>();
        AtomicBoolean done = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(people + 2);
        List<Future<?>> askers = new ArrayList<>(), readers = new ArrayList<>();
        for (int p = 0; p < people; p++) {
            String name = "user" + p;
            askers.add(pool.submit(() -> {
                for (int i = 0; i < each; i++) {
                    asked.incrementAndGet();
                    if (db.replaceSpaceRequest(name, (name + "-" + i).getBytes()))
                        want.put(name, name + "-" + i);
                    else
                        refused.incrementAndGet();
                }
            }));
        }
        for (int r = 0; r < 2; r++)
            readers.add(pool.submit(() -> {
                while (! done.get()) {
                    reads.incrementAndGet();
                    if (db.getSpaceRequests().size() < people)
                        shortReads.incrementAndGet();
                }
            }));
        for (Future<?> f : askers)
            f.get();
        done.set(true);
        for (Future<?> f : readers)
            f.get();
        pool.shutdown();
        PgTestDb.cutAll();
        System.out.println("MEASURED space requests of different people: " + asked + " asked, " + refused + " refused, " + reads + " reads, " + shortReads + " with people missing");
        Assert.assertEquals(want, committed());
    }

    /** One person asking twice at once: one row is left, and it is one that was accepted */
    @Test
    public void samePersonTwiceAtOnce() throws Exception {
        JdbcSpaceRequests db = store();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int bothRefused = 0;
        for (int i = 0; i < 300; i++) {
            CyclicBarrier start = new CyclicBarrier(2);
            Map<String, Future<Boolean>> both = new HashMap<>();
            for (String device : List.of("phone-" + i, "laptop-" + i))
                both.put(device, pool.submit(() -> {
                    start.await();
                    return db.replaceSpaceRequest("alice", device.getBytes());
                }));
            Set<String> accepted = new HashSet<>();
            for (Map.Entry<String, Future<Boolean>> e : both.entrySet())
                if (e.getValue().get())
                    accepted.add(e.getKey());
                else
                    refused.incrementAndGet();
            if (accepted.isEmpty())
                bothRefused++;
            else
                Assert.assertTrue(accepted + " " + committed(), accepted.contains(committed().get("alice")));
            Assert.assertEquals(1, committed().size());
        }
        pool.shutdown();
        System.out.println("MEASURED one person asking twice at once: 300 times, " + refused + " of 600 refused, both refused " + bothRefused);
    }
}
