package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Edge;
import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.model.circuit.signal.Access;
import pascal.netx.compiler.model.circuit.signal.Signal;
import pascal.netx.compiler.model.circuit.signal.Wire;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.Function;

record SliceAliases(Function<Wire, Signal> representative, Function<Wire, List<Edge>> drivers) {
    Slice sourceOf(Slice slice) {
        var source = project(slice);
        Slice next;
        while ((next = step(source)) != null) {
            source = project(next);
        }
        return source;
    }

    private Slice project(Slice slice) {
        return switch (representative.apply(slice.wire())) {
            case Wire wire when wire != slice.wire() -> new Slice(wire, slice.lo(), slice.width());
            case Access(var base, var selector) -> new Slice(base, selector.lsb() + slice.lo(), slice.width());
            default -> slice;
        };
    }

    @Nullable
    Slice step(Slice slice) {
        Slice source = null;
        int covered = 0;
        for (var edge : drivers.apply(slice.wire())) {
            if (!edge.pass()) {
                return null;
            }
            var part = edge.output().intersect(slice);
            if (part == null) {
                continue;
            }
            var input = edge.inputFor(part);
            if (source != null && (source.width() != 1 || !source.equals(input))) {
                return null;
            }
            source = input;
            covered += part.width();
        }
        return covered == slice.width() ? source : null;
    }
}
