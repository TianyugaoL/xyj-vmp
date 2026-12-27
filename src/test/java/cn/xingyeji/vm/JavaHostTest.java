package cn.xingyeji.vm;

import cn.xingyeji.vmp.vm.model.VmBuilder;
import cn.xingyeji.vmp.vm.runtime.VmEnvironment;
import cn.xingyeji.vmp.vm.runtime.VmLimitExceeded;
import cn.xingyeji.vmp.vm.runtime.VmMachine;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JavaHostTest {
    @Test void independentBudgetsAndLongCounters() {
        var program = new VmBuilder().readLine().len().storeGlobal(0).loadGlobal(0).ret().build();
        var input = new VmEnvironment(4, () -> "abc");
        input.setTimeoutMs(10000);
        var first = VmMachine.withLimits(3_000_000_000L, 2, 1).debug(program, new int[0], input);
        var second = VmMachine.withLimits(2L, 2, 1).debug(program, new int[0], new VmEnvironment(2, () -> "x"));
        first.step();
        second.step();
        assertEquals(3, first.resume(Set.of()).getResult());
        var fault = assertThrows(VmLimitExceeded.class, () -> second.resume(Set.of()));
        assertEquals("steps", fault.getResource());
        assertEquals(2L, fault.getLimit());
        assertEquals(0, second.inspectGlobal(0));
        assertEquals(3, first.inspectGlobal(0));
        assertEquals(4, first.stats().getHeapUsed());
        assertEquals(2, second.stats().getHeapUsed());
        long completed = first.snapshot().getSteps();
        assertEquals(5L, completed);
    }
}
