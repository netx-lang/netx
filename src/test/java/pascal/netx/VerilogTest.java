package pascal.netx;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pascal.netx.backend.optimization.GraphTransformer;
import pascal.netx.backend.verilog.VerilogTransformer;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NXBuilder;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.util.print.NotepadWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class VerilogTest {
    private static final boolean GENERATE_EXPECTED = false;
    private static final Path TEST_DIR = Path.of("src/test/resources/testcases/");
    private static final Path EXPECTED_DIR = Path.of("src/test/resources/testcases/verilog/");

    @Test
    void testVerilogFile(@TempDir Path dir) throws IOException {
        var file = Files.createDirectories(dir.resolve("rtl")).resolve("reg.v");
        var source = """
                // module description with "quotes"
                module custom_reg #(parameter rising=1) (output reg q, input d, input clk);
                  if (rising) always @(posedge clk) q <= d;
                  else always @(negedge clk) q <= d;
                endmodule
                """;
        Files.writeString(file, source);
        var netx = Files.writeString(dir.resolve("top.nx"), """
                @verilog("rtl/reg.v")
                component Cell(rising) : [clk, d] -> q {
                    wire clk of clock();
                    wire d, q of bit(1);
                    q <> REGISTER(rising) <> [clk, d];
                }
                component top : [clk, data] -> result {
                    wire clk of clock();
                    wire data, result of bit(2);
                    result[0] <> Cell(true) <> [clk, data[1]];
                    result[1] <> Cell(false) <> [clk, data[0]];
                }
                """);
        var builder = NXBuilder.from(Configuration.asDefault());
        var design = builder.load(netx).compileAndDump();
        var json = NotepadWriter.strOut();
        builder.printer(json).print(design);
        Files.move(file, dir.resolve("moved.v"));
        var copy = new ObjectMapper().readTree(json.toString());
        assertEquals(design, copy);
        assertEquals(2, copy.findValuesAsText("id").stream().filter("REGISTER"::equals).count());
        var out = NotepadWriter.strOut();
        new VerilogTransformer(out, copy).parse();
        var rtl = out.toString();
        assertEquals(1, rtl.lines().filter(line -> line.startsWith("module custom_reg ")).count());
        assertTrue(rtl.contains("custom_reg #(.rising(1'b0))"));
        assertTrue(rtl.contains("custom_reg #(.rising(1'b1))"));
        assertTrue(rtl.contains(".d(_1[1])"));
        assertTrue(rtl.contains(".q(_2[0])"));
        assertFalse(rtl.contains("__reg_"));
        assertThrows(CompileCancellationException.class, () -> builder.load(netx).compileAndDump());
    }

    @Test
    void testAdder() throws IOException {
        test("adder");
    }

    @Test
    void testDivideBy3() throws IOException {
        test("divide_by_3");
    }

    @Test
    void testSimpleTimer() throws IOException {
        test("simple_timer");
    }

    @Test
    void testNestedType() throws IOException {
        test("nested_type");
    }

    @Test
    void testAsync() throws IOException {
        test("async");
    }

    @Test
    void testRegisterOutputSelector() throws IOException {
        var design = new ObjectMapper().readTree("""
                {
                  "design": {
                    "type": "component",
                    "id": "top",
                    "loc": "test.nx:1:0",
                    "input": ["clk@0", "in@1"],
                    "output": ["out@2"],
                    "members": [
                      { "type": "clock", "id": "clk@0", "loc": "test.nx:2:9" },
                      { "type": "wire", "width": 1, "id": "in@1", "loc": "test.nx:2:14" },
                      { "type": "wire", "width": 4, "id": "out@2", "loc": "test.nx:2:18" },
                      {
                        "type": "builtin",
                        "id": "REGISTER",
                        "loc": "test.nx:3:7",
                        "input": ["clk@0", "in@1"],
                        "output": ["out@2[3]"],
                        "attribute": { "pos_edge": "true" }
                      }
                    ]
                  }
                }
                """);
        var notepad = NotepadWriter.strOut();
        new VerilogTransformer(notepad, design).parse();
        assertTrue(notepad.toString().contains("always @(posedge _0) __reg__2[3] <= _1;"));
    }

    @Test
    void testMixedDrivers() {
        var design = NXBuilder.from(Configuration.asDefault()).load("""
                application cdc;
                component top : [clk, x, z] -> p {
                    wire clk of clock(B);
                    wire x, z of bit(1);
                    wire p of bit(2);
                    p[0] <> SYNC <> [clk, x];
                    p[1] <> REGISTER(true) <> [clk, z];
                }
                """).compileAndDump();
        var notepad = NotepadWriter.strOut();
        new VerilogTransformer(notepad, design).parse();
        var rtl = notepad.toString();
        assertTrue(rtl.contains(".dout(_3[0])"));
        assertTrue(rtl.contains("assign _3[1] = __reg__3[1];"));
        assertFalse(rtl.contains("assign _3 = "));
    }

    @Test
    void testSyncPrimitive() {
        var design = NXBuilder.from(Configuration.asDefault()).load("""
                application cdc;
                component top : [clk, din] -> [dout, flag] {
                    wire clk of clock(B);
                    wire din of bit(5);
                    wire dout of bit(4);
                    wire flag of bit(1);
                    dout <> SYNC <> [clk, din[4:1]];
                    flag <> SYNC <> [clk, din[0]];
                }
                """).compileAndDump();
        var notepad = NotepadWriter.strOut();
        new VerilogTransformer(notepad, design).parse();
        var rtl = notepad.toString();
        assertTrue(rtl.contains("netx_sync #(.WIDTH(4), .STAGE(2)) __sync_0 (.clk(_0), .din(_1[4:1]), .dout(_2));"));
        assertTrue(rtl.contains("netx_sync #(.WIDTH(1), .STAGE(2)) __sync_1 (.clk(_0), .din(_1[0]), .dout(_3));"));
        assertEquals(1, rtl.lines().filter(line -> line.startsWith("module netx_sync ")).count());
        assertTrue(rtl.contains("always @(posedge clk)"));
        assertTrue(rtl.contains("assign dout = pipe[STAGE-1];"));
    }

    @Test
    void testSyncStageRoundTrip() {
        var design = NXBuilder.from(Configuration.asDefault()).load("""
                application cdc;
                component top : [clk, x, y] -> [p, q] {
                    wire clk of clock(B);
                    wire x, y, p, q of bit(1);
                    p <> SYNC(3) <> [clk, x];
                    q <> SYNC(stage=4) <> [clk, y];
                }
                """).compileAndDump();
        var graph = new GraphTransformer(NotepadWriter.strOut(), design);
        graph.parse();
        graph.rewrite();
        var notepad = NotepadWriter.strOut();
        new VerilogTransformer(notepad, graph.dumpNxon()).parse();
        var rtl = notepad.toString();
        assertTrue(rtl.contains(".STAGE(3)"), rtl);
        assertTrue(rtl.contains(".STAGE(4)"), rtl);
    }

    @Test
    void testLegacySync() {
        var design = NXBuilder.from(Configuration.asDefault()).load("""
                application cdc;
                component top : [clk, x] -> y {
                    wire clk of clock(B);
                    wire x, y of bit(1);
                    y <> SYNC <> [clk, x];
                }
                """).compileAndDump();
        var sync = (ObjectNode) design.findParent("attribute");
        assertEquals("2", sync.path("attribute").path("stage").asText());
        sync.remove("attribute");
        var notepad = NotepadWriter.strOut();
        new VerilogTransformer(notepad, design).parse();
        assertTrue(notepad.toString().contains(".STAGE(2)"));
    }

    private static void test(String other) throws IOException {
        var design = NXBuilder.from(Configuration.asDefault())
                .load(TEST_DIR.resolve(other + ".nx")).compileAndDump();
        if (GENERATE_EXPECTED) {
            var notepad = NotepadWriter.pathOut(EXPECTED_DIR.resolve(other + ".v"));
            new VerilogTransformer(notepad, design).parse();
        } else {
            var notepad = NotepadWriter.strOut();
            new VerilogTransformer(notepad, design).parse();
            assertEquals(Files.readString(EXPECTED_DIR.resolve(other + ".v")), notepad.toString());
        }
    }
}
