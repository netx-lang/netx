package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.TypeChecker.ReadSite;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Wire;

import javax.annotation.Nullable;
import java.util.*;

import static pascal.netx.util.lang.BuiltinComponent.SYNC;

final class TimingEnvironment {
    private final Map<Wire, Set<DomainId>> readers = new HashMap<>();
    private final Map<ReadSite, Integer> delta = new LinkedHashMap<>();

    TimingEnvironment(CDCSketch circuit, ClockDomains domains, Map<Wire, JointId> theta) {
        var pins = new LinkedHashMap<DomainId, List<Slice>>();
        for (var edge : circuit.edges()) {
            if (edge.builtin() == SYNC) {
                var reader = domains.sampling(edge.clock());
                pins.computeIfAbsent(reader, _ -> new ArrayList<>()).add(edge.input());
            }
        }
        pins.forEach((reader, inputs) -> trace(circuit, theta, reader, inputs));
        readers.replaceAll((_, set) -> Set.copyOf(set));
    }

    private static void enqueue(Queue<Step> queue, CDCSketch.Coverage reached, @Nullable Slice slice, int depth) {
        if (slice != null && reached.add(slice)) {
            queue.add(new Step(slice, depth));
        }
    }

    private void trace(CDCSketch circuit, Map<Wire, JointId> theta, DomainId reader, List<Slice> pins) {
        var reached = new CDCSketch.Coverage();
        var queue = new ArrayDeque<Step>();
        pins.forEach(pin -> enqueue(queue, reached, pin, 0));
        while (!queue.isEmpty()) {
            var step = queue.remove();
            var slice = step.slice();
            var wire = slice.wire();
            int depth = step.depth();
            readers.computeIfAbsent(wire, _ -> new HashSet<>()).add(reader);
            delta.putIfAbsent(new ReadSite(theta.get(wire), reader), Math.max(0, depth));

            for (var edge : circuit.drivers(wire)) {
                if (edge.link()) {
                    enqueue(queue, reached, edge.backward(slice), edge.register() ? depth + 1 : depth);
                }
            }
            for (var edge : circuit.loads(wire)) {
                if (edge.link()) {
                    enqueue(queue, reached, edge.forward(slice), edge.register() ? depth - 1 : depth);
                }
            }
        }
    }

    private record Step(Slice slice, int depth) {
    }

    Set<DomainId> uses(Wire wire) {
        return readers.getOrDefault(wire, Set.of());
    }

    Map<ReadSite, Integer> delta() {
        return Collections.unmodifiableMap(delta);
    }
}
