package pascal.netx.compiler.model.circuit.cdc;

import pascal.netx.compiler.model.circuit.Entity;
import pascal.netx.compiler.model.circuit.signal.Data;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.util.lang.SourceLoc;

import javax.annotation.Nullable;
import java.util.List;

public sealed interface CDCAssertion extends Entity {
    SourceLoc location();

    record Hamming(Wire clock, List<Data> inputs, SourceLoc location) implements CDCAssertion {}

    record Hold(Data data, @Nullable Data guard, SourceLoc location) implements CDCAssertion {}
}
