package pascal.netx.compiler.model.ast.element;

import pascal.netx.compiler.model.ast.ASTListener;
import pascal.netx.compiler.model.ast.ASTNode;

import java.util.List;

/** A lexical annotation whose declarations form one CDC joint group. */
public final class JointNode extends ASTNode implements ComponentElement {
    private final List<ComponentElement> elements;

    private JointNode(List<ComponentElement> elements) {
        this.elements = List.copyOf(elements);
    }

    public static JointNode of(List<ComponentElement> elements) {
        return new JointNode(elements);
    }

    public List<ComponentElement> getElements() {
        return elements;
    }

    @Override
    public void walk(ASTListener listener) {
        listener.enter(this);
        elements.forEach(element -> element.walk(listener));
        listener.exit(this);
    }
}
