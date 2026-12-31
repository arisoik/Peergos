package peergos.server.tests;

import org.junit.*;
import peergos.server.*;
import peergos.server.storage.*;
import peergos.server.util.*;
import peergos.shared.*;
import peergos.shared.crypto.*;
import peergos.shared.crypto.hash.*;
import peergos.shared.io.ipfs.*;
import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.user.fs.*;
import peergos.shared.util.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static peergos.server.tests.PeergosNetworkUtils.*;

/** Whoever was removed as a follower can't open what they had been given through a group, also when the removal
 *  was cut off after any of its writes and completed later. */
public class InterruptedFollowerRemovalTests {

    private static final Crypto crypto = Main.initCrypto();
    private static final Args args = UserTests.buildArgs().with("useIPFS", "false");
    private static final Random random = new Random(29);
    private static FailingStorage storage;
    private static NetworkAccess network;

    @BeforeClass
    public static void init() {
        UserService service = Main.PKI_INIT.main(args).localApi;
        storage = new FailingStorage(service.storage);
        network = NetworkAccess.buildBuffered(storage, service.bats, service.coreNode, service.account,
                service.mutable, 0, service.social, service.controller, service.usage, service.serverMessages,
                crypto.hasher, Arrays.asList("peergos"), false);
    }

    @Test
    public void everyWrite() {
        String password = generatePassword();
        UserContext sharer = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext kept = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        friendBetweenGroups(List.of(sharer), List.of(kept));
        SocialState social = sharer.getSocialState().join();
        String custom = sharer.createGroup("group", Set.of(kept.username)).join();
        Path home = PathUtil.get(sharer.username);
        boolean isWindows = System.getProperty("os.name").startsWith("Windows"); // which has no names that end with a space
        List<Path> shared = List.of(home.resolve("friends"), home.resolve("followers"), home.resolve(isWindows ? "custom" : "ends with a space "));
        for (Path dir : shared)
            sharer.getUserRoot().join().mkdir(dir.getFileName().toString(), sharer.network, false, sharer.mirrorBatId(), crypto).join();
        sharer.shareReadAccessWith(shared.get(0), Set.of(social.getFriendsGroupUid())).join();
        sharer.shareReadAccessWith(shared.get(1), Set.of(social.getFollowersGroupUid())).join();
        sharer.shareReadAccessWith(shared.get(2), Set.of(custom)).join();

        boolean finished = false;
        for (int writes = 0; ! finished; writes++) {
            UserContext removed = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
            friendBetweenGroups(List.of(sharer), List.of(removed));
            sharer.addGroupMembers(custom, Set.of(removed.username)).join();
            List<AbsoluteCapability> captured = new ArrayList<>();
            for (Path dir : shared)
                captured.add(removed.getByPath(dir).join().get().getPointer().capability);

            storage.writesLeft = writes;
            try {
                signIn(sharer.username, password).removeFollower(removed.username).join();
                finished = true;
            } catch (Exception cutOff) {}
            storage.writesLeft = Integer.MAX_VALUE;
            sharer = signIn(sharer.username, password);
            if (! finished)
                sharer.removeFollower(removed.username).join();

            for (int i = 0; i < captured.size(); i++) {
                Assert.assertTrue(shared.get(i) + " after " + writes + " writes",
                        network.clear().getFile(captured.get(i), sharer.username).join().isEmpty());
                Assert.assertTrue("kept " + shared.get(i) + " after " + writes + " writes",
                        signIn(kept.username, password).getByPath(shared.get(i)).join().isPresent());
            }
        }
    }

    /** Only the owner of a file can give it new keys, and one that was passed on to a group doesn't hold up the rest */
    @Test
    public void aFriendsFilePassedOnToAGroup() {
        String password = generatePassword();
        UserContext sharer = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext kept = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext removed = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        friendBetweenGroups(List.of(sharer), List.of(kept, removed));
        Path theirs = mkdir(kept, "theirs"), own = mkdir(sharer, "own");
        kept.shareReadAccessWith(theirs, Set.of(sharer.username)).join();
        Assert.assertTrue(sharer.getByPath(theirs).join().isPresent());
        String friends = sharer.getSocialState().join().getFriendsGroupUid();
        sharer.shareReadAccessWith(theirs, Set.of(friends)).join();
        sharer.shareReadAccessWith(own, Set.of(friends)).join();
        AbsoluteCapability captured = signIn(removed.username, password).getByPath(own).join().get().getPointer().capability;

        signIn(sharer.username, password).removeFollower(removed.username).join();
        Assert.assertTrue(network.clear().getFile(captured, sharer.username).join().isEmpty());
        Assert.assertTrue(signIn(kept.username, password).getByPath(own).join().isPresent());
    }

    /** What they could write to by name gets a new signing key, also when a group they were in can read it */
    @Test
    public void readByAGroupAndWrittenByName() {
        String password = generatePassword();
        UserContext sharer = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext removed = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        friendBetweenGroups(List.of(sharer), List.of(removed));
        Path dir = mkdir(sharer, "dir");
        sharer.shareReadAccessWith(dir, Set.of(sharer.getSocialState().join().getFriendsGroupUid())).join();
        sharer.shareWriteAccessWith(dir, Set.of(removed.username)).join();
        PublicKeyHash writer = signIn(removed.username, password).getByPath(dir).join().get().writer();

        signIn(sharer.username, password).removeFollower(removed.username).join();
        sharer = signIn(sharer.username, password);
        Assert.assertNotEquals(writer, sharer.getByPath(dir).join().get().writer());
        Assert.assertTrue(sharer.sharedWith(dir).join().writeAccess.isEmpty());
    }

    /** Renaming a folder used to leave the records of what is in it, and of what a link holds, at the old path. Whoever
     *  stays and whoever has the link keep what they had, and get nothing else that is at the old path by now. */
    @Test
    public void recordsAtAnOldPath() {
        String password = generatePassword();
        UserContext sharer = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext kept = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext removed = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        friendBetweenGroups(List.of(sharer), List.of(kept, removed));
        Path inFolder = mkdir(sharer, "folder/inside"), byName = mkdir(sharer, "folder/by name");
        Path linked = mkdir(sharer, "linked"), other = mkdir(sharer, "other");
        Set<String> friends = Set.of(sharer.getSocialState().join().getFriendsGroupUid());
        sharer.shareReadAccessWith(inFolder, friends).join();
        sharer.shareReadAccessWith(linked, friends).join();
        Set<String> group = Set.of(sharer.createGroup("group", Set.of(removed.username)).join());
        sharer.shareReadAccessWith(byName, group).join();
        sharer.shareWriteAccessWith(byName, Set.of(kept.username)).join();
        String link = sharer.createSecretLink(List.of(linked.toString(), other.toString()), List.of(), Optional.empty(),
                Optional.empty(), "", false).join().toLinkString(sharer.signer.publicKeyHash);
        LinkProperties before = sharer.sharedWith(linked).join().links.iterator().next();

        Path home = PathUtil.get(sharer.username), renamedOther = home.resolve("renamed-other");
        Path renamedInFolder = home.resolve("renamed/inside"), renamedByName = home.resolve("renamed/by name");
        sharer = signIn(sharer.username, password);
        rename(sharer, inFolder.getParent(), "renamed");
        rename(sharer, other, "renamed-other");
        mkdir(sharer, "other");
        UserContext old = signIn(sharer.username, password);
        String username = kept.username;
        old.network.synchronizer.applyComplexUpdate(old.signer.publicKeyHash, old.getUserRoot().join().signingPair(),
                (s, c) -> old.sharedWithCache.clearSharedWith(renamedInFolder, s, c, old.network)
                        .thenCompose(s2 -> old.sharedWithCache.addSharedWith(SharedWithCache.Access.READ, inFolder, friends, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.clearSharedWith(renamedByName, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.addSharedWith(SharedWithCache.Access.READ, byName, group, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.addSharedWith(SharedWithCache.Access.WRITE, byName, Set.of(username), s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.removeSecretLink(linked, before.label, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.addSecretLink(linked, before, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.removeSecretLink(renamedOther, before.label, s2, c, old.network))
                        .thenCompose(s2 -> old.sharedWithCache.addSecretLink(other, before, s2, c, old.network))).join();

        signIn(sharer.username, password).removeFollower(removed.username).join();
        kept = signIn(kept.username, password);
        Assert.assertTrue(kept.getByPath(renamedInFolder).join().isPresent());
        Assert.assertTrue(kept.getByPath(renamedByName).join().get().isWritable());
        Assert.assertTrue(kept.getByPath(linked).join().isPresent());
        UserContext guest = UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertTrue(guest.getByPath(linked).join().isPresent());
        Assert.assertTrue(guest.getByPath(renamedOther).join().isPresent());
        Assert.assertTrue(guest.getByPath(other).join().isEmpty());
        Assert.assertTrue(signIn(sharer.username, password).sharedWith(other).join().links.isEmpty());
    }

    /** Our record of something in a folder stays at the old path when somebody else who can write there renames it. Who
     *  has it by name and who has a link to it keep it, and the link doesn't get what is at the old path by now. */
    @Test
    public void renamedByTheRemoved() {
        String password = generatePassword();
        UserContext sharer = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext kept = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        UserContext removed = ensureSignedUp(generateUsername(random), password, network.clear(), crypto);
        friendBetweenGroups(List.of(sharer), List.of(kept, removed));
        Path plan = mkdir(sharer, "team/plan"), renamed = plan.resolveSibling("renamed");
        sharer.shareWriteAccessWith(plan.getParent(), Set.of(sharer.createGroup("group", Set.of(removed.username)).join())).join();
        sharer.shareReadAccessWith(plan, Set.of(kept.username)).join();
        String link = sharer.createSecretLink(plan.toString(), false, Optional.empty(), Optional.empty(), "", false).join()
                .toLinkString(sharer.signer.publicKeyHash);

        removed = signIn(removed.username, password);
        rename(removed, plan, "renamed");
        removed.getByPath(plan.getParent()).join().get().mkdir("plan", removed.network, false, Optional.empty(), crypto).join();

        signIn(sharer.username, password).removeFollower(removed.username).join();
        Assert.assertTrue(signIn(kept.username, password).getByPath(renamed).join().isPresent());
        UserContext guest = UserContext.fromSecretLinkV2(link, () -> Futures.of(""), network.clear(), crypto).join();
        Assert.assertTrue(guest.getByPath(renamed).join().isPresent());
        Assert.assertTrue(guest.getByPath(plan).join().isEmpty());
    }

    private static Path mkdir(UserContext owner, String path) {
        owner.getUserRoot().join().getOrMkdirs(PathUtil.get(path), owner.network, false, owner.mirrorBatId(), crypto).join();
        return PathUtil.get(owner.username).resolve(path);
    }

    private static void rename(UserContext owner, Path path, String name) {
        owner.getByPath(path).join().get().rename(name, owner.getByPath(path.getParent()).join().get(), path, owner).join();
    }

    private static UserContext signIn(String username, String password) {
        return ensureSignedUp(username, password, network.clear(), crypto);
    }

    private static class FailingStorage extends DelegatingStorage {
        private final ContentAddressedStorage target;
        volatile int writesLeft = Integer.MAX_VALUE;

        FailingStorage(ContentAddressedStorage target) {
            super(target);
            this.target = target;
        }

        @Override
        public ContentAddressedStorage directToOrigin() {
            return this;
        }

        @Override
        public CompletableFuture<List<Cid>> bulkCommit(PublicKeyHash owner, BulkCommit commit) {
            if (writesLeft-- <= 0)
                return Futures.errored(new IllegalStateException("cut off"));
            return target.bulkCommit(owner, commit);
        }
    }
}
