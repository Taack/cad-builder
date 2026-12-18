package org.taack.cad.dsl

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.BSplineCurve
import org.taack.cad.dsl.geom.BSplineSurface
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Shell
import org.taack.cad.dsl.geom.Vec

import static java.lang.Math.toRadians

/**
 * The faces of a solid given by its faces, see {@link CadDsl#shell}. Each face is its surface, then its loops, none
 * for a whole surface (a sphere); sameSense false when the outward normal of the face is the opposite of the one of its surface.
 */
@CompileStatic
class CadDslShell {
    final Shell shell = new Shell()

    void planeFace(Frame frame, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.Plane(frame), sameSense, c)
    }

    /** The cylinder of axis the z of the frame */
    void cylindricalFace(Frame frame, Number radius, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.Conical(frame, radius.toDouble(), 0), sameSense, c)
    }

    /** The cone of axis the z of the frame, radius in its plane, widening by its half-angle (degrees) along z */
    void conicalFace(Frame frame, Number radius, Number angle, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.Conical(frame, radius.toDouble(), toRadians(angle.toDouble())), sameSense, c)
    }

    void sphericalFace(Frame frame, Number radius, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.Spherical(frame, radius.toDouble()), sameSense, c)
    }

    void toroidalFace(Frame frame, Number major, Number minor, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.Toroidal(frame, major.toDouble(), minor.toDouble()), sameSense, c)
    }

    void bsplineFace(BSplineSurface surface, boolean sameSense = true, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        face(new Shell.BSpline(surface), sameSense, c)
    }

    private void face(Shell.Surface surface, boolean sameSense, @DelegatesTo(value = Loops, strategy = Closure.DELEGATE_FIRST) Closure c) {
        Shell.Face face = new Shell.Face(surface, sameSense)
        c.delegate = new Loops(face)
        c.resolveStrategy = Closure.DELEGATE_FIRST
        c.call()
        shell.faces << face
    }

    /** The loops of a face, the outer one first */
    @CompileStatic
    static class Loops {
        private final Shell.Face face

        Loops(Shell.Face face) { this.face = face }

        void loop(Vec start, @DelegatesTo(value = Edges, strategy = Closure.DELEGATE_FIRST) Closure c) {
            Shell.Loop loop = new Shell.Loop(start)
            c.delegate = new Edges(loop)
            c.resolveStrategy = Closure.DELEGATE_FIRST
            c.call()
            if (!loop.edges) throw new IllegalArgumentException('A loop without edge')
            face.loops << loop
        }
    }

    /**
     * The edges of a loop, each one from the end of the previous one; reversed when the edge goes against its curve
     */
    @CompileStatic
    static class Edges {
        private final Shell.Loop loop

        Edges(Shell.Loop loop) { this.loop = loop }

        void line(Vec to) {
            loop.edges << new Shell.Edge(new Shell.Line(), to, false)
        }

        /** An arc of the circle around the z of the frame, counterclockwise unless reversed */
        void circle(Frame frame, Number radius, Vec to, boolean reversed = false) {
            loop.edges << new Shell.Edge(new Shell.Conic(frame, radius.toDouble(), radius.toDouble()), to, reversed)
        }

        /** An arc of the ellipse of major radius along the x of the frame, counterclockwise unless reversed */
        void ellipse(Frame frame, Number major, Number minor, Vec to, boolean reversed = false) {
            loop.edges << new Shell.Edge(new Shell.Conic(frame, major.toDouble(), minor.toDouble()), to, reversed)
        }

        void bspline(BSplineCurve curve, Vec to, boolean reversed = false) {
            loop.edges << new Shell.Edge(new Shell.BSplineEdge(curve), to, reversed)
        }
    }
}
