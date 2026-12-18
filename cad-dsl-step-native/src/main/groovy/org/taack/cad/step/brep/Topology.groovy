package org.taack.cad.step.brep

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Vec

/**
 * The boundary representation of a solid: faces bounded by loops of oriented edges (coedges), sharing their edges
 */
@CompileStatic
final class Vertex {
    final long id
    final Vec point

    Vertex(long id, Vec point) {
        this.id = id
        this.point = point
    }

    @Override
    String toString() { "Vertex#$id$point" }
}

@CompileStatic
final class Edge {
    final long id
    final Vertex start
    final Vertex end
    final Curve curve
    // the edge runs along its curve, else against it
    final boolean sameSense
    // its uses by the loops of the faces: two in a closed shell, a seam being used twice by the same face
    final List<Coedge> coedges = []

    Edge(long id, Vertex start, Vertex end, Curve curve, boolean sameSense) {
        this.id = id
        this.start = start
        this.end = end
        this.curve = curve
        this.sameSense = sameSense
    }

    boolean isClosed() { start.is(end) || Geometry.same(start.point, end.point) }

    /** Points from start to end */
    List<Vec> sample(int n = 16) {
        curve.sample(start.point, end.point, sameSense, n)
    }

    @Override
    String toString() { "Edge#$id(${curve.class.simpleName} $start.point -> $end.point)" }
}

/**
 * An edge in a loop, the loop running along it when forward
 */
@CompileStatic
final class Coedge {
    final Edge edge
    final boolean forward
    Loop loop

    Coedge(Edge edge, boolean forward) {
        this.edge = edge
        this.forward = forward
    }

    Vec getStart() { forward ? edge.start.point : edge.end.point }

    Vec getEnd() { forward ? edge.end.point : edge.start.point }

    Face getFace() { loop.face }

    /** The other use of its edge, on the neighboring face (or on the same one for a seam) */
    Coedge getPartner() { edge.coedges.find { Coedge c -> !c.is(this) } }

    /** Points from start to end */
    List<Vec> sample(int n = 16) {
        List<Vec> points = edge.sample(n)
        forward ? points : points.reverse()
    }

    @Override
    String toString() { "${forward ? '+' : '-'}$edge" }
}

/**
 * A loop of a face, its coedges running counterclockwise seen from the outside of the material (the face on their
 * left), clockwise for the holes. A vertex loop (the apex of a cone) has no coedges.
 */
@CompileStatic
final class Loop {
    final List<Coedge> coedges
    final Vertex vertex
    final boolean outer
    Face face

    Loop(List<Coedge> coedges, Vertex vertex, boolean outer) {
        this.coedges = coedges
        this.vertex = vertex
        this.outer = outer
        coedges.each { Coedge c -> c.loop = this }
    }

    List<Vec> getPoints() {
        vertex ? [vertex.point] : coedges.collectMany { Coedge c -> c.sample() }
    }
}

@CompileStatic
final class Face {
    final long id
    final Surface surface
    // the normal of the face is the one of its surface, else the opposite
    final boolean sameSense
    final List<Loop> loops

    Face(long id, Surface surface, boolean sameSense, List<Loop> loops) {
        this.id = id
        this.surface = surface
        this.sameSense = sameSense
        this.loops = loops
        loops.each { Loop l -> l.face = this }
    }

    /** Normal out of the material at p */
    Vec normal(Vec p) {
        Vec n = surface.normal(p)
        n == null ? null : sameSense ? n : -n
    }

    List<Coedge> getCoedges() { loops.collectMany { Loop l -> l.coedges } }

    /**
     * A point inside the face, near the middle of its longest edge: the loops go counterclockwise around the normal out
     * of the material, the face is on their left. Null when its normal is not known (a B-spline surface)
     */
    Vec getInside() {
        Coedge longest = coedges.max { Coedge c -> length(c.sample(16)) }
        if (longest == null) return null
        List<Vec> s = longest.sample(16)
        // a line is sampled by its ends
        Vec m, t
        if (s.size() == 2) {
            m = (s[0] + s[1]) * 0.5d
            t = s[1] - s[0]
        } else {
            int k = s.size().intdiv(2) as int
            m = s[k]
            t = s[k + 1] - s[k - 1]
        }
        Vec n = normal(m)
        if (n == null || Geometry.norm(t) < 1e-12) return null
        Vec p = m + Geometry.unit(Geometry.cross(n, t)) * (length(s) * 0.02)
        surface.projected(p)
    }

    private static double length(List<Vec> points) {
        double l = 0
        for (int i = 1; i < points.size(); i++) l += Geometry.norm(points[i] - points[i - 1])
        l
    }

    List<Edge> getEdges() { coedges*.edge.unique { Edge e -> e.id } }

    /** Points of its boundary */
    List<Vec> getPoints() { loops.collectMany { Loop l -> l.points } }

    /** The faces sharing an edge with it */
    Set<Face> getNeighbors() {
        coedges.collect { Coedge c -> c.partner?.face }.findAll { Face f -> f != null && !f.is(this) } as Set<Face>
    }

    @Override
    String toString() { "Face#$id(${surface.class.simpleName})" }
}

/**
 * A solid: its outer shell, and the shells of its voids, all faces together
 */
@CompileStatic
final class Solid {
    final long id
    final List<Face> faces

    Solid(long id, List<Face> faces) {
        this.id = id
        this.faces = faces
    }

    List<Vertex> getVertices() {
        faces.collectMany { Face f -> f.coedges.collectMany { Coedge c -> [c.edge.start, c.edge.end] } + f.loops.findResults { Loop l -> l.vertex } }
                .unique { Vertex v -> v.id }
    }

    List<Edge> getEdges() { faces.collectMany { Face f -> f.edges }.unique { Edge e -> e.id } }

    /** Lowest and highest corners of the box around its boundary */
    List<Vec> getBounds() {
        List<Vec> points = faces.collectMany { Face f -> f.points }
        [new Vec(points*.x.min(), points*.y.min(), points*.z.min()), new Vec(points*.x.max(), points*.y.max(), points*.z.max())]
    }

    @Override
    String toString() { "Solid#$id(${faces.size()} faces)" }
}
