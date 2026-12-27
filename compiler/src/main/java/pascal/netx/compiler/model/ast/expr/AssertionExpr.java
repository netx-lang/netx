package pascal.netx.compiler.model.ast.expr;

import pascal.netx.compiler.model.ast.ASTListener;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

public final class AssertionExpr extends ExprNode {
    public enum Kind { HAMMING, HOLD }

    private final Kind kind;
    private final List<ExprNode> arguments;

    public AssertionExpr(Kind kind, List<ExprNode> arguments) {
        this.kind = kind;
        this.arguments = List.copyOf(arguments);
    }

    public Kind getKind() {
        return kind;
    }

    public List<ExprNode> getArguments() {
        return arguments;
    }

    @Override
    public void walk(ASTListener listener) {
        listener.enter(this);
        arguments.forEach(arg -> arg.walk(listener));
        listener.exit(this);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof AssertionExpr that && kind == that.kind
                && arguments.equals(that.arguments);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, arguments);
    }

    @Override
    public String toString() {
        var name = kind == Kind.HAMMING ? "hamming" : "hold";
        return arguments.stream().map(Object::toString).collect(Collectors.joining(", ", name + "!(", ")"));
    }
}
