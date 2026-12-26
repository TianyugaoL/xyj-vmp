package demo;

/** Run with two integers to compare the ordinary and virtualized versions. */
public final class Score {
    public static int total(int x, int n) {
        int total = 0;
        for (int i = 0; i < n; i++) {
            if ((i & 1) == 0) total += x * i;
            else total -= x + i;
        }
        return total;
    }

    public static int distance(int x, int y) {
        return x < y ? y - x : x - y;
    }

    public static int distance(int x) {
        return Math.abs(x);
    }

    public static int limit(int x, int bound) {
        int magnitude = Math.abs(bound);
        return Math.max(-magnitude, Math.min(x, magnitude));
    }

    public static int spread(int x, int y) {
        return Math.max(x, y) - Math.min(x, y) + Math.abs(x);
    }

    private static int offset(int x, int n) {
        return x < n ? n - x : x + n;
    }

    public static int combined(int x, int n) {
        return offset(n, x) + limit(x, n) - offset(x, n);
    }

    public static int nested(int x, int n) {
        return combined(x, n) + distance(x) - distance(x, n);
    }

    public static int recursive(int n) {
        return n <= 0 ? 0 : n + recursive(n - 1);
    }

    public static int checkedSum(int x, int y) {
        return Math.addExact(x, y);
    }

    public static int average(int sum, int count) {
        return sum / count;
    }

    public static int scaled(int x, int n) {
        float ratio = (float) x / n;
        float value = -(ratio + 1.5f) * 2.0f - 0.75f;
        return (int) (value % 101.25f);
    }

    public static int percent(int x, int n) {
        float ratio = (float) x / n;
        if (ratio < 0.0f) return 0;
        if (ratio > 1.0f) return 100;
        return (int) (ratio * 100.0f);
    }

    public static int narrow(int x, int n) {
        return (byte) x + (char) n - (short) x;
    }

    public static int bits(int x, int shift) {
        return (x << shift) ^ (x >>> shift) ^ (short) ~x;
    }

    public static int monthDays(int month, int leap) {
        return switch (month) {
            case 2 -> leap == 0 ? 28 : 29;
            case 4, 6, 9, 11 -> 30;
            case 1, 3, 5, 7, 8, 10, 12 -> 31;
            default -> 0;
        };
    }

    public static int adjust(int code, int value) {
        return value * 3 + switch (code) {
            case -2 -> value + 1;
            case -1, 0 -> 5;
            case 1 -> -value;
            case 3 -> 8;
            case 4 -> value >> 2;
            case 5 -> value << 1;
            case 6 -> value ^ 15;
            case 7 -> value + 2;
            case 8 -> value - 3;
            case 9 -> value & 7;
            case 10 -> value | 8;
            default -> code;
        };
    }

    public static int reward(int code, int value) {
        switch (code) {
            case Integer.MIN_VALUE: return value - 11;
            case -1000000: return value - 9;
            case -50000: return value - 7;
            case -10000: return value - 5;
            case -1024:
                value += 3;
                // Fall through to the same multiplier.
            case -7: return value * 2;
            case 100: return value + 4;
            case 500: return value + 6;
            case 1024:
            case 65536: return value - 10;
            case 1000000: return value + 9;
            case Integer.MAX_VALUE: return -value;
            default: return value + code;
        }
    }

    public static void main(String[] args) {
        int x = Integer.parseInt(args[0]);
        int n = Integer.parseInt(args[1]);
        if (args.length == 3 && args[2].equals("float")) {
            System.out.println(scaled(x, n));
            System.out.println(percent(x, n));
            System.out.println(narrow(x, n));
            return;
        }
        if (args.length == 3 && args[2].equals("month")) {
            System.out.println(monthDays(x, n));
            return;
        }
        if (args.length == 3 && args[2].equals("calls")) {
            System.out.println(combined(x, n));
            System.out.println(nested(x, n));
            return;
        }
        if (args.length == 3 && args[2].equals("math")) {
            System.out.println(distance(x));
            System.out.println(limit(x, n));
            System.out.println(spread(x, n));
            return;
        }
        if (args.length == 3 && args[2].equals("switch")) {
            System.out.println(adjust(x, n));
            System.out.println(reward(x, n));
            return;
        }
        System.out.println(total(x, n));
        System.out.println(distance(x, n));
    }
}
