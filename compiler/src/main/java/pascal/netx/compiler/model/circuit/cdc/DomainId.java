package pascal.netx.compiler.model.circuit.cdc;

import pascal.netx.util.lang.Identifier;

/** A clock-domain identity. */
public sealed interface DomainId permits DomainId.Global, DomainId.Nominal, DomainId.Unresolved {
    static DomainId global() {
        return Global.INSTANCE;
    }

    static DomainId named(Identifier packageId, String name) {
        return new Nominal(packageId, name);
    }

    static DomainId unresolved() {
        return Unresolved.INSTANCE;
    }

    enum Global implements DomainId {
        INSTANCE;

        @Override
        public String toString() {
            return "global";
        }
    }

    record Nominal(Identifier packageId, String name) implements DomainId {
        public Nominal {
            if (packageId == null || name == null) {
                throw new IllegalArgumentException();
            }
        }

        @Override
        public String toString() {
            return packageId.name() + "::" + name;
        }
    }

    enum Unresolved implements DomainId {
        INSTANCE
    }
}
