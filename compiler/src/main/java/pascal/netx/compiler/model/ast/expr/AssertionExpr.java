package pascal.netx.compiler.model.ast.expr;

import pascal.netx.compiler.model.ast.ASTListener;

import java.util.Objects;

public final class AssertionExpr extends ExprNode {
    public enum Kind { HAMMING, HOLD }

    private final Kind kind;
    private final ExprNode first;
    private final ExprNode second;

    public AssertionExpr(Kind kind, ExprNode first, ExprNode second) {
        this.kind = kind;
        this.first = first;
        this.second = second;
    }

    public Kind getKind() {
        return kind;
    }

    public ExprNode getFirst() {
        return first;
    }

    public ExprNode getSecond() {
        return second;
    }

    @Override
    public void walk(ASTListener listener) {
        listener.enter(this);
        first.walk(listener);
        second.walk(listener);
        listener.exit(this);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof AssertionExpr that && kind == that.kind
                && first.equals(that.first) && second.equals(that.second);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, first, second);
    }

    @Override
    public String toString() {
        var name = kind == Kind.HAMMING ? "hamming" : "hold";
        return name + "!(" + first + ", " + second + ")";
    }
}
