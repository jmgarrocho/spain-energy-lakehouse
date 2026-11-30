package dev.spainenergy.domain.archfixtures;

import java.io.File;

/** Deliberately violating class for DomainArchitectureTest: java.io.File in a signature. Test sources only. */
public class TakesFile {
    public boolean exists(File file) {
        return file != null;
    }
}
