import org.junit.runner.*;
import org.junit.runner.manipulation.Filter;
import org.junit.runner.notification.*;
import java.util.*;

/** RunMethods <test class> [method...]: run the named methods (all when none) of one JUnit 4 class. */
public class RunMethods {
    public static void main(String[] a) throws Exception {
        Class<?> c = Class.forName(a[0]);
        Set<String> names = new HashSet<>(Arrays.asList(Arrays.copyOfRange(a, 1, a.length)));
        Request r = Request.aClass(c).filterWith(new Filter() {
            public boolean shouldRun(Description d) {
                if (d.getMethodName() == null)
                    return true;
                return names.isEmpty() || names.contains(d.getMethodName().replaceAll("\\[.*\\]$", ""));
            }
            public String describe() { return "methods " + names; }
        });
        JUnitCore core = new JUnitCore();
        core.addListener(new RunListener() {
            long start;
            public void testStarted(Description d) { start = System.currentTimeMillis(); System.err.println("START " + d.getDisplayName()); }
            public void testFinished(Description d) { System.err.println("END " + d.getDisplayName() + " " + (System.currentTimeMillis() - start) + "ms"); }
            public void testFailure(Failure f) { System.err.println("FAILED " + f.getDescription().getDisplayName()); }
        });
        Result res = core.run(r);
        for (Failure f : res.getFailures()) {
            System.err.println("=== FAIL " + f.getTestHeader());
            System.err.println(f.getTrace());
        }
        System.err.println("RESULT run " + res.getRunCount() + " failed " + res.getFailureCount() + " ignored " + res.getIgnoreCount());
        System.exit(res.wasSuccessful() ? 0 : 1);
    }
}
