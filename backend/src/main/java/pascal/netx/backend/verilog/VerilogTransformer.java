package pascal.netx.backend.verilog;

import com.fasterxml.jackson.databind.JsonNode;
import pascal.netx.backend.*;
import pascal.netx.util.exception.ShallNotReachHereError;
import pascal.netx.util.lang.BitVector;
import pascal.netx.util.lang.BuiltinComponent;
import pascal.netx.util.nxon.NxonType;
import pascal.netx.util.print.NotepadWriter;

import java.util.*;

public final class VerilogTransformer extends AbstractNxonTransformer {

    private static final String BAR = "=".repeat(30);

    public static final Set<String> VERILOG_KEYWORDS;

    static {
        VERILOG_KEYWORDS = new HashSet<>();
        VERILOG_KEYWORDS.addAll(Arrays.asList(
                "always", "and", "assign", "automatic", "begin", "buf", "bufif0", "bufif1",
                "case", "casex", "casez", "cell", "cmos", "config", "deassign", "default",
                "defparam", "design", "disable", "edge", "else", "end", "endcase", "endconfig",
                "endfunction", "endgenerate", "endmodule", "endprimitive", "endspecify", "endtable", "endtask", "event",
                "for", "force", "forever", "fork", "function", "generate", "genvar", "highz0",
                "highz1", "if", "ifnone", "incdir", "include", "initial", "inout", "input",
                "instance", "integer", "join", "large", "liblist", "library", "localparam", "macromodule",
                "medium", "module", "nand", "negedge", "nmos", "nor", "noshowcancelled", "not",
                "notif0", "notif1", "or", "output", "parameter", "pmos", "posedge", "primitive",
                "pull0", "pull1", "pulldown", "pullup", "pulsestyle_onevent", "pulsestyle_ondetect", "rcmos", "real",
                "realtime", "reg", "release", "repeat", "rnmos", "rpmos", "rtran", "rtranif0",
                "rtranif1", "scalared", "showcancelled", "signed", "small", "specify", "specparam", "strong0",
                "strong1", "supply0", "supply1", "table", "task", "time", "tran", "tranif0",
                "tranif1", "tri", "tri0", "tri1", "triand", "trior", "trireg", "unsigned",
                "use", "uwire", "vectored", "wait", "wand", "weak0", "weak1", "while",
                "wire", "wor", "xnor", "xor"
        ));
    }

    public static String escape(String str) {
        if (!VERILOG_KEYWORDS.contains(str)) {
            return str;
        }
        return "\\" + str + " ";
    }

    private final HashSet<Integer> globalIn = new HashSet<>();
    private final HashSet<Integer> globalOut = new HashSet<>();
    private final List<String> extraDeclarations = new ArrayList<>();
    private final List<String> extraAssignments = new ArrayList<>();
    private final List<String> registerDeclarations = new ArrayList<>();
    private final Map<WireReference, Integer> wireWidths = new HashMap<>();
    private final Map<WireReference, String> wireLocs = new HashMap<>();
    private final Map<WireReference, String> registerTemps = new HashMap<>();
    private final Set<String> modules = new LinkedHashSet<>();
    private int instanceCount;
    private final String syncModule;
    private int syncCount;

    public VerilogTransformer(NotepadWriter notepad, JsonNode json) {
        super(notepad, json);
        var name = "netx_sync";
        while (name.equals(json.path("design").path("id").asText()) || json.path("verilog_sources").has(name)) {
            name += "_impl";
        }
        syncModule = name;
    }

    private static String parseWidth(int width) {
        if (width == 1) {
            return "";
        }
        return String.format("[%d:0] ", width - 1);
    }

    @Override
    public void parse() {
        var node = json.get("design");
        notepad.print("module ");
        collectWireWidths(node);
        prepareGlobalIO(node);
        collectRegisterTemps(node);
        notepad.newLine();
        notepad.println("/*%s DATA %s*/".formatted(BAR, BAR));
        notepad.newLine();
        extraDeclarations.forEach(notepad::println);
        parseComponent(node, ParseMode.DATA);
        if (!registerDeclarations.isEmpty()) {
            notepad.newLine();
            registerDeclarations.forEach(notepad::println);
        }
        notepad.newLine();
        notepad.println("/*%s CONNECTION %s*/".formatted(BAR, BAR));
        notepad.newLine();
        extraAssignments.forEach(notepad::println);
        parseComponent(node, ParseMode.CONNECTION);
        notepad.println("endmodule");
        emitSyncModule();
        for (var name : modules) {
            notepad.newLine();
            notepad.println(json.required("verilog_sources").required(name).textValue());
        }
        notepad.flush();
    }

    private void prepareGlobalIO(JsonNode node) {
        notepad.print(escape(json.get("design").get("id").textValue()));
        notepad.println("(");
        notepad.incIndent();
        Set<String> io = new LinkedHashSet<>();
        processIOPorts(node, "input", io, globalIn);
        processIOPorts(node, "output", io, globalOut);
        notepad.println(String.join(", ", io));
        notepad.decIndent();
        notepad.println(");");
    }

    private void processIOPorts(JsonNode node, String portType, Set<String> io, HashSet<Integer> globalSet) {
        NxonParseUtils.streamOf(node, portType)
                .map(JsonNode::textValue)
                .map(Reference::from)
                .forEach(ref -> {
                    switch (ref) {
                        case WireReference wireRef when wireRef.hasSelector() -> {
                            String tempName = "io" + wireRef.dump().replaceAll("[\\[\\].:]", "_");
                            addTempPort(portType, io, tempName, parseSelectorWidth(wireRef.selector()), wireRef.dump());
                        }
                        case WireReference wire -> {
                            if (io.add(wire.dump())) {
                                globalSet.add(wire.id());
                            } else {
                                addTempPort(portType, io, wire.dump(), wireWidths.get(wire), wire.dump());
                            }
                        }
                        case ValueReference valueRef -> {
                            int width = BitVector.parse(valueRef.constant()).size();
                            String tempName = "io_cons" + extraDeclarations.size();
                            addTempPort(portType, io, tempName, width, valueRef.dump());
                        }
                    }
                });
    }

    private void addTempPort(String portType, Set<String> io, String tempName, int width, String target) {
        if (!io.add(tempName)) {
            tempName = "io_alias" + io.size();
            io.add(tempName);
        }
        extraDeclarations.add("%s wire %s%s;".formatted(portType, parseWidth(width), tempName));
        if (portType.equals("input")) {
            extraAssignments.add("assign %s = %s;".formatted(target, tempName));
        } else {
            extraAssignments.add("assign %s = %s;".formatted(tempName, target));
        }
    }

    private int parseSelectorWidth(String selector) {
        String content = selector.replace("[", "").replace("]", "");
        if (content.contains(":")) {
            String[] parts = content.split(":");
            int msb = Integer.parseInt(parts[0].trim());
            int lsb = Integer.parseInt(parts[1].trim());
            return Math.abs(msb - lsb) + 1;
        }
        return 1;
    }

    private void parseComponent(JsonNode node, ParseMode mode) {
        printComponentHeader(node, mode);
        notepad.incIndent();
        if (!node.has("verilog")) {
            parseMembers(node, mode);
        } else if (mode == ParseMode.DATA) {
            declarePorts(node, portIds(node));
        } else {
            emitInstance(node);
        }
        notepad.decIndent();
        printComponentTail(node);
    }

    private static Set<Integer> portIds(JsonNode node) {
        var ports = new HashSet<Integer>();
        for (var field : List.of("input", "output")) {
            for (var arg : node.get(field)) {
                if (Reference.from(arg.textValue()) instanceof WireReference wire) {
                    ports.add(wire.id());
                }
            }
        }
        return ports;
    }

    private void declarePorts(JsonNode node, Set<Integer> ports) {
        for (var sub : node.path("members")) {
            switch (NxonType.typeOf(sub)) {
                case COMPONENT, BUILTIN -> declarePorts(sub, ports);
                case WIRE, CLOCK -> {
                    var ref = (WireReference) Reference.from(sub.get("id").textValue());
                    if (ports.contains(ref.id())) {
                        if (sub.has("width")) {
                            parseWire(sub);
                        } else {
                            parseClock(sub);
                        }
                    }
                }
            }
        }
    }

    private void emitInstance(JsonNode node) {
        var module = node.get("verilog").textValue();
        modules.add(module);
        notepad.print(module);
        if (node.has("attribute")) {
            var params = new StringJoiner(", ", " #(", ")");
            for (var entry : node.get("attribute").properties()) {
                var value = switch (entry.getValue().textValue()) {
                    case "true" -> "1'b1";
                    case "false" -> "1'b0";
                    default -> entry.getValue().textValue();
                };
                params.add(".%s(%s)".formatted(escape(entry.getKey()), value));
            }
            notepad.print(params.toString());
        }
        var args = new ArrayList<>(getArgList(node, "input"));
        args.addAll(getArgList(node, "output"));
        var ports = node.get("port_names");
        notepad.println(" __inst_%d (".formatted(instanceCount++));
        notepad.incIndent();
        for (int i = 0; i < args.size(); i++) {
            var name = escape(ports.get(i).textValue());
            notepad.println(".%s(%s)%s".formatted(name, args.get(i), i + 1 == args.size() ? "" : ","));
        }
        notepad.decIndent();
        notepad.println(");");
    }

    private void printComponentHeader(JsonNode node, ParseMode mode) {
        switch (mode) {
            case DATA -> notepad.println("/* %s; %s */".formatted(node.get("id"), node.get("loc")));
            case CONNECTION -> {
                notepad.println("/*");
                notepad.incIndent();
                notepad.print("COMPONENT ");
                notepad.println("%s; %s".formatted(node.get("id"), node.get("loc")));
                notepad.println("input: %s".formatted(String.join(", ",
                        NxonParseUtils.streamOf(node, "input").map(JsonNode::textValue).toList())));
                notepad.println("output: %s".formatted(String.join(", ",
                        NxonParseUtils.streamOf(node, "output").map(JsonNode::textValue).toList())));
                printAttributes(node);
                notepad.decIndent();
                notepad.println("*/");
            }
        }
    }

    private void printComponentTail(JsonNode node) {
        notepad.println("/* END %s; %s */".formatted(node.get("id"), node.get("loc")));
    }

    private void printAttributes(JsonNode node) {
        if (node.has("attribute")) {
            var attributes = new StringJoiner(", ", "attribute: { ", " }");
            for (var entry : node.get("attribute").properties()) {
                attributes.add("%s: %s".formatted(entry.getKey(), entry.getValue()));
            }
            notepad.println(attributes.toString());
        }
    }

    private void parseMembers(JsonNode node, ParseMode mode) {
        if (node.has("members")) {
            for (var sub : node.get("members")) {
                switch (NxonType.typeOf(sub)) {
                    case WIRE -> {
                        if (mode == ParseMode.DATA) {
                            parseWire(sub);
                        }
                    }
                    case CLOCK -> {
                        if (mode == ParseMode.DATA) {
                            parseClock(sub);
                        }
                    }
                    case BUILTIN -> parseBuiltin(sub, mode);
                    case COMPONENT -> parseComponent(sub, mode);
                }
            }
        }
    }

    private void collectWireWidths(JsonNode node) {
        if (!node.has("members")) {
            return;
        }
        for (var sub : node.get("members")) {
            switch (NxonType.typeOf(sub)) {
                case WIRE -> {
                    var ref = ((WireReference) Reference.from(sub.get("id").textValue())).withoutSelector();
                    wireWidths.put(ref, sub.get("width").intValue());
                    if (sub.has("loc")) {
                        wireLocs.put(ref, sub.get("loc").textValue());
                    }
                }
                case CLOCK -> {
                    var ref = ((WireReference) Reference.from(sub.get("id").textValue())).withoutSelector();
                    wireWidths.put(ref, 1);
                    if (sub.has("loc")) {
                        wireLocs.put(ref, sub.get("loc").textValue());
                    }
                }
                case BUILTIN, COMPONENT -> collectWireWidths(sub);
            }
        }
    }

    private void collectRegisterTemps(JsonNode node) {
        if (node.has("verilog") || !node.has("members")) {
            return;
        }
        for (var sub : node.get("members")) {
            switch (NxonType.typeOf(sub)) {
                case BUILTIN -> {
                    var builtin = BuiltinComponent.of(sub.get("id").textValue());
                    if (builtin == BuiltinComponent.REGISTER || builtin == BuiltinComponent.ASYNC_REGISTER) {
                        var ref = (WireReference) Reference.from(sub.get("output").get(0).textValue());
                        var temp = declareRegisterTemp(ref.withoutSelector());
                        extraAssignments.add("assign %s = %s%s;".formatted(ref.dump(), temp, ref.selector()));
                    }
                    collectRegisterTemps(sub);
                }
                case COMPONENT -> collectRegisterTemps(sub);
                case WIRE, CLOCK -> { /* ignored */ }
            }
        }
    }

    private void parseWire(JsonNode node) {
        var ref = (WireReference) Reference.from(node.get("id").textValue());
        if (globalIn.contains(ref.id())) {
            notepad.print("input ");
        } else if (globalOut.contains(ref.id())) {
            notepad.print("output ");
        }
        notepad.print("wire ");
        notepad.print(parseWidth(node.get("width").intValue()));
        notepad.print(ref.dump());
        notepad.print("; // ");
        notepad.print("%s:".formatted(node.get("loc").textValue()));
        notepad.println(ref.name());
    }

    private void parseClock(JsonNode node) {
        var ref = (WireReference) Reference.from(node.get("id").textValue());
        if (globalIn.contains(ref.id())) {
            notepad.print("input ");
        } else if (globalOut.contains(ref.id())) {
            notepad.print("output ");
        }
        notepad.print("wire ");
        notepad.print(ref.dump());
        notepad.print("; // CLOCK ");
        notepad.print("%s:".formatted(node.get("loc").textValue()));
        notepad.println(ref.name());
    }

    private void parseBuiltin(JsonNode node, ParseMode mode) {
        parseMembers(node, mode);
        if (mode == ParseMode.CONNECTION) {
            var builtin = BuiltinComponent.of(node.get("id").textValue());
            var input = getArgList(node, "input");
            var output = getArgList(node, "output");
            switch (builtin) {
                case REGISTER -> parseRegister(node, input);
                case ASYNC_REGISTER -> parseAsyncRegister(node, input);
                case SYNC -> parseSync(node, input);
                default -> parseCombinational(builtin, output, input);
            }
            notepad.println(" // %s".formatted(node.get("loc").textValue()));
        }
    }

    private void emitSyncModule() {
        if (syncCount == 0) {
            return;
        }
        notepad.newLine();
        notepad.println("""
                module %s #(parameter WIDTH = 1, parameter STAGE = 2) (
                  input wire clk,
                  input wire [WIDTH-1:0] din,
                  output wire [WIDTH-1:0] dout
                );
                  (* ASYNC_REG = "TRUE" *) reg [WIDTH-1:0] pipe [0:STAGE-1];
                  integer i;
                  always @(posedge clk) begin
                    pipe[0] <= din;
                    for (i = 1; i < STAGE; i = i + 1) begin
                      pipe[i] <= pipe[i-1];
                    end
                  end
                  assign dout = pipe[STAGE-1];
                endmodule""".formatted(syncModule));
    }

    private void parseSync(JsonNode node, List<String> input) {
        var out = (WireReference) Reference.from(node.get("output").get(0).textValue());
        int width = out.hasSelector() ? parseSelectorWidth(out.selector()) : wireWidths.get(out);
        int stage = NxonParseUtils.syncStage(node);
        notepad.print("%s #(.WIDTH(%d), .STAGE(%d)) __sync_%d (.clk(%s), .din(%s), .dout(%s));"
                .formatted(syncModule, width, stage, syncCount++, input.get(0), input.get(1), out.dump()));
    }

    private void parseRegister(JsonNode node, List<String> input) {
        boolean pos_edge = node.get("attribute").get("pos_edge").textValue().equals("true");
        String sensitive = pos_edge ? "posedge " : "negedge ";
        String tempReg = registerTargetOf(node.get("output").get(0).textValue());
        notepad.print("always @(%s%s) ".formatted(sensitive, input.get(0)));
        notepad.print("%s <= %s;".formatted(tempReg, input.get(1)));
    }

    private void parseAsyncRegister(JsonNode node, List<String> input) {
        boolean pos_edge = node.get("attribute").get("pos_edge").textValue().equals("true");
        boolean high_rst = node.get("attribute").get("high_rst").textValue().equals("true");
        String rst_value = node.get("attribute").get("rst_value").textValue();
        String clk_sensitive = pos_edge ? "posedge " : "negedge ";
        String rst_sensitive = high_rst ? "posedge " : "negedge ";
        String tempReg = registerTargetOf(node.get("output").get(0).textValue());
        notepad.println("always @(%s%s or %s%s) begin".formatted(clk_sensitive, input.get(0), rst_sensitive, input.get(1)));
        notepad.incIndent();
        notepad.print("if (%s%s) ".formatted(high_rst ? "" : "~", input.get(1)));
        notepad.println("%s <= %s;".formatted(tempReg, rst_value));
        notepad.println("else %s <= %s;".formatted(tempReg, input.get(2)));
        notepad.decIndent();
        notepad.print("end");
    }

    private String registerTargetOf(String target) {
        var ref = (WireReference) Reference.from(target);
        return registerTemps.get(ref.withoutSelector()) + ref.selector();
    }

    private String declareRegisterTemp(WireReference ref) {
        return registerTemps.computeIfAbsent(ref, key -> {
            Integer width = wireWidths.get(key);
            if (width == null) {
                throw new ShallNotReachHereError();
            }
            String tempReg = "__reg_" + key.dump().replaceAll("[^A-Za-z0-9_]", "_");
            String loc = wireLocs.get(key);
            String comment = loc == null
                    ? " // %s".formatted(key.dump())
                    : " // %s (%s)".formatted(key.dump(), loc);
            registerDeclarations.add("reg %s%s;%s".formatted(parseWidth(width), tempReg, comment));
            return tempReg;
        });
    }

    private void parseCombinational(BuiltinComponent builtin, List<String> output, List<String> input) {
        notepad.print("assign %s = ".formatted(output.getFirst()));
        switch (builtin) {
            case NOT -> {
                notepad.print("~");
                notepad.print(input.getFirst());
            }
            case CONCAT -> {
                notepad.print("{");
                notepad.print(String.join(", ", input));
                notepad.print("}");
            }
            case CAST -> {
                notepad.print("$signed(");
                notepad.print(input.getFirst());
                notepad.print(")");
            }
            case UCAST, TO, AS_CLK, AS_BIT -> notepad.print(input.getFirst());
            case NOR, NAND, XNOR -> {
                var delimiter = switch (builtin) {
                    case NOR -> " | ";
                    case NAND -> " & ";
                    case XNOR -> " ^ ";
                    default -> throw new ShallNotReachHereError();
                };
                notepad.print("~(");
                notepad.print(String.join(delimiter, input));
                notepad.print(")");
            }
            default -> {
                var delimiter = " %s ".formatted(BuiltinComponent.VERILOG_OP.get(builtin));
                notepad.print(String.join(delimiter, input));
            }
        }
        notepad.print(";");
    }

    private List<String> getArgList(JsonNode node, String field) {
        return NxonParseUtils.streamOf(node, field)
                .map(JsonNode::textValue)
                .map(Reference::from)
                .map(Reference::dump)
                .toList();
    }

    enum ParseMode {
        DATA, CONNECTION
    }
}
