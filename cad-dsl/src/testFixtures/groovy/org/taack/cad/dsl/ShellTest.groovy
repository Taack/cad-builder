package org.taack.cad.dsl

import groovy.transform.CompileStatic
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.taack.cad.dsl.geom.BSplineCurve
import org.taack.cad.dsl.geom.BSplineSurface
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Vec

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue
import static org.taack.cad.dsl.CadDsl.cd
import static org.taack.cad.dsl.TestImages.image

/**
 * Solids given by their faces, as STEP files give them. FreeCAD measures nothing: FreeCadShellTest builds them there.
 */
@CompileStatic
@Tag('measures')
class ShellTest {
    private static final double TOLERANCE = 1e-6d

    private static Vec v(double x, double y, double z) { new Vec(x, y, z) }

    /** A cube 10 by its 6 faces, each loop counterclockwise seen from outside */
    static CadDslSolid cube(CadDsl s = cd()) {
        s.shell {
            planeFace(new Frame(v(0, 0, 0), -Vec.vZ)) {
                loop(v(0, 0, 0)) { line(v(0, 10, 0)); line(v(10, 10, 0)); line(v(10, 0, 0)); line(v(0, 0, 0)) }
            }
            planeFace(new Frame(v(0, 0, 10), Vec.vZ)) {
                loop(v(0, 0, 10)) { line(v(10, 0, 10)); line(v(10, 10, 10)); line(v(0, 10, 10)); line(v(0, 0, 10)) }
            }
            planeFace(new Frame(v(0, 0, 0), -Vec.vY)) {
                loop(v(0, 0, 0)) { line(v(10, 0, 0)); line(v(10, 0, 10)); line(v(0, 0, 10)); line(v(0, 0, 0)) }
            }
            planeFace(new Frame(v(0, 10, 0), Vec.vY)) {
                loop(v(0, 10, 0)) { line(v(0, 10, 10)); line(v(10, 10, 10)); line(v(10, 10, 0)); line(v(0, 10, 0)) }
            }
            planeFace(new Frame(v(0, 0, 0), -Vec.vX)) {
                loop(v(0, 0, 0)) { line(v(0, 0, 10)); line(v(0, 10, 10)); line(v(0, 10, 0)); line(v(0, 0, 0)) }
            }
            planeFace(new Frame(v(10, 0, 0), Vec.vX)) {
                loop(v(10, 0, 0)) { line(v(10, 10, 0)); line(v(10, 10, 10)); line(v(10, 0, 10)); line(v(10, 0, 0)) }
            }
        }
    }

    /**
     * A cylinder: its side bounded by its two circles and its seam, a line gone up and down; its bottom facing down,
     * the normal of its plane up: sameSense false
     */
    static CadDslSolid cylinder() {
        Frame bottom = new Frame(v(0, 0, 0), Vec.vZ, Vec.vX)
        Frame top = new Frame(v(0, 0, 10), Vec.vZ, Vec.vX)
        cd().shell {
            // its loop counterclockwise around its outward normal, -Z: clockwise around the z of the frame
            planeFace(bottom, false) {
                loop(v(5, 0, 0)) { circle(bottom, 5, v(5, 0, 0), true) }
            }
            planeFace(top) {
                loop(v(5, 0, 10)) { circle(top, 5, v(5, 0, 10)) }
            }
            cylindricalFace(bottom, 5) {
                loop(v(5, 0, 0)) {
                    circle(bottom, 5, v(5, 0, 0))
                    line(v(5, 0, 10))
                    circle(top, 5, v(5, 0, 10), true)
                    line(v(5, 0, 0))
                }
            }
        }
    }

    /** A block 10 by 10 whose top is a B-spline surface, rising from 10 to 14 along X, bulging in its middle */
    static CadDslSolid roof() {
        BSplineSurface roof = new BSplineSurface(2, 1, [
                [v(0, 0, 10), v(0, 10, 10)],
                [v(5, 0, 14), v(5, 10, 14)],
                [v(10, 0, 14), v(10, 10, 14)]], [3, 3], [2, 2], [0, 1], [0, 1])
        BSplineCurve front = new BSplineCurve(2, [v(0, 0, 10), v(5, 0, 14), v(10, 0, 14)], [3, 3], [0, 1])
        BSplineCurve back = new BSplineCurve(2, [v(0, 10, 10), v(5, 10, 14), v(10, 10, 14)], [3, 3], [0, 1])
        cd().shell {
            planeFace(new Frame(v(0, 0, 0), -Vec.vZ)) {
                loop(v(0, 0, 0)) { line(v(0, 10, 0)); line(v(10, 10, 0)); line(v(10, 0, 0)); line(v(0, 0, 0)) }
            }
            bsplineFace(roof) {
                loop(v(0, 0, 10)) {
                    bspline(front, v(10, 0, 14))
                    line(v(10, 10, 14))
                    bspline(back, v(0, 10, 10), true)
                    line(v(0, 0, 10))
                }
            }
            planeFace(new Frame(v(0, 0, 0), -Vec.vY)) {
                loop(v(0, 0, 0)) { line(v(10, 0, 0)); line(v(10, 0, 14)); bspline(front, v(0, 0, 10), true); line(v(0, 0, 0)) }
            }
            planeFace(new Frame(v(0, 10, 0), Vec.vY)) {
                loop(v(0, 10, 0)) { line(v(0, 10, 10)); bspline(back, v(10, 10, 14)); line(v(10, 10, 0)); line(v(0, 10, 0)) }
            }
            planeFace(new Frame(v(0, 0, 0), -Vec.vX)) {
                loop(v(0, 0, 0)) { line(v(0, 0, 10)); line(v(0, 10, 10)); line(v(0, 10, 0)); line(v(0, 0, 0)) }
            }
            planeFace(new Frame(v(10, 0, 0), Vec.vX)) {
                loop(v(10, 0, 0)) { line(v(10, 10, 0)); line(v(10, 10, 14)); line(v(10, 0, 14)); line(v(10, 0, 0)) }
            }
        }
    }

    @Test
    void "Cube by its faces"() {
        Measures m = cube().measure()
        assertEquals(1000d, m.volume, TOLERANCE)
        assertTrue(m.valid)
    }

    @Test
    void "Cylinder by its faces"() {
        Measures m = cylinder().measure()
        assertEquals(PI * 250, m.volume, TOLERANCE)
        assertTrue(m.valid)
    }

    @Test
    void "Solid with a B-spline face"() {
        CadDslSolid s = roof()
        Measures m = s.measure()
        // the quadratic rises 4 over x in [0, 10] as 4 (2t - t^2): its mean is 8 / 3
        assertEquals(1000d + 100d * 8 / 3, m.volume, 1e-4)
        assertTrue(m.valid)
        s.display(image())
    }

    @Test
    void "A shell is placed from the current position"() {
        CadDsl s = cd()
        s.position(new Vec(100, 0, 0)) { cube(s) }
        Measures m = s.measure()
        assertEquals(1000d, m.volume, TOLERANCE)
        assertEquals(105d, m.center.x, TOLERANCE)
        assertEquals(5d, m.center.y, TOLERANCE)
        assertEquals(5d, m.center.z, TOLERANCE)
    }

    private static final double PI = Math.PI
}
