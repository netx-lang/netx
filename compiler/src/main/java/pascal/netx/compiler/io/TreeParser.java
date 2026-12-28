package pascal.netx.compiler.io;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.TerminalNode;
import pascal.netx.compiler.antlr.NetXParser.*;
import pascal.netx.compiler.model.ast.ASTListener;
import pascal.netx.compiler.model.ast.ASTNode;
import pascal.netx.compiler.model.ast.PackageInfoNode;
import pascal.netx.compiler.model.ast.PackageNode;
import pascal.netx.compiler.model.ast.element.*;
import pascal.netx.compiler.model.ast.expr.*;
import pascal.netx.compiler.model.ast.expr.qualifier.BindingQualifier;
import pascal.netx.compiler.model.ast.expr.qualifier.FilterQualifier;
import pascal.netx.compiler.model.ast.expr.qualifier.GeneratorQualifier;
import pascal.netx.compiler.model.ast.expr.qualifier.Qualifier;
import pascal.netx.compiler.model.ast.expr.selector.BitSelector;
import pascal.netx.compiler.model.ast.expr.selector.PartSelector;
import pascal.netx.compiler.model.ast.expr.selector.Selector;
import pascal.netx.compiler.utils.CompileCancellationException;
import pascal.netx.compiler.utils.ParseCancellationException;
import pascal.netx.util.exception.ShallNotReachHereError;
import pascal.netx.util.lang.BitVector;
import pascal.netx.util.lang.Identifier;
import pascal.netx.util.lang.SourceLoc;
import pascal.netx.util.type.Pair;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class TreeParser {
    private final String fileName;

    public TreeParser(String fileName) {
        this.fileName = fileName;
    }

    public PackageNode parseDesign(DesignContext ctx) {
        PackageNode result = PackageNode.of(parsePackageInfo(ctx.header())).setSourceLoc(locationOf(ctx.getStart()));
        for (var child : ctx.children) {
            switch (child) {
                case Import_Context sub -> parseImportInto(sub, result);
                case ComponentContext sub -> parseComponentInto(sub, result);
                case InterfaceContext sub -> parseInterfaceInto(sub, result);
                case EnumContext sub -> parseEnumInto(sub, result);
                case HeaderContext _ -> {
                    // do nothing
                }
                default -> throw new ShallNotReachHereError();
            }
        }
        return result;
    }

    void parseImportInto(Import_Context ctx, PackageNode design) {
        parseImport(ctx).forEach(design::addDefinition);
    }

    void parseComponentInto(ComponentContext ctx, PackageNode design) {
        design.addDefinition(parseComponent(ctx));
    }

     void parseInterfaceInto(InterfaceContext ctx, PackageNode design) {
        design.addDefinition(parseInterface(ctx));
    }

    void parseEnumInto(EnumContext ctx, PackageNode design) {
        design.addDefinition(parseEnum(ctx));
    }

    EnumNode parseEnum(EnumContext ctx) {
        var iterator = ctx.ID().iterator();
        EnumNode result = EnumNode.of(parseIdentifier(iterator.next()));
        iterator.forEachRemaining(field -> result.addField(parseIdentifier(field)));
        if (ctx.number() != null) {
            for (var number : ctx.number()) {
                if (!(number instanceof BitVectorNumberContext bitCtx)) {
                    Logger.error(locationOf(number.getStart()), "Expected a bitvector number for enum");
                    throw new ParseCancellationException();
                }
                var value = parseBitVectorNumber(bitCtx);
                result.addValue(value.setSourceLoc(locationOf(number.getStart())));
            }
        }
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    PackageInfoNode parsePackageInfo(HeaderContext ctx) {
        if (ctx == null) {
            return PackageInfoNode.of(PackageInfoNode.Kind.APPLICATION, Identifier.ofDummy());
        }
        PackageInfoNode.Kind kind = switch (ctx.kind.getText()) {
            case "library" -> PackageInfoNode.Kind.LIBRARY;
            case "application" -> PackageInfoNode.Kind.APPLICATION;
            default -> throw new ShallNotReachHereError();
        };
        return PackageInfoNode.of(kind, parseIdentifier(ctx.ID()));
    }

    ComponentNode parseComponent(ComponentContext ctx) {
        var identifier = parseIdentifier(ctx.ID());
        var attributes = parseComponentAttributes(ctx);
        var type = parseComponentType(ctx.component_sig(), locationOf(ctx.getStart()));
        var result = ComponentNode.of(identifier, type, attributes,
                parseElements(ctx.component_body().element()),
                parseObligation(ctx.obligation()), ctx.file == null ? null : parseVerilog(ctx.file));
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    private Path parseVerilog(Token token) {
        var literal = token.getText();
        var file = Path.of(literal.substring(1, literal.length() - 1)).normalize();
        if (file.isAbsolute() || file.startsWith("..") || !file.toString().endsWith(".v")) {
            Logger.error(locationOf(token), "@verilog expects a relative .v file within the source directory");
            throw new ParseCancellationException();
        }
        return Path.of(token.getInputStream().getSourceName()).resolveSibling(file);
    }

    InterfaceNode parseInterface(InterfaceContext ctx) {
        var type = parseExpr(ctx.expression());
        var identifier = parseIdentifier(ctx.ID());
        var attributes = parseInterfaceAttributes(ctx);
        var result = InterfaceNode.of(identifier, type, attributes, parseElements(ctx.component_body().element()));
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    List<ImportNode> parseImport(Import_Context ctx) {
        return switch (ctx.reference()) {
            case CommonRefContext refCtx -> parseCommonImport(ctx, refCtx);
            case WildcardRefContext refCtx -> parseWildcardImport(ctx, refCtx);
            default -> throw new ShallNotReachHereError();
        };
    }

    private List<ImportNode> parseWildcardImport(Import_Context ctx, WildcardRefContext refCtx) {
        return List.of(
                ImportNode.ofWildcard(
                        refCtx.ID().stream().map(this::parseIdentifier).toList()
                ).setSourceLoc(locationOf(ctx.getStart()))
        );
    }

    private List<ImportNode> parseCommonImport(Import_Context ctx, CommonRefContext refCtx) {
        var prefix = refCtx.ID().stream().map(this::parseIdentifier).toList();
        List<ImportNode> results;
        if (refCtx.reference_set() != null) {
            results = refCtx.reference_set().ID().stream()
                    .map(this::parseIdentifier)
                    .map(id -> new ArrayList<>(prefix) {{
                        add(id);
                    }})
                    .map(ImportNode::of)
                    .toList();
        } else {
            results = List.of(ImportNode.of(prefix));
        }
        if (ctx.alias() != null) {
            parseImportAlias(ctx.alias(), results);
        }
        results.forEach(stmt -> stmt.setSourceLoc(locationOf(ctx.getStart())));
        return results;
    }

    private void parseImportAlias(AliasContext ctx, List<ImportNode> results) {
        List<Identifier> aliasID;
        if (ctx.ID() != null) {
            aliasID = List.of(parseIdentifier(ctx.ID()));
        } else {
            aliasID = ctx.reference_set().ID().stream().map(this::parseIdentifier).toList();
        }
        if (aliasID.size() != results.size()) {
            Logger.error(locationOf(ctx.getStart()), "Unmatched number of import alias");
            throw new CompileCancellationException();
        }
        var iter = aliasID.iterator();
        results.forEach(stmt -> stmt.setAlias(iter.next()));
    }

    List<Identifier> parseInterfaceAttributes(InterfaceContext ctx) {
        if (ctx.attributes() == null) {
            return List.of();
        }
        return ctx.attributes().ID().stream()
                .map(this::parseIdentifier).toList();
    }

    List<Identifier> parseComponentAttributes(ComponentContext ctx) {
        if (ctx.attributes() == null) {
            return List.of();
        }
        return ctx.attributes().ID().stream()
                .map(this::parseIdentifier).toList();
    }

    ComponentSignatureNode parseComponentType(Component_sigContext ctx, SourceLoc sourceLoc) {
        if (ctx == null) {
            var result = ComponentSignatureNode.of(CommonList.ofEmpty(), CommonList.ofEmpty());
            result.walk(new ASTListener() {
                @Override
                public void enterDefault(ASTNode node) {
                    node.setSourceLoc(sourceLoc);
                }
            });
            return result;
        } else {
            return ComponentSignatureNode.of(parseExpr(ctx.from), parseExpr(ctx.to))
                    .setSourceLoc(locationOf(ctx.getStart()));
        }
    }

    @Nonnull
    ComponentElement parseElement(ElementContext ctx) {
        var result = switch (ctx) {
            case BindingStatementContext sub -> parseBinding(sub.binding());
            case MixedInstantiationContext sub -> parseMixedInstantiation(sub);
            case DataDeclarationContext sub -> parseDataInstantiation(sub);
            case ComponentInstantiationContext sub -> parseComponentInstantiation(sub);
            case LoopContext sub -> parseLoop(sub);
            case BranchContext sub -> parseBranch(sub);
            case JointBlockContext sub -> JointNode.of(parseElements(sub.element()));
            case BlockContext sub -> BlockNode.of(parseElements(sub.element()));
            default -> throw new ShallNotReachHereError();
        };
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    ComponentInstantiationNode parseComponentInstantiation(ComponentInstantiationContext ctx) {
        return ComponentInstantiationNode.of(parseExpr(ctx.expression()), false);
    }

    ComponentInstantiationNode parseMixedInstantiation(MixedInstantiationContext ctx) {
        return ComponentInstantiationNode.of(parseExpr(ctx.expression()), true);
    }

    LoopNode parseLoop(LoopContext ctx) {
        return LoopNode.of(parseGeneratorQualifier(ctx.iterator()), parseElement(ctx.element()));
    }

    BranchNode parseBranch(BranchContext ctx) {
        var result = BranchNode.of(parseExpr(ctx.cond), parseElement(ctx.thenBranch), null);
        if (ctx.elseBranch != null) {
            result.setElseBranch(parseElement(ctx.elseBranch));
        }
        return result;
    }

    DataInstantiationNode parseDataInstantiation(DataDeclarationContext ctx) {
        var decl = ctx.data_declaration();
        SymbolExpr type;
        DataInstantiationNode.Kind kind;
        var declarations = parseDeclarationList(decl.declaration_list());
        switch (decl.kind.getText()) {
            case "wire" -> {
                kind = DataInstantiationNode.Kind.WIRE;
                type = parseSymbolExpr(decl.type);
            }
            case "bundle" -> {
                kind = DataInstantiationNode.Kind.BUNDLE;
                type = parseSymbolExpr(decl.type);
            }
            case "auto" -> {
                kind = DataInstantiationNode.Kind.WIRE;
                type = null;
            }
            default -> throw new ShallNotReachHereError();
        }
        return DataInstantiationNode.of(kind, declarations, type);
    }

    List<DataRestNode> parseDeclarationList(Declaration_listContext ctx) {
        List<DataRestNode> result = new ArrayList<>();
        for (var sub : ctx.declaration_symbol()) {
            DataRestNode data = DataRestNode.of(
                    parseIdentifier(sub.ID()),
                    sub.expression().stream().map(this::parseExpr).toList()
            ).setSourceLoc(locationOf(sub.getStart()));
            result.add(data);
        }
        return result;
    }

    @Nonnull
    ExprNode parseExpr(ExpressionContext ctx) {
        return parseExpressionBody(ctx).setSourceLoc(locationOf(ctx.getStart()));
    }

    @Nonnull
    private ExprNode parseExpressionBody(ExpressionContext ctx) {
        return switch (ctx) {
            case ListExprContext sub -> parseListExpr(sub);
            case UnaryExprContext sub -> parseUnaryExpr(sub);
            case FieldExprContext sub -> parseFieldExpr(sub);
            case SymbolExprContext sub -> parseSymbolExpr(sub);
            case AssertionExprContext sub -> parseAssertionExpr(sub);
            case NumberExprContext sub -> parseNumberExpr(sub);
            case StringExprContext sub -> parseStringExpr(sub);
            case AccessExprContext sub -> parseAccessExpr(sub);
            case BinaryExprContext sub -> parseBinaryExpr(sub);
            case PortExprContext sub -> parsePortExpr(sub);
            case ConditionalExprContext sub -> parseConditionalExpr(sub);
            case LetExprContext sub -> parseLetExpr(sub);
            case ParenExprContext sub -> parseExpr(sub.expression());
            default -> throw new ShallNotReachHereError();
        };
    }

    @Nullable
    ExprNode parseObligation(@Nullable ObligationContext ctx) {
        if (ctx == null) {
            return null;
        }
        return parseExpr(ctx.expression());
    }

    AssertionExpr parseAssertionExpr(AssertionExprContext ctx) {
        var kind = switch (ctx.ID().getText()) {
            case "hamming" -> AssertionExpr.Kind.HAMMING;
            case "hold" -> AssertionExpr.Kind.HOLD;
            default -> {
                Logger.error(locationOf(ctx.getStart()), "Unknown CDC assertion {}!", ctx.ID().getText());
                throw new ParseCancellationException();
            }
        };
        if (kind == AssertionExpr.Kind.HAMMING && ctx.expression().size() != 2) {
            Logger.error(locationOf(ctx.getStart()), "hamming! expects a clock and data");
            throw new ParseCancellationException();
        }
        return new AssertionExpr(kind, parseExprList(ctx.expression()));
    }

    SymbolExpr parseSymbolExpr(SymbolExprContext ctx) {
        return parseSymbolExpr(ctx.symbol());
    }

    SymbolExpr parseSymbolExpr(SymbolContext ctx) {
        return switch (ctx) {
            case PrimarySymbolContext sub -> parsePrimarySymbol(sub);
            case CallSymbolContext sub -> parseParamSymbolExpr(sub);
            default -> throw new ShallNotReachHereError();
        };
    }

    ListExpr parseListExpr(ListExprContext ctx) {
        return switch (ctx.list()) {
            case CommonListContext sub -> CommonList.of(parseExprList(sub.expression()));
            case RangeListContext sub -> RangeList.of(parseExpr(sub.from), parseExpr(sub.to));
            case ListComprehensionContext sub -> parseListComprehension(sub);
            case EmptyListContext ignored -> CommonList.ofEmpty();
            default -> throw new ShallNotReachHereError();
        };
    }

    ListComprehension parseListComprehension(ListComprehensionContext ctx) {
        return ListComprehension.of(
                parseExpr(ctx.expression()),
                ctx.qualifier().stream().map(this::parserQualifier).toList());
    }

    Qualifier parserQualifier(QualifierContext ctx) {
        var result = switch (ctx) {
            case GeneratorContext sub -> parseGeneratorQualifier(sub.iterator());
            case FilterContext sub -> FilterQualifier.of(parseExpr(sub.expression()));
            case LocalBindingContext sub -> BindingQualifier.of(parseBinding(sub.binding()));
            default -> throw new ShallNotReachHereError();
        };
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    @Nonnull
    GeneratorQualifier parseGeneratorQualifier(IteratorContext ctx) {
        return GeneratorQualifier.of(
                parseIdentifier(ctx.ID()),
                parseExpr(ctx.expression())
        ).setSourceLoc(locationOf(ctx.getStart()));
    }

    @Nonnull
    BindingNode parseBinding(BindingContext ctx) {
        return BindingNode.of(parseSymbolExpr(ctx.symbol()), parseExpr(ctx.expression()))
                .setSourceLoc(locationOf(ctx.getStart()));
    }

    ExprNode parsePortExpr(PortExprContext ctx) {
        List<NamedPortExpr.PortAssign> ports = new ArrayList<>();
        for (var assign : ctx.port_assign()) {
            var lhs = assign.lhs == null ? null : parseExpr(assign.lhs);
            var rhs = parseExpr(assign.rhs);
            ports.add(NamedPortExpr.PortAssign.of(lhs, rhs));
        }
        return NamedPortExpr.of(ports);
    }

    ExprNode parseUnaryExpr(UnaryExprContext ctx) {
        UnaryExpr.Operator op;
        if (ctx.prev != null) {
            op = UnaryExpr.Operator.BLOCK_OUT;
        } else if (ctx.post != null) {
            op = UnaryExpr.Operator.BLOCK_IN;
        } else {
            op = UnaryExpr.Operator.fromString(ctx.op.getText());
        }
        return UnaryExpr.of(op, parseExpr(ctx.expression()));
    }

    ExprNode parseBinaryExpr(BinaryExprContext ctx) {
        var op = BinaryExpr.Operator.fromString(ctx.op.getText());
        return BinaryExpr.of(op, parseExpr(ctx.lhs), parseExpr(ctx.rhs));
    }

    NumberExpr parseNumberExpr(NumberExprContext ctx) {
        return parseNumber(ctx.number());
    }

    StringExpr parseStringExpr(StringExprContext ctx) {
        var literal = ctx.STRING().getText();
        return StringExpr.of(literal.substring(1, literal.length() - 1)).setSourceLoc(locationOf(ctx.getStart()));
    }

    private NumberExpr parseNumber(NumberContext n) {
        return switch (n) {
            case IntNumberContext sub -> IntNumber.of(Integer.parseUnsignedInt(sub.UNSIGNED_INTEGER().getText()));
            case BoolNumberContext sub -> BoolNumber.of(Boolean.parseBoolean(sub.BOOLEAN().getText()));
            case FloatNumberContext sub -> FloatNumber.of(sub.getText());
            case BitVectorNumberContext sub -> parseBitVectorNumber(sub);
            default -> throw new ShallNotReachHereError();
        };
    }

    BitVectorNumber parseBitVectorNumber(BitVectorNumberContext ctx) {
        return BitVectorNumber.of(BitVector.parse(ctx.getText()));
    }

    ExprNode parseFieldExpr(FieldExprContext ctx) {
        return FieldExpr.of(
                parseExpr(ctx.expression()),
                parseIdentifier(ctx.ID()));
    }

    ExprNode parseAccessExpr(AccessExprContext ctx) {
        var result = parseExpr(ctx.expression());
        for (var selector : ctx.selector()) {
            result = AccessExpr.of(result, parseSelector(selector)).setSourceLoc(result.getSourceLoc());
        }
        return result;
    }

    Selector parseSelector(SelectorContext ctx) {
        var result = switch (ctx) {
            case BitSelectorContext sub -> BitSelector.of(parseExpr(sub.expression()));
            case PartSelectorContext sub -> PartSelector.of(parseExpr(sub.from), parseExpr(sub.to));
            default -> throw new ShallNotReachHereError();
        };
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    CallExpr parseParamSymbolExpr(CallSymbolContext ctx) {
        CallExpr result;
        var head = parseIdentifier(ctx.ID());
        if (!ctx.expression().isEmpty()) {
            result = CallExpr.fromOrder(head, parseExprList(ctx.expression()));
        } else if (!ctx.attribute_assign().isEmpty()) {
            result = CallExpr.fromAssign(head, parseAttrAssigns(ctx.attribute_assign()));
        } else {
            result = CallExpr.ofEmpty(head);
        }
        return result.setSourceLoc(locationOf(ctx.getStart()));
    }

    List<Pair<Identifier, ExprNode>> parseAttrAssigns(List<Attribute_assignContext> list) {
        List<Pair<Identifier, ExprNode>> result = new ArrayList<>();
        for (var assign : list) {
            var id = parseIdentifier(assign.ID());
            var expr = parseExpr(assign.expression());
            result.add(Pair.of(id, expr));
        }
        return result;
    }

    ExprNode parseConditionalExpr(ConditionalExprContext ctx) {
        return ConditionalExpr.of(parseExpr(ctx.cond), parseExpr(ctx.thenBranch), parseExpr(ctx.elseBranch));
    }

    ExprNode parseLetExpr(LetExprContext ctx) {
        return LetExpr.of(parseBinding(ctx.binding()), parseExpr(ctx.body));
    }

    Identifier parseIdentifier(TerminalNode ID) {
        return Identifier.of(ID.getText()).setSourceLoc(locationOf(ID.getSymbol()));
    }

    IdentifierExpr parsePrimarySymbol(PrimarySymbolContext ctx) {
        return IdentifierExpr.of(parseIdentifier(ctx.ID())).setSourceLoc(locationOf(ctx.getStart()));
    }

    List<ComponentElement> parseElements(List<ElementContext> list) {
        List<ComponentElement> result = new ArrayList<>();
        for (var element : list) {
            result.add(parseElement(element));
        }
        return result;
    }

    List<ExprNode> parseExprList(List<ExpressionContext> list) {
        List<ExprNode> result = new ArrayList<>();
        for (var expr : list) {
            result.add(parseExpr(expr));
        }
        return result;
    }

    SourceLoc locationOf(Token token) {
        return new SourceLoc(token.getLine(), token.getCharPositionInLine(), fileName);
    }
}
