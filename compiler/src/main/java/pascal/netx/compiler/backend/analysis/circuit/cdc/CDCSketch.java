package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.util.lang.BitVector;
import pascal.netx.util.lang.BuiltinComponent;

import javax.annotation.Nullable;
import java.math.BigInteger;
import java.util.*;
import java.util.function.ObjIntConsumer;
import java.util.function.Predicate;

import static pascal.netx.util.lang.BuiltinComponent.*;

final class CDCSketch {
    record Slice(Wire wire, int lo, int width) {
        static Slice of(Signal signal) {
            if (signal instanceof Access(var base, var selector)) {
                return new Slice(base, selector.lsb(), selector.getWidth());
            }
            return new Slice((Wire) signal, 0, widthOf(signal));
        }

        int end() {
            return lo + width;
        }

        boolean whole() {
            return width == widthOf(wire);
        }

        @Nullable Slice intersect(Slice other) {
            assert wire.equals(other.wire);
            int start = Math.max(lo, other.lo);
            int stop = Math.min(end(), other.end());
            if (start >= stop) {
                return null;
            }
            return start == lo && stop == end() ? this : new Slice(wire, start, stop - start);
        }
    }

    static int widthOf(Signal signal) {
        return ((BitType) signal.getType()).width();
    }

    record Edge(Slice input, BuiltinComponent builtin, Slice output, @Nullable Clock clock) {
        private static final Set<BuiltinComponent> PASS_THROUGH = Set.of(TO, AS_CLK, AS_BIT, CAST, UCAST, CONCAT);

        Edge(Slice input, BuiltinComponent builtin, Slice output) {
            this(input, builtin, output, null);
        }

        Wire from() {
            return input.wire();
        }

        Wire to() {
            return output.wire();
        }

        @Nullable Slice forward(Slice source) {
            var part = input.intersect(source);
            if (part == null) {
                return null;
            }
            if (part == input) {
                return output;
            }
            return new Slice(to(), output.lo() + part.lo() - input.lo(), part.width());
        }

        @Nullable Slice backward(Slice target) {
            var part = output.intersect(target);
            if (part == null) {
                return null;
            }
            if (part == output || input.width() == 1) {
                return input;
            }
            return new Slice(from(), input.lo() + part.lo() - output.lo(), part.width());
        }

        boolean replicates(Slice target) {
            if (input.width() != 1 || output.width() == 1) {
                return false;
            }
            var part = output.intersect(target);
            return part != null && part.width() > 1;
        }

        boolean pass() {
            return PASS_THROUGH.contains(builtin);
        }

        boolean preservesStability() {
            return pass() || builtin == NOT;
        }

        boolean register() {
            return sequential() && builtin != SYNC;
        }

        boolean link() {
            return pass() || register();
        }

        boolean sequential() {
            return clock != null;
        }

        boolean gate() {
            return builtin.isCombinational() && !pass() && builtin != NOT;
        }
    }

    private final List<Wire> gates = new ArrayList<>();
    private final Set<Wire> exposed = new HashSet<>();
    private final Set<Wire> inputs = new LinkedHashSet<>();

    Set<Wire> inputs() {
        return Collections.unmodifiableSet(inputs);
    }

    boolean exposed(Wire wire) {
        return exposed.contains(wire);
    }
    private final Set<Wire> wires = new LinkedHashSet<>();
    private final List<Edge> edges = new ArrayList<>();
    private final Map<Wire, List<Edge>> incoming = new HashMap<>();
    private final Map<Wire, List<Edge>> outgoing = new HashMap<>();
    private final Map<Wire, List<Constant>> constants = new HashMap<>();
    private final Coverage constantInputs;

    record Constant(Slice output, BitVector value) {}

    CDCSketch(PackageScope pack) {
        for (var input : pack.getTop().getInputs()) {
            if (input instanceof Composition c) {
                inputs.addAll(c.flatten());
            } else if (!(input instanceof Value)) {
                inputs.add(Slice.of(input).wire());
            }
        }
        for (var output : pack.getTop().getOutputs()) {
            if (output instanceof Composition c) {
                exposed.addAll(c.flatten());
            } else if (!(output instanceof Value)) {
                exposed.add(Slice.of(output).wire());
            }
        }
        pack.forEachSubComponent(this::collect);
        retainObservedLogic();
        var literals = constants.values().stream().flatMap(Collection::stream).map(Constant::output).toList();
        constantInputs = propagate(literals, Edge::preservesStability);
    }

    private void retainObservedLogic() {
        var live = new HashSet<>(exposed);
        for (var edge : edges) {
            if (edge.sequential()) {
                live.add(edge.to());
                live.add(edge.clock());
            }
        }
        var queue = new ArrayDeque<>(live);
        while (!queue.isEmpty()) {
            for (var edge : drivers(queue.remove())) {
                if (live.add(edge.from())) {
                    queue.add(edge.from());
                }
            }
        }
        wires.removeIf(wire -> !live.contains(wire) && incoming.containsKey(wire));
        gates.retainAll(live);
        edges.removeIf(edge -> !live.contains(edge.to()));
        for (var edge : edges) {
            outgoing.computeIfAbsent(edge.from(), _ -> new ArrayList<>()).add(edge);
        }
    }

    Set<Wire> wires() {
        return Collections.unmodifiableSet(wires);
    }

    List<Edge> edges() {
        return Collections.unmodifiableList(edges);
    }

    /** Gate outputs in elaboration order. Their drivers retain operand order. */
    List<Wire> gates() {
        return Collections.unmodifiableList(gates);
    }

    List<Edge> drivers(Wire wire) {
        return incoming.getOrDefault(wire, List.of());
    }

    List<Edge> loads(Wire wire) {
        return outgoing.getOrDefault(wire, List.of());
    }

    /** Follow wiring to a producer. A replicated sign bit is a single
     * source. Keep composite words intact when they have multiple sources. */
    Slice aliasSource(Slice slice) {
        Slice source;
        while ((source = aliasStep(slice)) != null) {
            slice = source;
        }
        return slice;
    }

    @Nullable Slice aliasStep(Slice slice) {
        Slice source = null;
        int covered = 0;
        for (var edge : drivers(slice.wire())) {
            if (!edge.pass()) {
                return null;
            }
            var part = edge.output().intersect(slice);
            if (part == null) {
                continue;
            }
            var input = edge.backward(part);
            if (source != null && (source.width() != 1 || !source.equals(input))) {
                return null;
            }
            source = input;
            covered += part.width();
        }
        return covered == slice.width() ? source : null;
    }

    List<Constant> constants(Wire wire) {
        return constants.getOrDefault(wire, List.of());
    }

    boolean isConstant(Wire wire) {
        return constantInputs.all(wire);
    }

    static final class Coverage {
        private final Set<Wire> whole = new HashSet<>();
        private final Map<Wire, BitSet> partial = new HashMap<>();

        boolean add(Slice slice) {
            var wire = slice.wire();
            if (whole.contains(wire)) {
                return false;
            }
            if (!slice.whole()) {
                var bits = partial.computeIfAbsent(wire, _ -> new BitSet());
                if (bits.nextClearBit(slice.lo()) >= slice.end()) {
                    return false;
                }
                bits.set(slice.lo(), slice.end());
                if (bits.nextClearBit(0) < widthOf(wire)) {
                    return true;
                }
            }
            partial.remove(wire);
            whole.add(wire);
            return true;
        }

        boolean any(Wire wire) {
            return whole.contains(wire) || partial.containsKey(wire);
        }

        boolean all(Wire wire) {
            return whole.contains(wire);
        }

        int firstMissing(Wire wire) {
            var bits = partial.get(wire);
            return bits == null ? 0 : bits.nextClearBit(0);
        }
    }

    Coverage propagate(Collection<Slice> sources, Predicate<Edge> through) {
        var reached = new Coverage();
        var queue = new ArrayDeque<Slice>();
        for (var source : sources) {
            if (reached.add(source)) {
                queue.add(source);
            }
        }
        while (!queue.isEmpty()) {
            var source = queue.remove();
            for (var edge : loads(source.wire())) {
                if (!through.test(edge)) {
                    continue;
                }
                var target = edge.forward(source);
                if (target != null && reached.add(target)) {
                    queue.add(target);
                }
            }
        }
        return reached;
    }

    private void constant(Slice output, BitVector value) {
        constants.computeIfAbsent(output.wire(), _ -> new ArrayList<>()).add(new Constant(output, value));
    }

    private void connect(Edge edge) {
        if (edge.gate() && !incoming.containsKey(edge.to())) {
            gates.add(edge.to());
        }
        edges.add(edge);
        incoming.computeIfAbsent(edge.to(), _ -> new ArrayList<>()).add(edge);
    }

    private void collectSignal(Signal signal) {
        switch (signal) {
            case Wire wire -> wires.add(wire);
            case Access access -> wires.add(access.base());
            case Composition composition -> wires.addAll(composition.flatten());
            case Value _ -> { }
        }
    }

    private void collect(ComponentScope component) {
        component.forEachEntity(entity -> {
            if (entity instanceof Signal signal) {
                collectSignal(signal);
            }
        });
        component.getInputs().forEach(this::collectSignal);
        component.getOutputs().forEach(this::collectSignal);
        // AssignManager has already paired the individual members of arrays and bundles.
        for (var alias : component.getAliases()) {
            var output = Slice.of(alias.lhs());
            wires.add(output.wire());
            if (alias.rhs() instanceof Value value) {
                constant(output, value.toBitVector());
            } else {
                var input = Slice.of(alias.rhs());
                wires.add(input.wire());
                connect(new Edge(input, TO, output));
            }
        }
        if (component.isBuiltin()) {
            collectBuiltin(component);
        }
    }

    private void collectBuiltin(ComponentScope component) {
        var builtin = component.asBuiltin();
        if (builtin == TO || builtin == DUP || builtin == SPLIT) {
            return;
        }
        var pins = component.getInputs();
        var output = Slice.of(component.getOutputs().getFirst());
        switch (builtin) {
            // Asynchronous reset delivery is outside the CDC model.
            case REGISTER, ASYNC_REGISTER, SYNC ->
                    connect(new Edge(Slice.of(pins.getLast()), builtin, output, (Clock) pins.getFirst()));
            case CONCAT -> {
                int lo = 0;
                for (var pin : pins.reversed()) {
                    var input = Slice.of(pin);
                    connect(new Edge(input, CONCAT, new Slice(output.wire(), lo, input.width())));
                    lo += input.width();
                }
            }
            case CAST, UCAST -> route(Slice.of(pins.getFirst()), output, 0, builtin == CAST);
            case SHL, LSHR, ASHR -> {
                if (!(pins.getLast() instanceof Value amount)) {
                    pins.forEach(pin -> connect(new Edge(Slice.of(pin), builtin, output)));
                    return;
                }
                var input = Slice.of(pins.getFirst());
                int limit = builtin == SHL ? output.width() : input.width();
                int shift = amount.toBitVector().asUnsignedBI().min(BigInteger.valueOf(limit)).intValue();
                route(input, output, builtin == SHL ? shift : -shift, builtin == ASHR);
            }
            default -> pins.forEach(pin -> connect(new Edge(Slice.of(pin), builtin, output)));
        }
    }

    // Casts and constant shifts only route bits, with zero or sign padding.
    private void route(Slice input, Slice output, int offset, boolean signed) {
        int src = Math.max(0, -offset);
        int dst = Math.max(0, offset);
        int width = Math.min(input.width() - src, output.width() - dst);
        if (dst > 0) {
            constant(new Slice(output.wire(), 0, dst), BitVector.fromLong(dst, 0));
        }
        if (width > 0) {
            connect(new Edge(new Slice(input.wire(), src, width), TO, new Slice(output.wire(), dst, width)));
        }
        int end = dst + width;
        if (end < output.width()) {
            var high = new Slice(output.wire(), end, output.width() - end);
            if (signed) {
                connect(new Edge(new Slice(input.wire(), input.width() - 1, 1), CAST, high));
            } else {
                constant(high, BitVector.fromLong(high.width(), 0));
            }
        }
    }

    void traverseLinks(List<Slice> pins, ObjIntConsumer<Wire> visit) {
        record Step(Slice slice, int depth) {}
        var reached = new Coverage();
        var queue = new ArrayDeque<Step>();
        for (var pin : pins) {
            if (reached.add(pin)) {
                queue.add(new Step(pin, 0));
            }
        }
        while (!queue.isEmpty()) {
            var step = queue.remove();
            var slice = step.slice();
            visit.accept(slice.wire(), step.depth());
            for (var edge : drivers(slice.wire())) {
                if (!edge.link()) {
                    continue;
                }
                var source = edge.backward(slice);
                if (source != null && reached.add(source)) {
                    queue.add(new Step(source, step.depth() + (edge.register() ? 1 : 0)));
                }
            }
            for (var edge : loads(slice.wire())) {
                if (!edge.link()) {
                    continue;
                }
                var target = edge.forward(slice);
                if (target != null && reached.add(target)) {
                    queue.add(new Step(target, step.depth() - (edge.register() ? 1 : 0)));
                }
            }
        }
    }
}
