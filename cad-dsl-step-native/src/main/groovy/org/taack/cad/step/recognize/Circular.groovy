package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.step.brep.Geometry

import static java.lang.Math.*
import static org.taack.cad.step.brep.Geometry.LIN
import static org.taack.cad.step.brep.Geometry.cross
import static org.taack.cad.step.brep.Geometry.dot
import static org.taack.cad.step.brep.Geometry.norm
import static org.taack.cad.step.brep.Geometry.unit

/**
 * The same shape turned around an axis by the same angle, again and again: holes on a circle, the teeth of a wheel.
 * Its shapes are in their order around the axis, each one the one before turned by the angle.
 */
@CompileStatic
final class Circular {
    final List<Shape> shapes
    /** The shapes as found, some written from their other end in shapes */
    final Set<Shape> sources
    final Vec center
    final Vec axis
    final double degrees

    private Circular(List<Shape> shapes, Set<Shape> sources, Vec center, Vec axis, double degrees) {
        this.shapes = shapes
        this.sources = sources
        this.center = center
        this.axis = axis
        this.degrees = degrees
    }

    /**
     * The shapes evenly turned around an axis, the one through the circle of their anchors: null when they are not,
     * or fewer than 3
     */
    static Circular find(List<Shape> shapes) {
        if (shapes.size() < 3 || shapes.any { Shape s -> s.anchor == null }) return null
        Set<Shape> sources = Collections.newSetFromMap(new IdentityHashMap<Shape, Boolean>())
        sources.addAll(shapes)
        // each shape written from its end the nearest the middle of all: radial holes from the inside
        Vec middle = new Vec()
        shapes.each { Shape s -> middle = middle + s.anchor }
        middle = middle * (1d / shapes.size())
        shapes = shapes.collect { Shape s ->
            Shape f = s.flipped
            f != null && norm(f.anchor - middle) < norm(s.anchor - middle) - LIN ? f : s
        }
        List<Vec> anchors = shapes*.anchor
        Vec a0 = anchors[0]
        // the plane of the anchors, through 3 of them not in line
        Vec a1 = anchors[1]
        Vec a2 = anchors.drop(2).find { Vec a -> norm(cross(a1 - a0, a - a0)) > LIN * norm(a1 - a0) }
        if (a2 == null) return null
        Vec axis = Geometry.canonical(unit(cross(a1 - a0, a2 - a0)))
        if (anchors.any { Vec a -> abs(dot(a - a0, axis)) > LIN }) return null
        Vec center = circumcenter(a0, a1, a2)
        double radius = norm(a0 - center)
        if (radius < LIN || anchors.any { Vec a -> abs(norm(a - center) - radius) > LIN }) return null
        // the angles of the anchors from the first one, around the axis
        Vec e1 = unit(a0 - center), e2 = cross(axis, e1)
        List<Integer> order = (0..<shapes.size()).toList()
        List<Double> angles = anchors.collect { Vec a ->
            double t = atan2(dot(a - center, e2), dot(a - center, e1))
            t < -1e-12 ? t + 2 * PI : max(0d, t)
        }
        order.sort { int i -> angles[i] }
        // the pattern starts after the widest gap: anywhere when it goes all around
        int n = order.size()
        int start = 0
        double widest = -1
        for (int k = 0; k < n; k++) {
            double gap = k == 0 ? angles[order[0]] + 2 * PI - angles[order[n - 1]] : angles[order[k]] - angles[order[k - 1]]
            if (gap > widest + 1e-6) {
                widest = gap
                start = k
            }
        }
        double narrowest = (1..<n).collect { int k -> angles[order[k]] - angles[order[k - 1]] }.min()
        if (widest - narrowest < 1e-6) {
            // all around: from the shape the nearest the X axis (Y when the axis is X), counterclockwise
            Vec x = Geometry.parallel(axis, Vec.vX) ? Vec.vY : Vec.vX
            Vec u = unit(x - axis * dot(x, axis)), v = cross(axis, u)
            start = (0..<n).min { int k ->
                Vec a = anchors[order[k]] - center
                double t = atan2(dot(a, v), dot(a, u))
                t < -1e-9 ? t + 2 * PI : t
            }
        }
        List<Shape> ordered = (0..<n).collect { int k -> shapes[order[(start + k) % n]] }
        double step = angles[order[(start + 1) % n]] - angles[order[start]]
        if (step < 0) step += 2 * PI
        double degrees = toDegrees(step)
        double rounded = Math.rint(degrees * 1e6) / 1e6
        if (abs(degrees - rounded) < 1e-6) degrees = rounded
        // each shape the first one turned
        Shape first = ordered[0]
        for (int k = 1; k < n; k++) {
            Shape turned = first.rotated(Trsf.rotation(axis, degrees * k, center))
            if (turned == null || !same(turned, ordered[k]) && !same(turned.flipped, ordered[k])) return null
        }
        new Circular(ordered, sources, center, axis, degrees)
    }

    private static boolean same(Shape a, Shape b) {
        a != null && a.key() == b.key() && norm(a.anchor - b.anchor) <= LIN
    }

    private static Vec circumcenter(Vec a, Vec b, Vec c) {
        Vec ab = b - a, ac = c - a
        Vec n = cross(ab, ac)
        double d = 2 * dot(n, n)
        a + (cross(n, ab) * dot(ac, ac) + cross(ac, n) * dot(ab, ab)) * (1d / d)
    }
}
