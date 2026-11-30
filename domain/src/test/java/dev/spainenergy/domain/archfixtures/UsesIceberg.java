package dev.spainenergy.domain.archfixtures;

import org.apache.iceberg.archstub.IcebergStub;

/** Deliberately violating class for DomainArchitectureTest: depends on org.apache.iceberg. Test sources only. */
public class UsesIceberg {
    public Object use() {
        return new IcebergStub();
    }
}
