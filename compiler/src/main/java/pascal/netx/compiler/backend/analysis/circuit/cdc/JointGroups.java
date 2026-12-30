package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.IndexerManager;
import pascal.netx.compiler.backend.analysis.circuit.WireUnionFind;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class JointGroups {
    private final WireUnionFind groups;
    private final Map<Wire, Wire> nextStage = new HashMap<>();
    private final Map<JointId, Wire> declared = new LinkedHashMap<>();

    private JointGroups(IndexerManager indexer) {
        groups = new WireUnionFind(indexer);
    }

    static Map<Wire, JointId> infer(CDCSketch circuit, IndexerManager indexer) {
        var groups = new JointGroups(indexer);
        circuit.wires().forEach(groups::declare);
        circuit.edges().stream()
                .filter(CDCSketch.Edge::pass)
                .forEach(edge -> groups.join(edge.from(), edge.to()));
        groups.alignRegisters(circuit);
        return Collections.unmodifiableMap(groups.assignIds(circuit, indexer));
    }

    private void declare(Wire wire) {
        var id = wire.getDeclaredJointGroup();
        if (id != null) {
            var other = declared.putIfAbsent(id, wire);
            if (other != null) {
                join(wire, other);
            }
        }
    }

    private void join(Wire a, Wire b) {
        while (true) {
            var left = groups.find(a);
            var right = groups.find(b);
            if (left == right) {
                return;
            }
            groups.union(left, right);
            var x = nextStage.remove(left);
            if (x == null) {
                return;
            }
            var y = nextStage.put(right, x);
            if (y == null) {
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
