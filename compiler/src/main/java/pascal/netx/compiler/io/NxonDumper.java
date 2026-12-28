package pascal.netx.compiler.io;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import pascal.netx.compiler.model.ast.element.ComponentNode;
import pascal.netx.compiler.model.circuit.Entity;
import pascal.netx.compiler.model.circuit.scope.Attributes;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.scope.Scope;
import pascal.netx.compiler.model.circuit.signal.*;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.model.type.Hole;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.util.exception.ShallNotReachHereError;
import pascal.netx.util.lang.BuiltinComponent;
import pascal.netx.util.lang.Identifier;
import pascal.netx.util.lang.SourceLoc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static pascal.netx.util.lang.BuiltinComponent.ATTRIBUTED;

public final class NxonDumper {
    private static final Pattern MODULE = Pattern.compile("\\bmodule\\s+([a-zA-Z_][a-zA-Z_0-9]*)\\b");
    private static final Pattern PORT = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*");

    private final PackageScope design;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final Map<Wire, Integer> indexer = new HashMap<>();
    private final Map<Path, String> modules = new HashMap<>();
    private final ObjectNode verilogSources = createObjectNode();

    public NxonDumper(PackageScope scope) {
        this.design = scope;
    }

    private static void setType(ObjectNode node, String type) {
        node.put("type", type);
    }

    private static void setDefID(ObjectNode node, Identifier id, SourceLoc loc) {
        node.put("id", id.name());
        node.put("loc", loc.toString());
    }

    private static void setBuiltinID(ObjectNode node, Identifier id, SourceLoc loc) {
        node.put("id", id.name());
        node.put("loc", loc.toString());
    }

    private static ArrayNode makeArrayIn(ObjectNode node, String key) {
        return node.putArray(key);
    }

    private static ArrayNode makeMembersIn(ObjectNode node) {
        return makeArrayIn(node, "members");
    }

    public ObjectNode dump() {
        var result = createObjectNode();
        var design_node = dumperOf(design.getTop()).dump();

        result.put("total", indexer.size());
        var input = makeArrayIn(result, "top_input");
        var output = makeArrayIn(result, "top_output");
        var signature = design.getTop().getSignature();
        signature.inputs().stream().map(this::dumpTopPort).forEach(input::add);
        signature.outputs().stream().map(this::dumpTopPort).forEach(output::add);
        result.putIfAbsent("design", design_node);
        if (!verilogSources.isEmpty()) {
            result.set("verilog_sources", verilogSources);
        }
        return result;
    }

    private String loadVerilog(Path path, SourceLoc loc) {
        try {
            var source = Files.readString(path);
            var declaration = MODULE.matcher(source.replaceAll("(?s)/\\*.*?\\*/|//[^\\n]*", " "));
            if (!declaration.find()) {
                throw new IOException("Expected a Verilog module");
            }
            var name = declaration.group(1);
            if (declaration.find()) {
                throw new IOException("Expected a single Verilog module");
            }
            if (name.equals(design.getTop().getIdentifier().name())
                    || verilogSources.has(name) && !source.equals(verilogSources.get(name).textValue())) {
                throw new IOException("Conflicting Verilog module " + name);
            }
            verilogSources.put(name, source);
            return name;
        } catch (IOException e) {
            Logger.error(loc, "Cannot load @verilog file {} ({})", path, e.getMessage());
            throw new CompileCancellationException();
        }
    }

    private String dumpTopPort(Signal signal) {
        return switch (signal) {
            case Wire wire -> wire.getIdentifier().name();
            case Value value -> value.toString();
            case Access access -> dumpTopPort(access.base()) + access.selector();
            default -> throw new ShallNotReachHereError("Should be eliminated by CompositionBlaster");
        };
    }

    private ComponentDumper dumperOf(ComponentScope scope) {
        return new ComponentDumper(scope);
    }

    private ObjectNode createObjectNode() {
        return objectMapper.createObjectNode();
    }

    static private Collection<Wire> getDefinedWiresIn(ComponentScope scope) {
        var wires = new ArrayList<Wire>();
        scope.forEachEntity(entity -> {
            if (entity instanceof Wire wire && isDefinedIn(scope, wire)) {
                wires.add(wire);
            }
        });
        return wires;
    }

    static private Set<Wire> getReferencedWiresIn(ComponentScope scope) {
        var wires = new LinkedHashSet<Wire>();
        scope.getInputs().forEach(signal -> collectReferencedWires(signal, wires));
        scope.getOutputs().forEach(signal -> collectReferencedWires(signal, wires));
        collectReferencedWires(scope.getAttributes(), wires);
        scope.getAliases().forEach(alias -> {
            collectReferencedWires(alias.lhs(), wires);
            collectReferencedWires(alias.rhs(), wires);
        });
        scope.getChildren().stream()
                .map(ComponentScope.class::cast)
                .forEach(child -> {
                    child.getInputs().forEach(signal -> collectReferencedWires(signal, wires));
                    child.getOutputs().forEach(signal -> collectReferencedWires(signal, wires));
                    collectReferencedWires(child.getAttributes(), wires);
                });
        return wires;
    }

    static private void collectReferencedWires(Attributes attributes, Set<Wire> wires) {
        if (attributes == null) {
            return;
        }
        for (var entry : attributes.entrySet()) {
            collectReferencedWires(entry.getValue(), wires);
        }
    }

    static private void collectReferencedWires(Entity entity, Set<Wire> wires) {
        if (entity instanceof Signal signal) {
            collectReferencedWires(signal, wires);
        }
    }

    static private void collectReferencedWires(Signal signal, Set<Wire> wires) {
        switch (signal) {
            case Wire wire -> wires.add(wire);
            case Access access -> wires.add(access.base());
            case Composition composition -> composition.getElements()
                    .forEach(data -> collectReferencedWires(data, wires));
            case Value _ -> {
                // Constants do not need declarations.
            }
        }
    }

    static private boolean isDefinedIn(ComponentScope component, Wire wire) {
        Scope scope = wire.getParent();
        while (scope != null) {
            if (scope.equals(component)) {
                return true;
            }
            scope = scope.getParent();
        }
        return false;
    }

    private class ComponentDumper {
        private final ComponentScope component;

        private ComponentDumper(ComponentScope component) {
            this.component = component;
        }

        public ObjectNode dump() {
            var result = createObjectNode();
            setType(result, "component");
            setDefID(result, component.getIdentifier(), component.getSourceLoc());

            dumpInstIO(result, "input", component.getInputs());
            dumpInstIO(result, "output", component.getOutputs());
            if (component.hasAttributes()) {
                dumpInstAttr(result, component.getAttributes());
            }
            dumpVerilog(result);

            List<ObjectNode> needDump = new LinkedList<>();
            var referenced = getReferencedWiresIn(component);
            getDefinedWiresIn(component).stream()
                    .filter(referenced::contains)
                    .forEach(wire -> needDump.add(defineWire(wire)));
            component.getChildren().stream()
                    .map(ComponentScope.class::cast)
                    .forEach(child -> {
                        var instID = child.getIdentifier();
                        if (BuiltinComponent.isBuiltin(instID)) {
                            needDump.add(instantiateBuiltin(child, instID));
                        } else if (!child.isInterface()) {
                            needDump.add(dumperOf(child).dump());
                        }
                    });
            component.getAliases().stream()
                    .map(this::dumpAlias)
                    .forEach(needDump::add);
            if (!needDump.isEmpty()) {
                var members = makeMembersIn(result);
                needDump.forEach(members::add);
            }
            return result;
        }

        private void dumpVerilog(ObjectNode node) {
            var signature = component.getSignature();
            if (signature == null || !(signature.caller().getDefinition() instanceof ComponentNode def)
                    || def.getVerilog() == null) {
                return;
            }
            var file = def.getVerilog();
            var module = modules.computeIfAbsent(file, path -> loadVerilog(path, def.getSourceLoc()));
            var attributes = component.getAttributes();
            if (!component.hasAttributes() && !def.getAttributes().isEmpty()) {
                attributes = Attributes.from(def, signature.caller().getArgList());
                dumpInstAttr(node, attributes);
            }
            if (attributes != null) {
                for (var entry : attributes.entrySet()) {
                    if (!(entry.getValue() instanceof VectorValue || entry.getValue() instanceof BooleanValue)) {
                        Logger.error(def.getSourceLoc(), "@verilog parameter {} must be a constant bit vector or boolean", entry.getKey());
                        throw new CompileCancellationException();
                    }
                }
            }
            var names = Stream.concat(signature.inputs().stream(), signature.outputs().stream())
                    .map(NxonDumper.this::dumpTopPort).toList();
            if (names.stream().anyMatch(name -> !PORT.matcher(name).matches())
                    || new HashSet<>(names).size() != names.size()) {
                Logger.error(def.getSourceLoc(), "@verilog requires distinct, individually named ports");
                throw new CompileCancellationException();
            }
            var connected = new HashSet<>(component.getInputs());
            if (component.getOutputs().stream().anyMatch(out -> out instanceof Value || !connected.add(out))) {
                return;
            }
            node.put("verilog", module);
            names.forEach(node.putArray("port_names")::add);
        }

        private ObjectNode dumpAlias(ComponentScope.Alias alias) {
            var result = createObjectNode();
            setType(result, "builtin");
            setDefID(result, Identifier.of("TO"), component.getSourceLoc());
            dumpInstIO(result, "input", List.of(alias.rhs()));
            dumpInstIO(result, "output", List.of(alias.lhs()));
            return result;
        }

        private ObjectNode instantiateBuiltin(ComponentScope sub, Identifier instID) {
            var builtin = createObjectNode();
            setType(builtin, "builtin");
            setBuiltinID(builtin, instID, sub.getSourceLoc());
            dumpInstIO(builtin, "input", sub.getInputs());
            dumpInstIO(builtin, "output", sub.getOutputs());
            if (ATTRIBUTED.contains(BuiltinComponent.of(instID))) {
                dumpInstAttr(builtin, sub.getAttributes());
            }
            var referenced = getReferencedWiresIn(sub);
            List<Wire> needDump = getDefinedWiresIn(sub).stream()
                    .filter(referenced::contains)
                    .toList();
            if (!needDump.isEmpty()) {
                var subarray = makeMembersIn(builtin);
                needDump.forEach(c -> subarray.add(defineWire(c)));
            }
            return builtin;
        }

        private void dumpInstAttr(ObjectNode node, Attributes attributes) {
            var result = createObjectNode();
            for (var entry : attributes.entrySet()) {
                if (entry.getValue() instanceof Signal signal) {
                    result.put(entry.getKey().name(), dumpVariable(signal));
                } else {
                    result.put(entry.getKey().name(), entry.getValue().toString());
                }
            }
            node.putIfAbsent("attribute", result);
        }

        private ObjectNode defineWire(Wire wire) {
            if (wire instanceof Clock clock) {
                return defineClock(clock);
            }

            var result = createObjectNode();
            setType(result, "wire");
            switch (wire.getType()) {
                case BitType type -> result.put("width", type.width());
                case Hole ignored -> throw new ShallNotReachHereError();
                default -> {
                    // do nothing for ArrayType and InterfaceType
                }
            }
            setWireID(result, wire);
            return result;
        }

        private ObjectNode defineClock(Clock clock) {
            var result = createObjectNode();
            setType(result, "clock");
            setWireID(result, clock);
            return result;
        }

        private void dumpInstIO(ObjectNode node, String port, List<Signal> sub) {
            var array = makeArrayIn(node, port);
            sub.stream().map(this::dumpVariable).forEach(array::add);
        }

        private String dumpVariable(Signal entity) {
            return switch (entity) {
                case Wire wire -> dumpWire(wire);
                case Value value -> dumpValue(value);
                case Access access -> dumpAccess(access);
                default -> throw new ShallNotReachHereError("Should be eliminated by CompositionBlaster");
            };
        }

        private String dumpWire(Wire wire) {
            return String.format("%s@%d", wire.getIdentifier().name(), indexOf(wire));
        }

        private int indexOf(Wire data) {
            return indexer.computeIfAbsent(data, _ -> indexer.size());
        }

        private String dumpValue(Value value) {
            return value.toString();
        }

        private String dumpAccess(Access access) {
            return dumpWire(access.base()) + access.selector();
        }

        private void setWireID(ObjectNode node, Wire wire) {
            node.put("id", dumpWire(wire));
            node.put("loc", wire.getSourceLoc().toString());
        }
    }
}
