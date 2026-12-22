package pascal.netx.compiler.model.circuit.signal;

import pascal.netx.compiler.IndexerManager;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.type.BitType;
import pascal.netx.compiler.model.type.Type;
import pascal.netx.compiler.model.circuit.cdc.DomainId;
import pascal.netx.util.exception.ShallNotReachHereError;
import pascal.netx.util.lang.Identifier;
import java.util.Objects;

public final class Clock extends Wire {
    private final DomainId domain;

    public Clock(Identifier id, ComponentScope parent, int index, DomainId domain) {
        super(id, parent, BitType.forClock(), index);
        this.domain = Objects.requireNonNull(domain);
    }

    public DomainId getDomain() {
        return domain;
    }

    @Override
    public Type getType() {
        return BitType.forClock();
    }

    @Override
    public void setType(Type type) {
        throw new ShallNotReachHereError();
    }

    public static class Factory extends Data.Factory<Clock> {
        private final DomainId domain;

        public Factory(IndexerManager indexer) {
            this(indexer, DomainId.unresolved());
        }

        public Factory(IndexerManager indexer, DomainId domain) {
            super(indexer);
            this.domain = Objects.requireNonNull(domain);
        }

        @Override
        public Clock create(ComponentScope parent, Identifier id) {
            return new Clock(id, parent, indexer.nextDataIndex(), domain);
        }

        @Override
        public Type getType() {
            return BitType.forClock();
        }
    }
}
