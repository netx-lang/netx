package pascal.netx.compiler.backend.analysis.circuit.cdc;

import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.Slice;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Sync;
import pascal.netx.compiler.backend.analysis.circuit.cdc.SourceTracer.Source;
import pascal.netx.compiler.backend.analysis.circuit.cdc.TypeChecker.ReadSite;
import pascal.netx.compiler.io.Logger;
import pascal.netx.compiler.model.circuit.cdc.CDCAssertion;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.cdc.JointId;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.utils.TypeCheckingException;
import pascal.netx.util.lang.SourceLoc;

import java.util.*;
import java.util.stream.Stream;

import static pascal.netx.compiler.backend.analysis.circuit.cdc.CDCSketch.widthOf;

final class ProofObligations implements CDCContract.Bounds {
    private final List<Conditional> conditional = new ArrayList<>();
    private final HoldGuarantees holds;
    private final SourceTracer tracer;
    private final CDCDiagnostics diagnostics;
    private final Map<Wire, JointId> theta;
    private final Map<ReadSite, List<Signal>> required = new LinkedHashMap<>();
    private final Map<Origin, List<List<Source>>> guarantees = new HashMap<>();

    private record Origin(DomainId reader, Source whole) {}

    ProofObligations(CDCSketch circuit, ClockDomains domains, Map<Wire, JointId> theta) {
        this.holds = new HoldGuarantees(circuit);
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

    private static List<Signal> flatten(Collection<? extends Signal> inputs) {
        return inputs.stream().flatMap(signal -> signal instanceof Composition composition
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
        for (var input : flatten(Arrays.asList(inputs))) {
            if (input instanceof Value) {
                continue;
            }
            var group = theta.get(Slice.of(input).wire());
            add(new ReadSite(group, reader), input);
        }
    }

    @Override
    public void guarantee(Signal clock, Signal... inputs) {
        guarantee(reader(clock), flatten(Arrays.asList(inputs)));
    }

    private void guarantee(DomainId reader, List<Signal> inputs) {
        var sources = coordinates(reader, inputs, false);
        for (var origin : origins(reader, sources)) {
            guarantees.computeIfAbsent(origin, _ -> new ArrayList<>()).add(sources);
        }
    }

    void accept(CDCAssertion assertion) {
        switch (assertion) {
            case CDCAssertion.Hamming(var clock, var inputs, var loc) -> {
                if (!tracer.domains().isClock(clock)) {
                    throw error(loc, "hamming! expects a reader clock, got " + clock);
                }
                var words = flatten(inputs);
                words.forEach(input -> checkData(input, loc));
                guarantee(reader(clock), words);
            }
            case CDCAssertion.Hold(var data, var guard, var loc) -> {
                checkData(data, loc);
                if (guard != null) {
                    checkData(guard, loc);
                    if (widthOf(guard) != 1 && widthOf(guard) != widthOf(data)) {
                        throw error(loc, "hold! expects a scalar guard or one guard bit per data bit");
                    }
                }
                holds.add(Slice.of(data), guard == null ? null : Slice.of(guard));
            }
        }
    }

    private void checkData(Signal signal, SourceLoc loc) {
        var wire = signal instanceof Access access ? access.base() : signal;
        if (!(wire instanceof Wire base) || !(base.getType() instanceof BitType(int width))
                || tracer.domains().isClock(base)) {
            throw error(loc, "Expected a data wire or slice in CDC assertion, got " + signal);
        }
        if (signal instanceof Access(_, var selector)
                && (selector.lsb() < 0 || selector.msb() >= width)) {
            throw error(loc, "Invalid access in CDC assertion: " + signal);
        }
    }

    private static TypeCheckingException error(SourceLoc loc, String message) {
        Logger.error(loc, message);
        return new TypeCheckingException(message);
    }

    private static List<Origin> origins(DomainId reader, List<Source> sources) {
        if (sources.size() == 1) {
            return List.of(new Origin(reader, sources.getFirst().whole()));
        }
        return sources.stream().map(source -> new Origin(reader, source.whole())).distinct().toList();
    }

    private static boolean covers(List<Source> bound, List<Source> required) {
        return required.stream().allMatch(part -> bound.stream().anyMatch(source -> source.covers(part)));
    }

    List<Obligation> check() {
        var pending = new LinkedHashMap<DomainId, Set<Sync>>();
        var index = new HashMap<Origin, List<Sync>>();
        required.forEach((site, inputs) -> {
            if (inputs.size() == 1 && widthOf(inputs.getFirst()) == 1) {
                return;
            }
            var sources = coordinates(site.reader(), inputs, true);
            if (sources.isEmpty() || sources.size() == 1 && sources.getFirst().slice().width() == 1) {
                return;
            }
            var keys = origins(site.reader(), sources);
            for (var known : guarantees.getOrDefault(keys.getFirst(), List.of())) {
                if (covers(known, sources)) {
                    return;
                }
            }
            for (var prior : index.getOrDefault(keys.getFirst(), List.of())) {
                if (covers(prior.sources(), sources)) {
                    return;
                }
            }
            var bounds = pending.computeIfAbsent(site.reader(), _ -> new LinkedHashSet<>());
            var bound = new Sync(site.reader(), sources, inputs.getFirst().getSourceLoc(), diagnostics);
            for (var key : keys) {
                var bucket = index.computeIfAbsent(key, _ -> new ArrayList<>());
                bucket.removeIf(prior -> {
                    if (!covers(sources, prior.sources())) {
                        return false;
                    }
                    bounds.remove(prior);
                    return true;
                });
                bucket.add(bound);
            }
            bounds.add(bound);
        });
        return Stream.<Obligation>concat(pending.values().stream().flatMap(Collection::stream),
                conditional.stream().filter(bound -> !holds.covers(bound))).toList();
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
