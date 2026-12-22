package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.CircuitAnalysis;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.Utils;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.List;
import java.util.Map;

public final class CDCAnalysis extends CircuitAnalysis {
    private final Map<Wire, Clock> clocks;
    final CDCSketch circuit;

    public CDCAnalysis(PackageScope pack, Map<Wire, Clock> clocks) {
        super(pack);
        this.clocks = clocks;
        this.circuit = new CDCSketch(pack);
    }

    @Override
    public void analyze() {
        analyze(CDCContract.NONE);
    }

    public void analyze(CDCContract contract) {
        var diagnostics = new CDCDiagnostics(circuit);
        for (var bound : check(contract)) {
            Logger.warn(bound.location(), diagnostics.warning(bound.reader(), bound.sources()));
        }
    }

    List<ProofObligations.Pending> check(CDCContract contract) {
        var types = infer();
        var obligations = new ProofObligations(circuit, types.domains(), types.theta());
        types.check(circuit, obligations::add);
        if (contract != CDCContract.NONE) {
            pack.forEachSubComponent(component -> {
                if (!component.isBuiltin()) {
                    contract.contribute(component, obligations);
                }
            });
        }
        return obligations.check();
    }

    TypeChecker infer() {
        ZeroAnalysis.check(circuit);
        var theta = JointGroups.infer(circuit, Utils.compilerOf(pack).getIndexer());
        var domains = new ClockDomains(circuit, theta, clocks);
        var timing = new TimingEnvironment(circuit, domains, theta);
        var gamma = new TypeEnvironment(circuit, domains, timing);
        return new TypeChecker(domains, gamma, theta, timing.delta());
    }
}
