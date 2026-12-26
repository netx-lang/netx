package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Edge;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.VectorValue;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;
import pascal.netx.util.lang.Identifier;

import java.util.HashMap;
import java.util.Map;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind.CLOCK;
import static pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind.MAY_GLITCH_BIT;
import static pascal.netx.util.lang.BuiltinComponent.*;

record TypeChecker(ClockDomains domains, TypeEnvironment gamma,
                   Map<Wire, JointId> theta, Map<ReadSite, Integer> delta) {

    ProofObligations check(CDCSketch circuit) {
        var obligations = new ProofObligations(circuit, domains, theta);
        var syncStages = new HashMap<ReadSite, Integer>();
        checkClocks(circuit);
        for (var edge : circuit.edges()) {
            checkTypes(edge);
            if (edge.link()) {
                checkLink(edge);
            }
            if (edge.builtin() == SYNC) {
                obligations.add(checkSync(edge, syncStages), edge.from());
            }
        }
        var observation = new Observation(circuit, gamma);
        for (var output : circuit.gates()) {
            checkGate(circuit, output, obligations, observation);
        }
        return obligations;
    }

    private void checkGate(CDCSketch circuit, Wire output, ProofObligations obligations, Observation observation) {
        var local = gamma.definition(output);
        var edges = circuit.drivers(output);
        var gate = edges.getFirst().builtin();
        boolean hasLocal = false;
        boolean hasRemote = false;
        for (var edge : edges) {
            if (circuit.isConstant(edge.from())) {
                continue;
            }
            if (local.equals(gamma.definition(edge.from()))) {
                hasLocal = true;
            } else {
                hasRemote = true;
            }
        }
        if (!hasRemote) {
            return;
        }
        if (!hasLocal) {
            var inputs = edges.stream().filter(edge -> !circuit.isConstant(edge.from()))
                    .map(edge -> gamma.definition(edge.from())).distinct().toList();
            throw error(output, "Conflicting clock domains at %s: no input in %s matches output domain %s"
                    .formatted(gate, inputs, local));
        }
        var diagnostics = new CDCDiagnostics(circuit);
        var inputs = edges.stream().map(edge -> new Obligation.Operand(
                edge.input(), circuit.aliasSource(edge.input()),
                circuit.isConstant(edge.from()) ? local : gamma.definition(edge.from()))).toList();
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            if (local.equals(input.domain())) {
                continue;
            }
            var pin = edges.get(i).from();
            if (gamma.kind(pin) == MAY_GLITCH_BIT) {
                var name = diagnostics.describe(input.source());
                Logger.warn(pin.getSourceLoc(), "Cross-domain {} requires stable data. {} in {} may glitch when read in {}.",
                        gate, name, input.domain(), local);
            }
            obligations.add(new Obligation.Conditional(local, gate, inputs, i, diagnostics, observation.at(output)));
        }
    }

    private void checkClocks(CDCSketch circuit) {
        for (var wire : circuit.wires()) {
            if (!(wire instanceof Clock clock) || clock.getDomain() == DomainId.unresolved()) {
                continue;
            }
            if (!clock.getDomain().equals(domains.sampling(clock))) {
                throw conflict(clock, domains.declaration(clock));
            }
            if (!domains.generated(clock) && !clock.getDomain().equals(gamma.definition(clock))) {
                throw conflict(clock, domains.source(clock));
            }
        }
    }

    private void checkTypes(Edge edge) {
        var input = edge.from();
        var output = edge.to();
        var builtin = edge.builtin();

        if (edge.sequential() && !domains.sampling(edge.clock()).equals(gamma.definition(output))) {
            throw conflict(domains.declaration(edge.clock()), domains.source(output));
        }
        if ((builtin == AS_CLK || builtin == SYNC) && gamma.kind(input) == MAY_GLITCH_BIT) {
            Logger.warn(input.getSourceLoc(), "{} requires stable data at {} which may glitch", builtin, input);
        }
    }

    private void checkLink(Edge edge) {
        if (edge.pass()) {
            assert theta.get(edge.from()).equals(theta.get(edge.to())) : edge;
            return;
        }
        assert gamma.uses(edge.from()).equals(gamma.uses(edge.to())) : edge;
        for (var reader : gamma.uses(edge.from())) {
            var input = new ReadSite(theta.get(edge.from()), reader);
            var output = new ReadSite(theta.get(edge.to()), reader);
            int expected = delta.get(output) + 1;
            if (delta.get(input) != expected) {
                throw countError(edge, input, expected);
            }
        }
    }

    private ReadSite checkSync(Edge edge, Map<ReadSite, Integer> syncStages) {
        var reader = domains.sampling(edge.clock());
        var key = new ReadSite(theta.get(edge.from()), reader);
        assert gamma.uses(edge.from()).contains(reader) : edge;
        if (delta.get(key) != 0) {
            throw countError(edge, key, 0);
        }
        // A source register and a destination synchronization stage use different clocks.
        var attributes = edge.to().getParent().getAttributes();
        int stage = ((VectorValue) attributes.get(Identifier.of(SYNC_STAGE_ATTR))).toInt();
        var expected = syncStages.putIfAbsent(key, stage);
        if (expected != null && stage != expected) {
            throw error(edge.to(), "Inconsistent SYNC stages for joint group %d read in %s: %d, expected %d"
                    .formatted(key.group().value(), reader, stage, expected));
        }
        return key;
    }

    private TypeCheckingException countError(Edge edge, ReadSite key, int expected) {
        return error(edge.from(), "Inconsistent register count for joint group %d read in %s: %d at %s, expected %d on %s to %s"
                .formatted(key.group().value(), key.reader(), delta.get(key), edge.from(), expected, edge.builtin(), edge.to()));
    }

    private static TypeCheckingException conflict(Clock a, Clock b) {
        return error(a, "Conflicting clock domains %s at %s and %s at %s"
                .formatted(a.getDomain(), a, b.getDomain(), b));
    }

    private static TypeCheckingException error(Wire wire, String message) {
        Logger.error(wire.getSourceLoc(), message);
        return new TypeCheckingException(message);
    }

    record ReadSite(JointId group, DomainId reader) {}
}
