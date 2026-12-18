package org.taack.cad.step.emit

import groovy.transform.CompileStatic

/**
 * Lines of Groovy code, indented by blocks
 */
@CompileStatic
final class Code {
    private final StringBuilder text = new StringBuilder()
    private int depth = 0

    void line(String l) {
        text << (l ? '    ' * depth + l : '') << '\n'
    }

    void indent(Closure c) {
        depth++
        c.call()
        depth--
    }

    /** head { lines of c } */
    void block(String head, Closure c) {
        line(head + ' {')
        indent(c)
        line('}')
    }

    @Override
    String toString() { text.toString() }
}
