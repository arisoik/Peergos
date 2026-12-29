# Run from a Peergos checkout, with this folder's harness beside it: points the gc tests and the server tests at the job's Postgres
import os, re, shutil
here = os.path.dirname(os.path.abspath(__file__))
T = 'src/peergos/server/tests/'
master = 'startDeleting' not in open('src/peergos/server/storage/TransactionStore.java').read()
for f in ('PgTestDb', 'GcStressTests') + (() if master else ('GcClientTests', 'StoppedGcTests')):
    shutil.copy(os.path.join(here, f + '.java'), T)
if master: # has no deletion marks to test
    f = T + 'GcStressTests.java'
    s = open(f).read()
    open(f, 'w').write(s[:s.index('    /** The marks alone')] + '}\n')
else:
    shutil.copy(os.path.join(here, '../..', T, 'GCConcurrentWriteTests.java'), T)

def edit(name, *subs):
    s = open(T + name + '.java').read()
    for a, b in subs:
        s, n = re.subn(a, b, s)
        assert n > 0, (name, a)
        print(name, n, a)
    open(T + name + '.java', 'w').write(s)

# every store shares one database, through the server's pool; what the gc marks as reachable stays in its own SQLite file
if not master: edit('GCConcurrentWriteTests',
     (r'Connection instance = new Sqlite\.UncloseableConnection\(Sqlite\.build\(":memory:"\)\);\n\s*return \(\) -> instance;', 'return PgTestDb.pool();'),
     (r'SqliteCommands cmds = new SqliteCommands\(\);', 'PgTestDb.fresh();\n        PostgresCommands cmds = new PostgresCommands();'))
edit('GCTests',
     (r'SqliteCommands cmds = new SqliteCommands\(\);', 'PgTestDb.fresh();\n        PostgresCommands cmds = new PostgresCommands();'),
     (r'BlockMetadataStore metadb = new JdbcBlockMetadataStore\(getDb\(\), new SqliteCommands\(\)\)', 'PgTestDb.fresh();\n        BlockMetadataStore metadb = new JdbcBlockMetadataStore(PgTestDb.pool(), new PostgresCommands())'),
     (r'(new Jdbc\w+|JdbcTransactionStore\.build)\(getDb\(\), cmds\)', r'\1(PgTestDb.pool(), cmds)'))
edit('linux/S3MirrorGcTests',
     (r'Connection conn = new Sqlite\.UncloseableConnection\(Sqlite\.build\(":memory:"\)\);\n\s*return \(\) -> conn;', 'return PgTestDb.pool();'),
     (r'SqlSupplier cmds = new SqliteCommands\(\);', 'PgTestDb.fresh();\n        SqlSupplier cmds = new PostgresCommands();'))
for c in ('BulkCommitWriteTests', 'ConcurrentWriterAtomicityTests', 'RevokedWriterTests', 'ReplaceLargeFileTests'):
    edit(c, (r'Main\.PKI_INIT\.main\(args\)\.localApi', 'PgTestDb.pkiAndPostgresNode(args).localApi'))
