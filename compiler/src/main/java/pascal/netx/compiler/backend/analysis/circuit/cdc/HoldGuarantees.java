package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Observation.Literal;
import pascal.netx.compiler.model.circuit.signal.Wire;

import javax.annotation.Nullable;
import java.util.*;

import static pascal.netx.util.lang.BuiltinComponent.*;

final class HoldGuarantees {
    private final CDCSketch circuit;
    private final Map<Wire, List<Hold>> byData = new HashMap<>();
    private boolean hasUnconditional;

    HoldGuarantees(CDCSketch circuit) {
        this.circuit = circuit;
    }

    private record Hold(Slice data, @Nullable Slice guard, boolean high, int offset, int width) {
        @Nullable Slice guardAt(int start, int size) {
            return guard == null ? null : project(guard, start, size);
        }

        Hold slice(int start, int size) {
            return new Hold(project(data, start, size), guardAt(start, size), high, offset + start, size);
        }

        void cover(Hold read, BitSet covered) {
            var part = data.intersect(read.data);
            if (part != null && high == read.high && Objects.equals(guardAt(part.lo() - data.lo(), part.width()),
                    read.guardAt(part.lo() - read.data.lo(), part.width()))) {
                int start = read.offset + part.lo() - read.data.lo();
                covered.set(start, start + (read.data.width() == 1 ? read.width : part.width()));
            }
        }
    }

    void add(Slice data, @Nullable Slice enable) {
        for (var fact : trace(data, enable, true, true)) {
            // Treat a constant true guard exactly like an omitted guard.
            if (fact.guard != null && alwaysEnabled(fact.guard, fact.high)) {
                fact = new Hold(fact.data, null, true, fact.offset, fact.width);
            }
            hasUnconditional |= fact.guard == null;
            byData.computeIfAbsent(fact.data.wire(), _ -> new ArrayList<>()).add(fact);
        }
    }

    private boolean alwaysEnabled(Slice guard, boolean high) {
        if (guard.width() != 1) {
            return false;
        }
        for (var literal : circuit.constants(guard.wire())) {
            if (literal.output().intersect(guard) != null
                    && literal.value().get(guard.lo() - literal.output().lo()) == high) {
                return true;
            }
        }
        return false;
    }

    private void cover(Slice data, @Nullable Slice guard, boolean high, BitSet covered) {
        for (var read : trace(data, guard, high, false)) {
            for (var fact : byData.getOrDefault(read.data.wire(), List.of())) {
                fact.cover(read, covered);
            }
        }
    }

    boolean covers(Conditional bound) {
        if (byData.isEmpty()) {
            return false;
        }
        var data = bound.inputs().get(bound.index()).pin();
        var covered = new BitSet();
        if (hasUnconditional) {
            cover(data, null, true, covered);
        }
        for (var guard : bound.guards()) {
            cover(data, guard.signal(), guard.high(), covered);
        }
        if (covered.nextClearBit(0) >= data.width()) {
            return true;
        }
        boolean high;
        switch (bound.condition()) {
            case ALL_HIGH -> high = true;
            case ALL_LOW -> high = false;
            default -> {
                return false;
            }
        }

        for (var input : bound.inputs()) {
            if (!input.domain().equals(bound.reader())) {
                continue;
            }
            cover(data, input.pin(), high, covered);
        }
        return covered.nextClearBit(0) >= data.width();
    }

    private static Slice project(Slice slice, int offset, int width) {
        return slice.width() == 1 ? slice : new Slice(slice.wire(), slice.lo() + offset, width);
    }

    private Literal normalize(Slice slice, boolean high) {
        var source = circuit.aliasSource(slice);
        var drivers = circuit.drivers(source.wire());
        while (drivers.size() == 1 && drivers.getFirst().builtin() == NOT) {
            var input = Objects.requireNonNull(drivers.getFirst().backward(source));
            source = circuit.aliasSource(input);
            high = !high;
            drivers = circuit.drivers(source.wire());
        }
        return new Literal(source, high);
    }

    private List<Hold> trace(Slice data, @Nullable Slice guard, boolean high, boolean fact) {
        var result = new ArrayList<Hold>();
        var pending = new ArrayDeque<Hold>();
        Set<Hold> expanded = null;
        pending.push(new Hold(data, guard, high, 0, data.width()));
        while (!pending.isEmpty()) {
            var part = pending.pop();
            var source = normalize(part.data, true).signal();
            var enable = part.guard;
            boolean polarity = part.high;
            int split = boundary(source, part.width);
            if (enable != null) {
                var literal = normalize(enable, polarity);
                enable = literal.signal();
                polarity = literal.high();
                split = Math.min(split, boundary(enable, part.width));
            }
            var hold = new Hold(source, enable, polarity, part.offset, part.width);
            if (split < part.width) {
                pending.push(hold.slice(split, part.width - split));
                pending.push(hold.slice(0, split));
            } else if (enable != null && source.width() == 1 && enable.width() > 1) {
                for (int i = 0; i < enable.width(); i++) {
                    result.add(hold.slice(i, 1));
                }
            } else {
                result.add(hold);
                if (enable == null || enable.width() != 1) {
                    continue;
                }
                var drivers = circuit.drivers(enable.wire());
                var splitGate = polarity == fact ? OR : AND;
                if (!drivers.isEmpty() && drivers.getFirst().builtin() == splitGate) {
                    if (expanded == null) {
                        expanded = new HashSet<>();
                    }
                    if (expanded.add(hold)) {
                        for (var edge : drivers) {
                            var input = Objects.requireNonNull(edge.backward(enable));
                            pending.push(new Hold(source, input, polarity, part.offset, part.width));
                        }
                    }
                }
            }
        }
        return result;
    }

    private int boundary(Slice slice, int width) {
        if (slice.width() == 1) {
            return width;
        }
        for (var edge : circuit.drivers(slice.wire())) {
            if (edge.pass()) {
                var part = edge.output().intersect(slice);
                if (part != null) {
                    return part.lo() > slice.lo() ? part.lo() - slice.lo() : part.width();
                }
            }
        }
        return width;
    }
}
