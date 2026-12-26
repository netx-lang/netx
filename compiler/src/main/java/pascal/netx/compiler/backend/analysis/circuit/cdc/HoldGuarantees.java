package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.*;

import static pascal.netx.util.lang.BuiltinComponent.NOT;

final class HoldGuarantees {
    private final CDCSketch circuit;
    private final Map<Wire, List<Hold>> byData = new HashMap<>();

    HoldGuarantees(CDCSketch circuit) {
        this.circuit = circuit;
    }

    private record Hold(Slice data, Slice guard, boolean high, int offset, int width) {
        Slice guardFor(Slice part) {
            return project(guard, part.lo() - data.lo(), part.width());
        }

        void cover(Hold read, BitSet covered) {
            var part = data.intersect(read.data);
            if (part != null && high == read.high && guardFor(part).equals(read.guardFor(part))) {
                int start = read.offset + part.lo() - read.data.lo();
                covered.set(start, start + (read.data.width() == 1 ? read.width : part.width()));
            }
        }
    }

    void add(Slice data, Slice enable) {
        for (var fact : trace(data, enable, true)) {
            byData.computeIfAbsent(fact.data.wire(), _ -> new ArrayList<>()).add(fact);
        }
    }

    boolean covers(Conditional bound) {
        if (byData.isEmpty()) {
            return false;
        }
        var data = bound.inputs().get(bound.index()).pin();
        var covered = new BitSet();
        for (var guard : bound.guards()) {
            for (var read : trace(data, guard.signal(), guard.high())) {
                for (var fact : byData.getOrDefault(read.data.wire(), List.of())) {
                    fact.cover(read, covered);
                }
            }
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
            for (var read : trace(data, input.pin(), high)) {
                for (var fact : byData.getOrDefault(read.data.wire(), List.of())) {
                    fact.cover(read, covered);
                }
            }
        }
        return covered.nextClearBit(0) >= data.width();
    }

    private static Slice project(Slice slice, int offset, int width) {
        return slice.width() == 1 ? slice : new Slice(slice.wire(), slice.lo() + offset, width);
    }

    private List<Hold> trace(Slice data, Slice guard, boolean high) {
        var result = new ArrayList<Hold>();
        var pending = new ArrayDeque<Hold>();
        pending.push(new Hold(data, guard, high, 0, data.width()));
        while (!pending.isEmpty()) {
            var part = pending.pop();
            var source = circuit.aliasSource(part.data);
            var enable = circuit.aliasSource(part.guard);
            boolean polarity = part.high;
            var drivers = circuit.drivers(enable.wire());
            while (drivers.size() == 1 && drivers.getFirst().builtin() == NOT) {
                enable = circuit.aliasSource(drivers.getFirst().backward(enable));
                polarity = !polarity;
                drivers = circuit.drivers(enable.wire());
            }

            int split = Math.min(boundary(source, part.width), boundary(enable, part.width));
            if (split < part.width) {
                int rest = part.width - split;
                pending.push(new Hold(project(source, split, rest), project(enable, split, rest),
                        polarity, part.offset + split, rest));
                pending.push(new Hold(project(source, 0, split), project(enable, 0, split),
                        polarity, part.offset, split));
            } else if (source.width() == 1 && enable.width() > 1) {
                // The same source bit must hold under each of the distinct lane guards.
                for (int i = 0; i < enable.width(); i++) {
                    result.add(new Hold(source, project(enable, i, 1), polarity, part.offset + i, 1));
                }
            } else {
                result.add(new Hold(source, enable, polarity, part.offset, part.width));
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
