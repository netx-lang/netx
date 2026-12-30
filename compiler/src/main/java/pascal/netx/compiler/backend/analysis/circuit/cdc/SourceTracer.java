package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Edge;
import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.model.circuit.signal.BooleanValue;
import pascal.netx.compiler.model.circuit.signal.Clock;
import pascal.netx.compiler.model.circuit.signal.VectorValue;
import pascal.netx.util.lang.Identifier;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static pascal.netx.util.lang.BuiltinComponent.*;

record SourceTracer(CDCSketch circuit, ClockDomains domains) {
    record Reset(Slice signal, boolean high, boolean value) {}

    record Stage(Clock clock, boolean rising, @Nullable Reset reset) {}

    record Source(Slice slice, List<Stage> stages) {
        Source whole() {
            return slice.whole() ? this : new Source(Slice.of(slice.wire()), stages);
        }

        Source project(int lo, int width) {
            return new Source(new Slice(slice.wire(), lo, width), stages);
        }

        boolean covers(Source other) {
            return slice.wire().equals(other.slice.wire()) && stages.equals(other.stages)
                    && slice.lo() <= other.slice.lo() && slice.end() >= other.slice.end();
        }
    }

    private record Path(Slice input, Stage stage, @Nullable Path previous) {
        boolean contains(Slice slice) {
            for (var path = this; path != null; path = path.previous) {
                if (path.input.equals(slice)) {
                    return true;
                }
            }
            return false;
        }
    }

    private record Step(Slice slice, @Nullable Path path) {
        Source source() {
            if (path == null) {
                return new Source(slice, List.of());
            }
            var stages = new ArrayList<Stage>();
            for (var p = path; p != null; p = p.previous()) {
                stages.add(p.stage());
            }
            return new Source(slice, List.copyOf(stages.reversed()));
        }
    }

    List<Source> trace(Slice input) {
        var result = new ArrayList<Source>();
        var queue = new ArrayDeque<Step>();
        queue.add(new Step(input, null));
        while (!queue.isEmpty()) {
            var current = queue.remove();
            var slice = current.slice();
            var drivers = circuit.drivers(slice.wire());
            var constants = circuit.constants(slice.wire());
            boolean hasLink = false;
            for (var edge : drivers) {
                if (!edge.link()) {
                    continue;
                }
                hasLink = true;
                var part = edge.output().intersect(slice);
                if (part == null) {
                    continue;
                }
                var upstream = edge.inputFor(part);
                if (edge.register()) {
                    if (current.path() != null && current.path().contains(upstream)) {
                        result.add(current.source());
                    } else {
                        traceRegister(current.path(), edge, upstream, queue);
                    }
                } else {
                    var next = new Step(upstream, current.path());
                    queue.add(next);
                    if (edge.input().width() == 1 && part.width() > 1) {
                        queue.add(next);
                    }
                }
            }
            if (constants.isEmpty() && !hasLink) {
                result.add(current.source());
            } else if (current.path() != null && !constants.isEmpty()) {
                var source = current.source();
                for (var literal : constants) {
                    traceConstant(source, literal, result);
                }
            }
        }
        return result;
    }

    private void traceRegister(@Nullable Path path, Edge edge, Slice input, Queue<Step> queue) {
        var component = edge.to().getParent();
        var attributes = component.getAttributes();
        var clock = domains.declaration(edge.clock());
        boolean rising = ((BooleanValue) attributes.get(Identifier.of(REG_CLK_EDGE_ATTR))).value();
        if (edge.builtin() == REGISTER) {
            queue.add(new Step(input, new Path(input, new Stage(clock, rising, null), path)));
            return;
        }

        var signal = circuit.aliases.sourceOf(Slice.of(component.getInputs().get(1)));
        boolean high = ((BooleanValue) attributes.get(Identifier.of(REG_RST_EDGE_ATTR))).value();
        var value = ((VectorValue) attributes.get(Identifier.of(REG_RST_VALUE_ATTR))).value().asUnsignedBI();
        for (int lo = input.lo(); lo < input.end(); ) {
            boolean bit = value.testBit(lo);
            int end = lo + 1;
            while (end < input.end() && value.testBit(end) == bit) {
                end++;
            }
            var stage = new Stage(clock, rising, new Reset(signal, high, bit));
            queue.add(new Step(new Slice(input.wire(), lo, end - lo), new Path(input, stage, path)));
            lo = end;
        }
    }

    private static void traceConstant(Source source, CDCSketch.Constant literal, List<Source> result) {
        var part = literal.output().intersect(source.slice());
        if (part == null) {
            return;
        }
        if (source.stages().stream().anyMatch(stage -> stage.reset() != null && stage.reset().value())) {
            result.add(source.project(part.lo(), part.width()));
            return;
        }
        if (literal.value().isZero()) {
            return;
        }
        int offset = literal.output().lo();
        int i = part.lo();
        while (i < part.end()) {
            if (!literal.value().get(i - offset)) {
                i++;
                continue;
            }
            int start = i++;
            while (i < part.end() && literal.value().get(i - offset)) {
                i++;
            }
            result.add(source.project(start, i - start));
        }
    }
}
