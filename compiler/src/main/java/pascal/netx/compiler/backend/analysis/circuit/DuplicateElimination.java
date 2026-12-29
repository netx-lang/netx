package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;

import java.util.*;
import java.util.stream.Collectors;

import static pascal.netx.util.lang.BuiltinComponent.TO;

final class DuplicateElimination extends CircuitAnalysis {
    private final AliasAnalysis aliases;

    DuplicateElimination(PackageScope pack, AliasAnalysis aliases) {
        super(pack);
        this.aliases = aliases;
    }

    @Override
    public void analyze() {
        pack.forEachSubComponent(this::analyze);
    }

    private void analyze(ComponentScope scope) {
        var hashGroups = scope.getChildren().stream()
                .map(ComponentScope.class::cast)
                .collect(Collectors.groupingBy(this::hashOf));
        List<ComponentScope> toRemove = collectDuplicatedTo(scope);
        Set<ComponentScope> removed = new HashSet<>(toRemove);
        for (var group : hashGroups.values()) {
            for (int i = 0; i < group.size(); i++) {
                ComponentScope a = group.get(i);
                if (removed.contains(a)) {
                    continue;
                }
                for (int j = i + 1; j < group.size(); j++) {
                    ComponentScope b = group.get(j);
                    if (removed.contains(b)) {
                        continue;
                    }
                    if (isDuplicated(a, b)) {
                        var removedOutputs = b.getOutputs().iterator();
                        for (var output : a.getOutputs()) {
                            var other = removedOutputs.next();
                            aliases.union(other, output);
                            scope.getAliases().add(new ComponentScope.Alias(output, other));
                        }
                        toRemove.add(b);
                        removed.add(b);
                    }
                }
            }
        }
        if (!removed.isEmpty()) {
            toRemove.forEach(scope::mergeBindingsFrom);
            scope.getChildren().removeAll(removed);
        }
    }

    private int hashOf(ComponentScope scope) {
        return Objects.hash(scope.getIdentifier(), scope.getInputs(), scope.getAttributes());
    }

    private List<ComponentScope> collectDuplicatedTo(ComponentScope scope) {
        List<ComponentScope> toRemove = new ArrayList<>();
        for (var child : scope.getChildren()) {
            var component = (ComponentScope) child;
            if (component.isBuiltin() && component.asBuiltin() == TO) {
                var input = component.getInputs().getFirst();
                var output = component.getOutputs().getFirst();
                if (input.equals(output)) {
                    toRemove.add(component);
                }
            }
        }
        return toRemove;
    }

    private boolean isDuplicated(ComponentScope a, ComponentScope b) {
        if (!a.getIdentifier().equals(b.getIdentifier()) || !hasSameAttribute(a, b)
                || !a.getInputs().equals(b.getInputs())) {
            return false;
        }
        var left = a.getOutputs();
        var right = b.getOutputs();
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).getType().equals(right.get(i).getType())) {
                return false;
            }
        }
        return true;
    }

    private boolean hasSameAttribute(ComponentScope a, ComponentScope b) {
        if (a.hasAttributes()) {
            return a.getAttributes().equals(b.getAttributes());
        } else {
            return !b.hasAttributes();
        }
    }
}
