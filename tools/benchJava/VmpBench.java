/******
 * @Author: Xingyeji
 * @Time: 2026/12/25
 */

import cn.xingyeji.vmp.vm.compiler.VmCompiler;
import cn.xingyeji.vmp.vm.model.VmProgram;
import cn.xingyeji.vmp.vm.runtime.VmEnvironment;
import cn.xingyeji.vmp.vm.runtime.VmMachine;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import cn.xingyeji.vmp.vm.runtime.VmSession;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

// JDK 17, run against a distribution's lib/* to compare two builds with the same harness.
class VmpBench {
    private static final int N = 30_000;
    private static final int[] ARGS = {N};
    private static final VmMachine VM = new VmMachine(5_000_000, 64);
    private static final VmCompiler COMPILER = new VmCompiler();
    private static volatile Object sink;

    private static double medianMicros(int batch, Runnable action) {
        long[] samples = new long[11];
        for (int i = -10; i < samples.length; i++) {
            long start = System.nanoTime();
            for (int j = 0; j < batch; j++) action.run();
            long elapsed = System.nanoTime() - start;
            if (i >= 0) samples[i] = elapsed;
        }
        Arrays.sort(samples);
        return samples[samples.length / 2] / (1000.0 * batch);
    }

    private static void measure(String name, String source, int expected) {
        VmProgram program = COMPILER.compile(source);
        VmSession session = VM.debug(program, ARGS);
        long steps = session.resume(Collections.emptySet()).getSteps();
        double micros = medianMicros(3, () -> {
            int value = VM.run(program, ARGS);
            if (value != expected) throw new AssertionError(name + ": " + value);
            sink = value;
        });
        System.out.printf(Locale.ROOT, "%s instructions=%d steps=%d us=%.1f%n",
                name, program.open().size() / 2, steps, micros);
    }

    private static void measureCollection() {
        // Keep a shared child live across frequent collections in a small VM heap.
        String source = "fun main(n) { val row = [42]; val shared = [row,row,row,row,row,row,row,row];"
                + "var s = 0; while(n > 0) { val temp = [n,n,n]; s += shared[0][0]; n--; } return s; }";
        VmProgram program = COMPILER.compile(source);
        var env = new VmEnvironment(64);
        long steps = VM.debug(program, ARGS, env).resume(Collections.emptySet()).getSteps();
        Runnable run = () -> {
            int result = VM.run(program, ARGS, env);
            if (result != N * 42) throw new AssertionError(result);
            sink = result;
        };
        double micros = medianMicros(3, run);
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long start = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 10; i++) run.run();
        long bytes = (bean.getCurrentThreadAllocatedBytes() - start) / 10;
        System.out.printf(Locale.ROOT, "shared instructions=%d steps=%d us=%.1f bytes=%d%n",
                program.open().size() / 2, steps, micros, bytes);
    }

    public static void main(String[] args) {
        String sum = "fun main(n){let s=0; while(n>0){s+=n; n--;} return s;}";
        String calls = "fun main(n){let s=0; for(let i=0;i<n;i++){s+=inc(i);} return s;}"
                + "fun inc(x){return x+1;}";
        String constants = "fun main(n){let s=0; for(let i=0;i<n;i++){"
                + "if(2*3==6){s+=i*1+(4+5)*2;}else{s+=100;} } return s;}";
        String arrays = "fun main(n){let a=alloc(n);let s=0;for(let i=0;i<n;i++){"
                + "a[i]=i; s+=a[i];}free(a);return s;}";
        int expected = N * (N + 1) / 2;
        measure("sum", sum, expected);
        measure("calls", calls, expected);
        measure("constants", constants, expected + 17 * N);
        measure("arrays", arrays, expected - N);
        measureCollection();
        String mixed = sum + calls.replace("main", "callLoop") +
                constants.replace("main", "constantLoop") + arrays.replace("main", "arrayLoop");
        double compile = medianMicros(150, () -> sink = COMPILER.compile(mixed));
        System.out.printf(Locale.ROOT, "compile us=%.1f%n", compile);
    }
}
