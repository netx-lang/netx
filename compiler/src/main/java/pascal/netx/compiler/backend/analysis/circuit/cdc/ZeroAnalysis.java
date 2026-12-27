package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.util.ArrayList;
import java.util.BitSet;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.widthOf;
import static pascal.netx.util.lang.BuiltinComponent.ASYNC_REGISTER;
import static pascal.netx.util.lang.BuiltinComponent.SYNC;

final class ZeroAnalysis {
    private static boolean propagates(CDCSketch.Edge edge) {
        return edge.link() || edge.builtin() == SYNC;
    }

    private static void addSources(CDCSketch circuit, Wire wire, ArrayList<Slice> sources) {
        var drivers = circuit.drivers(wire);
        if (drivers.isEmpty() || drivers.getFirst().builtin() == ASYNC_REGISTER
                || drivers.stream().anyMatch(edge -> !propagates(edge))) {
            sources.add(Slice.of(wire));
            return;
        }
        if (drivers.getFirst().output().whole()) {
            return;
        }
        var driven = new BitSet();
        for (var edge : drivers) {
            driven.set(edge.output().lo(), edge.output().end());
        }
        for (int i = driven.nextClearBit(0); i < widthOf(wire); ) {
            int end = driven.nextSetBit(i);
            if (end < 0) {
                end = widthOf(wire);
            }
            sources.add(new Slice(wire, i, end - i));
            i = driven.nextClearBit(end);
        }
    }

    static void check(CDCSketch circuit) {
        var sources = new ArrayList<Slice>();
        for (var wire : circuit.wires()) {
            addSources(circuit, wire, sources);
        }
        var live = circuit.propagate(sources, ZeroAnalysis::propagates);
        Wire witness = null;
        for (var wire : circuit.wires()) {
            if (live.all(wire)) {
                continue;
            }
            witness = wire;
            if (!wire.isBuiltin()) {
                break;
            }
        }
        if (witness == null) {
            return;
        }
        var name = witness.getIdentifier().name();
        if (widthOf(witness) > 1) {
            name += "[" + live.firstMissing(witness) + "]";
        }
        var message = "Wire '%s' is driven by a closed feedback loop with no external data source.".formatted(name);
        Logger.error(witness.getSourceLoc(), message);
        throw new TypeCheckingException(message);
    }
}
