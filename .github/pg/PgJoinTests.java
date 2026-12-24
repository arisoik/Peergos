package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** People save while others sign up, on a server with every database on Postgres. Then all its connections are cut, as
 *  when it stops, and everyone signs in and finds their files. */
public class PgJoinTests {
    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false").with("max-daily-signups", "100000000").with("max-users", "2000");

    private static NetworkAccess network(UserService s) {
        return NetworkAccess.buildBuffered(s.storage, s.bats, s.coreNode, s.account, s.mutable, 0, s.social,
                s.controller, s.usage, s.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void nobodyLosesAnything() throws Exception {
        UserService service = PgTestDb.pkiAndPostgresNode(args).localApi;
        Map<String, Integer> saved = new ConcurrentSkipListMap<>();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(9);
        List<UserContext> savers = new ArrayList<>();
        for (int i = 0; i < 6; i++)
            savers.add(UserContext.signUp("saver" + i, "password", "", network(service), crypto).join());
        for (UserContext c : savers) {
            saved.put(c.username, 0);
            pool.submit(() -> {
                for (int f = 0; ! stop.get(); f++)
                    try {
                        byte[] d = ("file " + f).getBytes();
                        c.getUserRoot().join().uploadOrReplaceFile("d" + f, AsyncReader.build(d), d.length, c.network, crypto, () -> false, x -> {}).join();
                        saved.merge(c.username, 1, Integer::sum);
                    } catch (Throwable t) {
                        errors.merge("save: " + shortly(t), 1, Integer::sum);
                    }
            });
        }
        for (int j = 0; j < 3; j++) {
            int me = j;
            pool.submit(() -> {
                for (int n = 0; ! stop.get(); n++)
                    try {
                        UserContext.signUp("new" + me + "x" + n, "password", "", network(service), crypto).join();
                        saved.put("new" + me + "x" + n, 0);
                    } catch (Throwable t) {
                        errors.merge("sign up: " + shortly(t), 1, Integer::sum);
                    }
            });
        }
        Thread.sleep(180_000);
        stop.set(true);
        pool.shutdown();
        Assert.assertTrue(pool.awaitTermination(120, TimeUnit.SECONDS));
        int cut = PgTestDb.cutAll();
        int in = 0, seen = 0, total = saved.values().stream().mapToInt(x -> x).sum();
        for (String name : saved.keySet()) {
            for (int attempt = 0; ; attempt++)
                try {
                    UserContext c = UserContext.signIn(name, "password", m -> null, network(service), crypto).join();
                    in++;
                    seen += c.getUserRoot().join().getChildren(crypto.hasher, c.network).join().stream().filter(x -> x.getName().matches("d[0-9]+")).count();
                    break;
                } catch (Throwable t) {
                    // the first uses of a cut connection fail
                    if (attempt == 5) {
                        errors.merge("sign in: " + shortly(t), 1, Integer::sum);
                        break;
                    }
                    Thread.sleep(500);
                }
        }
        System.out.println("MEASURED server: " + cut + " connections cut, " + in + " of " + saved.size() + " can sign in, "
                + seen + " of " + total + " saved files there, errors " + errors);
        Assert.assertEquals(saved.size(), in);
        Assert.assertTrue(seen + " of " + total, seen >= total);
    }

    private static String shortly(Throwable t) {
        while (t.getCause() != null)
            t = t.getCause();
        String m = String.valueOf(t).split("\n")[0];
        return m.substring(0, Math.min(140, m.length()));
    }
}
