package demo;

import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

public final class Functions {
    public static int twice(int value) { return value * 2; }
    public static IntUnaryOperator doubler() { return Functions::twice; }
    public static IntUnaryOperator adder(int offset) { return x -> x + offset; }
    public static IntPredicate above(int limit) { return x -> x > limit; }
    public static Runnable validator(int x) { return () -> check(x); }
    public static IntUnaryOperator external() { return Integer::reverse; }
    public static String text() { return "text"; }
    public static int select(boolean flag, byte b, char c, short s) { return flag ? b + c : s; }
    public static float half(float x) { return x / 2f; }
    public static float blend(float x, int n) { return x / 2f + n; }
    public static boolean positive(int x) { return x > 0; }
    public static byte low(int x) { return (byte) x; }
    public static short narrow(int x) { return (short) x; }
    public static char symbol(int x) { return (char) x; }
    public static void check(int x) { int unused = 1 / x; }
    public static int checked(int x) { check(x); return x; }

    public static void main(String[] args) {
        int value = Integer.parseInt(args[0]);
        System.out.println(doubler().applyAsInt(value));
        System.out.println(adder(5).applyAsInt(value));
        System.out.println(above(3).test(value));
        System.out.println(half(value));
    }
}
