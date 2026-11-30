package dev.spainenergy.domain.archfixtures;

import org.apache.hadoop.archstub.HadoopStub;

/** Deliberately violating class for DomainArchitectureTest: depends on org.apache.hadoop. Test sources only. */
public class UsesHadoop {
    public Object use() {
        return new HadoopStub();
    }
}
