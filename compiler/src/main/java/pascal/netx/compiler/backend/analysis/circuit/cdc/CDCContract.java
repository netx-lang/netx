package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.signal.Signal;

@FunctionalInterface
public interface CDCContract {
    CDCContract NONE = (component, bounds) -> {};

    void contribute(ComponentScope component, Bounds bounds);

    interface Bounds {
        void require(Signal clock, Signal... inputs);

        void guarantee(Signal clock, Signal... inputs);
    }
}
