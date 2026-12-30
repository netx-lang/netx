package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.CircuitAnalysis;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.Utils;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Signal;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

public final class CDCAnalysis extends CircuitAnalysis {
    private final Map<Wire, Clock> clocks;
    final CDCSketch circuit;

    public CDCAnalysis(PackageScope pack, Map<Wire, Clock> clocks, Function<Wire, Signal> sourceOf) {
        super(pack);
        this.clocks = clocks;
        this.circuit = new CDCSketch(pack, sourceOf);
    }

    @Override
    public void analyze() {
        analyze(CDCContract.NONE);
    }

    public void analyze(CDCContract contract) {
        var pending = check(contract);
        for (int i = 0; i < pending.size();) {
            var bound = pending.get(i);
            var group = IndexedHolds.match(pending, i);
            if (group == null) {
                Logger.warn(bound.location(), bound.diagnostic());
                i++;
            } else {
                Logger.warn(bound.location(), group.diagnostic());
                i += group.size();
            }
        }
    }

    List<Obligation> check(CDCContract contract) {
        var obligations = infer().check(circuit);
        // A fact from a child may only become useful when its output is read by a caller.
        pack.forEachSubComponent(component -> {
            if (!component.isBuiltin()) {
                component.getAssertions().forEach(obligations::accept);
                contract.contribute(component, obligations);
            }
        });
        return obligations.check();
    }

    TypeChecker infer() {
        ZeroAnalysis.check(circuit);
        var theta = JointGroups.infer(circuit, Utils.compilerOf(pack).getIndexer());
        var unstable = TypeEnvironment.unstable(circuit);
        var domains = new ClockDomains(circuit, theta, clocks, unstable);
        var timing = new TimingEnvironment(circuit, domains, theta);
        var gamma = new TypeEnvironment(unstable, domains, timing);
        return new TypeChecker(domains, gamma, theta, timing.delta());
    }
}
