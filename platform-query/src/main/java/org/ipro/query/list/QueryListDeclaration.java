package org.ipro.query.list;

/** Один список, объявленный в коде потребителя платформы. */
@FunctionalInterface
public interface QueryListDeclaration {
    QueryListDefinition definition();

    /** Named layouts belong to code declarations and do not change the stored-list format. */
    default java.util.Map<String, org.ipro.metadata.GridViewState> variants() { return java.util.Map.of(); }
}
