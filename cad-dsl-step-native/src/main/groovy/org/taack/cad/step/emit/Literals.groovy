package org.taack.cad.step.emit

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.recognize.Shapes

/**
 * The numbers and vectors of the code: those written more than once become constants. The code is written three
 * times: the vectors are counted, then the numbers (those of the vector constants once), then it is written.
 */
@CompileStatic
final class Literals {
    /** What a number is, which names its constant */
    enum Role {
        RADIUS('R'), LENGTH('L'), COORDINATE('C'), ANGLE('A')

        final String prefix

        Role(String prefix) { this.prefix = prefix }
    }

    enum Pass { VECTORS, NUMBERS, WRITE }

    private Pass pass = Pass.VECTORS
    // number written (its absolute value) -> role -> uses
    private final Map<String, Map<Role, Integer>> numbers = [:]
    // vector written -> [uses, role name]
    private final Map<String, Integer> vectors = [:]
    private final Map<String, String> vectorRoles = [:]
    private final Map<String, Vec> vectorValues = [:]
    private final Map<String, String> numberNames = [:]
    private final Map<String, String> vectorNames = [:]

    Pass getPass() { pass }

    void next() {
        if (pass == Pass.VECTORS) {
            vectors.findAll { String k, Integer n -> n > 1 }.keySet().each { String k ->
                String role = vectorRoles[k]
                int i = (vectorNames.values().count { String name -> name.startsWith(role + '_') } as int) + 1
                vectorNames[k] = "${role}_$i".toString()
            }
            pass = Pass.NUMBERS
            // the numbers of the vector constants are written once, in their declaration
            vectorNames.keySet().each { String k -> coordinates(vectorValues[k]) }
        } else if (pass == Pass.NUMBERS) {
            numbers.each { String value, Map<Role, Integer> roles ->
                if (roles.values().sum() as int > 1 && value != '0') {
                    Role role = roles.max { it.value }.key
                    numberNames[value] = "${role.prefix}_${value.replace('.', '_')}".toString()
                }
            }
            pass = Pass.WRITE
        }
    }

    /** The number as written: a literal or a constant */
    String num(double v, Role role) {
        String value = Shapes.num(Math.abs(v))
        if (pass == Pass.NUMBERS) {
            Map<Role, Integer> roles = numbers.computeIfAbsent(value) { [:] }
            roles[role] = (roles[role] ?: 0) + 1
        }
        boolean negative = Shapes.num(v).startsWith('-')
        String name = numberNames[value]
        if (name) return negative ? "-$name" : name
        negative ? "-${value}d" : "${value}d"
    }

    /** A unit direction: one of the principal ones, or a vector */
    String direction(Vec d) {
        for (Vec a in [Vec.vX, Vec.vY, Vec.vZ]) {
            String name = 'Vec.v' + (a.is(Vec.vX) ? 'X' : a.is(Vec.vY) ? 'Y' : 'Z')
            if (Geometry.same(d, a, 1e-9)) return name
            if (Geometry.same(d, -a, 1e-9)) return '-' + name
        }
        vec(d, 'DIRECTION')
    }

    /** A point, a constant when it is written more than once */
    String point(Vec p) {
        if (Shapes.key(p) == Shapes.key(new Vec())) return 'new Vec()'
        vec(p, 'POINT')
    }

    private String vec(Vec v, String role) {
        String key = Shapes.key(v)
        if (pass == Pass.VECTORS) {
            vectors[key] = (vectors[key] ?: 0) + 1
            vectorRoles.putIfAbsent(key, role)
            vectorValues.putIfAbsent(key, v)
        }
        String name = vectorNames[key]
        if (name && pass == Pass.WRITE) return name
        if (name) return "new Vec()"
        coordinates(v)
    }

    private String coordinates(Vec v) {
        "new Vec(${num(v.x, Role.COORDINATE)}, ${num(v.y, Role.COORDINATE)}, ${num(v.z, Role.COORDINATE)})"
    }

    /** The declarations of the constants, numbers then vectors */
    List<String> declarations() {
        List<String> lines = numberNames.collect { String value, String name ->
            "private static final double $name = ${value}d".toString()
        }.sort()
        vectorNames.each { String key, String name ->
            lines << "private static final Vec $name = ${coordinates(vectorValues[key])}".toString()
        }
        lines
    }
}
