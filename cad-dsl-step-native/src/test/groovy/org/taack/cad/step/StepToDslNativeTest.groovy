package org.taack.cad.step

import groovy.transform.CompileStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.taack.cad.dsl.AssemblyTest
import org.taack.cad.dsl.CadDisplay
import org.taack.cad.dsl.CadDsl
import org.taack.cad.dsl.CadScript
import org.taack.cad.dsl.CadDslSolid
import org.taack.cad.dsl.Color
import org.taack.cad.dsl.CadDslPart
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Outline
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.emit.ScriptWriter.Conversion

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue
import static org.taack.cad.dsl.CadDsl.cd

/**
 * Models made with the DSL, exported to STEP, converted back to classes, which must rebuild them.
 */
@CompileStatic
class StepToDslNativeTest {
    @TempDir
    File dir

    /**
     * @return The class converted from the STEP file, checked to rebuild it
     */
    private String converted(File step) {
        Conversion c = StepToDslNative.convert(step)
        File main = StepToDslNative.write(c, new File(dir, 'out'))
        assertEquals(0d, StepToDslNative.check(step, main), 1e-6, c.classSource())
        assertTrue(c.classSource().contains('@CompileStatic'), c.classSource())
        assertFalse(c.classSource().contains('def '), c.classSource())
        c.classSource()
    }

    private String converted(String name, CadDslSolid model) {
        File step = new File(dir, "${name}.step")
        model.display(step.path)
        converted(step)
    }

    @Test
    void "The main script displays the model when it is given no file name"() {
        File step = new File(dir, 'plain.step')
        cd().box(10, 20, 30).display(step.path)
        File main = StepToDslNative.write(StepToDslNative.convert(step), new File(dir, 'out'))
        File glb = new File(dir, 'shown.glb')
        CadDisplay.redirect { glb.path }
        try {
            CadScript.run(main, [])
        } finally {
            CadDisplay.redirect(null)
        }
        assertTrue(glb.file)
    }

    @Test
    void "A box is a box"() {
        String code = converted('box', cd().position(new Vec(1, 2, 3)) { box(10, 20, 30) })
        assertTrue(code.contains('box(10d, 20d, 30d)'), code)
    }

    @Test
    void "A pillow block is a box, a boss on it and holes in a loop"() {
        String code = converted('block', cd().box(80, 60, 10).topZ().wireFrom() {
            [[-34, -24], [0, 48], [68, 0], [0, -48]].each { int x, int y ->
                move(x, y)
                circle(4)
            }
        }.toFace().hole(-2.4).topZ().wireFrom() {
            circle(4)
        }.toFace().prism(2.4))
        assertTrue(code.contains('s.box(80d, 60d, L_10)'), code)
        // the 4 holes are the same cylinder, at 4 positions
        assertEquals(1, code.count('for (Vec p : BLOCK_HOLES)'), code)
        // their radius is the one of the boss
        assertTrue(code.contains('private static final double R_4 = 4d'), code)
    }

    @Test
    void "A turned part is a revolution of its profile"() {
        String code = converted('turned', cd().wireFrom(new Vec2d()) {
            edge(new Vec2d(10, 0))
            edge(new Vec2d(10, 5))
            edge(new Vec2d(6, 8))
            edge(new Vec2d(6, 20))
            edge(new Vec2d(0, 20))
            edge(new Vec2d())
        }.toFace().revolution(new Vec(), new Vec(0, 1, 0), 360))
        assertTrue(code.contains('.revolution(new Vec(), Vec.vY)'), code)
        assertTrue(code.contains('new Outline()'), code)
    }

    @Test
    void "Holes across the prisms are cylinders cut from them"() {
        String code = converted('drilled', cd().box(40, 30, 20).topZ().wireFrom() {
            circle(5)
        }.toFace().hole(-20).topX().wireFrom() {
            circle(3)
        }.toFace().hole(-40))
        assertTrue(code.contains('direction(Vec.vX)'), code)
        assertEquals(2, code.count('cylinder('), code)
    }

    @Test
    void "A slotted head is a revolution, its slot a box cut from it"() {
        String code = converted('screw', cd().wireFrom(new Vec2d()) {
            edge(new Vec2d(3, 0))
            edge(new Vec2d(3, 20))
            edge(new Vec2d(6, 20))
            edge(new Vec2d(6, 22))
            arc(new Vec2d(0, 24), new Vec2d(4, 23.5))
            edge(new Vec2d())
        }.toFace().revolution(new Vec(), Vec.vY, 360).cut {
            position(new Vec(-7, 22.5, -0.8)) { box(14, 3, 1.6) }
        })
        assertTrue(code.contains('.revolution(new Vec(), Vec.vY)'), code)
        assertTrue(code.contains('box(') && code.contains(', 1.6d)'), code)
    }

    @Test
    void "A shaft with a flat is made of prisms, its section drawn where it is not an Outline"() {
        String code = converted('shaft', cd().cylinder(5, 30).cut {
            position(new Vec(-6, 3, 20)) { box(12, 6, 11) }
        })
        assertTrue(code.contains('s.cylinder('), code)
        assertTrue(code.contains('.toFace().prism(10d)'), code)
        assertTrue(code.contains('import org.taack.cad.dsl.geom.Vec2d'), code)
    }

    @Test
    void "Fillets on the edges of the top and bottom faces are written as such"() {
        String code = converted('rounded', cd().box(40, 30, 10).topZ().fillet(2).butZ().fillet(1))
        assertTrue(code.contains('s.box(40d, 30d, 10d)'), code)
        assertTrue(code.contains('s.topZ().fillet(2d)'), code)
        assertTrue(code.contains('s.butZ().fillet(1d)'), code)
    }

    @Test
    void "The edges of a plate are rounded before its holes are cut, unless they are rounded too"() {
        String plate = converted('plate', cd().face(Frame.xy(0), new Outline().line(0, 0, 40, 0).fillet(5).line(40, 0, 0, 30).fillet(5)
                .line(40, 30, -40, 0).fillet(5).line(0, 30, 0, -30).fillet(5)).prism(new Vec(8)).topZ().fillet(1.5).cut {
            position(new Vec(20, 15, -1)) { cylinder(4, 12) }
        })
        assertTrue(plate.indexOf('s.topZ().fillet(1.5d)') in 0..<plate.indexOf('s.cut {'), plate)
        String block = converted('block', cd().box(40, 30, 10).cut {
            position(new Vec(20, 15, -1)) { cylinder(5, 12) }
        }.topZ().fillet(1))
        assertTrue(block.indexOf('s.topZ().fillet(1d)') > block.indexOf('s.cut {'), block)
    }

    /**
     * A thread is helical, its flanks are B-spline faces: the converter does not recognize it, and writes the solid
     * as its faces, as the STEP file gives them.
     */
    @Test
    @Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void "A solid not recognized is written as its faces"() {
        File step = new File(dir, 'threaded.step')
        cd().cylinder(7.6d, 20d).fuse {
            position(new Vec(0d, 0d, 10d)) {
                helix(7.5d, 25.4d / 24d, 8d).profile(new Vec2d(-0.1d, 0d)) {
                    edge(new Vec2d(0.45d, 0.4d))
                    edge(new Vec2d(0.45d, 0.55d))
                    edge(new Vec2d(-0.1d, 0.95d))
                    edge(new Vec2d(-0.1d, 0d))
                }
            }
        }.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        String code = c.classSource() + c.companions().values().join('\n')
        assertTrue(c.classSource().contains('s.shell {'), c.classSource())
        assertTrue(code.contains('bsplineFace('), code)
        assertFalse(code.contains('not recognized'), code)
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    @Test
    @Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void "A shell of many faces writes them in classes apart, with their B-splines"() {
        File step = new File(dir, 'knurled.step')
        // a threaded rod, not recognized, its plain part cut by many small spheres at random, in no pattern: more
        // faces than a class holds
        Random random = new Random(1)
        cd().cylinder(7.6d, 20d).fuse {
            position(new Vec(0d, 0d, 10d)) {
                helix(7.5d, 25.4d / 24d, 4d).profile(new Vec2d(-0.1d, 0d)) {
                    edge(new Vec2d(0.45d, 0.4d))
                    edge(new Vec2d(0.45d, 0.55d))
                    edge(new Vec2d(-0.1d, 0.95d))
                    edge(new Vec2d(-0.1d, 0d))
                }
            }
        }.cut {
            (0..<60).each {
                double a = 2 * Math.PI * random.nextDouble()
                position(new Vec(7.6d * Math.cos(a), 7.6d * Math.sin(a), 1 + 7 * random.nextDouble())) { sphere(0.3) }
            }
        }.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        assertTrue(c.companions().keySet().any { String n -> n.startsWith('KnurledFaces') }, c.classSource())
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    private static final String WAVE = 'M 0 0 C 10 -8 20 8 30 0 L 30 10 C 20 18 10 2 0 10 Z'

    @Test
    void "A prism of a free-form outline is written as the path of an SVG drawing"() {
        File step = new File(dir, 'wave.step')
        cd().box(40, 20, 4).topZ().wireFrom() {
            svg(WAVE, 30, align: 'center', valign: 'center')
        }.toFace().prism(2).display(step.path)
        Conversion c = StepToDslNative.convert(step)
        // the same path, moved
        assertTrue(c.classSource().contains("svg('M 5 -5 C 15 -13 25 3 35 -5 L 35 -15 C 25 -7 15 -23 5 -15 L 5 -5 Z', 30d"), c.classSource())
        assertFalse(c.classSource().contains('shell'), c.classSource())
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    @Test
    void "A solid with faces swept along a B-spline, not a prism, is written as its faces"() {
        File step = new File(dir, 'wavedome.step')
        CadDsl s = cd()
        s.wireFrom(new Vec(0, 0, 0)) {
            svg(WAVE, 30)
        }.toFace().prism(new Vec(0, 0, 5))
        s.fuse { position(new Vec(15, 5, 5)) { sphere(3) } }
        s.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        assertTrue(c.classSource().contains('bsplineFace('), c.classSource())
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    private static CadDslSolid bracket(double k) {
        CadDsl s = cd()
        s.box(40 * k, 10 * k, 5 * k)
        s.fuse { box(5 * k, 10 * k, 25 * k) }
        s.cut { position(new Vec(28 * k, 5 * k, 0)) { cylinder(2 * k, 5 * k) } }
        s.cut { position(new Vec(30 * k, 0, 0)) { box(10 * k, 3 * k, 5 * k) } }
        s
    }

    @Test
    void "Parts the same as another one but moved, mirrored or scaled are written from it"() {
        File step = new File(dir, 'brackets.step')
        CadDsl.assembly('brackets') {
            CadDslPart left = part(bracket(1), 'left', Color.RED)
            // its own solid, turned
            CadDslPart turned = part(bracket(1).rotate(new Vec(), Vec.vZ, 90), 'turned', Color.BLUE)
            CadDslPart right = part(bracket(1).mirror(new Vec(), Vec.vX, false), 'right', Color.GREEN)
            CadDslPart big = part(bracket(1.5), 'big', Color.YELLOW)
            place(left)
            place(turned) { translate(0, 60, 0) }
            place(right) { translate(-20, 0, 0) }
            place(big) { translate(0, -40, 0) }
        }.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        String code = c.classSource()
        assertTrue(code.contains("part(left(), 'turned'"), code)
        assertFalse(code.contains('CadDslSolid turned()'), code)
        assertTrue(code.contains('left().mirror(new Vec(), Vec.vX, false)'), code)
        assertTrue(code.contains('left().scale(1.5d)'), code)
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    @Test
    void "The same shape turned around an axis is written once, then turned"() {
        File step = new File(dir, 'hub.step')
        CadDsl s = cd()
        s.cylinder(20, 20)
        s.cut {
            // radial holes, the first one across the seam of the cylinder
            (0..<4).each { int i ->
                direction(Vec.vX)
                position(new Vec(10, 0, 10)) { cylinder(2, 15) }.rotate(new Vec(), Vec.vZ, 90 * i)
                direction(Vec.vZ)
            }
            // holes on a circle, along the axis
            (0..<6).each { int i -> position(new Vec(15 * Math.cos(Math.PI * i / 3), 15 * Math.sin(Math.PI * i / 3), 0)) { cylinder(1, 5) } }
        }
        s.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        String code = c.classSource()
        assertTrue(code.contains('for (int i = 1; i < 4; i++) rotate('), code)
        assertTrue(code.contains('for (int i = 1; i < 6; i++) rotate('), code)
        assertEquals(0d, StepToDslNative.check(step, StepToDslNative.write(c, new File(dir, 'out'))), 1e-6)
    }

    @Test
    void "Faces of their own color keep it"() {
        File step = new File(dir, 'colored.step')
        CadDsl s = cd()
        s.box(20, 10, 5)
        s.cut { position(new Vec(10, 5, 0)) { cylinder(2, 5) } }
        s.color(Color.RED, new Vec(0, 5, 2.5))
        s.color(Color.BLUE, new Vec(8, 5, 2.5))
        s.display(step.path)
        Conversion c = StepToDslNative.convert(step)
        assertTrue(c.classSource().contains('s.color(Color.RED,'), c.classSource())
        assertTrue(c.classSource().contains('s.color(Color.BLUE,'), c.classSource())
        File script = StepToDslNative.write(c, new File(dir, 'out'))
        assertEquals(0d, StepToDslNative.check(step, script), 1e-6)
        // the script writes the same colors
        File again = new File(dir, 'again.step')
        org.taack.cad.dsl.CadScript.run(script, [again.path])
        assertTrue(again.text.contains("DRAUGHTING_PRE_DEFINED_COLOUR('red')"))
        assertTrue(again.text.contains("DRAUGHTING_PRE_DEFINED_COLOUR('blue')"))
    }

    @Test
    void "Assemblies keep their tree and colors, each part written once"() {
        File step = new File(dir, 'cart.step')
        AssemblyTest.cart().display(step.path)
        String code = converted(step)
        assertTrue(code.contains("assembly('cart')"), code)
        assertTrue(code.contains("assembly('axle')"), code)
        // chassis, wheel, shaft and cap
        assertEquals(4, code.count('= part('), code)
        // axle: shaft and 2 wheels, cart: chassis, 2 axles and the cap
        assertEquals(7, code.count('place('), code)
        assertTrue(code.contains('Color.ORANGE'), code)
    }
}
