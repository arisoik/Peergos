#!/usr/bin/env bash
# Run from a Peergos checkout: points the pointer store and server tests at the CI job's Postgres, and lists in
# pg-classes.txt the test classes that now run on it.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
T=src/peergos/server/tests
cp "$here/PgTestDb.java" "$T/PgTestDb.java"
: > pg-classes.txt

# the pointer store's own tests, as they are in the PR, for every tree: the server's pool instead of an in-memory SQLite
cp "$here/../../$T/JdbcIpnsAndSocialTests.java" "$here/PgPointerTests.java" "$here/PgSpaceRequestTests.java" "$here/PgJoinTests.java" "$T/"
f="$T/JdbcIpnsAndSocialTests.java"
sed -i \
    -e 's/new Sqlite\.UncloseableConnection(Sqlite\.build(":memory:"))/PgTestDb.fresh()/' \
    -e 's/new Sqlite\.UncloseableConnection(Sqlite\.build(file\.toString()))/PgTestDb.fresh()/' \
    -e 's/try (Connection reader = Sqlite\.build(file\.toString()))/try (Connection reader = PgTestDb.connect())/' \
    -e 's/new JdbcIpnsAndSocial(() -> conn, commands)/new JdbcIpnsAndSocial(PgTestDb.pool(), commands)/' \
    -e 's/new JdbcIpnsAndSocial(() -> conn, new SqliteCommands())/new JdbcIpnsAndSocial(PgTestDb.pool(), new PostgresCommands())/' \
    -e 's/new SqliteCommands()/new PostgresCommands()/' \
    "$f"
# on Postgres some overlapping updates are refused, so PgPointerTests.overlappingWritersAreCommitted does this one there
sed -i 's/public void overlappingUpdatesAreCommitted()/@org.junit.Ignore public void overlappingUpdatesAreCommitted()/' "$f"
if grep -q -E 'Sqlite\.build|SqliteCommands' "$f"; then
    echo "NOT PATCHED:"; grep -n -E 'Sqlite\.build|SqliteCommands' "$f"; exit 1
fi
printf '%s\n' JdbcIpnsAndSocialTests PgPointerTests PgSpaceRequestTests PgJoinTests >> pg-classes.txt

# server tests: a normal (non PKI) node with every database on Postgres, using a PKI node on SQLite; Main is not changed
for c in BulkCommitWriteTests ConcurrentWriterAtomicityTests RevokedWriterTests ReplaceLargeFileTests MultiUserTests slow/PostgresUserTests; do
    f="$T/$c.java"
    [ -f "$f" ] || { echo "not in this tree: $c"; continue; }
    sed -i -e 's/Main\.PKI_INIT\.main(args)\.localApi/PgTestDb.pkiAndPostgresNode(args).localApi/' "$f"
    if grep -q 'PKI_INIT' "$f" || ! grep -q 'PgTestDb.pkiAndPostgresNode' "$f"; then echo "NOT PATCHED: $c"; exit 1; fi
    echo "$c" >> pg-classes.txt
done

# the candidate for two saves racing on one writer: SERIALIZABLE, as in setPointer, and a lost race is a refusal
if [ "${1:-}" = serializable ]; then
    python3 - <<'P'
p = 'src/peergos/server/corenode/JdbcIpnsAndSocial.java'
s = open(p).read()
at = s.index('CompletableFuture<Boolean> setPointers(')
a = 'PreparedStatement stmt = conn.prepareStatement(sql)) {\n'
i = s.index(a, at) + len(a)
s = s[:i] + '            conn.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);\n' + s[i:]
b = '            return Futures.errored(new RuntimeException(sqe));'
j = s.index(b, i)
s = s[:j] + '            if ("40001".equals(sqe.getSQLState()))\n                return CompletableFuture.completedFuture(false);\n' + s[j:]
open(p, 'w').write(s)
P
    git diff -- src/peergos/server/corenode/JdbcIpnsAndSocial.java
fi

cat pg-classes.txt
