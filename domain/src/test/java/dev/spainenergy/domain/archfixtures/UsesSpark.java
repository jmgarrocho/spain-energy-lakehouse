package dev.spainenergy.domain.archfixtures;

import org.apache.spark.archstub.SparkStub;

/** Deliberately violating class for DomainArchitectureTest: depends on org.apache.spark. Test sources only. */
public class UsesSpark {
    public Object use() {
        return new SparkStub();
    }
}
