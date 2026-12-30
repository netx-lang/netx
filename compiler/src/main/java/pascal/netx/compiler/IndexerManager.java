package pascal.netx.compiler;

import pascal.netx.compiler.model.circuit.cdc.JointId;

import java.util.concurrent.atomic.AtomicInteger;

/** Allocates independent data and joint group indices across a compilation and its imports. */
public final class IndexerManager {
    private final AtomicInteger data = new AtomicInteger();
    private final AtomicInteger groups = new AtomicInteger();

    public int nextDataIndex() {
        return data.incrementAndGet();
    }

    public int dataCount() {
        return data.get();
    }

    public JointId nextJointId() {
        return new JointId(groups.incrementAndGet());
    }
}
