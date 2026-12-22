package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.circuit.signal.selector.Selector;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.util.collection.UnionFind;
import pascal.netx.util.lang.BuiltinComponent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

final class BuiltinSimplification extends CircuitAnalysis {
    private final AliasAnalysis aliases;

    BuiltinSimplification(PackageScope pack, AliasAnalysis aliases) {
        super(pack);
        this.aliases = aliases;
    }

    @Override
    public void analyze() {
        pack.forEachSubComponent(scope -> {
            if (scope.isBuiltin()) {
                switch (scope.asBuiltin()) {
                    case CAST, UCAST, AS_CLK, AS_BIT -> extractFromCast(scope);
                    case CONCAT -> extractFromConcat(scope);
                    case OR -> extractFromOr(scope);
                    case NOR -> extractFromNor(scope);
                    case XOR -> extractFromXor(scope);
                    case AND -> extractFromAnd(scope);
                    case NAND -> extractFromNand(scope);
                }
            }
        });
        pack.forEachSubComponent(this::inlineIndirectToAlias);
    }

    private void extractFromCast(ComponentScope scope) {
        var lhs = scope.getOutputs().getFirst();
        var rhs = scope.getInputs().getFirst();
        if (!(lhs.getType() instanceof BitType(int lhsW)) || !(rhs.getType() instanceof BitType(int rhsW))) {
            Logger.error("Unexpected type for CAST component: {} -> {}", lhs.getType(), rhs.getType());
            throw new CompileCancellationException();
        }
        if (lhsW == rhsW) {
            aliases.derive(scope, lhs, rhs);
        } else if (lhsW < rhsW) {
            var truncated = Signal.accessOf(rhs, Selector.ofWidth(lhsW));
            aliases.derive(scope, lhs, truncated);
        }
    }

    private void extractFromConcat(ComponentScope scope) {
        if (scope.getInputs().size() == 1) {
            var lhs = scope.getOutputs().getFirst();
            var rhs = scope.getInputs().getFirst();
            aliases.derive(scope, lhs, rhs);
        }
    }

    private void extractFromAnd(ComponentScope scope) {
        if (scope.getInputs().size() == 2) {
            var inputA = scope.getInputs().get(0);
            var inputB = scope.getInputs().get(1);

            if (allHigh(inputA)) {
                setAsTo(scope, inputB);
            } else if (allHigh(inputB)) {
                setAsTo(scope, inputA);
            }
        }
    }

    private void extractFromOr(ComponentScope scope) {
        if (scope.getInputs().size() == 2) {
            var inputA = scope.getInputs().get(0);
            var inputB = scope.getInputs().get(1);

            if (allLow(inputA)) {
                setAsTo(scope, inputB);
            } else if (allLow(inputB)) {
                setAsTo(scope, inputA);
            }
        }
    }

    private void extractFromNand(ComponentScope scope) {
        if (scope.getInputs().size() == 2) {
            var inputA = scope.getInputs().get(0);
            var inputB = scope.getInputs().get(1);

            if (allHigh(inputA)) {
                setAsNot(scope, inputB);
            } else if (allHigh(inputB)) {
                setAsNot(scope, inputA);
            }
        }
    }

    private void extractFromNor(ComponentScope scope) {
        if (scope.getInputs().size() == 2) {
            var inputA = scope.getInputs().get(0);
            var inputB = scope.getInputs().get(1);

            if (allLow(inputA)) {
                setAsNot(scope, inputB);
            } else if (allLow(inputB)) {
                setAsNot(scope, inputA);
            }
        }
    }

    private void extractFromXor(ComponentScope scope) {
        if (scope.getInputs().size() == 2) {
            var inputA = scope.getInputs().get(0);
            var inputB = scope.getInputs().get(1);

            if (allLow(inputA)) {
                setAsTo(scope, inputB);
            } else if (allHigh(inputA)) {
                setAsNot(scope, inputB);
            } else if (allLow(inputB)) {
                setAsTo(scope, inputA);
            } else if (allHigh(inputB)) {
                setAsNot(scope, inputA);
            }
        }
    }

    private void setAsTo(ComponentScope scope, Signal input) {
        transformComponent(scope, BuiltinComponent.TO, input);
        var output = scope.getOutputs().getFirst();
        // The gate has been replaced, so this is now its actual data path.
        scope.getAliases().add(new ComponentScope.Alias(output, input));
        aliases.union(output, input);
    }

    private void setAsNot(ComponentScope scope, Signal input) {
        transformComponent(scope, BuiltinComponent.NOT, input);
    }

    private void transformComponent(ComponentScope scope, BuiltinComponent builtin, Signal input) {
        scope.setInputs(new ArrayList<>(List.of(input)));
        scope.setIdentifier(builtin.asID());
    }

    private boolean allLow(Signal signal) {
        signal = aliases.repOf(signal);
        if (signal instanceof Value value) {
            return switch (value) {
                case BooleanValue _ -> false;
                case VectorValue v -> v.isZero();
                case FloatValue v -> v.toBitVector().isZero();
            };
        }
        return false;
    }

    private boolean allHigh(Signal signal) {
        signal = aliases.repOf(signal);
        if (signal instanceof Value value) {
            return switch (value) {
                case BooleanValue _ -> false;
                case VectorValue v -> v.value().not().isZero();
                case FloatValue v -> v.toBitVector().not().isZero();
            };
        }
        return false;
    }

    /**
     * In TO components, there are alias relations i -> dummy and dummy -> o.
     * This indirect alias may cause further problems, so we inline them here.
     */
    private void inlineIndirectToAlias(ComponentScope scope) {
        var dummies = collectDummies(scope);

        // Collect non-dummy <-> dummy relations
        var dummyToRhs = collectNonDummies(scope, dummies, true);
        var dummyToLhs = collectNonDummies(scope, dummies, false);

        // Build direct alias for non-dummy <-> non-dummy relations
        for (var dummy : dummies.representatives()) {
            var lhsList = dummyToLhs.get(dummy);
            var rhsList = dummyToRhs.get(dummy);
            if (lhsList == null || rhsList == null) {
                continue;
            }
            for (var lhs : lhsList) {
                for (var rhs : rhsList) {
                    aliases.derive(scope, lhs, rhs);
                }
            }
        }
    }

    // Find all dummies and group them using UnionFind
    private UnionFind<Signal> collectDummies(ComponentScope scope) {
        var dummies = new UnionFind<Signal>();
        for (var alias : scope.getAliases()) {
            boolean dummyLhs = isToDummy(alias.lhs());
            boolean dummyRhs = isToDummy(alias.rhs());
            if (dummyLhs) {
                dummies.add(alias.lhs());
            }
            if (dummyRhs) {
                dummies.add(alias.rhs());
            }
            if (dummyLhs && dummyRhs) {
                dummies.union(alias.lhs(), alias.rhs());
            }
        }
        return dummies;
    }

    private HashMap<Signal, List<Signal>> collectNonDummies(
            ComponentScope scope, UnionFind<Signal> dummies, boolean lhsIsDummy) {
        var dummyToOther = new HashMap<Signal, List<Signal>>();
        for (var alias : scope.getAliases()) {
            Signal dummy = lhsIsDummy ? alias.lhs() : alias.rhs();
            Signal other = lhsIsDummy ? alias.rhs() : alias.lhs();
            if (isToDummy(dummy) && !isToDummy(other)) {
                dummyToOther.computeIfAbsent(dummies.find(dummy), _ -> new ArrayList<>()).add(other);
            }
        }
        return dummyToOther;
    }

    private boolean isToDummy(Signal var) {
        return var instanceof Wire wire && wire.getIdentifier().name().equals("$TO_DUMMY");
    }
}
