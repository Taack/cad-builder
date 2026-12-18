package org.taack.cad.freecad

import groovy.transform.CompileStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.taack.cad.dsl.CadDsl
import org.taack.cad.dsl.CadDslSolid
import org.taack.cad.dsl.ShellTest
import org.taack.cad.dsl.geom.Vec

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.taack.cad.dsl.CadDsl.cd

/**
 * The solids of ShellTest, by their faces, and the moves that replace a solid, built by FreeCAD: their volumes read
 * back from the STEP files written, as FreeCAD measures nothing yet
 */
@CompileStatic
class FreeCadShellTest {
    @TempDir
    File dir

    private double volume(CadDslSolid s, String name) {
        File step = new File(dir, name + '.step')
        s.display(step.path)
        FreeCadSession.get().call(null, 'volume', step.path) as double
    }

    @Test
    void "Cube by its faces"() {
        assertEquals(1000d, volume(ShellTest.cube(), 'cube'), 1e-6)
    }

    @Test
    void "Cylinder by its faces, its seam an edge gone both ways"() {
        assertEquals(Math.PI * 250, volume(ShellTest.cylinder(), 'cylinder'), 1e-6)
    }

    @Test
    void "Solid with a B-spline face"() {
        assertEquals(1000d + 100d * 8 / 3, volume(ShellTest.roof(), 'roof'), 1e-4)
    }

    @Test
    void "A shell is placed from the current position, and cut"() {
        CadDsl s = cd()
        s.position(new Vec(100, 0, 0)) { ShellTest.cube(s) }
        s.cut { position(new Vec(100, 0, 0)) { box(5, 10, 10) } }
        assertEquals(500d, volume(s, 'placed'), 1e-6)
    }

    @Test
    void "A scaled solid, and a solid mirrored without its copy"() {
        assertEquals(48000d, volume(cd().box(10, 20, 30).scale(2, new Vec(10, 0, 0)), 'scaled'), 1e-6)
        // the box mirrored alone, x from 30 to 40, fused with a box from 35 to 45: x from 30 to 45
        CadDsl m = cd()
        m.box(10, 20, 30).mirror(new Vec(20, 0, 0), Vec.vX, false)
        m.fuse { position(new Vec(35, 0, 0)) { box(10, 20, 30) } }
        assertEquals(9000d, volume(m, 'mirrored'), 1e-6)
    }
}
