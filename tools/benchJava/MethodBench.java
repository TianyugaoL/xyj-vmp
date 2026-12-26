import com.sun.management.ThreadMXBean;
import demo.Score;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.IntBinaryOperator;

/** Run on JDK 17 against a single original or translated Score JAR. */
class MethodBench {
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static volatile long sink;

    private static void measure(String name, int count, IntBinaryOperator method) {
        long[] times = new long[11];
        long[] bytes = new long[times.length];
        long expected = 0;
        for (int round = -10; round < times.length; round++) {
            long checksum = 0;
            long allocated = MEMORY.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            for (int i = 0; i < count; i++) {
                checksum = checksum * 31 + method.applyAsInt((i & 1) == 0 ? i * 65537 : -i * 65537, i & 15);
            }
            long elapsed = System.nanoTime() - start;
            long used = MEMORY.getCurrentThreadAllocatedBytes() - allocated;
            sink = checksum;
            if (round == -10) expected = checksum;
            if (checksum != expected) throw new AssertionError(name);
            if (round >= 0) {
                times[round] = elapsed;
                bytes[round] = used;
            }
        }
        Arrays.sort(times);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "%s ns/call=%.1f B/call=%.1f checksum=%d%n", name,
                (double) times[times.length / 2] / count, (double) bytes[bytes.length / 2] / count, expected);
    }

    public static void main(String[] args) {
        if (MEMORY == null || !MEMORY.isThreadAllocatedMemorySupported()) {
            throw new UnsupportedOperationException("Thread allocation measurements unavailable");
        }
        if (!MEMORY.isThreadAllocatedMemoryEnabled()) MEMORY.setThreadAllocatedMemoryEnabled(true);
        if (args.length == 1 && args[0].equals("switch")) {
            int[] sparse = {Integer.MIN_VALUE, -1000000, -50000, -10000, -1024, -7, 100, 500,
                    1024, 65536, 1000000, Integer.MAX_VALUE, 0, 1, -1, 101};
            measure("monthDays", 100000, (x, i) -> Score.monthDays(i, (x >>> 4) & 1));
            measure("adjust", 100000, (x, i) -> Score.adjust(i - 3, x));
            measure("reward", 100000, (x, i) -> Score.reward(sparse[i], x));
            measure("default", 100000, (x, i) -> Score.reward(200 + i, x));
            measure("distance", 100000, Score::distance);
            measure("total", 20000, Score::total);
            return;
        }
        measure("distance", 100000, Score::distance);
        measure("nested", 30000, Score::nested);
        measure("total", 20000, Score::total);
    }
}
