package ro.sellfluence.googleapi;

import org.jspecify.annotations.Nullable;

/** Links Google API retries to the current background task without mutating shared clients. */
public final class GoogleApiCancellation {
    private static final Runnable noCheckpoint = () -> {};
    private static final ScopedValue<Runnable> checkpoint = ScopedValue.newInstance();

    private GoogleApiCancellation() {
    }

    public static <T, X extends Throwable> T callWithCheckpoint(
            Runnable stopCheckpoint, ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(checkpoint, stopCheckpoint).call(action);
    }

    static @Nullable Runnable currentCheckpoint() {
        var current = checkpoint.orElse(noCheckpoint);
        return current == noCheckpoint ? null : current;
    }

    static void check() {
        checkpoint.orElse(noCheckpoint).run();
    }

    /** Finish a group of writes that must remain consistent when the task stops. */
    public static void runWithoutCheckpoint(Runnable action) {
        ScopedValue.where(checkpoint, noCheckpoint).run(action);
    }
}
