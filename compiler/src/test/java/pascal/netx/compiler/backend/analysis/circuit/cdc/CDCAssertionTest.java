package pascal.netx.compiler.backend.analysis.circuit.cdc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pascal.netx.compiler.NXCompiler;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NXBuilder;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.compiler.utils.ParseCancellationException;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CDCAssertionTest {
    private static NXCompiler compiler(String code) {
        return NXBuilder.from(Configuration.asDefault()).load("application cdc;\n" + code);
    }

    private static List<Obligation> pending(String code) {
        return CDCAnalysisTest.analysis(compiler(code)).check(CDCContract.NONE);
    }

    private static final String BUS = """
            component top : [a, b, word] -> result {
                wire a of clock(A); wire b of clock(B);
                wire word, result of bit(4);
                result <> SYNC <> [b, word];
            }
            """;

    @Test
    void testJointBound() {
        var code = """
                component top : [b, lane] -> q {
                    wire b of clock(B);
                    let lanes = 2;
                    joint { wire lane[lanes] of bit(2); }
                    wire q[lanes] of bit(2);
                    for i in [0..lanes] {
                        q[i] <> SYNC <> [b, lane[i]];
                    }
                } with obligation
                    let words = [lane[i] | i in [0..lanes]] in
                    let bound(x) = hamming!(b, x) in
                    if %s then [bound(words)] else [bound(x) | x in words]
                """;
        assertTrue(pending(code.formatted("true")).isEmpty());
        var separate = pending(code.formatted("false"));
        assertEquals(1, separate.size());
        assertEquals(2, assertInstanceOf(Obligation.Sync.class, separate.getFirst()).sources().size());
    }

    @Test
    void testChildAssertion() {
        var code = """
                component top : [a, b, x, y] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire x, y of bit(4);
                    wire p, q of bit(2);
                    auto u <> producer(true) <> [a, b, x];
                    auto v <> producer(false) <> [a, b, y];
                    p <> SYNC <> [b, TO <> u[2:1]];
                    q <> SYNC <> [b, v[2:1]];
                }
                component producer(trusted) : [src, dst, d] -> out {
                    auto src, dst;
                    wire d, out of bit(4);
                    out <> REGISTER(true) <> [src, d];
                } with obligation if trusted then [hamming!(dst, out)] else []
                """;
        var bounds = pending(code);
        assertEquals(1, bounds.size());
        assertTrue(bounds.getFirst().diagnostic().contains("y[2:1]"));
    }

    @Test
    void testReusedBound() {
        var code = """
                component top : [b, x, y] -> [p, q] {
                    wire b of clock(B);
                    wire x, y, p, q of bit(2);
                    p <> SYNC <> [b, x];
                    q <> SYNC <> [b, y];
                }
                """;
        assertEquals(2, pending(code).size());
        assertTrue(pending(code + "with obligation [hamming!(b, [x, y])]").isEmpty());
    }

    @Test
    void testParentAssertion() {
        var code = """
                component top : [a, b, d] -> q {
                    wire a of clock(A); wire b of clock(B);
                    wire d, q of bit(4);
                    auto x <> REGISTER(true) <> [a, d];
                    q <> consumer <> [b, x];
                } with obligation [hamming!(b, %s)]
                component consumer : [clk, x] -> y {
                    auto clk;
                    wire x, y of bit(4);
                    y <> SYNC <> [clk, x];
                }
                """;
        assertTrue(pending(code.formatted("x")).isEmpty());
        assertEquals(1, pending(code.formatted("d")).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[hamming!(a, word)]", "[hamming!(b, word[2:0])]",
            "[hamming!(b, word[1:0])] ++ [hamming!(b, word[3:2])]", "[hold!(word, word)]"})
    void testUncoveredBus(String facts) {
        assertEquals(1, pending(BUS + "with obligation " + facts).size());
    }

    @Test
    void testNoExtraReads() {
        var suffix = "with obligation [hamming!(b, [word[1:0], word[3:2]])]";
        assertTrue(pending(BUS + suffix).isEmpty());
        assertEquals(compiler(BUS).compileAndDump(), compiler(BUS + suffix).compileAndDump());
    }

    @Test
    void testDivergence() {
        var code = BUS.replace("[b, word]", "[b, CONCAT <> [word[1:0], word[1:0]]]")
                + "with obligation [hamming!(b, word)]";
        var error = assertThrows(TypeCheckingException.class, () -> pending(code));
        assertTrue(error.getMessage().contains("divergence"));
    }

    private static final String GATE = """
            component top : [a, b, d, e] -> [p, q] {
                wire a of clock(A); wire b of clock(B);
                wire d, e of bit(4); wire p, q of bit(2);
                auto x <> REGISTER(true) <> [a, d];
                auto y <> REGISTER(true) <> [b, e];
                auto en <> y[0];
                auto mask <> CAST(2) <> en;
                p <> REGISTER(true) <> [b, AND <> [x[3:2], mask]];
                q <> REGISTER(true) <> [b, NAND <> [x[1:0], mask, y[2:1]]];
            }
            """;

    private static final String BANK = """
            component top : [a, b, d, e] -> p {
                wire a of clock(A); wire b of clock(B);
                wire d, e of bit(4);
                wire x[4], p[4] of bit(4);
                auto mask <> REGISTER(true) <> [b, e];
                for i in [0..4] {
                    x[i] <> REGISTER(true) <> [a, d];
                    p[i] <> REGISTER(true) <> [b, AND <> [x[i], CAST <> mask[i]]];
                }
            }
            """;

    @Test
    void testIndexedHolds() {
        var code = BANK + "with obligation [hold!(x[1], mask[1])]";
        assertEquals(3, pending(code).size());
        var output = CDCAnalysisTest.warnings(() -> CDCAnalysisTest.analysis(compiler(code)).analyze());
        assertEquals(1, output.split("CDC check required", -1).length - 1, output);
        assertTrue(output.contains("[0..1] ++ [2..4] (3 holds)"), output);
        assertTrue(output.contains("x[i]"), output);
        assertTrue(output.contains("mask[i]"), output);
    }

    @Test
    void testSharedMaskKeepsItsIndex() {
        var code = BANK.replace("mask[i]", "mask[0]");
        var output = CDCAnalysisTest.warnings(() -> CDCAnalysisTest.analysis(compiler(code)).analyze());
        assertTrue(output.contains("[0..4] (4 holds)"), output);
        assertTrue(output.contains("mask[0]"), output);
    }

    @Test
    void testSeparateReadInstances() {
        var code = """
                component top : [a, b, d, e] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire d, e of bit(4);
                    wire x[4], p[2], q[2] of bit(4);
                    auto mask <> REGISTER(true) <> [b, e];
                    for i in [0..4] {
                        x[i] <> REGISTER(true) <> [a, d];
                    }
                    p <> bank <> [b, x[0], x[1], mask[0], mask[1]];
                    q <> bank <> [b, x[2], x[3], mask[2], mask[3]];
                }
                component bank : [b, x[0], x[1], en[0], en[1]] -> p {
                    auto b;
                    wire x[2], p[2] of bit(4);
                    wire en[2] of bit(1);
                    for i in [0..2] {
                        p[i] <> REGISTER(true) <> [b, AND <> [x[i], CAST <> en[i]]];
                    }
                }
                """;
        var output = CDCAnalysisTest.warnings(() -> CDCAnalysisTest.analysis(compiler(code)).analyze());
        assertEquals(3, output.split("CDC check required", -1).length - 1, output);
        assertTrue(output.contains("[0..2] (2 holds)"), output);
        assertFalse(output.contains("[0..4]"), output);
    }

    @Test
    void testPermutedMaskDoesNotFold() {
        var code = BANK.replace("mask[i]", "mask[3-i]");
        var output = CDCAnalysisTest.warnings(() -> CDCAnalysisTest.analysis(compiler(code)).analyze());
        assertEquals(4, output.split("CDC check required", -1).length - 1, output);
    }

    @Test
    void testChildHold() {
        var code = """
                component top : [a, b, d, e] -> [p, q] {
                    wire a of clock(A); wire b of clock(B);
                    wire d, p, q of bit(4); wire e of bit(1);
                    auto en <> REGISTER(true) <> [b, e];
                    auto x <> producer <> [a, d, en];
                    auto delayed <> REGISTER(true) <> [a, x];
                    p <> REGISTER(true) <> [b, AND <> [x, CAST <> en]];
                    q <> REGISTER(true) <> [b, AND <> [delayed, CAST <> en]];
                }
                component producer : [clk, data, read] -> out {
                    auto clk;
                    wire data, out of bit(4); wire read of bit(1);
                    out <> REGISTER(true) <> [clk, data];
                } with obligation [hold!(out, read)]
                """;
        var remaining = pending(code);
        assertEquals(1, remaining.size());
        assertTrue(remaining.getFirst().diagnostic().contains("delayed"));
    }

    @Test
    void testHoldProjection() {
        assertEquals(2, pending(GATE).size());
        assertTrue(pending(GATE + "with obligation [hold!(x, en)]").isEmpty());
        assertTrue(pending(GATE + "with obligation [hold!(x[i], y[0]) | i in [0..4]]").isEmpty());
        var remaining = pending(GATE + "with obligation [hold!(x[3:2], en)] ++ [hold!(x[1:0], y[3])]");
        assertEquals(1, remaining.size());
        assertTrue(remaining.getFirst().diagnostic().contains("NAND"));
    }

    @Test
    void testHoldPolarity() {
        var code = GATE.replace("auto mask", "auto disabled <> NOT <> en; auto mask")
                .replace("NAND", "NOR");
        var high = pending(code + "with obligation [hold!(x, en)]");
        assertEquals(1, high.size());
        assertTrue(high.getFirst().diagnostic().contains("NOR"));
        assertTrue(pending(code + "with obligation [hold!(x, en), hold!(x, disabled)]").isEmpty());
        var other = pending(GATE.replace("NAND", "XOR") + "with obligation [hold!(x, en)]");
        assertEquals(1, other.size());
        assertTrue(other.getFirst().diagnostic().contains("XOR"));
    }

    @Test
    void testUnconditionalHold() {
        var code = GATE.replace("NAND", "XOR");
        assertTrue(pending(code + "with obligation [hold!(x)]").isEmpty());
        var remaining = pending(code + "with obligation [hold!(x[3:2])]");
        assertEquals(1, remaining.size());
        assertTrue(remaining.getFirst().diagnostic().contains("XOR"));
        assertTrue(pending(code + "with obligation [hold!(x[1:0]), hold!(x[3:2], en)]").isEmpty());
        assertTrue(pending(code + "with obligation [hold!(field) | field in [x[3:2], x[1:0]]]").isEmpty());
    }

    @Test
    void testConstantHold() {
        var code = GATE.replace("auto mask", "wire one of bit(1); one <> 1'b1; auto mask")
                .replace("NAND", "XOR");
        assertTrue(pending(code + "with obligation [hold!(x, one)]").isEmpty());
        assertEquals(1, pending(code + "with obligation [hold!(x[1:0], one)]").size());
        assertEquals(2, pending(code.replace("1'b1", "1'b0")
                + "with obligation [hold!(x, one)]").size());
    }

    @Test
    void testScalarGuardImplication() {
        var code = GATE.replace("auto mask", """
                auto read <> AND <> [en, y[1]];
                auto any <> OR <> [read, y[3]];
                auto mask""").replace("CAST(2) <> en", "CAST(2) <> read");
        assertTrue(pending(code + "with obligation [hold!(x, en)]").isEmpty());
        assertTrue(pending(code + "with obligation [hold!(x, any)]").isEmpty());
        assertEquals(2, pending(code.replace("AND <> [en,", "OR <> [en,")
                + "with obligation [hold!(x, en)]").size());
        assertEquals(2, pending(code.replace("OR <> [read,", "AND <> [read,")
                + "with obligation [hold!(x, any)]").size());
        var inverted = code.replace("auto mask", "auto disabled <> NOT <> en; auto mask")
                .replace("AND <> [en,", "OR <> [en,").replace("NAND", "NOR")
                .replace("x[1:0], mask", "NOT <> x[1:0], mask");
        var left = pending(inverted + "with obligation [hold!(x, disabled)]");
        assertEquals(1, left.size());
        assertTrue(left.getFirst().diagnostic().contains("AND"));
    }

    @Test
    void testVectorGuard() {
        var code = GATE.replace("x[3:2], mask", "x[3:2], y[3:2]").replace("x[1:0], mask", "x[1:0], y[1:0]");
        assertTrue(pending(code + "with obligation [hold!(x, y)]").isEmpty());
        assertEquals(2, pending(code + "with obligation [hold!(x[3:2], y[1:0])]").size());
    }

    @Test
    void testRepackedHold() {
        var code = """
                component top : [a, b, d, e] -> p {
                    wire a of clock(A); wire b of clock(B);
                    wire d, e, p of bit(4);
                    auto x <> REGISTER(true) <> [a, d];
                    auto y <> REGISTER(true) <> [b, e];
                    auto swapped <> CONCAT <> [x[1:0], x[3:2]];
                    auto enable <> CONCAT <> [y[1:0], y[3:2]];
                    p <> REGISTER(true) <> [b, AND <> [swapped, enable]];
                }
                """;
        assertTrue(pending(code + "with obligation [hold!(x, y)]").isEmpty());
        assertEquals(1, pending(code + "with obligation [hold!(swapped, y)]").size());
        assertTrue(pending(code + "with obligation [hold!(swapped, enable)]").isEmpty());
        assertTrue(pending(code + "with obligation [hold!(swapped)]").isEmpty());
        assertEquals(1, pending(code + "with obligation [hold!(swapped[1:0])]").size());
    }

    @Test
    void testReplicatedData() {
        var code = GATE.replace("x[3:2], mask", "CAST <> x[0], y[3:2]");
        var shared = GATE.replace("x[3:2], mask", "CAST <> x[0], mask");
        assertTrue(pending(shared + "with obligation [hold!(x, en)]").isEmpty());
        assertEquals(2, pending(code + "with obligation [hold!(x[0], y[2])]").size());
        var remaining = pending(code + "with obligation [hold!(x[0], y[2]), hold!(x[0], y[3])]");
        assertEquals(1, remaining.size());
        assertTrue(remaining.getFirst().diagnostic().contains("NAND"));
    }

    @Test
    void testGlitch() {
        var code = BUS.replace("[b, word]", "[b, XOR <> [word, word]]") + "with obligation [hamming!(b, word)]";
        var output = CDCAnalysisTest.warnings(() -> {
            var bounds = pending(code);
            assertEquals(1, bounds.size());
            assertInstanceOf(Obligation.Sync.class, bounds.getFirst());
        });
        assertTrue(output.contains("may glitch"), output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[hamming!(word, word)]", "[hamming!(b, a)]", "[hold!(word, a)]",
            "[hold!(word, word[2:1])]", "[hamming!(b, word[4])]", "[hold!(word[4], word[0])]",
            "[hold!(a)]"})
    void testInvalidSignals(String expr) {
        assertThrows(TypeCheckingException.class, () -> pending(BUS + "with obligation " + expr));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1]", "hamming!(b, word)", "[[hamming!(b, word)]]",
            "[hold!(word, NOT <> word)]", "[hamming!(b, 2)]"})
    void testInvalidList(String expr) {
        assertThrows(CompileCancellationException.class, () -> pending(BUS + "with obligation " + expr));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[unknown!(word, word)]", "[hold!()]", "[hold!(word, word, word)]",
            "[hamming!(b)]", "[hamming!(b, word, word)]"})
    void testInvalidSyntax(String expr) {
        assertThrows(ParseCancellationException.class, () -> compiler(BUS + "with obligation " + expr));
    }
}
