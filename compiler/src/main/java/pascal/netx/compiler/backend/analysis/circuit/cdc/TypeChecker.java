package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Edge;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.util.Map;
import java.util.function.BiConsumer;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind.CLOCK;
import static pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind.MAY_GLITCH_BIT;
import static pascal.netx.util.lang.BuiltinComponent.*;

record TypeChecker(ClockDomains domains, TypeEnvironment gamma,
                   Map<Wire, JointId> theta, Map<ReadSite, Integer> delta) {

    void check(CDCSketch circuit, BiConsumer<ReadSite, Wire> require) {
        checkClocks(circuit);
        for (var edge : circuit.edges()) {
            checkTypes(edge);
            if (edge.link()) {
                checkLink(edge);
            }
            if (edge.builtin() == SYNC) {
                require.accept(checkSync(edge), edge.from());
            }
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

        assert builtin == SYNC || gamma.definition(input).equals(gamma.definition(output)) : edge;
        assert builtin != NOT || gamma.kind(input) == gamma.kind(output) : edge;
        assert !edge.gate() || gamma.kind(output) == MAY_GLITCH_BIT : edge;
        assert builtin != AS_BIT || gamma.kind(input) == CLOCK : edge;

        if (edge.sequential() && !domains.sampling(edge.clock()).equals(gamma.definition(output))) {
            throw conflict(domains.declaration(edge.clock()), domains.source(output));
        }
        if ((builtin == AS_CLK || builtin == SYNC) && gamma.kind(input) == MAY_GLITCH_BIT) {
            throw error(input, "%s requires stable data at %s which may glitch".formatted(builtin, input));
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

    private ReadSite checkSync(Edge edge) {
        var reader = domains.sampling(edge.clock());
        var key = new ReadSite(theta.get(edge.from()), reader);
        assert gamma.uses(edge.from()).contains(reader) : edge;
        if (delta.get(key) != 0) {
            throw countError(edge, key, 0);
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
