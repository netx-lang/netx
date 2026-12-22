package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** Check the driver of each read and output bit before alias resolution. */
public final class IOAnalysis extends CircuitAnalysis {
    public IOAnalysis(PackageScope pack) {
        super(pack);
    }

    @Override
    public void analyze() {
        pack.forEachSubComponent(component -> {
            if (!component.isBuiltin() && !component.isInterface()) {
                check(component);
            }
        });
    }

    private static void check(ComponentScope component) {
        var drivers = new Coverage();
        var uses = new Coverage();
        var assignments = component.assigns();
        for (var data : assignments.getDefCount()) {
            if (!drivers.add(data)) {
                throw error(data, "multiple drivers");
            }
        }
        for (var data : assignments.getUseCount()) uses.add(data);
        for (var output : component.getOutputs()) {
            if (output instanceof Data data) {
                uses.add(data);
            }
        }

        // An input is driven by the caller and cannot also be defined locally.
        for (var input : component.getInputs()) {
            if (!(input instanceof Data data)) {
                continue;
            }
            if (!drivers.add(data)) {
                throw error(data, "component defines its input");
            }
            if (!(data instanceof Clock) && !uses.contains(data)) {
                Logger.warn("component has unused bits of input {}", data);
            }
        }
        for (var output : component.getOutputs()) {
            if (output instanceof Data data && !drivers.contains(data)) {
                throw error(data, "component has undefined bits of output");
            }
        }
        for (var data : assignments.getUseCount()) {
            if (!drivers.contains(data)) {
                throw error(data, "read of undriven signal");
            }
        }
    }

    private static TypeCheckingException error(Data data, String reason) {
        var message = reason + " " + data;
        Logger.error(data.getSourceLoc(), message);
        return new TypeCheckingException(message);
    }

    /** Only a partial assignment needs a bit mask. */
    private static final class Coverage {
        private final Map<Wire, BitSet> covered = new HashMap<>();
        private static final BitSet WHOLE = new BitSet();

        // Return false on any overlap, including a whole assignment following a slice.
        boolean add(Data data) {
            if (data instanceof Wire wire) {
                return covered.put(wire, WHOLE) == null;
            }
            if (!(data instanceof Access(var wire, var selector))) {
                return true;
            }
            var bits = covered.computeIfAbsent(wire, _ -> new BitSet());
            if (bits == WHOLE) {
                return false;
            }
            int first = bits.nextSetBit(selector.lsb());
            bits.set(selector.lsb(), selector.msb() + 1);
            return first < 0 || first > selector.msb();
        }

        boolean contains(Data data) {
            if (data instanceof Access(var wire, var selector)) {
                var bits = covered.get(wire);
                return bits == WHOLE || bits != null && bits.nextClearBit(selector.lsb()) > selector.msb();
            }
            if (!(data instanceof Wire wire)) {
                return true;
            }
            var bits = covered.get(wire);
            return bits == WHOLE || bits != null && bits.nextClearBit(0) >= ((BitType) wire.getType()).width();
        }
    }
}
