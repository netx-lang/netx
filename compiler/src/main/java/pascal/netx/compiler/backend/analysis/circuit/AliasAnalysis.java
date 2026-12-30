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
import java.util.function.Predicate;

import static pascal.netx.util.lang.BuiltinComponent.CAST;

/** Resolve aliases while retaining the original pins until rewrite. */
public final class AliasAnalysis extends CircuitAnalysis {
    private final UnionFind<Signal> set = new UnionFind<>();
    private final Map<Signal, Signal> rewriteRep = new HashMap<>();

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

    private static boolean isSelfAlias(Access access) {
        return access.base().getType() instanceof BitType(int width) && width == access.selector().getWidth();
    }

    private static Signal preferRepresentative(Signal current, Signal candidate) {
        if (current instanceof Value) {
            return current;
        }
        if (candidate instanceof Value) {
            return candidate;
        }
        if (current instanceof Access access && access.base().equals(candidate)) {
            return candidate;
        }
        return ((Data) candidate).getIndex() < ((Data) current).getIndex() ? candidate : current;
    }

    private void addAliasForScope(ComponentScope scope) {
        for (var alias : scope.getAliases()) {
            if (alias.lhs() instanceof Access lhs && isSelfAlias(lhs)) {
                set.union(lhs, lhs.base());
            }
            if (alias.rhs() instanceof Access rhs && isSelfAlias(rhs)) {
                set.union(rhs, rhs.base());
            }
            set.union(alias.lhs(), alias.rhs());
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
        var aliases = scope.getAliases();
        var retained = new LinkedHashSet<ComponentScope.Alias>();
        for (var alias : aliases) {
            if (!(alias.lhs() instanceof Access || alias.rhs() instanceof Access)) {
                continue;
            }
            var lhs = normalizeAliasSide(alias.lhs());
            var rhs = normalizeAliasSide(alias.rhs());
            if (!isValidDump(lhs) || lhs.equals(rhs)) {
                continue;
            }
            if (rhs instanceof Access access && isSelfAlias(access) && access.base().equals(lhs)) {
                continue;
            }
            var candidate = lhs instanceof Value
                    ? new ComponentScope.Alias(rhs, lhs) : new ComponentScope.Alias(lhs, rhs);
            var flipped = candidate.flip();
            if (candidate.lhs() instanceof Access && !(candidate.rhs() instanceof Access)) {
                retained.remove(flipped);
            } else if (retained.contains(flipped)) {
                continue;
            }
            retained.add(candidate);
        }
        aliases.clear();
        aliases.addAll(retained);
    }

    private boolean isValidDump(Signal signal) {
        return needDump(signal) || (signal instanceof Access access && needDump(access.base()));
    }

    private Signal normalizeAliasSide(Signal signal) {
        if (isValidDump(signal)) {
            return signal;
        }
        var representative = repOf(signal);
        return isValidDump(representative) ? representative : signal;
    }

    void resolveRepresentatives() {
        rewriteRep.clear();
        for (var signal : set.elements()) {
            if (signal.isUserDefined()) {
                rewriteRep.merge(set.find(signal), signal, AliasAnalysis::preferRepresentative);
            }
        }
    }

    private boolean needDump(Entity entity) {
        if (!(entity instanceof Signal signal)) {
            return false;
        }
        if (signal.isUserDefined()) {
            return repOf(signal) == signal;
        }
        return set.find(signal) == signal && !rewriteRep.containsKey(signal);
    }

    public Signal sourceOf(Wire wire) {
        return set.contains(wire) ? set.find(wire) : wire;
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
        if (inst instanceof Access(var base, var selector) && rewriteRep.containsKey(sourceOf(base))) {
            var baseRep = repOf(base);
            if (baseRep != base) {
                if (baseRep.getType() instanceof BitType(int width) && selector.getWidth() == width) {
                    return baseRep;
                }
                return Signal.accessOf(baseRep, selector);
            }
        }
        if (!set.contains(inst)) {
            return inst;
        }
        var root = set.find(inst);
        return rewriteRep.getOrDefault(root, root);
    }
}
