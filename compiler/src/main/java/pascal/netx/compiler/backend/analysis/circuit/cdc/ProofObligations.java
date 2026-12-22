package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Sync;
import pascal.netx.compiler.backend.analysis.circuit.cdc.SourceTracer.Source;
import pascal.netx.compiler.backend.analysis.circuit.cdc.TypeChecker.ReadSite;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.util.lang.SourceLoc;

import java.util.*;
import java.util.stream.Stream;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.widthOf;

final class ProofObligations implements CDCContract.Bounds {
    private final List<Conditional> conditional = new ArrayList<>();
    private final SourceTracer tracer;
    private final CDCDiagnostics diagnostics;
    private final Map<Wire, JointId> theta;
    private final Map<ReadSite, List<Signal>> required = new LinkedHashMap<>();
    private final Map<DomainId, List<List<Source>>> guarantees = new HashMap<>();

    ProofObligations(CDCSketch circuit, ClockDomains domains, Map<Wire, JointId> theta) {
        this.tracer = new SourceTracer(circuit, domains);
        this.diagnostics = new CDCDiagnostics(circuit);
        this.theta = theta;
    }

    void add(Conditional bound) {
        conditional.add(bound);
    }

    Map<ReadSite, List<Signal>> syncInputs() {
        return Collections.unmodifiableMap(required);
    }

    void add(ReadSite site, Signal input) {
        required.computeIfAbsent(site, _ -> new ArrayList<>()).add(input);
    }

    private static List<Signal> flatten(Signal[] inputs) {
        return Arrays.stream(inputs).flatMap(signal -> signal instanceof Composition composition
                ? composition.flatten().stream() : Stream.of(signal)).toList();
    }

    private DomainId reader(Signal clock) {
        if (!(clock instanceof Wire wire) || !tracer.domains().isClock(wire)) {
            throw new IllegalArgumentException("CDC contract requires a clock");
        }
        return tracer.domains().sampling(wire);
    }

    @Override
    public void require(Signal clock, Signal... inputs) {
        var reader = reader(clock);
        for (var input : flatten(inputs)) {
            if (input instanceof Value) {
                continue;
            }
            var group = theta.get(Slice.of(input).wire());
            add(new ReadSite(group, reader), input);
        }
    }

    @Override
    public void guarantee(Signal clock, Signal... inputs) {
        var reader = reader(clock);
        var sources = coordinates(reader, flatten(inputs), false);
        guarantees.computeIfAbsent(reader, _ -> new ArrayList<>()).add(sources);
    }

    private static boolean covers(List<Source> bound, List<Source> required) {
        return required.stream().allMatch(part -> bound.stream().anyMatch(source -> source.covers(part)));
    }

    List<Obligation> check() {
        var pending = new LinkedHashMap<DomainId, List<Sync>>();
        required.forEach((site, inputs) -> {
            if (inputs.size() == 1 && widthOf(inputs.getFirst()) == 1) {
                return;
            }
            var sources = coordinates(site.reader(), inputs, true);
            if (sources.isEmpty() || sources.size() == 1 && sources.getFirst().slice().width() == 1) {
                return;
            }
            for (var known : guarantees.getOrDefault(site.reader(), List.of())) {
                if (covers(known, sources)) {
                    return;
                }
            }
            var bounds = pending.computeIfAbsent(site.reader(), _ -> new ArrayList<>());
            if (bounds.stream().anyMatch(bound -> covers(bound.sources(), sources))) {
                return;
            }
            bounds.removeIf(bound -> covers(sources, bound.sources()));
            bounds.add(new Sync(site.reader(), sources, inputs.getFirst().getSourceLoc(), diagnostics));
        });
        return Stream.<Obligation>concat(pending.values().stream().flatMap(Collection::stream),
                conditional.stream()).toList();
    }

    private record Read(Slice slice, SourceLoc location) {}

    private List<Source> coordinates(DomainId reader, List<Signal> inputs, boolean checkDuplicates) {
        var reads = new LinkedHashMap<Source, List<Read>>();
        for (var input : inputs) {
            if (input instanceof Value) {
                continue;
            }
            for (var source : tracer.trace(Slice.of(input))) {
                reads.computeIfAbsent(source.whole(), _ -> new ArrayList<>())
                        .add(new Read(source.slice(), input.getSourceLoc()));
            }
        }
        var result = new ArrayList<Source>();
        reads.forEach((source, parts) -> {
            parts.sort(Comparator.comparingInt(read -> read.slice().lo()));
            var previous = parts.getFirst();
            int lo = previous.slice().lo();
            int end = previous.slice().end();
            for (int i = 1; i < parts.size(); i++) {
                var read = parts.get(i);
                var next = read.slice();
                if (checkDuplicates && next.lo() < end) {
                    throw diagnostics.divergence(reader, source.project(next.lo(), 1),
                            previous.location(), read.location());
                }
                if (next.lo() > end) {
                    result.add(source.project(lo, end - lo));
                    lo = next.lo();
                }
                end = Math.max(end, next.end());
                previous = read;
            }
            result.add(source.project(lo, end - lo));
        });
        return List.copyOf(result);
    }
}
