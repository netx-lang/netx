package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.IndexerManager;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.function.Consumer;

public final class WireUnionFind {
    private final Wire[] wires;
    private final int[] parent;

    public WireUnionFind(IndexerManager indexer) {
        wires = new Wire[indexer.dataCount() + 1];
        parent = new int[wires.length];
    }

    private int root(Wire wire) {
        int id = wire.getIndex();
        if (wires[id] == null) {
            wires[id] = wire;
            parent[id] = id;
        }
        while (parent[id] != id) {
            parent[id] = parent[parent[id]];
            id = parent[id];
        }
        return id;
    }

    public Wire find(Wire wire) {
        return wires[root(wire)];
    }

    public void union(Wire left, Wire right) {
        parent[root(left)] = root(right);
    }

    boolean contains(Wire wire) {
        return wires[wire.getIndex()] != null;
    }

    void forEach(Consumer<Wire> action) {
        for (var wire : wires) {
            if (wire != null) {
                action.accept(wire);
            }
        }
    }
}
