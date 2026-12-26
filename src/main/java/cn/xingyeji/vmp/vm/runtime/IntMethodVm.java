package cn.xingyeji.vmp.vm.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

import static cn.xingyeji.vmp.vm.model.Op.*;

/** Standalone 32-bit subset of VMP for JVM and DEX. Opcode constants are inlined by javac. */
public final class IntMethodVm {
    // Shared by all translated methods in this class loader. Hits never update eviction state.
    private static final int MAX_PROGRAMS = 64;
    private static final int MAX_WORDS = 65536;
    // Private to the decoded copy. Serialized VMP opcodes are nonnegative.
    private static final int DENSE_CASES = -1;
    private static final int SPARSE_CASES = -2;
    private static final int CASE_WORDS = 8;
    private static final ConcurrentHashMap<String, int[]> PROGRAMS = new ConcurrentHashMap<>();
    private static final ArrayDeque<String> ORDER = new ArrayDeque<>();
    private static int cachedWords;

    private IntMethodVm() {}

    private static int[] decode(String program) {
        byte[] bytes = program.getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        if (bytes.length < 17 || buffer.getInt() != 0x564D5000) {
            throw new IllegalArgumentException("Invalid VMP method");
        }
        int version = buffer.getInt();
        int words = buffer.getInt();
        int body = bytes.length - 16;
        if (words <= 0 || (words & 1) != 0 || version < 1 || version > 3 ||
                (version == 1 ? words * 4L != body : body < words / 2 || body > words * 3L)) {
            throw new IllegalArgumentException("Invalid VMP method");
        }
        CRC32 checksum = new CRC32();
        checksum.update(bytes, 16, bytes.length - 16);
        if (buffer.getInt() != (int) checksum.getValue()) {
            throw new IllegalArgumentException("VMP method checksum mismatch");
        }
        int[] code = new int[words];
        if (version == 1) {
            buffer.asIntBuffer().get(code);
        } else {
            decodePacked(buffer, code, version);
        }
        indexCases(code);
        return code;
    }

    // This class is embedded without the Kotlin runtime. Expand v3 short forms to logical PCs.
    private static void decodePacked(ByteBuffer input, int[] code, int version) {
        for (int pc = 0; pc < code.length; pc += 2) {
            if (!input.hasRemaining()) throw new IllegalArgumentException("Missing VMP opcode");
            int op = input.get() & 255;
            int arg = 0;
            if (version == 3 && op >= 0x70) {
                if (op < 0x90) { arg = pc + 2 * (op - 0x80); op = JMP; }
                else if (op < 0xb0) { arg = pc + 2 * (op - 0x90 + 1); op = JZ; }
                else if (op < 0xc0) { arg = op - 0xb0; op = LOAD; }
                else if (op < 0xd0) { arg = op - 0xc0; op = STORE; }
                else if (op < 0xe0) { arg = op - 0xd0 - 1; op = PUSH; }
                else if (op < 0xf0) { arg = op - 0xe0; op = CLEAR; }
                else if (op < 0xf8) { arg = op - 0xf0; op = ENTER; }
                else { arg = op - 0xf8; op = FRAME; }
            } else {
                if (op > F2TEXT) throw new IllegalArgumentException("Invalid VMP opcode");
                switch (op) {
                    case PUSH: case LOAD: case STORE: case JMP: case JZ: case CALL: case ENTER:
                    case GLOAD: case GSTORE: case FRAME: case CLEAR: case INVOKE:
                        arg = readOperand(input);
                        if (op == PUSH) arg = (arg >>> 1) ^ -(arg & 1);
                        break;
                }
            }
            if ((op == LOAD || op == STORE) && arg < 0) {
                throw new IllegalArgumentException("Negative local index");
            }
            if ((op == JMP || op == JZ || op == CALL) && (arg < 0 || arg >= code.length || (arg & 1) != 0)) {
                throw new IllegalArgumentException("Invalid VMP target");
            }
            code[pc] = op;
            code[pc + 1] = arg;
        }
        if (input.hasRemaining()) throw new IllegalArgumentException("Trailing VMP bytes");
    }

    private static int readOperand(ByteBuffer input) {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            if (!input.hasRemaining()) throw new IllegalArgumentException("Truncated VMP operand");
            int b = input.get() & 255;
            if ((shift == 28 && b > 15) || (shift > 0 && b == 0)) {
                throw new IllegalArgumentException("Invalid VMP operand");
            }
            value |= (b & 127) << shift;
            if (b < 128) return value;
        }
        throw new IllegalArgumentException("Invalid VMP operand");
    }

    private static void indexCases(int[] code) {
        for (int start = 0; start < code.length; ) {
            if (code[start] < 0) throw new IllegalArgumentException("Invalid VMP method opcode");
            // Each comparison is LOAD slot, PUSH key, NE, JZ target.
            int end = start;
            int previous = 0;
            boolean dense = true;
            while (end <= code.length - CASE_WORDS && code[end] == LOAD && code[end + 1] == code[start + 1]
                    && code[end + 2] == PUSH && code[end + 4] == NE && code[end + 6] == JZ) {
                int key = code[end + 3];
                if (end != start) {
                    if (key <= previous) break;
                    if (key != previous + 1) dense = false;
                }
                previous = key;
                end += CASE_WORDS;
            }
            int count = (end - start) / CASE_WORDS;
            if (count >= 4) {
                // NE ignores its operand. Preserve every instruction address, including interior jump targets.
                code[start] = dense ? DENSE_CASES : SPARSE_CASES;
                code[start + 5] = count;
            }
            start = end == start ? start + 2 : end;
        }
    }

    private static int caseTarget(int[] code, int start, int key) {
        int count = code[start + 5];
        if (code[start] == DENSE_CASES) {
            int index = key - code[start + 3];
            if (index >= 0 && index < count) return code[start + index * CASE_WORDS + 7];
        } else {
            int low = 0;
            int high = count - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                int entry = start + mid * CASE_WORDS;
                int candidate = code[entry + 3];
                if (key < candidate) high = mid - 1;
                else if (key > candidate) low = mid + 1;
                else return code[entry + 7];
            }
        }
        return start + count * CASE_WORDS;
    }

    private static int[] load(String program) {
        int[] code = PROGRAMS.get(program);
        if (code != null) return code;

        // Validate outside the lock. Only fully decoded, read-only instructions are published.
        int[] decoded = decode(program);
        if (decoded.length > MAX_WORDS) return decoded;
        synchronized (ORDER) {
            code = PROGRAMS.get(program);
            if (code != null) return code;
            while (ORDER.size() >= MAX_PROGRAMS || cachedWords + decoded.length > MAX_WORDS) {
                cachedWords -= PROGRAMS.remove(ORDER.removeFirst()).length;
            }
            PROGRAMS.put(program, decoded);
            ORDER.addLast(program);
            cachedWords += decoded.length;
        }
        return decoded;
    }

    private static int duplicate(int[] stack, int sp, int copies, int beneath) {
        int start = sp - copies - beneath;
        System.arraycopy(stack, start, stack, start + copies, copies + beneath);
        System.arraycopy(stack, sp, stack, start, copies);
        return sp + copies;
    }

    private static int floatBinary(int op, int left, int right) {
        float a = Float.intBitsToFloat(left);
        float b = Float.intBitsToFloat(right);
        switch (op) {
            case FADD: return Float.floatToRawIntBits(a + b);
            case FSUB: return Float.floatToRawIntBits(a - b);
            case FMUL: return Float.floatToRawIntBits(a * b);
            case FDIV: return Float.floatToRawIntBits(a / b);
            case FREM: return Float.floatToRawIntBits(a % b);
            case FCMPL: return a == b ? 0 : a > b ? 1 : -1;
            case FCMPG: return a == b ? 0 : a < b ? -1 : 1;
            default: throw new IllegalArgumentException("Invalid float operation");
        }
    }

    // Typed entry points let both verifiers see the exact return type at the call site.
    public static boolean runBoolean(String code, int[] locals, int capacity) {
        return (run(code, locals, capacity) & 1) != 0;
    }

    public static byte runByte(String code, int[] locals, int capacity) {
        return (byte) run(code, locals, capacity);
    }

    public static char runChar(String code, int[] locals, int capacity) {
        return (char) run(code, locals, capacity);
    }

    public static short runShort(String code, int[] locals, int capacity) {
        return (short) run(code, locals, capacity);
    }

    public static float runFloat(String code, int[] locals, int capacity) {
        return Float.intBitsToFloat(run(code, locals, capacity));
    }

    public static void runVoid(String code, int[] locals, int capacity) {
        run(code, locals, capacity);
    }

    public static int run(String program, int[] locals, int stackCapacity) {
        int[] code = load(program);
        int[] stack = new int[stackCapacity];
        int pc = 0;
        int sp = 0;
        while (true) {
            int op = code[pc++];
            int arg = code[pc++];
            switch (op) {
                case PUSH: stack[sp++] = arg; continue;
                case LOAD: stack[sp++] = locals[arg]; continue;
                case DENSE_CASES:
                case SPARSE_CASES:
                    // With insufficient space execute the original LOAD and let PUSH fail normally.
                    if (sp > stack.length - 2) stack[sp++] = locals[arg];
                    else pc = caseTarget(code, pc - 2, locals[arg]);
                    continue;
                case STORE: locals[arg] = stack[--sp]; continue;
                case DUP: stack[sp] = stack[sp - 1]; sp++; continue;
                case DUP2: sp = duplicate(stack, sp, 2, 0); continue;
                case DUP_X1: sp = duplicate(stack, sp, 1, 1); continue;
                case DUP_X2: sp = duplicate(stack, sp, 1, 2); continue;
                case DUP2_X1: sp = duplicate(stack, sp, 2, 1); continue;
                case DUP2_X2: sp = duplicate(stack, sp, 2, 2); continue;
                case POP2: sp -= 2; continue;
                case SWAP:
                    int top = stack[sp - 1];
                    stack[sp - 1] = stack[sp - 2];
                    stack[sp - 2] = top;
                    continue;
                case NEG: stack[sp - 1] = -stack[sp - 1]; continue;
                case I2B: stack[sp - 1] = (byte) stack[sp - 1]; continue;
                case I2C: stack[sp - 1] = (char) stack[sp - 1]; continue;
                case I2S: stack[sp - 1] = (short) stack[sp - 1]; continue;
                case I2F: stack[sp - 1] = Float.floatToRawIntBits((float) stack[sp - 1]); continue;
                case F2I: stack[sp - 1] = (int) Float.intBitsToFloat(stack[sp - 1]); continue;
                case FNEG: stack[sp - 1] ^= Integer.MIN_VALUE; continue;
                case DROP: sp--; continue;
                case NOT: stack[sp - 1] = ~stack[sp - 1]; continue;
                case JMP: pc = arg; continue;
                case JZ: if (stack[--sp] == 0) pc = arg; continue;
                case RET: return stack[sp - 1];
                // Binary operations replace the left operand with the result and pop the right one.
                case FADD: case FSUB: case FMUL: case FDIV: case FREM: case FCMPL: case FCMPG:
                    stack[sp - 2] = floatBinary(op, stack[sp - 2], stack[sp - 1]);
                    break;
                case ADD: stack[sp - 2] += stack[sp - 1]; break;
                case SUB: stack[sp - 2] -= stack[sp - 1]; break;
                case MUL: stack[sp - 2] *= stack[sp - 1]; break;
                case DIV: stack[sp - 2] /= stack[sp - 1]; break;
                case MOD: stack[sp - 2] %= stack[sp - 1]; break;
                case AND: stack[sp - 2] &= stack[sp - 1]; break;
                case OR: stack[sp - 2] |= stack[sp - 1]; break;
                case XOR: stack[sp - 2] ^= stack[sp - 1]; break;
                case SHL: stack[sp - 2] <<= stack[sp - 1]; break;
                case SHR: stack[sp - 2] >>= stack[sp - 1]; break;
                case USHR: stack[sp - 2] >>>= stack[sp - 1]; break;
                case EQ: stack[sp - 2] = stack[sp - 2] == stack[sp - 1] ? 1 : 0; break;
                case NE: stack[sp - 2] = stack[sp - 2] != stack[sp - 1] ? 1 : 0; break;
                case LT: stack[sp - 2] = stack[sp - 2] < stack[sp - 1] ? 1 : 0; break;
                case LE: stack[sp - 2] = stack[sp - 2] <= stack[sp - 1] ? 1 : 0; break;
                case GT: stack[sp - 2] = stack[sp - 2] > stack[sp - 1] ? 1 : 0; break;
                case GE: stack[sp - 2] = stack[sp - 2] >= stack[sp - 1] ? 1 : 0; break;
                default: throw new IllegalArgumentException("Unsupported VMP method instruction");
            }
            sp--;
        }
    }
}
