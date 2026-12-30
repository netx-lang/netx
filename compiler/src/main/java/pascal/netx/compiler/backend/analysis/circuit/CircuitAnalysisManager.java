package pascal.netx.compiler.backend.analysis.circuit;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCAnalysis;
import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCContract;
import pascal.netx.compiler.model.circuit.scope.PackageScope;

/** Per-package passes, ordered by the circuit information they consume. */
public final class CircuitAnalysisManager {
    private final PackageScope pack;
    private final AliasAnalysis aliases;

    public CircuitAnalysisManager(PackageScope pack) {
        this.pack = pack;
        aliases = new AliasAnalysis(pack);
    }

    public void analyze(CDCContract contract) {
        new MetaElimination(pack).analyze();
        new CompositionBlaster(pack).analyze();
        var clocks = new ClockTypeChecker(pack).check();
        new WireTypeInference(pack).analyze();
        new AccessChecker(pack).analyze();
        new IOAnalysis(pack).analyze();
        aliases.analyze();
        new CombinationalLoopAnalysis(pack, aliases).analyze();

        aliases.rewriteConstantShift();
        new CDCAnalysis(pack, clocks, aliases::sourceOf).analyze(contract);

        aliases.rewrite();
        new DuplicateElimination(pack, aliases).analyze();
        aliases.resolveRepresentatives();
        aliases.rewrite();
        new RedundantElimination(pack).analyze();
    }
}
