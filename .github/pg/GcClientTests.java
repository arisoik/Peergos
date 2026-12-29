package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.corenode.*;
import peergos.server.space.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.corenode.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/** An ordinary client deletes a file while the gc is between its last check and its first batch, then signs in again */
public class GcClientTests {
    static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    static class Hooked extends DelegatingDeletableStorage {
        final PublicKeyHash user;
        Runnable client;
        PublicKeyHash current;
        int looks = 0;
        Set<Cid> listed = new HashSet<>();

        Hooked(DeletableContentAddressedStorage target, PublicKeyHash user, Runnable client) {
            super(target);
            this.user = user;
            this.client = client;
        }

        @Override
        public ContentAddressedStorage directToOrigin() { return this; }

        @Override
        public synchronized List<Cid> getOpenTransactionBlocks(PublicKeyHash owner) {
            if (! owner.equals(current)) looks = 0;
            current = owner;
            looks++;
            return super.getOpenTransactionBlocks(owner);
        }

        synchronized void beforeDeleting(List<Cid> blocks) {
            if (! user.equals(current) || looks < 2 || client == null) return;
            listed.addAll(blocks);
            Runnable r = client;
            client = null;
            r.run();
        }

        @Override
        public Set<Cid> startDeleting(String batch, List<Cid> blocks) {
            beforeDeleting(blocks);
            return super.startDeleting(batch, blocks);
        }
    }

    @Test
    public void accountStaysWhole() throws Exception {
        int trials = 10;
        Random random = new Random(1);
        Args args = UserTests.buildArgs().with("useIPFS", "false").with("enable-gc", "false");
        UserService service = PgTestDb.pkiAndPostgresNode(args).localApi;
        Crypto crypto = Main.initCrypto();
        NetworkAccess network = NetworkAccess.buildBuffered(service.storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages, crypto.hasher, Arrays.asList("peergos"), false);
        int lost = 0;
        for (int t = 0; t < trials; t++) {
            String name = PeergosNetworkUtils.generateUsername(random), password = PeergosNetworkUtils.generatePassword();
            UserContext user = PeergosNetworkUtils.ensureSignedUp(name, password, network.clear(), crypto);
            user.getUserRoot().join().mkdir("world", user.network, false, user.mirrorBatId(), crypto).join();
            Path dir = PathUtil.get(name, "world");
            for (int i = 0; i < 40; i++) {
                byte[] data = ("file " + i).getBytes();
                user.getByPath(dir).join().get().uploadOrReplaceFile("f" + i, AsyncReader.build(data), data.length, user.network, crypto, () -> false, x -> {}).join();
            }
            String last = "f39";
            Runnable deleteOne = () -> {
                Path p = dir.resolve(last);
                user.getByPath(p).join().get().remove(user.getByPath(dir).join().get(), p, user).join();
            };
            GarbageCollector gc = service.gc;
            DeletableContentAddressedStorage target = (DeletableContentAddressedStorage) field(gc, "storage");
            Hooked hooked = new Hooked(target, user.signer.publicKeyHash, deleteOne);
            new GarbageCollector(hooked, (JdbcIpnsAndSocial) field(gc, "pointers"), (UsageStore) field(gc, "usage"), (CoreNode) field(gc, "core"),
                    Files.createTempDirectory("rv-gc"), (c, r, n, u) -> Futures.of(true), u -> Futures.of(true), false).collect(x -> Futures.of(true));
            if (hooked.client != null) throw new IllegalStateException("the delete never ran");
            String outcome;
            try {
                UserContext again = UserContext.signIn(name, password, m -> { throw new IllegalStateException("mfa"); }, network.clear(), crypto).join();
                FileWrapper folder = again.getByPath(dir).join().orElseThrow(() -> new IllegalStateException("folder gone"));
                Set<FileWrapper> kids = folder.getChildren(crypto.hasher, again.network).join();
                Set<String> names = kids.stream().map(FileWrapper::getName).collect(Collectors.toSet());
                for (int i = 0; i < 39; i++) {
                    if (! names.contains("f" + i)) throw new IllegalStateException("f" + i + " is gone (" + names.size() + " of 39 listed)");
                    FileWrapper f = again.getByPath(dir.resolve("f" + i)).join().get();
                    byte[] back = Serialize.readFully(f.getInputStream(again.network, crypto, x -> {}).join(), f.getSize()).join();
                    if (! Arrays.equals(back, ("file " + i).getBytes())) throw new IllegalStateException("f" + i + " differs");
                }
                outcome = "ok";
            } catch (Throwable e) {
                Throwable c = e;
                while (c.getCause() != null) c = c.getCause();
                outcome = "LOST: " + c.getMessage();
                lost++;
            }
            System.out.println("TRIAL " + t + " " + outcome);
        }
        String res = "accounts damaged: " + lost + " of " + trials;
        System.out.println("MEASURED client Postgres: " + res);
        Assert.assertEquals(res, 0, lost);
    }
}
