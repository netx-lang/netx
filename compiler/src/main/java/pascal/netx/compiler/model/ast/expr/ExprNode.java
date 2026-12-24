package pascal.netx.compiler.model.ast.expr;

import pascal.netx.compiler.model.ast.ASTNode;

public abstract sealed class ExprNode extends ASTNode permits AccessExpr, AssertionExpr, BinaryExpr, ConditionalExpr, FieldExpr, LetExpr, ListExpr, NumberExpr, NamedPortExpr, StringExpr, SymbolExpr, UnaryExpr {
}
