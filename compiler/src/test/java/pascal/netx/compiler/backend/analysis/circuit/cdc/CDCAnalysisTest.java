package pascal.netx.compiler.backend.analysis.circuit.cdc;

import org.antlr.v4.runtime.CharStreams;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pascal.netx.compiler.NXCompiler;
import pascal.netx.compiler.backend.analysis.circuit.*;
import pascal.netx.compiler.backend.analysis.circuit.cdc.TypeEnvironment.Kind;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NXBuilder;
import pascal.netx.compiler.io.NXParser;
import pascal.netx.compiler.io.PackageManager;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.compiler.model.circuit.signal.Signal;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.compiler.utils.TypeCheckingException;
import pascal.netx.util.lang.Identifier;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static pascal.netx.util.lang.BuiltinComponent.SYNC;

class CDCAnalysisTest {
    private static final DomainId A = DomainId.named(Identifier.of("cdc"), "A");
    private static final DomainId B = DomainId.named(Identifier.of("cdc"), "B");
    private static final DomainId C = DomainId.named(Identifier.of("cdc"), "C");

    static String warnings(Runnable action) {
        var log = (Logger) LogManager.getLogger(pascal.netx.compiler.io.Logger.class);
        var output = new StringBuilder();
        var appender = new AbstractAppender("cdc-warnings", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN) {
                    output.append(event.getMessage().getFormattedMessage());
                }
            }
        };
        var level = log.getLevel();
        appender.start();
        log.addAppender(appender);
        log.setLevel(Level.WARN);
        try {
            action.run();
            return output.toString();
        } finally {
            log.setLevel(level);
            log.removeAppender(appender);
            appender.stop();
        }
    }

    private static void checkGlitch(String code, boolean expected) {
        var output = warnings(() -> compiler(code).compile());
        assertEquals(expected, output.contains("may glitch"), output);
    }

    private static NXCompiler compiler(String code) {
        return NXBuilder.from(Configuration.asDefault()).load("application cdc;\n" + code);
    }

    private record Result(CDCSketch circuit, TypeChecker types, Map<TypeChecker.ReadSite, List<Signal>> obligations) {}

    private static Result infer(String code) {
        return infer(compiler(code));
    }

    static CDCAnalysis analysis(NXCompiler compiler) {
        var pack = compiler.elaborate().getTop();
        new MetaElimination(pack).analyze();
        new CompositionBlaster(pack).analyze();
        var clocks = new ClockTypeChecker(pack).check();
        new WireTypeInference(pack).analyze();
        new AccessChecker(pack).analyze();
        new IOAnalysis(pack).analyze();
        var aliases = new AliasAnalysis(pack);
        aliases.analyze();
        new CombinationalLoopAnalysis(pack, aliases).analyze();
        aliases.rewriteConstantShift();
        return new CDCAnalysis(pack, clocks, aliases::sourceOf);
    }

    private static Result infer(NXCompiler compiler) {
        var analysis = analysis(compiler);
        var circuit = analysis.circuit;
        var checker = analysis.infer();
        return new Result(circuit, checker, checker.check(circuit).syncInputs());
    }

    private static Wire wire(Result result, String name) {
        var matches = result.circuit().wires().stream()
                .filter(w -> w.getIdentifier().name().equals(name)).toList();
        assertEquals(1, matches.size(), name);
        return matches.getFirst();
    }

    private static TypeChecker.ReadSite read(Result result, String name, DomainId reader) {
        return new TypeChecker.ReadSite(result.types().theta().get(wire(result, name)), reader);
    }

    @Test
    void testDomainIntersectionAcrossGlitchEdges() {
        var code = """
                component top : [a, b, c, x, y, z] -> q {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    wire x, y, z, q of bit(1);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [b, y];
                    auto w <> REGISTER(true) <> [c, z];
                    auto left <> AND <> [u, v];
                    auto right <> OR <> [w, v];
                    q <> AND <> [NOT <> left, right];
                }
                """;
        for (var source : List.of(code, code.replace("NOT <> left, right", "right, NOT <> left"))) {
            var result = infer(source);
            for (var name : List.of("left", "right", "q")) {
                assertEquals(B, result.types().gamma().definition(wire(result, name)));
            }
            checkGlitch(source, false);
        }
    }

    @Test
    void testDisjointUnstableInputs() {
        var code = """
                component top : [a, b, x, y, z, w] -> q {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, z, w, q of bit(1);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [a, y];
                    auto r <> REGISTER(true) <> [b, z];
                    auto s <> REGISTER(true) <> [b, w];
                    auto take <> AND <> [u, v];
                    auto valid <> OR <> [r, s];
                    q <> AND <> [take, valid];
                }
                """;
        var error = assertThrows(TypeCheckingException.class, () -> infer(code));
        assertTrue(error.getMessage().contains("may glitch"), error.getMessage());
        assertTrue(error.getMessage().contains("cdc::A") && error.getMessage().contains("cdc::B"));
    }

    @Test
    void testSingleClockInputDefaults() {
        var result = infer("""
                component top : [clk, x, y, z] -> [p, q] {
                    wire clk of clock(A);
                    wire x, y, z, p, q of bit(1);
                    p <> REGISTER(true) <> [clk, z];
                    q <> AND <> [x, y];
                }
                """);
        for (var name : List.of("x", "y", "q")) {
            assertEquals(A, result.types().gamma().definition(wire(result, name)));
        }
    }

    @Test
    void testBacktrackSharedInputs() {
        var code = """
                component top : [a, b, x, y, z] -> [p, q, r, s] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, z, p, q, r, s of bit(1);
                    p <> REGISTER(true) <> [b, AND <> [x, y]];
                    q <> REGISTER(true) <> [a, AND <> [x, y]];
                    r <> REGISTER(true) <> [a, AND <> [x, z]];
                    s <> REGISTER(true) <> [b, AND <> [y, z]];
                }
                """;
        for (var source : List.of(code, code.replace("[x, y]", "[y, x]"))) {
            var result = infer(source);
            assertEquals(A, result.types().gamma().definition(wire(result, "x")));
            assertEquals(B, result.types().gamma().definition(wire(result, "y")));
        }
    }

    @Test
    void testUnsatisfiableDomainTriangle() {
        var code = """
                component top : [a, b, x, y, z] -> [p, q, r, s, u, v] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, z, p, q, r, s, u, v of bit(1);
                    p <> REGISTER(true) <> [a, AND <> [x, y]];
                    q <> REGISTER(true) <> [b, AND <> [x, y]];
                    r <> REGISTER(true) <> [a, AND <> [y, z]];
                    s <> REGISTER(true) <> [b, AND <> [y, z]];
                    u <> REGISTER(true) <> [a, AND <> [x, z]];
                    v <> REGISTER(true) <> [b, AND <> [x, z]];
                }
                """;
        var error = assertThrows(TypeCheckingException.class, () -> infer(code));
        assertTrue(error.getMessage().contains("Conflicting clock domains"));
    }

    @Test
    void testUnstableFanoutToDisjointReaders() {
        var code = """
                component top : [a, b, x, y] -> [r, s] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, r, s of bit(1);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [b, y];
                    auto p <> AND <> [u, v];
                    r <> REGISTER(true) <> [b, OR <> [v, p]];
                    s <> REGISTER(true) <> [a, OR <> [u, p]];
                }
                """;
        var error = assertThrows(TypeCheckingException.class, () -> infer(code));
        assertTrue(error.getMessage().contains("may glitch"), error.getMessage());
    }

    @Test
    void testUnstableInputWithLocalAlternative() {
        var code = """
                component Test : [a, b, x, y, z] -> q {
                    wire a of clock(A);
                    wire b of clock(B);
                    wire x, y, z, q of bit(1);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [a, y];
                    auto w <> REGISTER(true) <> [%s, z];
                    auto p <> AND <> [u, v];
                    q <> REGISTER(true) <> [b, OR <> [p, w]];
                }
                """;
        var valid = code.formatted("b");
        var result = infer(valid);
        assertEquals(A, result.types().gamma().definition(wire(result, "p")));
        assertEquals(B, result.types().gamma().definition(wire(result, "q")));
        var log = warnings(() -> compiler(valid).compile());
        assertTrue(log.contains("Cross-domain OR"), log);
        assertTrue(log.contains("may glitch"), log);
        assertTrue(log.contains("CDC check required"), log);

        var error = assertThrows(TypeCheckingException.class, () -> infer(code.formatted("a")));
        assertTrue(error.getMessage().contains("Conflicting clock domains"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"REGISTER(true) <> [b, r]", "ASYNC_REGISTER(true, true, 0) <> [b, rst, r]"})
    void testMissingSync(String register) {
        var code = """
                component top : [a, b, rst, x] -> y {
                    wire a of clock(A);
                    wire b of clock(B);
                    wire rst, x, y of bit(1);
                    auto r <> REGISTER(true) <> [a, x];
                    y <> %s;
                }
                """.formatted(register);
        var error = assertThrows(TypeCheckingException.class, () -> compiler(code).compile());
        assertTrue(error.getMessage().contains("Conflicting clock domains"));
        assertTrue(error.getMessage().contains("cdc::A"));
        assertTrue(error.getMessage().contains("cdc::B"));
        assertTrue(error.getMessage().contains("test.nx:3:"));
        assertTrue(error.getMessage().contains("test.nx:4:"));
        compiler(code.replace(", r]", ", SYNC <> [b, r]]")).compile();
    }

    @Test
    void testGlitch() {
        var code = """
                component top : [a, b, x, y] -> z {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, z of bit(1);
                    auto r <> REGISTER(true) <> [a, x];
                    auto s <> REGISTER(true) <> [a, y];
                    auto g <> AND <> [r, s];
                    z <> SYNC <> [b, g];
                }
                """;
        var output = warnings(() -> compiler(code).compile());
        assertTrue(output.contains("SYNC requires stable data"), output);
        checkGlitch(code.replace("[b, g]", "[b, NOT <> g]"), true);
        checkGlitch(code.replace("[b, g]", "[b, REGISTER(true) <> [a, g]]"), false);
    }

    @Test
    void testGlitchProjection() {
        var code = """
                component top : [a, b, x, y, z] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, z, p of bit(1); wire q of bit(2);
                    auto r <> REGISTER(true) <> [a, x];
                    q <> CONCAT <> [r, AND <> [y, z]];
                    auto copy <> TO <> q;
                    p <> SYNC <> [b, %s];
                }
                """;
        checkGlitch(code.formatted("copy[1]"), false);
        checkGlitch(code.formatted("copy[0]"), true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SHL", "LSHR", "ASHR"})
    void testShift(String op) {
        var code = """
                component top : [a, b, x] -> y {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y of bit(4);
                    auto r <> REGISTER(true) <> [a, x];
                    auto amount <> %s;
                    y <> SYNC <> [b, %s <> [r, amount]];
                }
                """;
        for (var amount : List.of("3'd1", "CAST(3) <> 3'd1")) {
            var result = infer(code.formatted(amount, op));
            assertEquals(Set.of(B), result.types().gamma().uses(wire(result, "r")));
        }
        checkGlitch(code.formatted("r[1:0]", op), true);
    }

    @Test
    void testShiftProjection() {
        var code = """
                component top : [clk, x, y] -> z {
                    wire clk of clock; wire x, y, z of bit(1);
                    auto g <> AND <> [x, y];
                    wire data of bit(4);
                    data <> CONCAT <> [g, x, y, g];
                    wire shifted of bit(4);
                    shifted <> %s <> [data, %s];
                    z <> SYNC <> [clk, shifted[%d]];
                }
                """;
        checkGlitch(code.formatted("SHL", 1, 0), false);
        checkGlitch(code.formatted("LSHR", 1, 3), false);
        checkGlitch(code.formatted("LSHR", 1, 0), false);
        checkGlitch(code.formatted("SHL", "40'h100000000", 3), false);
        for (var input : List.of(code.formatted("SHL", 1, 1), code.formatted("LSHR", 1, 2),
                code.formatted("ASHR", 1, 3), code.formatted("ASHR", 4, 0), code.formatted("LSHR", 0, 0))) {
            checkGlitch(input, true);
        }
    }

    @Test
    void testPartialFeedback() {
        var code = """
                component top : [a, x] -> q {
                    wire a of clock(A); wire x of bit(1); wire q of bit(2);
                    q[0] <> REGISTER(true) <> [a, q[%d]];
                    q[1] <> x;
                }
                """;
        var error = assertThrows(TypeCheckingException.class, () -> compiler(code.formatted(0)).compile());
        assertTrue(error.getMessage().contains("closed feedback loop"));
        assertTrue(error.getMessage().contains("q[0]"));
        compiler(code.formatted(1)).compile();
    }

    @Test
    void testPackedFeedback() {
        var error = assertThrows(TypeCheckingException.class, () -> compiler("""
                component top : [a, x] -> q {
                    wire a of clock(A); wire x, r of bit(1); wire q of bit(2);
                    r <> REGISTER(true) <> [a, r];
                    q <> CONCAT <> [x, r];
                }
                """).compile());
        assertTrue(error.getMessage().contains("closed feedback loop"));
    }

    @Test
    void testDivergence() {
        var code = """
                component top : [a, b, x] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, p, q of bit(1);
                    auto r <> REGISTER(true) <> [a, x];
                    %s
                }
                component cross : [clk, i] -> o {
                    wire clk of clock(B); wire i, o of bit(1);
                    o <> SYNC <> [clk, i];
                }
                """;
        var split = code.formatted("p <> cross <> [b, r]; q <> cross <> [b, TO <> r];");
        var error = assertThrows(TypeCheckingException.class, () -> compiler(split).compile());
        assertTrue(error.getMessage().contains("divergence in cdc::B: x (registered on posedge a)"), error.getMessage());
        compiler(code.formatted("[p, q] <> DUP(2) <> cross <> [b, r];")).compile();
    }

    @Test
    void testNestedSync() {
        var code = """
                component top : [a, b, din] -> dout {
                    wire a of clock(A); wire b of clock(B);
                    wire din, dout of bit(4);
                    auto copy <> din;
                    auto q <> stage <> [a, copy];
                    dout <> SYNC <> [b, q];
                }
                component stage : [clk, data] -> y {
                    wire clk of clock(A); wire data, y of bit(4);
                    y <> REGISTER(true) <> [clk, data];
                }
                """;
        var nxon = compiler(code).compileAndDump();
        assertFalse(nxon.has("cdc"));
        assertTrue(nxon.findValuesAsText("domain").isEmpty());
        assertTrue(nxon.findValuesAsText("id").contains("SYNC"));
        var result = infer(code);
        for (var name : List.of("din", "copy", "data", "q", "y")) {
            var wire = wire(result, name);
            assertEquals(A, result.types().gamma().definition(wire));
            assertEquals(Set.of(B), result.types().gamma().uses(wire));
        }
        assertEquals(read(result, "copy", B), read(result, "din", B));
        assertEquals(1, result.types().delta().get(read(result, "din", B)));
        assertEquals(0, result.types().delta().get(read(result, "q", B)));
        assertEquals(2, result.types().delta().size());
        var stages = result.circuit().edges().stream().filter(CDCSketch.Edge::sequential).toList();
        assertEquals(2, stages.size());
        for (var stage : stages) {
            assertEquals(stage.builtin() == SYNC ? B : A, result.types().domains().sampling(stage.clock()));
        }
        var output = wire(result, "dout");
        assertEquals(Kind.STABLE_BIT, result.types().gamma().kind(output));
        assertEquals(B, result.types().gamma().definition(output));
        assertTrue(result.types().gamma().uses(output).isEmpty());
        var bound = result.obligations().get(read(result, "q", B));
        assertEquals(1, bound.size());
        assertEquals(BitType.of(4), bound.getFirst().getType());
        assertNotEquals(read(result, "q", B), read(result, "dout", B));
    }

    @Test
    void testParallelBanks() {
        var result = infer("""
                component top : [a, b, c, x, y] -> [p, q, r] {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    joint { wire x, y of bit(1); }
                    wire p, q, r of bit(1);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [a, y];
                    p <> SYNC <> [b, u];
                    q <> SYNC <> [b, v];
                    r <> SYNC(3) <> [c, v];
                }
                """);
        assertEquals(read(result, "u", B), read(result, "v", B));
        assertEquals(Set.of(B, C), result.types().gamma().uses(wire(result, "y")));
        assertEquals(Set.of(B), result.types().gamma().uses(wire(result, "x")));
        assertEquals(2, result.obligations().size());
        assertEquals(2, result.obligations().get(read(result, "u", B)).size());
        assertEquals(1, result.obligations().get(read(result, "v", C)).size());
        assertEquals(1, result.types().delta().get(read(result, "y", C)));
        assertEquals(0, result.types().delta().get(read(result, "v", C)));
        assertEquals(1, result.types().delta().get(read(result, "x", B)));
    }

    @Test
    void testReaderDepths() {
        var result = infer("""
                component top : [a, b, c, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    joint { wire x, y of bit(1); }
                    wire p, q of bit(1);
                    p <> SYNC <> [b, x];
                    q <> SYNC <> [c, REGISTER(true) <> [a, REGISTER(true) <> [a, y]]];
                }
                """);
        assertEquals(0, result.types().delta().get(read(result, "x", B)));
        assertEquals(2, result.types().delta().get(read(result, "x", C)));
    }

    @Test
    void testAsyncReset() {
        var result = infer("""
                component top : [a, b, rst, x] -> y {
                    wire a of clock(A); wire b of clock(B);
                    wire rst, x, y of bit(1);
                    auto q <> ASYNC_REGISTER(true, true, 0) <> [a, rst, x];
                    y <> SYNC <> [b, q];
                }
                """);
        assertEquals(1, result.types().delta().get(read(result, "x", B)));
        assertEquals(0, result.types().delta().get(read(result, "q", B)));
        var reset = wire(result, "rst");
        assertEquals(DomainId.global(), result.types().gamma().definition(reset));
        assertTrue(result.types().gamma().uses(reset).isEmpty());
    }

    @Test
    void testAsyncResetAlsoUsedAsData() {
        var code = """
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, p, q of bit(1);
                    auto rst <> REGISTER(true) <> [a, x];
                    p <> ASYNC_REGISTER(true, true, 0) <> [b, rst, y];
                    q <> REGISTER(true) <> [a, rst];
                }
                """;
        var result = infer(code);
        assertEquals(A, result.types().gamma().definition(wire(result, "rst")));
        assertEquals(B, result.types().gamma().definition(wire(result, "p")));
        assertThrows(TypeCheckingException.class, () -> infer(code.replace("[a, rst]", "[b, rst]")));
    }

    @Test
    void testResetOnlyGateAndSharedFanout() {
        var code = """
                component top : [a, b, x, y, d] -> q {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, d, q, rst of bit(1);
                    auto soft <> REGISTER(true) <> [a, x];
                    auto hard <> REGISTER(true) <> [b, y];
                    rst <> OR <> [soft, hard];
                    q <> ASYNC_REGISTER(true, true, 0) <> [b, rst, d];
                }
                """;
        assertEquals("", warnings(() -> compiler(code).compile()));
        var shared = code.replace("[b, rst, d]", "[b, rst, AND <> [rst, d]]");
        assertTrue(warnings(() -> compiler(shared).compile()).contains("CDC check required"));
        var exposed = code.replace("-> q", "-> [q, rst]");
        assertTrue(warnings(() -> compiler(exposed).compile()).contains("CDC check required"));
    }

    @Test
    void testJointDomains() {
        assertThrows(TypeCheckingException.class, () -> infer("""
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    joint { wire x, y of bit(1); }
                    wire p, q of bit(1);
                    p <> REGISTER(true) <> [a, x];
                    q <> REGISTER(true) <> [b, y];
                }
                """));
    }

    @Test
    void testClockGlitch() {
        var output = warnings(() -> infer("""
                component top : [clk, x, y] -> slow {
                    wire clk of clock(A); wire slow of clock(B);
                    wire x, y of bit(1);
                    auto r <> REGISTER(true) <> [clk, x];
                    slow <> AS_CLK <> OR <> [r, y];
                }
                """));
        assertTrue(output.contains("AS_CLK requires stable data"), output);
    }

    @Test
    void testRegisteredGlitch() {
        var result = infer("""
                component top : [clk, a, b] -> y {
                    wire clk of clock; wire a, b, y of bit(1);
                    auto z <> AND <> [a, b];
                    auto r <> REGISTER(true) <> [clk, z];
                    auto n <> NOT <> r;
                    y <> SYNC <> [clk, AS_BIT <> AS_CLK <> n];
                }
                """);
        assertEquals(Kind.MAY_GLITCH_BIT, result.types().gamma().kind(wire(result, "z")));
        assertEquals(Kind.STABLE_BIT, result.types().gamma().kind(wire(result, "r")));
        assertTrue(result.types().gamma().uses(wire(result, "r")).isEmpty());
        assertEquals(Set.of(DomainId.global()), result.types().gamma().uses(wire(result, "n")));
        assertEquals(1, result.types().delta().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "true", "2, 3", "depth=3"})
    void testInvalidSyncStage(String stage) {
        var design = compiler("""
                component top : [clk, x] -> y {
                    wire clk of clock(B);
                    wire x, y of bit(1);
                    y <> SYNC(%s) <> [clk, x];
                }
                """.formatted(stage));
        assertThrows(CompileCancellationException.class, design::compile);
    }

    @Test
    void testSyncStageSkew() {
        var code = """
                component top : [clk, x, y] -> [p, q] {
                    wire clk of clock(B);
                    joint { wire x, y of bit(1); }
                    wire p, q of bit(1);
                    p <> SYNC(3) <> [clk, x];
                    q <> %s <> [clk, y];
                }
                """;
        var result = infer(code.formatted("SYNC(stage=1+2)"));
        assertEquals(2, result.obligations().get(read(result, "x", B)).size());
        var error = assertThrows(TypeCheckingException.class, () -> infer(code.formatted("SYNC")));
        assertTrue(error.getMessage().contains("Inconsistent SYNC stages"), error.getMessage());
    }

    @Test
    void testIndependentSlices() {
        var result = infer("""
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y, p, q of bit(1);
                    auto packed <> CONCAT <> [x, y];
                    auto copy <> TO <> packed;
                    p <> SYNC <> [b, copy[1]];
                    q <> REGISTER(true) <> [a, y];
                }
                """);
        assertEquals(Set.of(B), result.types().gamma().uses(wire(result, "x")));
        assertTrue(result.types().gamma().uses(wire(result, "y")).isEmpty());
        assertEquals(0, result.types().delta().get(read(result, "x", B)));
    }

    @Test
    void testPackedSkew() {
        var ex = assertThrows(TypeCheckingException.class, () -> infer("""
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    joint { wire x, y of bit(1); }
                    wire p, q of bit(1);
                    auto packed <> CONCAT <> [x, y];
                    p <> SYNC <> [b, packed[1]];
                    q <> SYNC <> [b, REGISTER(true) <> [a, packed[0]]];
                }
                """));
        assertTrue(ex.getMessage().contains("register count"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "REGISTER(true) <> [a, x]",
            "REGISTER(true) <> [a, SYNC <> [a, x]]"
    })
    void testClosedFeedback(String driver) {
        var compiler = compiler("""
                component top : [a] -> x {
                    wire a of clock(A);
                    wire x of bit(1);
                    x <> %s;
                }
                """.formatted(driver));
        var error = assertThrows(TypeCheckingException.class, compiler::compile);
        assertTrue(error.getMessage().contains("closed feedback loop"));
        assertTrue(error.getMessage().contains("'x'"));
    }

    @Test
    void testClockForwarding() {
        var result = infer("""
                component top : [a, b, d] -> [x, y] {
                    wire a of clock; wire b of clock(); wire d, x, y of bit(1);
                    auto f <> TO <> b;
                    x <> REGISTER(true) <> [a, d];
                    y <> REGISTER(true) <> [f, d];
                }
                """);
        for (var name : List.of("a", "b", "f")) {
            var wire = wire(result, name);
            assertSame(DomainId.global(), result.types().gamma().definition(wire));
            assertEquals(Kind.CLOCK, result.types().gamma().kind(wire));
        }
        assertTrue(result.obligations().isEmpty());
        assertTrue(result.types().delta().isEmpty());
    }

    private static NXCompiler imported(String clock) {
        var manager = PackageManager.ofEmpty();
        manager.addPackage(new NXParser(CharStreams.fromString("""
                application app;
                import lib.stage;
                component top : [clk, d] -> q {
                    wire clk of %s; wire d, q of bit(1);
                    q <> stage <> [clk, d];
                }
                """.formatted(clock)), "app.nx").parse());
        manager.addPackage(new NXParser(CharStreams.fromString("""
                library lib;
                component stage : [clk, i] -> o {
                    wire clk of %s; wire i, o of bit(1);
                    o <> REGISTER(true) <> [clk, i];
                }
                """.formatted(clock)), "lib.nx").parse());
        return new NXCompiler(Configuration.asDefault(), manager);
    }

    @Test
    void testPackageClocks() {
        var result = infer(imported("clock()"));
        var stage = result.circuit().edges().stream().filter(CDCSketch.Edge::sequential).findFirst().orElseThrow();
        assertSame(DomainId.global(), result.types().domains().sampling(stage.clock()));
        var ex = assertThrows(TypeCheckingException.class, () -> imported("clock(A)").compile());
        assertTrue(ex.getMessage().contains("app::A"));
        assertTrue(ex.getMessage().contains("lib::A"));
    }

    @Test
    void testClocklessJoint() {
        var result = infer("""
                component top : [x, y] -> q {
                    joint { wire x, y of bit(1); }
                    wire q of bit(1);
                    q <> NOT <> AND <> [x, y];
                }
                """);
        var groups = result.types().theta();
        var group = groups.get(wire(result, "x"));
        assertNotNull(group);
        assertEquals(group, groups.get(wire(result, "y")));
        assertSame(DomainId.global(), result.types().gamma().definition(wire(result, "q")));
    }

    @Test
    void testJointSelectors() {
        var result = infer("""
                interface Payload : [v, data] { wire v of bit(1); wire data of bit(4); }
                component top : [clk, x, pkt] -> [p, q] {
                    wire clk of clock(B);
                    joint { wire x[2] of bit(1); if true then { bundle pkt of Payload; } }
                    wire p, q of bit(1);
                    p <> SYNC <> [clk, x[0]];
                    q <> SYNC <> [clk, pkt.data[2]];
                }
                """);
        var bank = read(result, "x[0]", B);
        for (var name : List.of("x[1]", "pkt.v", "pkt.data")) {
            assertEquals(bank, read(result, name, B));
        }
        assertEquals(2, result.obligations().get(bank).size());
    }

    @Test
    void testGeneratedClock() {
        var code = """
                component top : [clk, x, d] -> [q, level] {
                    wire clk of clock(A); wire slow of clock(B);
                    wire x, d, q, level of bit(1);
                    slow <> AS_CLK <> REGISTER(true) <> [clk, x];
                    auto forwarded <> TO <> slow;
                    q <> REGISTER(true) <> [forwarded, d];
                    level <> AS_BIT <> forwarded;
                }
                """;
        var result = infer(code);
        for (var name : List.of("slow", "forwarded")) {
            var clock = wire(result, name);
            assertEquals(A, result.types().gamma().definition(clock));
            assertEquals(B, result.types().domains().sampling(clock));
        }
        assertEquals(A, result.types().gamma().definition(wire(result, "level")));
        assertEquals(B, result.types().gamma().definition(wire(result, "q")));
        var crossing = code.replace("[forwarded, d]", "[forwarded, level]");
        assertThrows(TypeCheckingException.class, () -> infer(crossing));
        var implicit = infer(crossing.replace("clock(A)", "clock").replace("clock(B)", "clock()"));
        assertSame(DomainId.global(), implicit.types().domains().sampling(wire(implicit, "slow")));
        assertSame(DomainId.global(), implicit.types().gamma().definition(wire(implicit, "q")));
    }

    @Test
    void testImplicitClock() {
        var result = infer("""
                component top : [clk, x, y] -> q {
                    wire clk of clock(A);
                    wire x, y, q of bit(1);
                    auto slow <> AS_CLK <> REGISTER(true) <> [clk, x];
                    q <> SYNC <> [slow, y];
                }
                """);
        assertEquals(A, result.types().domains().sampling(wire(result, "slow")));
        assertEquals(A, result.types().gamma().definition(wire(result, "q")));
        assertEquals(Set.of(A), result.types().gamma().uses(wire(result, "y")));
    }

    @Test
    void testClockAliases() {
        var code = """
                component top : x -> forwarded {
                    wire x of bit(1);
                    wire slow of clock(B);
                    wire forwarded of clock(%s);
                    slow <> AS_CLK <> x;
                    forwarded <> slow;
                }
                """;
        var result = infer(code.formatted("B"));
        assertEquals(B, result.types().gamma().definition(wire(result, "x")));
        assertEquals(B, result.types().domains().sampling(wire(result, "forwarded")));
        var ex = assertThrows(TypeCheckingException.class, () -> infer(code.formatted("C")));
        assertTrue(ex.getMessage().contains("cdc::B"));
        assertTrue(ex.getMessage().contains("cdc::C"));
    }

    @Test
    void testJointFeedback() {
        var error = assertThrows(TypeCheckingException.class, () -> infer("""
                component top : [clk, target, x] -> [a, b] {
                    wire clk of clock(A); wire target of clock(B);
                    joint { wire z, x of bit(1); }
                    wire a, b of bit(1);
                    z <> REGISTER(true) <> [clk, z];
                    a <> SYNC <> [target, z];
                    b <> SYNC <> [target, REGISTER(true) <> [clk, x]];
                }
                """));
        assertTrue(error.getMessage().contains("closed feedback loop"));
        assertTrue(error.getMessage().contains("'z'"));
    }

    @Test
    void testFeedbackTiming() {
        var result = infer("""
                component top : [clk, target] -> y {
                    wire clk of clock(A); wire target of clock(B);
                    wire x, y of bit(1);
                    auto n <> NOT <> x;
                    x <> REGISTER(true) <> [clk, n];
                    y <> SYNC <> [target, x];
                }
                """);
        assertEquals(1, result.types().delta().get(read(result, "n", B)));
        assertEquals(0, result.types().delta().get(read(result, "x", B)));
    }

    @Test
    void testJointInstances() {
        var result = infer("""
                component top : [b, x, y] -> [p, q] {
                    wire b of clock(B);
                    wire x[2], y[2], p[2], q[2] of bit(1);
                    for i in [0..2] {
                        [p[i], q[i]] <> bank <> [b, x[i], y[i]];
                    }
                }
                component bank : [clk, l, r] -> [lo, ro] {
                    wire clk of clock(B);
                    wire l, r, lo, ro of bit(1);
                    joint { auto left <> l; auto right <> r; }
                    lo <> SYNC <> [clk, left];
                    ro <> SYNC <> [clk, right];
                }
                """);
        assertEquals(2, result.obligations().size());
        for (int i = 0; i < 2; ++i) {
            var bank = read(result, "x[" + i + "]", B);
            assertEquals(bank, read(result, "y[" + i + "]", B));
            assertEquals(2, result.obligations().get(bank).size());
        }
    }
}
