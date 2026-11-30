package dev.spainenergy.domain.archfixtures;

import com.amazonaws.archstub.AwsLambdaStub;

/** Deliberately violating class for DomainArchitectureTest: depends on com.amazonaws. Test sources only. */
public class UsesAwsLambda {
    public Object use() {
        return new AwsLambdaStub();
    }
}
