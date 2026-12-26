import cn.xingyeji.vmp.vm.compiler.VmCompiler;
import cn.xingyeji.vmp.vm.model.VmProgram;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

// Run from the checkout with JDK 17. File I/O for the entry source is outside the samples.
class CompileBench {
    private static volatile VmProgram sink;

    public static void main(String[] args) throws Exception {
        var compiler = new VmCompiler();
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        for (String name : new String[]{"loop", "types", "text", "collections"}) {
            String source = Files.readString(Path.of("tools", "bench", name + ".xyj"));
            // Short programs need more iterations for JIT warmup and stable samples.
            int batch = name.equals("loop") || name.equals("types") ? 200 : 20;
            long[] times = new long[11];
            long[] bytes = new long[times.length];
            for (int i = -10; i < times.length; i++) {
                long allocated = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                for (int j = 0; j < batch; j++) sink = compiler.compile(source);
                if (i >= 0) {
                    times[i] = System.nanoTime() - start;
                    bytes[i] = bean.getCurrentThreadAllocatedBytes() - allocated;
                }
            }
            Arrays.sort(times);
            Arrays.sort(bytes);
            System.out.printf(Locale.ROOT, "%s us=%.1f bytes=%d hash=%08x%n", name,
                    times[times.length / 2] / (1000.0 * batch), bytes[bytes.length / 2] / batch,
                    Arrays.hashCode(sink.toByteArray()));
        }
    }
}
