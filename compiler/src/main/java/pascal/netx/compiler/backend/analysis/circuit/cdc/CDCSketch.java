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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import static pascal.netx.util.lang.BuiltinComponent.*;

final class CDCSketch {
    final SliceAliases aliases;

    static int widthOf(Signal signal) {
        return ((BitType) signal.getType()).width();
    }

    private final List<Wire> wires = new ArrayList<>();

    private final List<Wire> gates = new ArrayList<>();
    private final Set<Wire> exposed = new HashSet<>();
    private final Set<Wire> inputs = new LinkedHashSet<>();
    private final Adjacency incoming = new Adjacency();
    private final List<Edge> edges = new ArrayList<>();
    private final Adjacency outgoing = new Adjacency();

    CDCSketch(PackageScope pack, Function<Wire, Signal> sourceOf) {
        aliases = new SliceAliases(sourceOf, incoming::get);
        var top = pack.getTop();
        top.getInputs().forEach(input -> forEachWire(input, inputs::add));
        top.getOutputs().forEach(output -> forEachWire(output, exposed::add));
        var addWire = distinct(wires, new BitSet());
        pack.forEachSubComponent(component -> collect(component, addWire));
        retainObservedLogic();
        var literals = constants.values().stream().flatMap(Collection::stream).map(Constant::output).toList();
        constantInputs = propagate(literals, Edge::preservesStability);
    }
    private final Map<Wire, List<Constant>> constants = new HashMap<>();
    private final Coverage constantInputs;

    private static Consumer<Wire> distinct(Collection<Wire> target, BitSet seen) {
        return wire -> {
            int index = wire.getIndex();
            if (!seen.get(index)) {
                seen.set(index);
                target.add(wire);
            }
        };
    }

    record Constant(Slice output, BitVector value) {}

    private static void forEachWire(Signal signal, Consumer<Wire> add) {
        switch (signal) {
            case Wire wire -> add.accept(wire);
            case Access access -> add.accept(access.base());
            case Composition composition -> composition.flatten().forEach(add);
            case Value _ -> {
            }
        }
    }

    private void retainObservedLogic() {
        var live = new BitSet();
        var queue = new ArrayDeque<Wire>();
        var mark = distinct(queue, live);
        exposed.forEach(mark);
        for (var edge : edges) {
            if (edge.sequential()) {
                mark.accept(edge.to());
                mark.accept(edge.clock());
            }
        }
        while (!queue.isEmpty()) {
            for (var edge : drivers(queue.remove())) {
                mark.accept(edge.from());
            }
        }
        wires.removeIf(wire -> !live.get(wire.getIndex()) && !drivers(wire).isEmpty());
        gates.removeIf(wire -> !live.get(wire.getIndex()));
        edges.removeIf(edge -> !live.get(edge.to().getIndex()));
        for (var edge : edges) {
            outgoing.add(edge.from(), edge);
        }
    }

    Set<Wire> inputs() {
        return Collections.unmodifiableSet(inputs);
    }

    boolean exposed(Wire wire) {
        return exposed.contains(wire);
    }

    List<Wire> wires() {
        return Collections.unmodifiableList(wires);
    }

    List<Edge> drivers(Wire wire) {
        return incoming.get(wire);
    }

    List<Edge> edges() {
        return Collections.unmodifiableList(edges);
    }

    /** Gate outputs in elaboration order. Their drivers retain operand order. */
    List<Wire> gates() {
        return Collections.unmodifiableList(gates);
    }

    List<Edge> loads(Wire wire) {
        return outgoing.get(wire);
    }

    Coverage propagate(Collection<Slice> sources, Predicate<Edge> through) {
        var reached = new Coverage();
        var queue = new ArrayDeque<Slice>();
        sources.forEach(source -> reached.enqueue(queue, source));
        while (!queue.isEmpty()) {
            var source = queue.remove();
            for (var edge : loads(source.wire())) {
                if (through.test(edge)) {
                    reached.enqueue(queue, edge.forward(source));
                }
            }
        }
        return reached;
    }

    private void connect(Edge edge) {
        if (edge.gate() && drivers(edge.to()).isEmpty()) {
            gates.add(edge.to());
        }
        edges.add(edge);
        incoming.add(edge.to(), edge);
    }

    List<Constant> constants(Wire wire) {
        return constants.getOrDefault(wire, List.of());
    }

    boolean isConstant(Wire wire) {
        return constantInputs.all(wire);
    }

    private void collect(ComponentScope component, Consumer<Wire> addWire) {
        component.forEachEntity(entity -> {
            if (entity instanceof Signal signal) {
                forEachWire(signal, addWire);
            }
        });
        component.getInputs().forEach(pin -> forEachWire(pin, addWire));
        component.getOutputs().forEach(pin -> forEachWire(pin, addWire));
        // AssignManager has already paired the individual members of arrays and bundles.
        for (var alias : component.getAliases()) {
            var output = Slice.of(alias.lhs());
            addWire.accept(output.wire());
            if (alias.rhs() instanceof Value value) {
                constant(output, value.toBitVector());
            } else {
                var input = Slice.of(alias.rhs());
                addWire.accept(input.wire());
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
                if (pins.getLast() instanceof Value amount) {
                    var input = Slice.of(pins.getFirst());
                    int limit = builtin == SHL ? output.width() : input.width();
                    int shift = amount.toBitVector().asUnsignedBI().min(BigInteger.valueOf(limit)).intValue();
                    route(input, output, builtin == SHL ? shift : -shift, builtin == ASHR);
                } else {
                    connectInputs(pins, builtin, output);
                }
            }
            default -> connectInputs(pins, builtin, output);
        }
    }

    private void constant(Slice output, BitVector value) {
        constants.computeIfAbsent(output.wire(), _ -> new ArrayList<>()).add(new Constant(output, value));
    }

    private void connectInputs(List<Signal> pins, BuiltinComponent builtin, Slice output) {
        pins.forEach(pin -> connect(new Edge(Slice.of(pin), builtin, output)));
    }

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

        Slice project(int offset, int size) {
            return width == 1 ? this : new Slice(wire, lo + offset, size);
        }

        @Nullable
        Slice intersect(Slice other) {
            assert wire.equals(other.wire);
            int start = Math.max(lo, other.lo);
            int stop = Math.min(end(), other.end());
            if (start >= stop) {
                return null;
            }
            return start == lo && stop == end() ? this : new Slice(wire, start, stop - start);
        }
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

        @Nullable
        Slice forward(Slice source) {
            var part = input.intersect(source);
            if (part == null) {
                return null;
            }
            return part == input ? output : new Slice(to(), output.lo() + part.lo() - input.lo(), part.width());
        }

        @Nullable
        Slice backward(Slice target) {
            var part = output.intersect(target);
            return part == null ? null : inputFor(part);
        }

        Slice inputFor(Slice part) {
            return part == output ? input : input.project(part.lo() - output.lo(), part.width());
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
            return builtin.isCombinational() && !preservesStability();
        }
    }

    private static final class Adjacency {
        private final List<List<Edge>> slots = new ArrayList<>();

        List<Edge> get(Wire wire) {
            int index = wire.getIndex();
            return index < slots.size() ? slots.get(index) : List.of();
        }

        void add(Wire wire, Edge edge) {
            int index = wire.getIndex();
            while (slots.size() <= index) {
                slots.add(List.of());
            }
            var list = slots.get(index);
            if (list.isEmpty()) {
                slots.set(index, List.of(edge));
            } else if (list.size() == 1) {
                var pair = new ArrayList<Edge>(2);
                pair.add(list.getFirst());
                pair.add(edge);
                slots.set(index, pair);
            } else {
                list.add(edge);
            }
        }
    }

    static final class Coverage {
        private final BitSet whole = new BitSet();
        private final Map<Wire, BitSet> partial = new HashMap<>();

        private void enqueue(Queue<Slice> queue, @Nullable Slice slice) {
            if (slice != null && add(slice)) {
                queue.add(slice);
            }
        }

        boolean add(Slice slice) {
            var wire = slice.wire();
            if (all(wire)) {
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
            whole.set(wire.getIndex());
            return true;
        }

        boolean any(Wire wire) {
            return all(wire) || partial.containsKey(wire);
        }

        boolean all(Wire wire) {
            return whole.get(wire.getIndex());
        }

        int firstMissing(Wire wire) {
            var bits = partial.get(wire);
            return bits == null ? 0 : bits.nextClearBit(0);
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
}
