import cn.xingyeji.vmp.vm.model.VmProgram;
import cn.xingyeji.vmp.vm.runtime.VmEnvironment;
import cn.xingyeji.vmp.vm.runtime.VmMachine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

// Compare two precompiled examples/narrow images on the same warmed VM.
class NarrowBench {
    public static void main(String[] args) throws Exception {
        var vm = new VmMachine(3_000_000, 64);
        var env = new VmEnvironment(64);
        var input = new int[]{100_000};
        var code = new VmProgram[2];
        for (int i = 0; i < 2; i++) {
            code[i] = VmProgram.Companion.fromByteArray(Files.readAllBytes(Path.of(args[i])));
        }
        long[][] times = new long[2][21];
        for (int round = -15; round < 21; round++) {
            for (int j = 0; j < 2; j++) {
                int index = (round & 1) ^ j;
                long start = System.nanoTime();
                int result = vm.run(code[index], input, env);
                long elapsed = System.nanoTime() - start;
                if (result != -1071010800) throw new AssertionError(result);
                if (round >= 0) times[index][round] = elapsed;
            }
        }
        for (int i = 0; i < 2; i++) {
            Arrays.sort(times[i]);
            System.out.println(args[i] + " medianNs=" + times[i][10]);
        }
    }
}
