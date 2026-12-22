package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.*;
import java.util.function.Function;

final class GateInference {
    private record Gate(JointId output, List<JointId> inputs) {}

    private final Map<JointId, Clock> sources;
    private final Map<JointId, List<Gate>> adjacent = new HashMap<>();
    private final Map<JointId, List<JointId>> local = new HashMap<>();
    private final List<JointId> assigned;
    private int processed;

    GateInference(Map<JointId, Clock> sources) {
        this.sources = sources;
        assigned = new ArrayList<>(sources.keySet());
    }

    void add(CDCSketch circuit, Wire wire, Function<Wire, JointId> group, CDCSketch.Coverage unstable) {
        var output = group.apply(wire);
        var inputs = new LinkedHashSet<JointId>();
        for (var edge : circuit.drivers(wire)) {
            var input = group.apply(edge.from());
            if (circuit.isConstant(edge.from())) {
                local.computeIfAbsent(output, _ -> new ArrayList<>()).add(input);
                continue;
            }
            if (unstable.any(edge.from())) {
                local.computeIfAbsent(input, _ -> new ArrayList<>()).add(output);
                local.computeIfAbsent(output, _ -> new ArrayList<>()).add(input);
            }
            inputs.add(input);
        }
        var gate = new Gate(output, List.copyOf(inputs));
        inputs.add(output);
        for (var id : inputs) {
            adjacent.computeIfAbsent(id, _ -> new ArrayList<>()).add(gate);
        }
    }

    void solve() {
        propagate();
        complete(false);
        complete(true);
    }

    private void complete(boolean inferInputs) {
        for (int i = 0; i < assigned.size(); i++) {
            var id = assigned.get(i);
            var clock = sources.get(id);
            for (var gate : adjacent.getOrDefault(id, List.of())) {
                if (!gate.output().equals(id)) {
                    bind(gate.output(), clock);
                    propagate();
                } else if (inferInputs) {
                    for (var input : gate.inputs()) {
                        bind(input, clock);
                        propagate();
                    }
                }
            }
        }
    }

    private void bind(JointId id, Clock clock) {
        if (sources.putIfAbsent(id, clock) == null) {
            assigned.add(id);
        }
    }

    private void propagate() {
        while (processed < assigned.size()) {
            var id = assigned.get(processed++);
            for (var next : local.getOrDefault(id, List.of())) {
                bind(next, sources.get(id));
            }
            for (var gate : adjacent.getOrDefault(id, List.of())) {
                forceLocalInput(gate);
            }
        }
    }

    private void forceLocalInput(Gate gate) {
        var clock = sources.get(gate.output());
        if (clock == null) {
            return;
        }
        JointId candidate = null;
        for (var input : gate.inputs()) {
            var source = sources.get(input);
            if (source == null) {
                if (candidate != null) {
                    return;
                }
                candidate = input;
            } else if (clock.getDomain().equals(source.getDomain())) {
                return;
            }
        }
        if (candidate != null) {
            bind(candidate, clock);
        }
    }
}
