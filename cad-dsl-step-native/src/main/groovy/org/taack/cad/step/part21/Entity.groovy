package org.taack.cad.step.part21

import groovy.transform.CompileStatic

/**
 * An entity instance of the DATA section: #id = TYPE(parameters), or a complex one, #id = (TYPE1(...) TYPE2(...)),
 * which has the attributes of several types.
 * <p>
 * Parameters are: {@link Ref}, String, {@link EnumValue}, Double, Long, List, {@link Typed}, null for $ (unset), and
 * {@link #DERIVED} for * (an attribute derived from the others).
 */
@CompileStatic
final class Entity {
    static final Object DERIVED = new Object() {
        @Override
        String toString() { '*' }
    }

    /** A reference to the entity #id */
    @CompileStatic
    static record Ref(long id) {
        @Override
        String toString() { "#$id" }
    }

    /** An enumeration value, .NAME. in the file, NAME here; booleans are .T. and .F. */
    @CompileStatic
    static record EnumValue(String name) {
        @Override
        String toString() { ".$name." }
    }

    /** A value of a defined type, e.g. LENGTH_MEASURE(1.E-07) */
    @CompileStatic
    static record Typed(String type, Object value) {}

    final long id
    // Type to parameters, a single one for a simple entity, in the order of the file
    private final Map<String, List<Object>> records

    Entity(long id, Map<String, List<Object>> records) {
        this.id = id
        this.records = records
    }

    /**
     * @return The type of a simple entity, the types joined by '+' for a complex one
     */
    String getType() {
        records.size() == 1 ? records.keySet().first() : records.keySet().join('+')
    }

    boolean isComplex() {
        records.size() > 1
    }

    /**
     * @return Whether the entity is of the type, or has it among its types when it is complex
     */
    boolean is(String type) {
        records.containsKey(type)
    }

    boolean isAny(Collection<String> types) {
        types.any { String t -> records.containsKey(t) }
    }

    /**
     * @return The parameters of a simple entity
     */
    List<Object> getParams() {
        if (complex) throw new IllegalStateException("#$id is a complex entity ($type): give the type of its parameters")
        records.values().first()
    }

    /**
     * @return The parameters of the record of the type, null when the entity has none
     */
    List<Object> params(String type) {
        records[type]
    }

    Object getAt(int i) {
        params[i]
    }

    @Override
    String toString() {
        "#$id=${records.collect { String t, List<Object> p -> "$t$p" }.join(' ')}"
    }
}
