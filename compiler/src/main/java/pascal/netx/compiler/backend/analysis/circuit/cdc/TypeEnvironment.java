package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.signal.Wire;

import java.util.Set;

final class TypeEnvironment {
    enum Kind { CLOCK, STABLE_BIT, MAY_GLITCH_BIT }

    private final ClockDomains domains;
    private final TimingEnvironment timing;
    private final CDCSketch.Coverage unstable;

    TypeEnvironment(CDCSketch.Coverage unstable, ClockDomains domains, TimingEnvironment timing) {
        this.domains = domains;
        this.timing = timing;
        this.unstable = unstable;
    }

    static CDCSketch.Coverage unstable(CDCSketch circuit) {
        var gates = circuit.gates().stream().map(CDCSketch.Slice::of).toList();
        return circuit.propagate(gates, CDCSketch.Edge::preservesStability);
    }

    DomainId definition(Wire wire) {
        return domains.definition(wire);
    }

    Set<DomainId> uses(Wire wire) {
        return timing.uses(wire);
    }

    Kind kind(Wire wire) {
        if (domains.isClock(wire)) {
            return Kind.CLOCK;
        }
        return unstable.any(wire) ? Kind.MAY_GLITCH_BIT : Kind.STABLE_BIT;
    }
}
