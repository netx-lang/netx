package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;

import javax.annotation.Nullable;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

final class GateInference {
    private record Gate(Wire wire, Node output, List<Node> inputs) {
        void forEachNode(Consumer<Node> action) {
            action.accept(output);
            inputs.forEach(action);
        }

        @Nullable Node uniqueCandidate() {
            Node candidate = null;
            for (var input : inputs) {
                if (input.overlaps(output)) {
                    if (candidate != null) {
                        return null;
                    }
                    candidate = input;
                }
            }
            return candidate;
        }
    }

    private record Link(Gate gate, Node input, CDCSketch.Edge edge) {}

    private final CDCSketch circuit;
    private final List<Link> links = new ArrayList<>();
    private final Map<JointId, Clock> sources;
    private final Map<JointId, Node> nodes = new LinkedHashMap<>();
    private final List<Gate> gates = new ArrayList<>();

    GateInference(CDCSketch circuit, Map<JointId, Clock> sources) {
        this.circuit = circuit;
        this.sources = sources;
    }

    private Node node(JointId id) {
        return nodes.computeIfAbsent(id, key -> new Node(sources.get(key)));
    }

    void add(Wire wire, Function<Wire, JointId> group, CDCSketch.Coverage unstable) {
        var output = node(group.apply(wire));
        var inputs = new LinkedHashSet<Node>();
        var local = new LinkedHashMap<Node, CDCSketch.Edge>();
        for (var edge : circuit.drivers(wire)) {
            if (!circuit.isConstant(edge.from())) {
                var input = node(group.apply(edge.from()));
                inputs.add(input);
                if (unstable.any(edge.from())) {
                    local.putIfAbsent(input, edge);
                }
            }
        }
        if (!inputs.isEmpty()) {
            var gate = new Gate(wire, output, List.copyOf(inputs));
            gates.add(gate);
            if (local.isEmpty() && output.unconstrained() && inputs.stream().allMatch(Node::fixed)) {
                output.choices = union(gate.inputs);
            }
            local.forEach((input, edge) -> links.add(new Link(gate, input, edge)));
        }
    }

    void solve() {
        nodes.values().forEach(node -> node.boundary = node.fixed());
        links.stream().filter(link -> link.input.boundary && !link.gate.output.boundary).forEach(this::join);
        links.stream().filter(link -> !link.input.boundary).forEach(this::join);
        nodes.replaceAll((_, node) -> node.root());
        solveBoundaries();
        nodes.forEach((id, node) -> {
            if (node.fixed()) {
                sources.putIfAbsent(id, node.clock());
            }
        });
    }

    private void solveBoundaries() {
        var search = new Search();
        for (var gate : gates) {
            var output = gate.output.root();
            var inputs = gate.inputs.stream().map(Node::root).distinct().toList();
            for (var input : inputs) {
                if (input != output) {
                    input.readers.add(output);
                    output.drivers.add(input);
                }
            }
            if (!inputs.contains(output) && !(output.fixed() && inputs.stream().allMatch(Node::fixed))) {
                search.add(new Gate(gate.wire, output, inputs));
            }
        }
        var failure = search.propagate();
        if (failure != null) {
            throw conflict(failure);
        }
        while ((failure = search.tryPreferred(nodes.values())) != null) {
            search.solveComponent(failure);
        }
    }

    private static TypeCheckingException conflict(Gate gate) {
        var message = "Conflicting clock domains at %s: no input in %s matches output domain %s"
                .formatted(gate.wire.getParent().getIdentifier().name(),
                        union(gate.inputs).keySet(), gate.output.choices.keySet());
        Logger.error(gate.wire.getSourceLoc(), message);
        return new TypeCheckingException(message);
    }

    private void join(Link link) {
        var a = link.gate.output.root();
        var b = link.input.root();
        if (a == b) {
            return;
        }
        if (a.size < b.size) {
            var tmp = a;
            a = b;
            b = tmp;
        }
        var common = a.intersection(b.choices);
        if (common == null) {
            throw glitchConflict(link);
        }
        a.choices = common;
        b.parent = a;
        a.size += b.size;
    }

    private TypeCheckingException glitchConflict(Link link) {
        var diagnostics = new CDCDiagnostics(circuit);
        var output = link.gate.output.root();
        var name = diagnostics.describe(circuit.aliases.sourceOf(link.edge.input()));
        var other = links.stream().filter(l -> l.gate == link.gate && l.input.root() == output)
                .findFirst()
                .map(l -> diagnostics.describe(circuit.aliases.sourceOf(l.edge.input())))
                .orElse("output");
        var message = "Conflicting clock domains at %s: %s in %s may glitch, must match %s in %s"
                .formatted(link.edge.builtin(), name, link.input.root().choices.keySet(), other, output.choices.keySet());
        Logger.error(link.gate.wire.getSourceLoc(), message);
        return new TypeCheckingException(message);
    }

    private static Map<DomainId, Clock> union(List<Node> inputs) {
        var result = new LinkedHashMap<DomainId, Clock>();
        for (var input : inputs) {
            result.putAll(input.choices);
        }
        return result;
    }

    private static final class Search {
        private record Change(Node node, Map<DomainId, Clock> previous) {}
        private record Decision(int index, int mark, Iterator<Clock> alternatives) {}

        private final LinkedHashSet<Gate> pending = new LinkedHashSet<>();
        private final List<Change> trail = new ArrayList<>();

        void add(Gate gate) {
            pending.add(gate);
            gate.forEachNode(node -> node.uses.add(gate));
        }

        @Nullable Gate propagate() {
            while (!pending.isEmpty()) {
                var gate = pending.removeFirst();
                var output = gate.output;
                if (gate.inputs.stream().noneMatch(Node::unconstrained)
                        && !update(output, output.intersection(union(gate.inputs)))) {
                    return gate;
                }
                var only = output.unconstrained() ? null : gate.uniqueCandidate();
                if (only != null && !update(only, only.intersection(output.choices))) {
                    return gate;
                }
            }
            return null;
        }

        private boolean update(Node node, @Nullable Map<DomainId, Clock> choices) {
            if (choices == null) {
                return false;
            }
            if (choices != node.choices) {
                trail.add(new Change(node, node.choices));
                node.choices = choices;
                pending.addAll(node.uses);
            }
            return true;
        }

        private @Nullable Gate assign(Node node, Clock clock) {
            update(node, Map.of(clock.getDomain(), clock));
            return propagate();
        }

        @Nullable Gate tryPreferred(Collection<Node> nodes) {
            trail.clear();
            var candidates = new LinkedHashSet<>(nodes);
            while (!candidates.isEmpty()) {
                var node = candidates.removeFirst();
                var clock = node.fixed() ? null : node.preferred();
                if (clock == null) {
                    continue;
                }
                int mark = trail.size();
                var failure = assign(node, clock);
                if (failure != null) {
                    return failure;
                }
                for (int i = mark; i < trail.size(); i++) {
                    var assigned = trail.get(i).node;
                    if (assigned.fixed()) {
                        candidates.addAll(assigned.drivers);
                        candidates.addAll(assigned.readers);
                    }
                }
            }
            return null;
        }

        private void undo(int mark) {
            pending.clear();
            while (trail.size() > mark) {
                var change = trail.removeLast();
                change.node.choices = change.previous;
            }
        }

        void solveComponent(Gate failure) {
            var fallback = failure.output.clock();
            undo(0);
            var domains = new LinkedHashMap<DomainId, Clock>();
            var variables = new LinkedHashSet<Node>();
            var seen = new HashSet<Gate>();
            var queue = new ArrayDeque<Gate>();
            queue.add(failure);
            while (!queue.isEmpty()) {
                var gate = queue.remove();
                if (!seen.add(gate)) {
                    continue;
                }
                gate.forEachNode(node -> {
                    domains.putAll(node.choices);
                    if (!node.fixed() && variables.add(node)) {
                        queue.addAll(node.uses);
                    }
                });
            }
            if (domains.isEmpty()) {
                domains.put(fallback.getDomain(), fallback);
            }
            search(List.copyOf(variables), domains);
        }

        private void search(List<Node> variables, Map<DomainId, Clock> domains) {
            assert !variables.isEmpty() && !domains.isEmpty();
            var stack = new ArrayDeque<Decision>();
            int index = 0;
            while (index < variables.size()) {
                var node = variables.get(index);
                if (node.fixed()) {
                    index++;
                    continue;
                }
                if (stack.isEmpty() || stack.getFirst().index != index) {
                    stack.push(new Decision(index, trail.size(), node.alternatives(domains)));
                }
                var failure = assign(node, stack.getFirst().alternatives.next());
                if (failure == null) {
                    index++;
                    continue;
                }
                while (!stack.getFirst().alternatives.hasNext()) {
                    stack.pop();
                    if (stack.isEmpty()) {
                        throw conflict(failure);
                    }
                }
                var retry = stack.getFirst();
                undo(retry.mark);
                index = retry.index;
            }
        }
    }

    private static final class Node {
        private Node parent = this;
        private int size = 1;
        private boolean boundary;
        private Map<DomainId, Clock> choices;
        private final List<Node> readers = new ArrayList<>();
        private final List<Node> drivers = new ArrayList<>();
        private final List<Gate> uses = new ArrayList<>();

        Node(@Nullable Clock clock) {
            choices = clock == null ? Map.of() : Map.of(clock.getDomain(), clock);
        }

        Node root() {
            if (parent != this) {
                parent = parent.root();
            }
            return parent;
        }

        boolean unconstrained() {
            return choices.isEmpty();
        }

        boolean fixed() {
            return choices.size() == 1;
        }

        Clock clock() {
            return choices.values().iterator().next();
        }

        boolean overlaps(Node other) {
            return unconstrained() || other.unconstrained()
                    || !Collections.disjoint(choices.keySet(), other.choices.keySet());
        }

        @Nullable Map<DomainId, Clock> intersection(Map<DomainId, Clock> allowed) {
            if (unconstrained()) {
                return allowed;
            }
            if (allowed.isEmpty() || allowed.keySet().containsAll(choices.keySet())) {
                return choices;
            }
            var common = new LinkedHashMap<>(choices);
            common.keySet().retainAll(allowed.keySet());
            return common.isEmpty() ? null : common;
        }

        @Nullable Clock preferred() {
            for (var neighbors : List.of(readers, drivers)) {
                for (var node : neighbors) {
                    if (node.fixed() && overlaps(node)) {
                        return node.clock();
                    }
                }
            }
            return unconstrained() ? null : clock();
        }

        Iterator<Clock> alternatives(Map<DomainId, Clock> domains) {
            var ordered = new LinkedHashMap<>(unconstrained() ? domains : choices);
            var first = preferred();
            if (first != null) {
                ordered.putFirst(first.getDomain(), first);
            }
            return ordered.values().iterator();
        }
    }
}
