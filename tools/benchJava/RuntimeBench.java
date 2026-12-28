import cn.xingyeji.vmp.vm.assembly.VmAssembler;
import cn.xingyeji.vmp.vm.model.VmProgram;
import cn.xingyeji.vmp.vm.runtime.VmEnvironment;
import cn.xingyeji.vmp.vm.runtime.VmMachine;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

// JDK 17. Compile once and swap the runtime JAR on the classpath.
class RuntimeBench {
    private static final int N = 30_000;
    private static final int[] INPUT = {N, 1};
    private static final VmMachine VM = new VmMachine(2_000_000, 64);
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    private static void measure(String name, String source, int expected) {
        VmProgram program = new VmAssembler().assemble(source);
        VmEnvironment env = new VmEnvironment(64);
        var reference = VM.debug(program, INPUT, env).resume(Collections.emptySet());
        if (reference.getResult() != expected) throw new AssertionError(name);
        long[] times = new long[15];
        long[] bytes = new long[times.length];
        for (int i = -15; i < times.length; i++) {
            long before = MEMORY.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            int result = VM.run(program, INPUT, env);
            long elapsed = System.nanoTime() - start;
            long allocated = MEMORY.getCurrentThreadAllocatedBytes() - before;
            if (result != expected) throw new AssertionError(name);
            if (i >= 0) {
                times[i] = elapsed;
                bytes[i] = allocated;
            }
        }
        Arrays.sort(times);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "%s result=%d steps=%d us=%.1f bytes=%d%n",
                name, expected, reference.getSteps(), times[7] / 1000.0, bytes[7]);
    }

    public static void main(String[] args) {
        if (MEMORY == null || !MEMORY.isThreadAllocatedMemoryEnabled()) {
            throw new UnsupportedOperationException("Thread allocation measurements unavailable");
        }
        String loop = "loop: LOAD 0\nJZ end\n";
        String next = "LOAD 0\nPUSH 1\nSUB\nSTORE 0\nJMP loop\nend: LOAD 1\nRET\n";
        int expected = 1;
        for (int i = N; i > 0; i--) expected = (expected * 31) ^ i;
        measure("mix", loop + "LOAD 1\nPUSH 31\nMUL\nSTORE 1\nLOAD 1\nLOAD 0\nXOR\nSTORE 1\n" + next, expected);
        measure("frame", loop + "LOAD 0\nCALL f\nSTORE 1\n" + next
                + "f: ENTER 1\nFRAME 64\nLOAD 63\nLOAD 0\nADD\nLOAD 0\nSTORE 63\nRET", 1);
        measure("gc", "MANAGE\nPUSH 1\nALLOC\nSTORE 2\n" + loop
                + "PUSH 3\nALLOC\nDROP\nLOAD 2\nLEN\nSTORE 1\n" + next, 1);
        measure("staged", loop + "LOAD 0\nCALL f\nSTORE 1\n" + next
                + "f: ENTER 1\nFRAME 32\nLOAD 0\nSTORE 31\nFRAME 64\nLOAD 31\nLOAD 63\nADD\nSTORE 63\nLOAD 63\nRET", 1);
        measure("empty", "MANAGE\n" + loop + "PUSH 0\nALLOC\nLEN\nSTORE 1\n" + next, 0);
        measure("guarded", "MANAGE\nPUSH 3\nALLOC\nSTORE 2\n" + loop
                + "LOAD 2\nDUP\nJZ missing\nLEN\nSTORE 1\n" + next + "missing: DROP\nPUSH -1\nRET", 3);
        measure("retained", "MANAGE\nPUSH 1\nALLOC\nSTORE 2\nLOAD 2\nPUSH 0\nPUSH 2\nALLOC\nASET\n" + loop
                + "PUSH 0\nALLOC\nDROP\nLOAD 2\nPUSH 0\nAGET\nLEN\nSTORE 1\n" + next, 2);
    }
}
