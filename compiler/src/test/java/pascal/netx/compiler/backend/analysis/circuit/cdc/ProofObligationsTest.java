package pascal.netx.compiler.backend.analysis.circuit.cdc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pascal.netx.compiler.NXCompiler;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Condition;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Conditional;
import pascal.netx.compiler.backend.analysis.circuit.cdc.Obligation.Sync;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NXBuilder;
import pascal.netx.compiler.model.circuit.signal.Wire;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProofObligationsTest {
    private static NXCompiler compiler(String code) {
        return NXBuilder.from(Configuration.asDefault()).load("application cdc;\n" + code);
    }

    private static List<Obligation> pending(String code, CDCContract contract) {
        return CDCAnalysisTest.analysis(compiler(code)).check(contract);
    }

    private static Sync single(List<Obligation> bounds) {
        assertEquals(1, bounds.size());
        return assertInstanceOf(Sync.class, bounds.getFirst());
    }

    private static final String CROSSING = """
            component top : [a, b, d, e] -> p {
                wire a of clock(A); wire b of clock(B);
                wire d, e, p of bit(1);
                auto x <> REGISTER(true) <> [a, d];
                auto y <> REGISTER(true) <> [b, e];
                p <> REGISTER(true) <> [b, %s];
            }
            """;

    private static Conditional crossing(String expression) {
        var bounds = pending(CROSSING.formatted(expression), CDCContract.NONE);
        assertEquals(1, bounds.size());
        var result = assertInstanceOf(Conditional.class, bounds.getFirst());
        assertEquals("cdc::B", result.reader().toString());
        return result;
    }

    @ParameterizedTest
    @CsvSource({
            "AND, ALL_HIGH", "NAND, ALL_HIGH", "OR, ALL_LOW", "NOR, ALL_LOW",
            "XOR, ALWAYS", "XNOR, ALWAYS", "ADD, ALWAYS", "SUB, ALWAYS",
            "EQ, ALWAYS", "NE, ALWAYS", "ULT, SENSITIVE", "MUL, SENSITIVE",
            "SHL, SENSITIVE", "LSHR, SENSITIVE", "ASHR, SENSITIVE"
    })
    void testConditional(String gate, Condition condition) {
        for (var pins : List.of("[x, y]", "[y, x]")) {
            var bound = crossing(gate + " <> " + pins);
            assertEquals(condition, bound.condition());
            assertEquals("cdc::A", bound.inputs().get(bound.index()).domain().toString());
            assertEquals(pins.startsWith("[x") ? 0 : 1, bound.index());
        }
    }

    @Test
    void downstreamMaskAndFanout() {
        var code = """
                component top : [a,b,d,e,f] -> [p,q] {
                    wire a of clock(A); wire b of clock(B);
                    wire d,e,f,p,q of bit(1);
                    auto x <> REGISTER(true) <> [a,d];
                    auto sel <> REGISTER(true) <> [b,e];
                    auto en <> REGISTER(true) <> [b,f];
                    auto slot <> AND <> [x,sel];
                    p <> REGISTER(true) <> [b,AND <> [slot,en]];
                    q <> REGISTER(true) <> [b,%s];
                } with obligation [hold!(x,en)]
                """;
        assertTrue(pending(code.formatted("AND <> [en,slot]"), CDCContract.NONE).isEmpty());
        for (var second : List.of("slot", "OR <> [en,slot]")) {
            var result = pending(code.formatted(second), CDCContract.NONE);
            assertEquals(1, result.size());
            assertTrue(((Conditional) result.getFirst()).guards().isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"AND, true", "NAND, true", "OR, false", "NOR, false"})
    void onlyEarlierOperandsCanMaskLaterOnes(String gate, boolean high) {
        for (var first : List.of("AND", "OR")) {
            var second = first.equals("AND") ? "OR" : "AND";
            var expr = "%s <> [%s <> [x,y], %s <> [x,y]]".formatted(gate, first, second);
            var bounds = pending(CROSSING.formatted(expr), CDCContract.NONE);
            assertEquals(2, bounds.size());
            for (var bound : bounds) {
                var check = assertInstanceOf(Conditional.class, bound);
                if (check.gate().name().equals(first)) {
                    assertTrue(check.guards().isEmpty());
                } else {
                    assertEquals(1, check.guards().size());
                    assertEquals(high, check.guards().getFirst().high());
                    assertTrue(check.diagnostic().contains("Observation requires " + first + " at"),
                            check::diagnostic);
                }
            }
        }
    }

    @Test
    void sharedOperandCannotMaskItself() {
        var code = CROSSING.formatted("AND <> [slot,slot]")
                .replace("p <> REGISTER", "auto slot <> AND <> [x,y]; p <> REGISTER");
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(1, bounds.size());
        assertTrue(assertInstanceOf(Conditional.class, bounds.getFirst()).guards().isEmpty());
    }

    @Test
    void localCombinationalMaskCanPrecedeCrossing() {
        for (var pins : List.of("[AND <> [x,y], AND <> [y,y]]", "[AND <> [y,y], AND <> [x,y]]")) {
            var check = crossing("AND <> " + pins);
            assertEquals(1, check.guards().size());
            assertTrue(check.guards().getFirst().high());
        }
    }

    @Test
    void testNestedGate() {
        var bound = crossing("OR <> [AND <> [x, y], y]");
        assertEquals(Condition.ALL_HIGH, bound.condition());
        assertEquals(0, bound.index());
    }

    @ParameterizedTest
    @CsvSource({"a, b", "b, a"})
    void testSharedControl(String first, String second) {
        var code = """
                component top : [a, b, d, s] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire d, s, p, q of bit(1);
                    auto x <> REGISTER(true) <> [a, d];
                    p <> REGISTER(true) <> [%s, AND <> [x, s]];
                    q <> REGISTER(true) <> [%s, OR <> [x, s]];
                }
                """.formatted(first, second);
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(2, bounds.size());
        for (var obligation : bounds) {
            var bound = assertInstanceOf(Conditional.class, obligation);
            assertEquals("cdc::B", bound.inputs().get(1).domain().toString());
        }
    }

    @Test
    void testConstantIsNotAClock() {
        var code = CROSSING.formatted("AND <> [EQ <> [x, 1'b1], y]");
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(1, bounds.size());
        var gate = assertInstanceOf(Conditional.class, bounds.getFirst());
        assertEquals("cdc::A", gate.inputs().get(gate.index()).domain().toString());
    }

    @Test
    void testSameDomainGate() {
        var local = CROSSING.formatted("AND <> [x, y]").replace("[a, d]", "[b, d]");
        assertTrue(pending(local, CDCContract.NONE).isEmpty());
    }

    @Test
    void testSharedInput() {
        var code = """
                component top : [clk, d, e] -> [p, q] {
                    wire clk of clock(A);
                    wire d, e, p, q of bit(1);
                    p <> REGISTER(true) <> [clk, AND <> [d, e]];
                    q <> OR <> [d, e];
                }
                """;
        assertTrue(pending(code, CDCContract.NONE).isEmpty());
    }

    @Test
    void testRepeatedInput() {
        var bounds = pending(CROSSING.formatted("AND <> [x, y, x]"), CDCContract.NONE);
        assertEquals(2, bounds.size());
        var first = assertInstanceOf(Conditional.class, bounds.getFirst());
        var last = assertInstanceOf(Conditional.class, bounds.getLast());
        assertEquals(first.data(), last.data());
        assertEquals(0, first.index());
        assertEquals(2, last.index());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[x, y]", "[x, y, 1'b1]"})
    void testThirdDomain(String inputs) {
        var code = """
                component top : [a, b, c, d, e] -> p {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    wire d, e, p of bit(1);
                    auto x <> REGISTER(true) <> [a, d];
                    auto y <> REGISTER(true) <> [b, e];
                    p <> REGISTER(true) <> [c, AND <> %s];
                }
                """.formatted(inputs);
        var error = assertThrows(TypeCheckingException.class, () -> pending(code, CDCContract.NONE));
        assertTrue(error.getMessage().contains("output domain cdc::C"), error.getMessage());
    }

    @Test
    void testUnstableData() {
        var code = """
                component top : [a, b, d, e] -> [p, keep] {
                    wire a of clock(A); wire b of clock(B);
                    wire d, e, p, keep of bit(1);
                    auto x <> REGISTER(true) <> [a, d];
                    auto y <> REGISTER(true) <> [b, e];
                    auto g <> XOR <> [x, d];
                    keep <> REGISTER(true) <> [a, g];
                    p <> REGISTER(true) <> [b, AND <> [g, y]];
                }
                """;
        var output = CDCAnalysisTest.warnings(() -> {
            var bounds = pending(code, CDCContract.NONE);
            assertEquals(1, bounds.size());
            assertEquals(Condition.ALL_HIGH, assertInstanceOf(Conditional.class, bounds.getFirst()).condition());
        });
        assertTrue(output.contains("Cross-domain AND"), output);
        assertTrue(output.contains("may glitch"), output);
    }

    @Test
    void testMultipleDomains() {
        var code = """
                component top : [a, b, c, d, e, f] -> p {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    wire d, e, f, p of bit(1);
                    auto x <> REGISTER(true) <> [a, d];
                    auto y <> REGISTER(true) <> [b, e];
                    auto z <> REGISTER(true) <> [c, f];
                    p <> REGISTER(true) <> [b, OR <> [x, y, z, y]];
                }
                """;
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(2, bounds.size());
        for (int i = 0; i < 2; i++) {
            var bound = assertInstanceOf(Conditional.class, bounds.get(i));
            assertEquals(2 * i, bound.index());
            var warning = bound.diagnostic();
            assertTrue(warning.contains("hold!(") && warning.contains(", y)"), warning);
            assertTrue(warning.contains("low in the preceding step"), warning);
            assertTrue(warning.contains("Local input 2: y at test.nx:"), warning);
            assertTrue(warning.contains("\n\t- Local input 4: y at test.nx:"), warning);
            assertFalse(warning.contains("Local input 1:"));
            assertFalse(warning.contains("Local input 3:"));
        }
    }

    @Test
    void testReplicatedGuard() {
        var code = """
                component top : [a, b, d, e] -> p {
                    wire a of clock(A); wire b of clock(B);
                    wire d of bit(4); wire e of bit(1); wire p of bit(2);
                    auto held <> REGISTER(true) <> [a, d];
                    auto enable <> REGISTER(true) <> [b, e];
                    p <> REGISTER(true) <> [b, AND <> [held[2:1], CAST <> enable]];
                }
                """;
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(1, bounds.size());
        var bound = assertInstanceOf(Conditional.class, bounds.getFirst());
        assertEquals(2, bound.inputs().get(1).pin().width());
        assertEquals(1, bound.inputs().get(1).source().width());
        var warning = bound.diagnostic();
        assertTrue(warning.contains("held[2:1] at test.nx:"), warning);
        assertTrue(warning.contains("enable at test.nx:"), warning);
        assertTrue(warning.contains("high in the preceding step"), warning);
    }

    @Test
    void testSyncAndConditional() {
        var code = """
                component top : [a, b, d, e] -> [p, q, x] {
                    wire a of clock(A); wire b of clock(B);
                    wire d, e, p, q of bit(2);
                    auto x <> REGISTER(true) <> [a, d];
                    auto y <> REGISTER(true) <> [b, e];
                    p <> REGISTER(true) <> [b, AND <> [x, y]];
                    q <> SYNC <> [b, x];
                }
                """;
        var bounds = pending(code, CDCContract.NONE);
        assertEquals(2, bounds.size());
        assertInstanceOf(Sync.class, bounds.getFirst());
        assertInstanceOf(Conditional.class, bounds.getLast());
        var remaining = pending(code, (scope, contract) ->
                contract.guarantee(scope.getInputs().get(1), scope.getOutputs().get(2)));
        assertEquals(1, remaining.size());
        assertInstanceOf(Conditional.class, remaining.getFirst());
    }

    @ParameterizedTest
    @ValueSource(strings = {"x", "TO <> x", "x[0]"})
    void testAliasDivergence(String copy) {
        var code = """
                component top : [clk, x] -> [p, q] {
                    wire clk of clock(B);
                    wire x, p, q of bit(1);
                    p <> SYNC <> [clk, x];
                    q <> SYNC <> [clk, %s];
                }
                """.formatted(copy);
        var error = assertThrows(TypeCheckingException.class, () -> compiler(code).withCDCContract((scope, bounds) ->
                bounds.guarantee(scope.getInputs().getFirst(), scope.getInputs().getLast())).compile());
        assertTrue(error.getMessage().contains("divergence in cdc::B: x"), error.getMessage());
        assertTrue(error.getMessage().contains("test.nx:5:"));
        assertTrue(error.getMessage().contains("test.nx:6:"));
    }

    @Test
    void testSingleBitReads() {
        assertEquals(List.of(), pending("""
                component top : [a, b, x] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, p, q of bit(1);
                    p <> SYNC <> [a, x];
                    q <> SYNC <> [b, x];
                }
                """, CDCContract.NONE));
    }

    @Test
    void testSliceOverlap() {
        var error = assertThrows(TypeCheckingException.class, () -> compiler("""
                component top : [clk, x] -> [p, q] {
                    wire clk of clock(B);
                    wire x, p of bit(4);
                    wire q of bit(1);
                    p <> SYNC <> [clk, x];
                    q <> SYNC <> [clk, x[2]];
                }
                """).compile());
        assertTrue(error.getMessage().contains("x[2]"));
    }

    private static final String SLICES = """
            component top : [clk, x] -> [p, q] {
                wire clk of clock(B);
                wire x of bit(4);
                wire p, q of bit(1);
                auto copy <> TO <> x[3:1];
                p <> SYNC <> [clk, copy[1]];
                q <> SYNC <> [clk, copy[0]];
            }
            """;

    @Test
    void testSliceGuarantee() {
        var bound = single(pending(SLICES, CDCContract.NONE));
        assertEquals(1, bound.sources().size());
        assertTrue(bound.diagnostic().contains("hamming!(cdc::B, [x[2:1]])"));
        assertTrue(bound.diagnostic().endsWith("\n\t- x[2:1] at test.nx:4:9"));
        assertTrue(pending(SLICES, (scope, bounds) ->
                bounds.guarantee(scope.getInputs().getFirst(), scope.getInputs().getLast())).isEmpty());
    }

    @Test
    void testPartialGuarantees() {
        var result = pending("""
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    joint { wire x, y of bit(1); }
                    wire p, q of bit(1);
                    p <> SYNC <> [b, x];
                    q <> SYNC <> [b, y];
                }
                """, (scope, bounds) -> {
            var in = scope.getInputs();
            bounds.guarantee(in.get(0), in.get(2), in.get(3));
            bounds.guarantee(in.get(1), in.get(2));
            bounds.guarantee(in.get(1), in.get(3));
        });
        assertEquals(List.of("x", "y"), single(result).sources().stream()
                .map(source -> source.slice().wire().getIdentifier().name()).sorted().toList());
    }

    @Test
    void testContractPorts() {
        var code = """
                interface Pair : [v, d] { wire v of bit(1); wire d of bit(3); }
                component top : [clk, a, p] -> y {
                    wire clk of clock(B);
                    wire a[2] of bit(2);
                    bundle p of Pair;
                    wire y of bit(3);
                    y <> p.d;
                }
                """;
        var bounds = pending(code, (component, contract) -> {
            if (!component.getIdentifier().name().equals("top")) {
                return;
            }
            var inputs = component.getInputs();
            assertEquals(List.of("clk", "a[0]", "a[1]", "p.v", "p.d"), inputs.stream()
                    .map(port -> ((Wire) port).getIdentifier().name()).toList());
            contract.require(inputs.getFirst(), inputs.getLast());
        });
        assertEquals(3, single(bounds).sources().getFirst().slice().width());
    }

    @Test
    void testLibraryRequirement() {
        var result = pending("""
                component top : [b, x] -> q {
                    wire b of clock(B);
                    wire x, q of bit(3);
                    q <> stage <> [b, x];
                }
                component stage : [clk, i] -> o {
                    wire clk of clock(B);
                    wire i, o of bit(3);
                    o <> i;
                }
                """, (scope, bounds) -> {
            if (scope.getIdentifier().name().equals("stage")) {
                bounds.require(scope.getInputs().getFirst(), scope.getInputs().getLast());
            }
        });
        assertEquals(3, single(result).sources().getFirst().slice().width());
    }

    @Test
    void testRegisterDivergence() {
        var ex = assertThrows(TypeCheckingException.class, () -> compiler("""
                component top : [a, b, x] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, q of bit(4); wire p of bit(2);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [a, x];
                    p <> SYNC <> [b, u[1:0]];
                    q <> SYNC <> [b, v];
                }
                """).compile());
        assertTrue(ex.getMessage().contains("divergence in cdc::B: x[0] (registered on posedge a)"), ex.getMessage());
    }

    private static final String ASYNC = """
            component top : [a, b, x, rst, other] -> [p, q] {
                wire a of clock(A); wire b of clock(B);
                wire rst, other, x, p, q of bit(1);
                auto u <> ASYNC_REGISTER(true, true, 0) <> [a, rst, x];
                auto v <> %s;
                p <> SYNC <> [b, u];
                q <> SYNC <> [b, v];
            }
            """;

    @Test
    void testAsyncDivergence() {
        var code = ASYNC.formatted("ASYNC_REGISTER(true, true, 0) <> [a, TO <> rst, x]");
        var error = assertThrows(TypeCheckingException.class, () -> compiler(code).compile());
        assertTrue(error.getMessage().contains("divergence in cdc::B: x"), error.getMessage());
        assertTrue(error.getMessage().contains("rst"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ASYNC_REGISTER(true, true, 0) <> [a, other, x]",
            "ASYNC_REGISTER(true, false, 0) <> [a, rst, x]",
            "ASYNC_REGISTER(true, true, 1) <> [a, rst, x]",
            "ASYNC_REGISTER(false, true, 0) <> [a, rst, x]",
            "REGISTER(true) <> [a, x]"
    })
    void testDistinctStages(String stage) {
        var bound = single(pending(ASYNC.formatted(stage), CDCContract.NONE));
        assertEquals(2, bound.sources().size());
        var first = bound.sources().getFirst();
        var second = bound.sources().getLast();
        assertEquals(first.slice(), second.slice());
        assertNotEquals(first.stages(), second.stages());
    }

    @Test
    void testResetSlices() {
        var code = """
                component top : [a, b, rst, x] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire rst, x, p, q of bit(1);
                    auto u <> ASYNC_REGISTER(true, false, 2'b10) <> [a, rst, CONCAT <> [x, x]];
                    p <> SYNC <> [b, u[0]];
                    q <> SYNC <> [b, u[1]];
                }
                """;
        var bound = single(pending(code, CDCContract.NONE));
        var warning = bound.diagnostic();
        assertTrue(warning.contains("the following wires."), warning);
        assertTrue(warning.lines().allMatch(line -> line.startsWith("\t") && !line.startsWith("\t\t")), warning);
        assertTrue(warning.contains("- x (registered on posedge a with active-low reset rst to 0) at test.nx:4:"));
        assertTrue(warning.contains("- x (registered on posedge a with active-low reset rst to 1) at test.nx:4:"));
        var sameReset = code.replace("2'b10", "2'b00");
        var ex = assertThrows(TypeCheckingException.class, () -> compiler(sameReset).compile());
        assertTrue(ex.getMessage().contains("divergence"));
    }

    @Test
    void testResetConstant() {
        var code = """
                component top : [a, b, rst] -> y {
                    wire a of clock(A); wire b of clock(B);
                    wire rst of bit(1); wire y of bit(2);
                    auto u <> ASYNC_REGISTER(true, true, 2'b11) <> [a, rst, 2'b00];
                    y <> SYNC <> [b, u];
                }
                """;
        assertEquals(2, single(pending(code, CDCContract.NONE)).sources().getFirst().slice().width());
        assertTrue(pending(code.replace("2'b11", "2'b00"), CDCContract.NONE).isEmpty());
    }

    @Test
    void testAsyncFeedback() {
        var code = """
                component top : [a, b, rst] -> x {
                    wire a of clock(A); wire b of clock(B);
                    wire rst of bit(1); wire x of bit(2);
                    x <> ASYNC_REGISTER(true, true, 3) <> [a, rst, x];
                }
                """;
        var bound = single(pending(code, (scope, bounds) ->
                bounds.require(scope.getInputs().get(1), scope.getOutputs().getFirst())));
        assertEquals(2, bound.sources().getFirst().slice().width());
    }

    @Test
    void testContractAndSync() {
        var code = """
                component top : [b, x, y] -> q {
                    wire b of clock(B); wire q of bit(1);
                    joint { wire x, y of bit(1); }
                    q <> SYNC <> [b, x];
                }
                """;
        var bound = single(pending(code, (scope, bounds) ->
                bounds.require(scope.getInputs().getFirst(), scope.getInputs().getLast())));
        assertEquals(2, bound.sources().size());
        assertTrue(pending(code, (scope, bounds) -> {
            var in = scope.getInputs();
            bounds.require(in.getFirst(), in.getLast());
            bounds.guarantee(in.getFirst(), in.get(1), in.getLast());
        }).isEmpty());
    }

    @Test
    void testClockEdges() {
        var result = pending("""
                component top : [a, b, x] -> [p, q, r] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, r of bit(4);
                    wire p, q of bit(2);
                    auto u <> REGISTER(true) <> [a, x];
                    auto v <> REGISTER(true) <> [a, x];
                    auto w <> REGISTER(false) <> [a, x];
                    p <> SYNC <> [b, u[1:0]];
                    q <> SYNC <> [b, v[3:2]];
                    r <> SYNC <> [b, w];
                }
                """, (scope, bounds) -> bounds.guarantee(scope.getInputs().get(1), scope.getInputs().getLast()));
        var sources = single(result).sources();
        assertEquals(2, sources.size());
        assertTrue(sources.stream().allMatch(source -> source.slice().width() == 4));
        assertEquals(1, sources.stream().filter(source -> source.stages().getFirst().rising()).count());
    }

    @Test
    void testSplitBus() {
        var code = """
                component top : [a, b, x] -> y {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y of bit(2);
                    wire hi, lo of bit(1);
                    auto r <> REGISTER(true) <> [a, x];
                    [hi, lo] <> SPLIT(2) <> r;
                    y <> CONCAT <> [SYNC <> [b, hi], SYNC <> [b, lo]];
                }
                """;
        var bound = single(pending(code, CDCContract.NONE));
        assertEquals(2, bound.sources().getFirst().slice().width());
        assertTrue(bound.sources().stream().allMatch(source -> source.stages().size() == 1));
        var error = assertThrows(TypeCheckingException.class, () ->
                compiler(code.replace("[b, lo]", "[b, r[1]]")).compile());
        assertTrue(error.getMessage().contains("divergence in cdc::B: x[1] (registered on posedge a)"), error.getMessage());
    }

    @Test
    void testPipelineSkew() {
        var code = """
                component top : [a, b, x] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x of bit(2); wire p, q of bit(1);
                    auto r <> REGISTER(true) <> [a, x];
                    p <> stage <> [a, b, r[0]];
                    q <> stage <> [a, b, %s];
                }
                component stage : [src, dst, i] -> o {
                    wire src of clock(A); wire dst of clock(B);
                    wire i, o of bit(1);
                    o <> SYNC <> [dst, REGISTER(true) <> [src, i]];
                }
                """;
        var skew = code.formatted("REGISTER(true) <> [a, r[1]]");
        var error = assertThrows(TypeCheckingException.class, () -> compiler(skew).compile());
        assertTrue(error.getMessage().contains("register count"), error.getMessage());
        assertTrue(error.getMessage().contains("cdc::B"));
        var aligned = single(pending(code.formatted("r[1]"), CDCContract.NONE));
        assertEquals(2, aligned.sources().getFirst().slice().width());
        assertTrue(aligned.sources().stream().allMatch(source -> source.stages().size() == 2));
    }

    @Test
    void testDomainReturn() {
        var code = """
                component top : [a, b, c, x] -> y {
                    wire a of clock(A); wire b of clock(B); wire c of clock(C);
                    wire x, y of bit(2);
                    auto r <> REGISTER(true) <> [a, x];
                    auto s <> SYNC <> [b, r];
                    auto t <> SYNC <> [c, s];
                    y <> SYNC <> [b, t];
                }
                """;
        var result = pending(code, CDCContract.NONE);
        assertEquals(List.of("cdc::B", "cdc::B", "cdc::C"),
                result.stream().map(bound -> bound.reader().toString()).sorted().toList());
        assertEquals(List.of(0, 0, 1), result.stream()
                .map(bound -> assertInstanceOf(Sync.class, bound).sources().getFirst().stages().size()).sorted().toList());
    }

    @Test
    void testRepackedBus() {
        var code = """
                component top : [clk, x] -> y {
                    wire clk of clock(B);
                    wire x of bit(4); wire y of bit(3);
                    auto packed <> CONCAT <> [x[1:0], x[3:2]];
                    y <> SYNC <> [clk, packed[2:0]];
                }
                """;
        var bound = single(pending(code, CDCContract.NONE));
        assertEquals(List.of(0, 2, 3), bound.sources().stream()
                .map(SourceTracer.Source::slice)
                .flatMapToInt(slice -> java.util.stream.IntStream.range(slice.lo(), slice.end())).boxed().toList());
    }

    @Test
    void testRegisteredConstant() {
        var code = """
                component top : [a, b] -> p {
                    wire a of clock(A); wire b of clock(B);
                    wire p of bit(2);
                    p <> SYNC <> [b, %s];
                }
                """;
        var ones = code.formatted("REGISTER(true) <> [a, 2'b11]");
        var bound = single(pending(ones, CDCContract.NONE));
        assertEquals(2, bound.sources().getFirst().slice().width());
        assertTrue(bound.sources().stream().allMatch(source -> source.stages().size() == 1));
        assertTrue(pending(ones.replace("2'b11", "2'b01"), CDCContract.NONE).isEmpty());
        assertTrue(pending(code.formatted("2'b11"), CDCContract.NONE).isEmpty());
    }

    @Test
    void testWideBus() {
        var code = """
                component top : [clk, x] -> y {
                    wire clk of clock(B);
                    wire x, y of bit(65536);
                    y <> SYNC <> [clk, TO <> x];
                }
                """;
        var sources = single(pending(code, CDCContract.NONE)).sources();
        assertEquals(1, sources.size());
        assertEquals(65536, sources.getFirst().slice().width());
    }

    @Test
    void testSignExtension() {
        var code = """
                component top : [clk, x] -> y {
                    wire clk of clock(B);
                    wire x of bit(1); wire y of bit(4);
                    y <> SYNC <> [clk, %s(4) <> x];
                }
                """;
        assertTrue(pending(code.formatted("UCAST"), CDCContract.NONE).isEmpty());
        var error = assertThrows(TypeCheckingException.class, () -> compiler(code.formatted("CAST")).compile());
        assertTrue(error.getMessage().contains("divergence in cdc::B: x"), error.getMessage());
    }
}
