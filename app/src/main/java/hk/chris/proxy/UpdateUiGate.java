package hk.chris.proxy;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** UI-thread lifecycle gate for one operation; late callbacks cannot unlock another job. */
final class UpdateUiGate {
    private final BooleanSupplier activityAlive;
    private final Consumer<Runnable> dispatch;
    private final AtomicBoolean busy;
    private boolean destroyed;
    private boolean ownsBusy;

    UpdateUiGate(BooleanSupplier activityAlive, Consumer<Runnable> dispatch, AtomicBoolean busy) {
        this.activityAlive = activityAlive;
        this.dispatch = dispatch;
        this.busy = busy;
    }

    boolean isAlive() { return !destroyed && activityAlive.getAsBoolean(); }

    boolean begin() {
        if (!isAlive() || !busy.compareAndSet(false, true)) return false;
        ownsBusy = true;
        return true;
    }

    private void release() {
        if (ownsBusy) { ownsBusy = false; busy.set(false); }
    }

    /** Each cancellable operation owns its own gate and temporary file. */
    void cancel(Runnable dismiss) {
        destroyed = true;
        release();
        dismissSafely(dismiss);
    }

    void runIfAlive(Runnable update) {
        if (isAlive()) update.run();
    }

    void progress(Runnable update) {
        // Check when the UI queue runs, not when the worker posts its result.
        dispatch.accept(() -> runIfAlive(update));
    }

    void complete(Runnable dismiss, Runnable update) {
        dispatch.accept(() -> {
            release();
            dismissSafely(dismiss);
            runIfAlive(update);
        });
    }

    static void dismissSafely(Runnable dismiss) {
        try { dismiss.run(); }
        catch (IllegalArgumentException | IllegalStateException detachedWindow) {
            // Activity teardown may have already removed the dialog's window.
        }
    }
}
