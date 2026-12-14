package com.anvilsecure.bytebanter;

/**
 * A {@link CharSequence} view that throws {@link DeadlineExceededException} from
 * {@link #charAt(int)} once a wall-clock deadline has passed. {@link java.util.regex.Matcher}
 * reads its input through {@code charAt}, so wrapping the input bounds the run time of a
 * user-supplied regex, including one that backtracks catastrophically, which a length cap
 * alone does not.
 */
public final class DeadlineCharSequence implements CharSequence {

    /** Thrown when a match runs past its deadline. */
    public static final class DeadlineExceededException extends RuntimeException {
        public DeadlineExceededException() {
            super("Regex evaluation exceeded its time budget", null, false, false);
        }
    }

    private final CharSequence inner;
    private final long deadlineNanos;

    private DeadlineCharSequence(CharSequence inner, long deadlineNanos) {
        this.inner = inner;
        this.deadlineNanos = deadlineNanos;
    }

    /** Wraps {@code inner} with a deadline {@code budgetMillis} from now. */
    public static DeadlineCharSequence of(CharSequence inner, long budgetMillis) {
        return new DeadlineCharSequence(inner, System.nanoTime() + budgetMillis * 1_000_000L);
    }

    @Override
    public char charAt(int index) {
        if (System.nanoTime() - deadlineNanos > 0) {
            throw new DeadlineExceededException();
        }
        return inner.charAt(index);
    }

    @Override
    public int length() {
        return inner.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return new DeadlineCharSequence(inner.subSequence(start, end), deadlineNanos);
    }

    @Override
    public String toString() {
        return inner.toString();
    }
}
