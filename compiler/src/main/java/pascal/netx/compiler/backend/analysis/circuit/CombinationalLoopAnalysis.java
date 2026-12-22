package pascal.netx.compiler.backend.analysis.circuit;

import org.jgrapht.Graph;
import org.jgrapht.alg.cycle.CycleDetector;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.signal.Data;
import pascal.netx.compiler.model.circuit.signal.Signal;
import pascal.netx.compiler.utils.CompileCancellationException;

import java.util.List;

public final class CombinationalLoopAnalysis extends CircuitAnalysis {
    private final AliasAnalysis aliases;
    private final Graph<Data, DefaultEdge> graph = new DefaultDirectedGraph<>(DefaultEdge.class);

    public CombinationalLoopAnalysis(PackageScope pack, AliasAnalysis aliases) {
        super(pack);
        this.aliases = aliases;
    }

    @Override
    public void analyze() {
        pack.forEachSubComponent(this::analyze);
        var detector = new CycleDetector<>(graph);
        if (detector.detectCycles()) {
            Logger.error("Combinational loop detected, involving wires: {}", detector.findCycles());
            throw new CompileCancellationException();
        }
    }

    private void analyze(ComponentScope scope) {
        if (!scope.isBuiltin() || !scope.asBuiltin().isCombinational() || wiring(scope)) {
            return;
        }
        var inputs = collectVertices(scope.getInputs());
        var outputs = collectVertices(scope.getOutputs());
        for (var source : inputs) {
            for (var target : outputs) {
                graph.addEdge(source, target);
            }
        }
    }

    // Alias resolution already identifies the endpoints of wiring primitives.
    private static boolean wiring(ComponentScope scope) {
        return switch (scope.asBuiltin()) {
            case TO, DUP, SPLIT, AS_BIT, AS_CLK -> true;
            case CAST, UCAST -> scope.getInputs().getFirst().getType().equals(scope.getOutputs().getFirst().getType());
            default -> false;
        };
    }

    private List<Data> collectVertices(List<Signal> signals) {
        List<Data> result = signals.stream()
                .map(aliases::repOf)
                .filter(Data.class::isInstance)
                .map(Data.class::cast).toList();
        for (var vertex : result) {
            graph.addVertex(vertex);
        }
        return result;
    }
}
