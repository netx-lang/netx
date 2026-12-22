package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.SourceTracer.Source;
import pascal.netx.compiler.backend.analysis.circuit.cdc.SourceTracer.Stage;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;
import pascal.netx.util.lang.Identifier;
import pascal.netx.util.lang.SourceLoc;

import java.util.*;

import static pascal.netx.util.lang.BuiltinComponent.TO;

record CDCDiagnostics(CDCSketch circuit) {
    String warning(DomainId reader, List<Source> sources) {
        return """
                CDC check required for domain %s
                At each active edge, at most one bit may change across the following wires.
                - %s""".formatted(reader, describe(sources));
    }

    static TypeCheckingException divergence(CDCSketch circuit, DomainId reader, Source bit,
                                            SourceLoc first, SourceLoc second) {
        var source = new CDCDiagnostics(circuit).describe(List.of(bit));
        var message = "CDC divergence in %s: %s is sampled twice at %s and %s"
                .formatted(reader, source, first, second);
        Logger.error(second, message);
        return new TypeCheckingException(message);
    }

    private static String label(String name, Slice slice) {
        if (slice.whole()) {
            return name;
        }
        return slice.width() == 1 ? "%s[%d]".formatted(name, slice.lo())
                : "%s[%d:%d]".formatted(name, slice.end() - 1, slice.lo());
    }

    private Identifier displayIdentifier(Wire wire) {
        if (!wire.isBuiltin()) {
            return wire.getIdentifier();
        }
        for (var edge : circuit.loads(wire)) {
            if (edge.builtin() == TO && !edge.to().isBuiltin()
                    && edge.input().whole() && edge.output().whole()) {
                return edge.to().getIdentifier();
            }
        }
        return Identifier.of(wire.getParent().getIdentifier().name()).setSourceLoc(wire.getSourceLoc());
    }

    private String describe(Stage stage) {
        var edge = stage.rising() ? "posedge " : "negedge ";
        var clock = edge + displayIdentifier(stage.clock()).name();
        var reset = stage.reset();
        if (reset == null) {
            return clock;
        }
        var signal = reset.signal();
        var name = label(displayIdentifier(signal.wire()).name(), signal);
        return "%s with active-%s reset %s to %d"
                .formatted(clock, reset.high() ? "high" : "low", name, reset.value() ? 1 : 0);
    }

    String describe(List<Source> sources) {
        var words = new LinkedHashMap<Source, List<Slice>>();
        for (var source : sources) {
            words.computeIfAbsent(source.whole(), _ -> new ArrayList<>()).add(source.slice());
        }
        var result = new StringJoiner("\n- ");
        words.forEach((word, slices) -> {
            var id = displayIdentifier(word.slice().wire());
            var parts = new StringJoiner(", ");
            for (var slice : slices) {
                parts.add(label(id.name(), slice));
            }
            var path = new StringJoiner(", then ", " (registered on ", ")").setEmptyValue("");
            for (var stage : word.stages().reversed()) {
                path.add(describe(stage));
            }
            var loc = id.getSourceLoc();
            result.add(parts.toString() + path + (loc.isNone() ? "" : " at " + loc));
        });
        return result.toString();
    }
}
