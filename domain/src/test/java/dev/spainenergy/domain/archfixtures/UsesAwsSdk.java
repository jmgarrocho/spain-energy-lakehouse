package dev.spainenergy.domain.archfixtures;

import software.amazon.archstub.AwsSdkStub;

/** Deliberately violating class for DomainArchitectureTest: depends on software.amazon. Test sources only. */
public class UsesAwsSdk {
    public Object use() {
        return new AwsSdkStub();
    }
}
