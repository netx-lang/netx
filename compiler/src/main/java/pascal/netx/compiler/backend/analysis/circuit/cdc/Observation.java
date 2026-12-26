package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Edge;
import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.*;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind.STABLE_BIT;
import static pascal.netx.util.lang.BuiltinComponent.*;

final class Observation {
    record Literal(Slice signal, boolean high) {}

    private final CDCSketch circuit;
    private final TypeEnvironment gamma;
    private final Set<Wire> remote = new HashSet<>();
    private final Map<Wire, List<Literal>> guards = new HashMap<>();

    Observation(CDCSketch circuit, TypeEnvironment gamma) {
        this.circuit = circuit;
        this.gamma = gamma;
        var queue = new ArrayDeque<Wire>();
        for (var gate : circuit.gates()) {
            if (circuit.drivers(gate).stream().anyMatch(e -> !local(e)) && remote.add(gate)) {
                queue.add(gate);
            }
        }
        while (!queue.isEmpty()) {
            for (var edge : circuit.loads(queue.remove())) {
                if (propagates(edge) && remote.add(edge.to())) {
                    queue.add(edge.to());
                }
            }
        }

        var remaining = new HashMap<Wire, Integer>();
        for (var wire : remote) {
            int count = 0;
            if (!circuit.exposed(wire)) {
                for (var edge : circuit.loads(wire)) {
                    if (!propagates(edge)) {
                        count = 0;
                        break;
                    }
                    count++;
                }
            }
            if (count == 0) {
                queue.add(wire);
            } else {
                remaining.put(wire, count);
            }
        }

        while (!queue.isEmpty()) {
            var wire = queue.remove();
            var demand = at(wire);
            var drivers = circuit.drivers(wire);
            boolean high;
            switch (drivers.getFirst().builtin()) {
                case AND, NAND -> high = true;
                case OR, NOR -> high = false;
                default -> {
                    for (var edge : drivers) {
                        contribute(edge, demand, remaining, queue);
                    }
                    continue;
                }
            }

            var pins = new ArrayList<Edge>(drivers.size());
            for (var edge : drivers) {
                if (local(edge) && !circuit.isConstant(edge.from())) {
                    pins.add(edge);
                }
            }
            pins.sort(Comparator.comparingInt(this::priority));
            for (int i = 0; i < pins.size(); i++) {
                var pin = pins.get(i);
                contribute(pin, demand, remaining, queue);
                if (i + 1 < pins.size()) {
                    demand = extend(pin, high, demand);
                }
            }
        }
        remaining.keySet().forEach(guards::remove);
    }

    private int priority(Edge pin) {
        if (gamma.kind(pin.from()) == STABLE_BIT) {
            return 0;
        }
        return remote.contains(pin.from()) ? 2 : 1;
    }

    private void contribute(Edge edge, List<Literal> demand, Map<Wire, Integer> remaining,
                            Queue<Wire> queue) {
        var source = edge.from();
        var left = remaining.get(source);
        if (left == null) {
            return;
        }
        guards.merge(source, demand, Observation::intersect);
        if (left == 1) {
            remaining.remove(source);
            queue.add(source);
        } else {
            remaining.put(source, left - 1);
        }
    }

    private boolean local(Edge e) {
        return circuit.isConstant(e.from()) || gamma.definition(e.from()).equals(gamma.definition(e.to()));
    }

    private boolean propagates(Edge e) {
        return (e.pass() || e.gate() || e.builtin() == NOT)
                && e.builtin() != AS_CLK && !e.sequential() && local(e);
    }

    private List<Literal> extend(Edge edge, boolean high, List<Literal> inherited) {
        var source = circuit.aliasSource(edge.input());
        if (source.width() != 1) {
            return inherited;
        }
        var literal = new Literal(source, high);
        if (inherited.isEmpty()) {
            return List.of(literal);
        }
        if (inherited.contains(literal)) {
            return inherited;
        }
        var result = new ArrayList<>(inherited);
        result.add(literal);
        return List.copyOf(result);
    }

    private static List<Literal> intersect(List<Literal> a, List<Literal> b) {
        if (a == b || a.isEmpty()) {
            return a;
        }
        if (b.isEmpty()) {
            return b;
        }
        if (a.size() > b.size()) {
            return intersect(b, a);
        }
        Collection<Literal> lookup = b.size() > 16 && a.size() > 4 ? new HashSet<>(b) : b;
        ArrayList<Literal> common = null;
        for (int i = 0; i < a.size(); i++) {
            var literal = a.get(i);
            if (!lookup.contains(literal)) {
                if (common == null) {
                    common = new ArrayList<>(a.subList(0, i));
                }
            } else if (common != null) {
                common.add(literal);
            }
        }
        return common == null ? a : List.copyOf(common);
    }

    List<Literal> at(Wire output) {
        return guards.getOrDefault(output, List.of());
    }
}
