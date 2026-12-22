package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.IndexerManager;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.util.collection.UnionFind;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class JointGroups {
    private final UnionFind<Wire> groups = new UnionFind<>();
    private final Map<Wire, Wire> nextStage = new HashMap<>();
    private final Map<JointId, Wire> declared = new LinkedHashMap<>();

    static Map<Wire, JointId> infer(CDCSketch circuit, IndexerManager indexer) {
        var groups = new JointGroups();
        circuit.wires().forEach(groups::add);
        circuit.edges().stream()
                .filter(CDCSketch.Edge::pass)
                .forEach(edge -> groups.join(edge.from(), edge.to()));
        groups.alignRegisters(circuit);
        return Collections.unmodifiableMap(groups.assignIds(circuit, indexer));
    }

    private void add(Wire wire) {
        groups.add(wire);
        var id = wire.getDeclaredJointGroup();
        if (id != null) {
            var other = declared.putIfAbsent(id, wire);
            if (other != null) {
                join(wire, other);
            }
        }
    }

    private void join(Wire a, Wire b) {
        while (!groups.connected(a, b)) {
            var left = groups.find(a);
            var right = groups.find(b);
            var x = nextStage.remove(left);
            var y = nextStage.remove(right);
            groups.union(left, right);
            if (x == null && y == null) {
                return;
            }
            nextStage.put(groups.find(left), x != null ? x : y);
            if (x == null || y == null) {
                return;
            }
            a = x;
            b = y;
        }
    }

    private void alignRegisters(CDCSketch circuit) {
        for (var edge : circuit.edges()) {
            if (!edge.register()) {
                continue;
            }
            var other = nextStage.putIfAbsent(groups.find(edge.from()), edge.to());
            if (other != null) {
                join(edge.to(), other);
            }
        }
    }

    private Map<Wire, JointId> assignIds(CDCSketch circuit, IndexerManager indexer) {
        var ids = new HashMap<Wire, JointId>();
        declared.forEach((id, wire) -> ids.merge(groups.find(wire), id,
                (a, b) -> a.value() <= b.value() ? a : b));
        var result = new LinkedHashMap<Wire, JointId>();
        for (var wire : circuit.wires()) {
            result.put(wire, ids.computeIfAbsent(groups.find(wire), _ -> indexer.nextJointId()));
        }
        return result;
    }
}
