package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.util.collection.UnionFind;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Predicate;

import static pascal.netx.util.lang.BuiltinComponent.AS_CLK;
import static pascal.netx.util.lang.BuiltinComponent.SYNC;

final class ClockDomains {
    private final Map<Wire, Clock> clocks;
    private final Map<Wire, JointId> theta;
    private final Set<Clock> generated = new LinkedHashSet<>();
    private final Map<JointId, Clock> sources = new LinkedHashMap<>();

    ClockDomains(CDCSketch circuit, Map<Wire, JointId> theta, Map<Wire, Clock> clocks,
                 CDCSketch.Coverage unstable) {
        this.clocks = clocks;
        this.theta = theta;

        var groups = new UnionFind<JointId>();
        for (var output : circuit.gates()) {
            var inputs = circuit.drivers(output).stream().map(CDCSketch.Edge::from)
                    .filter(Predicate.not(circuit::isConstant)).limit(2).toList();
            if (inputs.size() == 1) {
                groups.union(theta.get(inputs.getFirst()), theta.get(output));
            }
        }
        for (var edge : circuit.edges()) {
            if (edge.builtin() == AS_CLK) {
                generated.add(declaration(edge.to()));
            }
            if (!edge.pass() && !edge.gate() && edge.builtin() != SYNC) {
                groups.union(theta.get(edge.from()), theta.get(edge.to()));
            }
            if (edge.sequential() && !resolved(declaration(edge.clock()))) {
                groups.union(theta.get(edge.clock()), theta.get(edge.to()));
            }
        }

        var defaults = new HashMap<JointId, Clock>();
        generated.stream().filter(ClockDomains::resolved)
                .forEach(clock -> defaults.putIfAbsent(groupOf(groups, clock), clock));

        circuit.wires().stream()
                .filter(Clock.class::isInstance).map(Clock.class::cast)
                .filter(ClockDomains::resolved)
                .filter(Predicate.not(this::generated))
                .forEach(clock -> sources.putIfAbsent(groupOf(groups, clock), clock));
        circuit.edges().stream().filter(CDCSketch.Edge::sequential).forEach(edge -> {
            var clock = declaration(edge.clock());
            if (resolved(clock)) {
                sources.putIfAbsent(groupOf(groups, edge.to()), clock);
            }
        });

        defaults.forEach(sources::putIfAbsent);
        var clocksInUse = circuit.wires().stream().filter(this::isClock)
                .map(this::declaration).distinct().toList();
        if (!clocksInUse.isEmpty() && resolved(clocksInUse.getFirst())
                && clocksInUse.stream().allMatch(pin -> pin.getDomain().equals(clocksInUse.getFirst().getDomain()))) {
            for (var input : circuit.inputs()) {
                if (!isClock(input) && theta.containsKey(input)) {
                    sources.putIfAbsent(groupOf(groups, input), clocksInUse.getFirst());
                }
            }
        }
        var gates = new GateInference(circuit, sources);
        for (var output : circuit.gates()) {
            gates.add(output, wire -> groupOf(groups, wire), unstable);
        }
        gates.solve();
        for (var id : groups.elements()) {
            var clock = sources.get(groups.find(id));
            if (clock != null) {
                sources.put(id, clock);
            }
        }
    }

    private JointId groupOf(UnionFind<JointId> groups, Wire wire) {
        var id = theta.get(wire);
        return groups.contains(id) ? groups.find(id) : id;
    }

    private static boolean resolved(Clock clock) {
        return clock.getDomain() != DomainId.unresolved();
    }

    boolean isClock(Wire wire) {
        return wire instanceof Clock || clocks.containsKey(wire);
    }

    Clock declaration(Wire wire) {
        if (wire instanceof Clock clock) {
            return clocks.getOrDefault(clock, clock);
        }
        return Objects.requireNonNull(clocks.get(wire), "Expected a clock alias");
    }

    boolean generated(Clock clock) {
        return generated.contains(declaration(clock));
    }

    @Nullable Clock source(Wire wire) {
        return sources.get(theta.get(wire));
    }

    DomainId definition(Wire wire) {
        var source = source(wire);
        return source == null ? DomainId.global() : source.getDomain();
    }

    DomainId sampling(Wire pin) {
        var clock = declaration(pin);
        return resolved(clock) ? clock.getDomain() : definition(pin);
    }
}
