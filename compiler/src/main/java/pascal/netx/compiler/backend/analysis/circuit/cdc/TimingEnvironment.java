package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.TypeChecker.ReadSite;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Wire;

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
        pins.forEach((reader, inputs) -> circuit.traverseLinks(inputs, (wire, depth) -> {
            readers.computeIfAbsent(wire, _ -> new HashSet<>()).add(reader);
            delta.putIfAbsent(new ReadSite(theta.get(wire), reader), Math.max(0, depth));
        }));
        readers.replaceAll((_, set) -> Set.copyOf(set));
    }

    Set<DomainId> uses(Wire wire) {
        return readers.getOrDefault(wire, Set.of());
    }

    Map<ReadSite, Integer> delta() {
        return Collections.unmodifiableMap(delta);
    }
}
