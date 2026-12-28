package pascal.netx.compiler.model.ast;

import pascal.netx.util.lang.SourceLoc;

import javax.annotation.Nonnull;

public abstract class ASTNode implements Locatable {

    protected SourceLoc sourceLoc;

    public SourceLoc getSourceLoc() {
        return sourceLoc;
    }

    @Nonnull
    @SuppressWarnings("unchecked")
    public <T extends ASTNode> T setSourceLoc(SourceLoc sourceLoc) {
        this.sourceLoc = sourceLoc;
        return (T) this;
    }

    abstract public void walk(ASTListener listener);
}
