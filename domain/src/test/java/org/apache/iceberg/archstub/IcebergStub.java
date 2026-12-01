package org.apache.iceberg.archstub;

/**
 * Stand-in for a class of a forbidden package, so DomainArchitectureTest can prove the rule catches it without that
 * library on the domain test classpath. Test sources only; ArchUnit only needs the referenced class name.
 */
public class IcebergStub {}
