package org.taack.cad.dsl.geom

import groovy.transform.CompileStatic

/**
 * A solid given by its faces, as in a STEP file: each face a surface bounded by loops of edges, each edge a curve
 * between two points. The kernel sews the faces into a solid.
 */
@CompileStatic
final class Shell {
    final List<Face> faces = []

    /**
     * A face: its surface, whether its outward normal is the one of the surface (else the opposite), and its loops
     */
    static final class Face {
        final Surface surface
        final boolean sameSense
        final List<Loop> loops = []

        Face(Surface surface, boolean sameSense) {
            this.surface = surface
            this.sameSense = sameSense
        }
    }

    /** Edges, from start back to start */
    static final class Loop {
        final Vec start
        final List<Edge> edges = []

        Loop(Vec start) { this.start = start }
    }

    /**
     * An edge of a loop, from the end of the previous one (or the start of the loop) to: along its curve, or against it
     * when reversed. A closed curve, a whole circle, goes from a point back to it.
     */
    static final class Edge {
        final Curve curve
        final Vec to
        final boolean reversed

        Edge(Curve curve, Vec to, boolean reversed) {
            this.curve = curve
            this.to = to
            this.reversed = reversed
        }
    }

    /** PLANE, CYLINDRICAL_SURFACE, CONICAL_SURFACE, SPHERICAL_SURFACE, TOROIDAL_SURFACE or B_SPLINE_SURFACE */
    static abstract class Surface {}

    static final class Plane extends Surface {
        final Frame frame

        Plane(Frame frame) { this.frame = frame }
    }

    /** Cylinder (angle 0) or cone, of radius radius in the plane of the frame, its half-angle in radians */
    static final class Conical extends Surface {
        final Frame frame
        final double radius
        final double angle

        Conical(Frame frame, double radius, double angle) {
            this.frame = frame
            this.radius = radius
            this.angle = angle
        }
    }

    static final class Spherical extends Surface {
        final Frame frame
        final double radius

        Spherical(Frame frame, double radius) {
            this.frame = frame
            this.radius = radius
        }
    }

    static final class Toroidal extends Surface {
        final Frame frame
        final double major
        final double minor

        Toroidal(Frame frame, double major, double minor) {
            this.frame = frame
            this.major = major
            this.minor = minor
        }
    }

    static final class BSpline extends Surface {
        final BSplineSurface surface

        BSpline(BSplineSurface surface) { this.surface = surface }
    }

    /** LINE, CIRCLE, ELLIPSE or B_SPLINE_CURVE */
    static abstract class Curve {}

    /** The line through the ends of the edge */
    static final class Line extends Curve {}

    /** Circle (radius1 == radius2) or ellipse in the plane of the frame, counterclockwise around its z */
    static final class Conic extends Curve {
        final Frame frame
        final double radius1
        final double radius2

        Conic(Frame frame, double radius1, double radius2) {
            this.frame = frame
            this.radius1 = radius1
            this.radius2 = radius2
        }
    }

    static final class BSplineEdge extends Curve {
        final BSplineCurve curve

        BSplineEdge(BSplineCurve curve) { this.curve = curve }
    }
}
