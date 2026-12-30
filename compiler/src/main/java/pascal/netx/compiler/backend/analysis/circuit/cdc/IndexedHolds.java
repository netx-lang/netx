package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Condition;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.model.circuit.scope.Scope;
import pascal.netx.compiler.model.circuit.signal.Wire;

import javax.annotation.Nullable;
import java.util.List;
import java.util.StringJoiner;

record IndexedHolds(int size, String diagnostic) {
    static @Nullable IndexedHolds match(List<Obligation> pending, int start) {
        if (start + 1 >= pending.size() || !(pending.get(start) instanceof Conditional first)
                || first.inputs().size() != 2 || first.location().isNone()
                || (first.condition() != Condition.ALL_HIGH && first.condition() != Condition.ALL_LOW)
                || !sameSite(first, pending.get(start + 1))) {
            return null;
        }
        var base = lane(first);
        if (base == null) {
            return null;
        }
        int begin = base.index, last = begin;
        boolean shared = false;
        var ranges = new StringJoiner(" ++ ");
        int end = start + 1;
        for (; end < pending.size() && sameSite(first, pending.get(end)); end++) {
            var next = lane((Conditional) pending.get(end));
            if (next == null || next.index <= last || !parallel(base.data, next.data)) {
                break;
            }
            if (end == start + 1) {
                shared = base.local.equals(next.local);
            }
            if (shared ? !base.local.equals(next.local) : !base.parallelMask(next)) {
                break;
            }
            if (next.index != last + 1) {
                ranges.add(range(begin, last));
                begin = next.index;
            }
            last = next.index;
        }
        int size = end - start;
        if (size < 2) {
            return null;
        }
        ranges.add(range(begin, last));
        String local = shared ? first.diagnostics().describe(base.local) : indexed(base.local);
        return new IndexedHolds(size, first.indexedDiagnostic(ranges.toString(), size, indexed(base.data), local));
    }

    private static String range(int begin, int last) {
        return "[" + begin + ".." + (last + 1) + "]";
    }

    private static boolean sameSite(Conditional a, Obligation other) {
        return other instanceof Conditional b && b.inputs().size() == 2
                && a.gate() == b.gate() && a.index() == b.index() && a.reader().equals(b.reader())
                && a.location().equals(b.location()) && a.guards().equals(b.guards())
                && a.inputs().get(a.index()).domain().equals(b.inputs().get(b.index()).domain())
                && owner(a) == owner(b);
    }

    private static Scope owner(Conditional hold) {
        return hold.inputs().getFirst().pin().wire().getParent().getParent();
    }

    private record Lane(int index, Slice data, Slice local) {
        boolean parallelMask(Lane other) {
            return subscript(local) == index && subscript(other.local) == other.index
                    && parallel(local, other.local);
        }
    }

    private static int subscript(Slice slice) {
        if (!slice.whole()) {
            return slice.width() == 1 ? slice.lo() : -1;
        }
        var name = slice.wire().getIdentifier().name();
        int open = name.lastIndexOf('[');
        if (open < 0 || !name.endsWith("]")) {
            return -1;
        }
        return Integer.parseInt(name, open + 1, name.length() - 1, 10);
    }

    private static boolean parallel(Slice a, Slice b) {
        Wire x = a.wire(), y = b.wire();
        if (!a.whole() || !b.whole()) {
            return x == y && a.width() == 1 && b.width() == 1;
        }
        var left = x.getIdentifier().name();
        var right = y.getIdentifier().name();
        int open = left.lastIndexOf('[');
        return x.getParent() == y.getParent() && x.getSourceLoc().equals(y.getSourceLoc())
                && a.width() == b.width() && open == right.lastIndexOf('[')
                && left.regionMatches(0, right, 0, open);
    }

    private static String indexed(Slice slice) {
        var name = slice.wire().getIdentifier().name();
        var base = slice.whole() ? name.substring(0, name.lastIndexOf('[')) : name;
        return base + "[i] at " + slice.wire().getSourceLoc();
    }

    private static @Nullable Lane lane(Conditional hold) {
        var data = named(hold, hold.index());
        if (data == null || !data.whole()) {
            return null;
        }
        int i = subscript(data);
        if (i < 0) {
            return null;
        }
        var local = named(hold, 1 - hold.index());
        return local == null ? null : new Lane(i, data, local);
    }

    private static @Nullable Slice named(Conditional hold, int index) {
        var operand = hold.inputs().get(index);
        Slice name = null;
        var slice = operand.pin();
        while (slice != null) {
            if (!slice.wire().isBuiltin()) {
                name = slice;
                if (index != hold.index()) {
                    break;
                }
            }
            if (slice.equals(operand.source())) {
                break;
            }
            slice = hold.diagnostics().circuit().aliases.step(slice);
        }
        return name;
    }
}
