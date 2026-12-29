package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.model.circuit.Entity;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.scope.Scope;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.util.collection.UnionFind;

import javax.annotation.Nonnull;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static pascal.netx.util.lang.BuiltinComponent.CAST;

/** Resolve aliases while retaining the original pins until rewrite. */
public final class AliasAnalysis extends CircuitAnalysis {
    private final UnionFind<Signal> set = new UnionFind<>();
    private final Map<Signal, Signal> sourceRep = new HashMap<>();

    private final Map<ComponentScope, List<ComponentScope.Alias>> derived = new LinkedHashMap<>();

    public AliasAnalysis(PackageScope pack) {
        super(pack);
    }

    @Override
    public void analyze() {
        pack.forEachSubComponent(this::addAliasForScope);
        resolveRepresentatives();
        new BuiltinSimplification(pack, this).analyze();
        resolveRepresentatives();
    }

    void union(Signal lhs, Signal rhs) {
        set.union(lhs, rhs);
    }

    // Derived equalities are shortcuts for rewriting, not extra physical drivers.
    void derive(ComponentScope scope, Signal lhs, Signal rhs) {
        union(lhs, rhs);
        derived.computeIfAbsent(scope, _ -> new ArrayList<>()).add(new ComponentScope.Alias(lhs, rhs));
    }

    public void rewriteConstantShift() {
        pack.forEachSubComponent(scope -> {
            if (!scope.isBuiltin()) {
                return;
            }
            switch (scope.asBuiltin()) {
                case SHL, LSHR, ASHR -> {
                    var pins = scope.getInputs();
                    if (repOf(pins.get(1)) instanceof Value amount) {
                        pins.set(1, amount);
                    }
                }
            }
        });
    }

    void rewrite() {
        derived.forEach((scope, additions) -> scope.getAliases().addAll(additions));
        derived.clear();
        Map<Scope, Set<ComponentScope>> toRemove = new HashMap<>();
        pack.forEachSubComponent(scope -> {
            scope.releaseEntityIf(Predicate.not(this::needDump));
            scope.getInputs().replaceAll(this::repOf);
            scope.getOutputs().replaceAll(this::repOf);
            if (scope.hasAttributes()) {
                scope.getAttributes().replaceAllVariable(this::repOf);
            }
            clearIn(scope);

            if (scope.isBuiltin() && scope.asBuiltin() == CAST) {
                var input = scope.getInputs().getFirst();
                var output = scope.getOutputs().getFirst();
                if (output instanceof Access(var base, var _) && base.equals(input)) {
                    toRemove.computeIfAbsent(scope.getParent(), _ -> new HashSet<>()).add(scope);
                }
            }
        });
        toRemove.forEach((parent, children) -> parent.getChildren().removeAll(children));
    }

    private static boolean isSelfAlias(Signal signal) {
        if (signal instanceof Access(var base, var selector)) {
            if (base.getType() instanceof BitType(int width)) {
                return width == selector.getWidth();
            }
        }
        return false;
    }

    private void addAliasForScope(ComponentScope scope) {
        List<Access> selfAlias = new ArrayList<>();
        for (var alias : scope.getAliases()) {
            if (isSelfAlias(alias.lhs())) {
                selfAlias.add((Access) alias.lhs());
            }
            if (isSelfAlias(alias.rhs())) {
                selfAlias.add((Access) alias.rhs());
            }
            set.union(alias.lhs(), alias.rhs());
        }
        for (var access : selfAlias) {
            set.union(access, access.base());
        }
    }

    /**
     * Clear the alias relations in the given scope, only keep the necessary ones,
     * i.e., multiple variables in the equivalence class of both sides need to be dumped.
     * <p>
     * This happens only when selections are involved in the alias relations,
     * e.g., there is a relation {@code Alias(a[3], b)}
     * with both {@code a} of bit(4) and {@code b} of bit(1) need to be dumped.
     */
    private void clearIn(ComponentScope scope) {
        Set<ComponentScope.Alias> newAlias = new LinkedHashSet<>();
        Consumer<ComponentScope.Alias> addNew = (alias) -> {
            alias = normalizeAliasDirection(alias);
            if (newAlias.contains(alias)) {
                return;
            }

            var flipped = alias.flip();
            if (newAlias.contains(flipped)) {
                if (preferAliasDirection(alias, flipped)) {
                    newAlias.remove(flipped);
                } else {
                    return;
                }
            }
            newAlias.add(alias);
        };
        for (var alias : scope.getAliases()) {
            if (alias.lhs() instanceof Access || alias.rhs() instanceof Access) {
                var lhs = normalizeAliasSide(alias.lhs());
                var rhs = normalizeAliasSide(alias.rhs());
                if (isValidDump(lhs) && isNotIdentity(lhs, rhs)) {
                    addNew.accept(new ComponentScope.Alias(lhs, rhs));
                }
            }
        }
        newAlias.removeIf(alias -> alias.lhs().equals(alias.rhs()));
        scope.getAliases().clear();
        scope.getAliases().addAll(newAlias);
    }

    private ComponentScope.Alias normalizeAliasDirection(ComponentScope.Alias alias) {
        if (alias.lhs() instanceof Value) {
            return alias.flip();
        }
        return alias;
    }

    private boolean preferAliasDirection(ComponentScope.Alias candidate, ComponentScope.Alias existing) {
        return isSelectedAssignment(candidate) && !isSelectedAssignment(existing);
    }

    private boolean isSelectedAssignment(ComponentScope.Alias alias) {
        return alias.lhs() instanceof Access && !(alias.rhs() instanceof Access);
    }

    private Signal normalizeAliasSide(Signal signal) {
        if (isValidDump(signal)) {
            return signal;
        }
        var representative = repOf(signal);
        if (isValidDump(representative)) {
            return representative;
        }
        return signal;
    }

    private boolean isValidDump(Signal signal) {
        return needDump(signal) || (signal instanceof Access access && needDump(access.base()));
    }

    private boolean isNotIdentity(Signal lhs, Signal rhs) {
        return !lhs.equals(rhs)
                && (!(rhs instanceof Access access)
                        || (!isSelfAlias(access) || !access.base().equals(lhs)));
    }

    void resolveRepresentatives() {
        sourceRep.clear();
        for (var element : set.elements()) {
            // Set user-defined instances as the representatives for the generated instances
            if (element.isUserDefined()) {
                var root = set.find(element);
                // If there are multiple user-defined instances, decide which to use
                if (!sourceRep.containsKey(root) || needUpdate(element, sourceRep.get(root))) {
                    sourceRep.put(root, element);
                }
            }
        }
    }

    private boolean needDump(Entity entity) {
        if (entity instanceof Signal inst) {
            if (inst.isUserDefined()) {
                return repOf(inst) == inst;
            } else {
                return !hasSourceAlias(inst) && set.find(inst) == inst;
            }
        }
        return false;
    }

    private boolean needUpdate(Signal now, Signal old) {
        // Prefer Value to Data
        if (old instanceof Value) {
            return false;
        } else if (now instanceof Value) {
            return true;
        } else {
            if (old instanceof Access(var base, var _) && base.equals(now)) {
                return true;
            }
            if (now instanceof Access(var base, var _) && base.equals(old)) {
                return false;
            }
            return ((Data) now).getIndex() < ((Data) old).getIndex();
        }
    }

    private boolean hasSourceAlias(Signal inst) {
        if (set.contains(inst)) {
            return sourceRep.containsKey(set.find(inst));
        }
        return false;
    }

    @Nonnull
    Signal repOf(Signal inst) {
        // We need to keep trying to get the representative until reach a fixed point,
        // since there may have a representation chain such as x -> y[2:0] -> z[2:0]
        while (true) {
            var next = getNextRep(inst);
            if (next == inst) {
                return inst;
            }
            inst = next;
        }
    }

    @Nonnull
    private Signal getNextRep(Signal inst) {
        // If the inst is a DataAccess, find the alias of its base
        if (inst instanceof Access(var base, var selector)) {
            var baseRep = repOf(base);
            if (hasSourceAlias(base) && baseRep != base) {
                if (baseRep.getType() instanceof BitType(int width)) {
                    if (selector.getWidth() == width) {
                        return baseRep;
                    }
                }
                return Signal.accessOf(baseRep, selector);
            }
        }
        // Otherwise find the alias of the inst itself
        if (set.contains(inst)) {
            var result = set.find(inst);
            return Objects.requireNonNullElse(sourceRep.get(result), result);
        }
        return inst;
    }
}
