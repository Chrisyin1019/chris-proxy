package hk.chris.proxy;

import java.io.Closeable;
import java.io.IOException;

/** Service-owned reference. Engine teardown never releases the last descriptor. */
final class TunLease<T extends Closeable> implements Closeable {
    private T held;

    synchronized void replace(T next) {
        if (next == null) throw new IllegalArgumentException("missing tunnel");
        T old = held;
        held = next;
        release(old);
    }

    synchronized boolean active() { return held != null; }

    @Override public synchronized void close() {
        T old = held;
        held = null;
        release(old);
    }

    private void release(T old) {
        if (old != null) try { old.close(); } catch (IOException ignored) { }
    }
}
