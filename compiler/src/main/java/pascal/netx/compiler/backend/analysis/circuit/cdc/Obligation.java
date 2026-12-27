package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.SourceTracer.Source;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.util.lang.BuiltinComponent;
import pascal.netx.util.lang.SourceLoc;

import java.util.List;
import java.util.StringJoiner;
import java.util.stream.Collectors;

sealed interface Obligation {
    DomainId reader();

    SourceLoc location();

    String diagnostic();

    private static String format(DomainId reader, String body) {
        return "\tCDC check required for domain " + reader + "\n\t" + body.replace("\n", "\n\t");
    }

    record Sync(DomainId reader, List<Source> sources, SourceLoc location,
                CDCDiagnostics diagnostics) implements Obligation {
        @Override
        public String diagnostic() {
            return format(reader, """
                    hamming!(%s, [%s])
                    At each active edge, at most one bit may change across the following wires.
                    - %s""".formatted(reader, sources.stream()
                    .map(diagnostics::assertion)
                    .collect(Collectors.joining(", ")), diagnostics.describe(sources)));
        }
    }

    record Operand(Slice pin, Slice source, DomainId domain) {}

    enum Condition {
        ALL_HIGH("Each data bit must hold if all corresponding local bits were high in the preceding step."),
        ALL_LOW("Each data bit must hold if all corresponding local bits were low in the preceding step."),
        ALWAYS("All data bits must hold at every step."),
        SENSITIVE("""
                Hold the data if changing this input could affect the output.
                Fix local inputs at their preceding values and allow any values for other remote inputs.""");

        private final String message;

        Condition(String message) {
            this.message = message;
        }
    }

    record Conditional(DomainId reader, BuiltinComponent gate, List<Operand> inputs,
                       int index, CDCDiagnostics diagnostics, List<Observation.Literal> guards) implements Obligation {
        @Override
        public SourceLoc location() {
            return inputs.get(index).pin().wire().getSourceLoc();
        }

        Slice data() {
            return inputs.get(index).source();
        }

        Condition condition() {
            return switch (gate) {
                case AND, NAND -> Condition.ALL_HIGH;
                case OR, NOR -> Condition.ALL_LOW;
                case XOR, XNOR, ADD, SUB, EQ, NE -> Condition.ALWAYS;
                default -> Condition.SENSITIVE;
            };
        }

        private String assertion(List<String> localInputs) {
            if (localInputs.size() == 1) {
                return "hold!(%s, %s)".formatted(diagnostics.assertion(data()), localInputs.getFirst());
            }
            return "hold!(%s, [%s])".formatted(diagnostics.assertion(data()),
                    String.join(", ", localInputs));
        }

        @Override
        public String diagnostic() {
            var body = new StringJoiner("\n");
            var localInputs = inputs.stream()
                    .filter(input -> reader.equals(input.domain()))
                    .map(input -> diagnostics.assertion(input.source()))
                    .distinct()
                    .toList();
            if (guards.isEmpty()) {
                body.add(assertion(localInputs));
            }
            describeCheck(body);
            body.add("- Data input %d: %s".formatted(index + 1, diagnostics.describe(data())));
            for (int i = 0; i < inputs.size(); i++) {
                var input = inputs.get(i);
                if (reader.equals(input.domain())) {
                    body.add("- Local input %d: %s".formatted(i + 1, diagnostics.describe(input.source())));
                }
            }
            return format(reader, body.toString());
        }

        String indexedDiagnostic(String indices, int count, String data, String local) {
            var body = new StringJoiner("\n");
            body.add("For each i in %s (%d holds)".formatted(indices, count));
            describeCheck(body);
            body.add("- Data input %d: %s".formatted(index + 1, data));
            body.add("- Local input %d: %s".formatted(2 - index, local));
            return format(reader, body.toString());
        }

        private void describeCheck(StringJoiner body) {
            if (!guards.isEmpty()) {
                body.add("Observation requires " + guards.stream()
                        .map(g -> diagnostics.describe(g.signal()) + (g.high() ? " = 1" : " = 0"))
                        .collect(Collectors.joining(" AND ")) + " in the preceding step.");
                body.add("Only under this condition apply the following check.");
            }
            body.add("Check %s at every global step, including steps between clock edges.".formatted(gate));
            body.add(condition().message);
        }
    }
}
