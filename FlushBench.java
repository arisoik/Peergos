import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.StandardOpenOption.*;

/** What each way of getting a new file onto the disk costs: written to a temp file, forced, moved into place */
public class FlushBench {
    interface Writer { void write(Path tmp, byte[] data) throws Exception; }

    static void through(Path tmp, byte[] data, boolean force, OpenOption... options) throws Exception {
        try (FileChannel c = FileChannel.open(tmp, options)) {
            ByteBuffer b = ByteBuffer.wrap(data);
            while (b.hasRemaining())
                c.write(b);
            if (force)
                c.force(true);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Map<String, Writer> ways = new LinkedHashMap<>();
        ways.put("not forced", (t, d) -> Files.write(t, d, TRUNCATE_EXISTING, CREATE, WRITE));
        ways.put("write, open again, force", (t, d) -> {
            Files.write(t, d, TRUNCATE_EXISTING, CREATE, WRITE);
            try (FileChannel c = FileChannel.open(t, WRITE)) { c.force(true); }
        });
        ways.put("write and force, one open", (t, d) -> through(t, d, true, TRUNCATE_EXISTING, CREATE, WRITE));
        ways.put("write-through (DSYNC)", (t, d) -> through(t, d, false, TRUNCATE_EXISTING, CREATE, WRITE, DSYNC));
        for (int warm = 0; warm < 2; warm++)
            for (String where : args)
                for (Map.Entry<String, Writer> way : ways.entrySet()) {
                    Path dir = Files.createTempDirectory(Path.of(where), "flush");
                    StringBuilder out = new StringBuilder();
                    for (int[] job : new int[][]{{1000, 100, 1}, {1000, 400, 50}, {5 * 1024 * 1024, 20, 1}}) {
                        byte[] data = new byte[job[0]];
                        new Random(1).nextBytes(data);
                        long start = System.nanoTime();
                        try (ExecutorService pool = Executors.newFixedThreadPool(job[2])) {
                            List<Future<?>> all = new ArrayList<>();
                            for (int i = 0; i < job[1]; i++) {
                                String name = job[0] + "-" + job[2] + "-" + i;
                                all.add(pool.submit(() -> {
                                    Path parent = Files.createDirectories(dir.resolve(name.substring(name.length() - 1)));
                                    Path tmp = parent.resolve(name + ".tmp");
                                    way.getValue().write(tmp, data);
                                    Files.move(tmp, parent.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                                    if (! windows && ! way.getKey().equals("not forced"))
                                        try (FileChannel c = FileChannel.open(parent, READ)) { c.force(true); }
                                    return null;
                                }));
                            }
                            for (Future<?> f : all) f.get();
                        }
                        out.append(String.format("  %8.2f ms", (System.nanoTime() - start) / 1e6 / job[1]));
                    }
                    if (warm == 1)
                        System.out.printf("%-30s %-28s%s%n", dir.getParent(), way.getKey(), out);
                }
        System.out.println("columns: a file, for 1 KB one at a time | 1 KB, 50 at once | 5 MiB one at a time");
    }
}
