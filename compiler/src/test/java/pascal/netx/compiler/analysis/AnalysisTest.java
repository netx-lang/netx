package pascal.netx.compiler.analysis;

import org.antlr.v4.runtime.CharStreams;
import org.junit.jupiter.api.Test;
import pascal.netx.compiler.backend.analysis.ast.SourceLocChecker;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NXBuilder;
import pascal.netx.compiler.io.NXParser;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.compiler.utils.TypeCheckingException;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static pascal.netx.test.TestUtils.*;


class AnalysisTest {
    @Test
    void testSourceLocChecker() throws IOException {
        for (var testcase : collectAllFilesUnder(TEST_DIR)) {
            if (testcase.getFileName().endsWith(".nx")) {
                var node = new NXParser(CharStreams.fromPath(testcase), "test").parse();
                new SourceLocChecker(node).analyze();
            }
        }
    }

    @Test
    void testDataTypeInference() {
        var expected = """
                component top : [clk, a, b] -> [x, c] {
                    wire clk of clock();
                    wire a of bit(4);
                    wire b of bit(4);
                    wire x of bit(4);
                    wire c of bit(2);
                    x <> OR <> [a, b];
                    c <> NOT <> REGISTER(true) <> [clk, AND <> [a[1:0], b[1:0]]];
                }
                """;
        var actual = """
                component top : [clk, a, b] -> [x, c] {
                    wire clk of clock();
                    wire a of bit(4);
                    wire b of bit(4);
                    auto x;
                    auto c;
                    x <> OR <> [a, b];
                    c <> NOT <> REGISTER(true) <> [clk, AND <> [a[1:0], b[1:0]]];
                }
                """;
        var builder = NXBuilder.from(Configuration.asDefault());
        assertEquals(
                builder.load(expected).compileAndDump(),
                builder.load(actual).compileAndDump()
        );
    }

    @Test
    void testNestedDataTypeInference() {
        var code = """
                component top : a -> b {
                    wire a of bit(3);
                    auto b <> sub <> a;
                }
                component sub: [a] -> [b] {
                    auto a, b;
                    b <> tricky <> [a, CAST <> 1'b0];
                }
                component tricky : [a, b] -> [c] {
                    auto a, b;
                    auto c <> AND <> [
                        AND <> [a, CAST <> 1'b1],
                        AND <> [b, CAST <> 1'b1]
                    ];
                }
                """;
        assertDoesNotThrow(() -> NXBuilder.from(Configuration.asDefault()).load(code).compileAndDump());
    }

    @Test
    void testTransitiveDataTypeInference() {
        var expected = """
                component top : [a, b, c, d] -> z {
                    wire a of bit(4);
                    wire b of bit(4);
                    wire c of bit(4);
                    wire d of bit(4);
                    wire x of bit(4);
                    wire y of bit(4);
                    wire z of bit(4);
                    x <> AND <> [a, b];
                    y <> OR <> [x, c];
                    z <> ADD <> [y, d];
                }
                """;
        var actual = """
                component top : [a, b, c, d] -> z {
                    wire a of bit(4);
                    wire b of bit(4);
                    wire c of bit(4);
                    wire d of bit(4);
                    auto x;
                    auto y;
                    auto z;
                    x <> AND <> [a, b];
                    y <> OR <> [x, c];
                    z <> ADD <> [y, d];
                }
                """;
        var builder = NXBuilder.from(Configuration.asDefault());
        assertEquals(
                builder.load(expected).compileAndDump(),
                builder.load(actual).compileAndDump()
        );
    }

    @Test
    void testDuplicatedElimination() {
        var expected = """
                component top: [a, b] -> [e] {
                    wire a, b, c, e of bit(4);
                    c <> AND <> [a, b];
                    e <> ADD <> [c, c];
                }
                """;
        var actual = """
                component top: [a, b] -> [e] {
                    wire a, b, c, e, d of bit(4);
                    c <> AND <> [a, b];
                    e <> ADD <> [c, d];
                    d <> AND <> [a, b];
                }
                """;
        var builder = NXBuilder.from(Configuration.asDefault());
        assertEquals(
                builder.load(expected).compileAndDump(),
                builder.load(actual).compileAndDump());
    }

    @Test
    void testSelector() {
        var expected = """
                component top: [a] -> [b, c, d, e, f] {
                    wire a of bit(8);
                    auto b, c, d, e, f;
                    b <> a[5:3];
                    c <> a[1];
                    d <> a[3];
                    e <> 7'b1001011;
                    f <> a;
                }
                """;
        var actual = """
                component top: [a] -> [b, c, d, e, f] {
                    wire a of bit(8);
                    auto b, c, d, e, f;
                    b <> a[5:2][3:1];
                    c <> a[1][0];
                    d <> a[4:3][0];
                    e <> 8'b10010110[7:1];
                    f <> a;
                }
                """;
        var builder = NXBuilder.from(Configuration.asDefault());
        assertEquals(
                builder.load(expected).compileAndDump(),
                builder.load(actual).compileAndDump());
    }

    @Test
    void testInvalidAccess() {
        var a = """
                component top {
                    wire a, b of bit(4);
                    a[1:0] <> b[5:4];
                }
                """;
        var b = """
                component top {
                    wire a, b of bit(4);
                    a[1:0] <> AND <> [b[5:4], b[3:2]];
                }
                """;
        var builder = NXBuilder.from(Configuration.asDefault());
        assertThrows(TypeCheckingException.class, () -> builder.load(a).compileAndDump());
        assertThrows(TypeCheckingException.class, () -> builder.load(b).compileAndDump());
    }

    @Test
    void testDirectAliasA() {
        var code = """
                component top : i -> o {
                  wire i of bit(1);
                  wire o of bit(5);
                  for index in [0..5] {
                    o[index] <> i;
                  }
                }
                """;
        testGen(EXPECTED_DIR.resolve("direct_alias_a.json"), code);
    }

    @Test
    void testDirectAliasB() {
        var code = """
                component top : i -> o {
                  wire i of bit(5);
                  wire o of bit(5);
                  for index in [0..5] {
                    o[4 - index] <> i[index];
                  }
                }
                """;
        testGen(EXPECTED_DIR.resolve("direct_alias_b.json"), code);
    }

    @Test
    void testDirectAliasC() {
        var code = """
                component top : i -> o {
                  wire i of bit(5);
                  wire o of bit(1);
                  o <> i[4];
                }
                """;
        testGen(EXPECTED_DIR.resolve("direct_alias_c.json"), code);
    }

    @Test
    void testDirectAliasD() {
        var code = """
                component top : a -> [b, c] {
                  wire a, b of bit(5);
                  wire c of bit(2);
                  c[0] <> b[0];
                  c[1] <> b[1];
                  for index in [0..5] {
                    b[index] <> a[index];
                  }
                }
                """;
        testGen(EXPECTED_DIR.resolve("direct_alias_d.json"), code);
    }

    @Test
    void testDirectAliasE() {
        var code = """
                component top : a -> [b, c] {
                  wire a, b of bit(2);
                  wire c of bit(1);
                  wire tmp of bit(5);
                  tmp[1:0] <> a;
                  tmp[3] <> 1'b1;
                  tmp[2] <> XOR <> [a[0], a[1]];
                  tmp[4] <> AND <> [a[0], a[1]];
                  b[0] <> tmp[4];
                  b[1] <> tmp[2];
                  c <> tmp[3];
                }
                """;
        testGen(EXPECTED_DIR.resolve("direct_alias_e.json"), code);
    }

    @Test
    void testConstantGateAnd() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> AND <> [a, 1'b1];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testConstantGateOr() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> OR <> [a, 1'b0];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testConstantGateXor1() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> XOR <> [a, 1'b0];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testConstantGateXor2() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> XOR <> [a, 1'b1];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> NOT <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testConstantGateNand() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> NAND <> [a, 1'b1];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> NOT <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testConstantGateNor() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> NOR <> [a, 1'b0];
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(1);
                    b <> NOT <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testDup() {
        var code = """
                component top : a -> b {
                    wire a    of bit(4);
                    wire b[4] of bit(4);
                    [b[i] | i in [0..4]] <> DUP(4) <> a;
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a    of bit(4);
                    wire b[4] of bit(4);
                    b[0] <> a;
                    b[1] <> a;
                    b[2] <> a;
                    b[3] <> a;
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testSplit() {
        var code = """
                component top : a -> b {
                    wire a, b of bit(4);
                    [b[i] | i in [0..4]] <> SPLIT(4) <> a;
                }
                """;
        var expected = """
                component top : a -> b {
                    wire a, b of bit(4);
                    b[0] <> a[3];
                    b[1] <> a[2];
                    b[2] <> a[1];
                    b[3] <> a[0];
                }
                """;
        testSugar(expected, code);
    }

    @Test
    void testMissingDriver() {
        var code = """
                component top : [clk, a] -> y {
                    wire clk of clock; wire a, y of bit(1); wire x of bit(2);
                    x[0] <> a;
                    y <> SYNC <> [clk, x[1]];
                }
                """;
        var error = assertThrows(TypeCheckingException.class, () -> compileSingleComponent(code));
        assertTrue(error.getMessage().contains("undriven"));
        assertDoesNotThrow(() -> compileSingleComponent(code.replace("clk, x[1]", "clk, x[0]")));
    }

    @Test
    void testMultipleDrivers() {
        var code = """
                component top : a -> y {
                    wire a, x, y of bit(4);
                    x[2:0] <> a[2:0];
                    %s
                    y <> x;
                }
                """;
        for (var overlap : List.of("x <> a;", "x[3:2] <> a[3:2];", "x[1] <> a[1];")) {
            var error = assertThrows(TypeCheckingException.class, () -> compileSingleComponent(code.formatted(overlap)));
            assertTrue(error.getMessage().contains("multiple drivers"), error.getMessage());
        }
        assertDoesNotThrow(() -> compileSingleComponent(code.formatted("x[3] <> a[3];")));
    }

    @Test
    void testInputProjection() {
        var code = """
                component top : x[0] -> y {
                    wire x of bit(2); wire y of bit(1);
                    x[%d] <> 1'b1;
                    y <> x[0];
                }
                """;
        assertDoesNotThrow(() -> compileSingleComponent(code.formatted(1)));
        var error = assertThrows(TypeCheckingException.class, () -> compileSingleComponent(code.formatted(0)));
        assertTrue(error.getMessage().contains("defines its input"));
    }

    @Test
    void testCombinationalSelfLoop() {
        var code = """
                component top : [clk, a] -> y {
                    wire clk of clock; wire x, a, y of bit(1);
                    x <> AND <> [a, x];
                    y <> SYNC <> [clk, x];
                }
                """;
        // The combinational cycle must be diagnosed before CDC checks the glitchy input.
        assertThrows(CompileCancellationException.class, () -> compileSingleComponent(code));
        assertThrows(CompileCancellationException.class,
                () -> compileSingleComponent(code.replace("AND <> [a, x]", "NOT <> x")));
    }

    @Test
    void testCombinationalLoop() {
        var code = """
                component top : b -> d {
                    wire a, b, c, d of bit(1);
                    a <> AND <> [b, c];
                    d <> OR <> [a, b];
                    c <> NOT <> d;
                }
                """;
        assertThrows(CompileCancellationException.class, () -> compileSingleComponent(code));
    }

    @Test
    void testComplexAccessAlias() {
        var code = """
                component top: [x, y] -> [z, w, v, u] {
                    wire x, y, z, w of bit(1);
                    wire a, v, u of bit(4);
                
                    a[0] <> NOT <> x;
                    a[1] <> NOT <> y;
                    a[2] <> ADD <> [a[0], a[1]];
                    a[3] <> NOT <> a[2];
                    z <> NOT <> a[2];
                    w <> NOT <> a[3];
                    for i in [0..4] {
                        v[i] <> a[3 - i];
                    }
                    u <> ADD <> [a, v];
                }
                """;
        testGen(EXPECTED_DIR.resolve("complex_access_alias.json"), code);
    }

    @Test
    void testTruncate() {
        var code = """
                component top: [clk, input] -> [output] {
                    wire clk of clock;
                    wire input of bit(4);
                    wire output of bit(8);
                    output <> REGISTER(pos_edge=true) <> [
                      clk, CAST <> AND <> [input, CAST <> output]
                    ];
                }
                """;
        var expected = """
                component top: [clk, input] -> [output] {
                    wire clk of clock;
                    wire input of bit(4);
                    wire output of bit(8);
                    output <> REGISTER(pos_edge=true) <> [
                      clk, CAST <> AND <> [input, output[3:0]]
                    ];
                }
                """;
        testSugar(expected, code);
    }
}
