package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.brep.Solid
import org.taack.cad.step.brep.SplineCurve

import static java.lang.Math.*

/**
 * What a solid is converted to: the shapes the DSL builds, fused or cut in order. Each shape is drawn from an anchor
 * point, so that the same shape at several places is the same once the anchor is taken away (see {@link Shape#key}),
 * and is written once, in a loop.
 */
@CompileStatic
final class Shapes {
    private Shapes() {}

    /** Digits of the numbers written, and compared */
    static final int DIGITS = 6

    static String num(double v) {
        String s = String.format(Locale.ROOT, "%.${DIGITS}f", v).replaceAll(/\.?0+$/, '')
        s == '-0' ? '0' : s
    }

    static String key(Vec v) { "(${num(v.x)},${num(v.y)},${num(v.z)})" }

    static String key(Vec2d v) { "(${num(v.x)},${num(v.y)})" }
}

/**
 * A segment of a loop in a plane: a line, an arc of circle around center, counterclockwise when ccw, or a B-spline
 */
@CompileStatic
final class Seg {
    final Vec2d from
    final Vec2d to
    final Vec2d center
    final boolean ccw
    /** The B-spline from from to to, its poles (u, v, 0) */
    final SplineCurve spline

    Seg(Vec2d from, Vec2d to, Vec2d center = null, boolean ccw = true) {
        this.from = from
        this.to = to
        this.center = center
        this.ccw = ccw
        this.spline = null
    }

    Seg(Vec2d from, Vec2d to, SplineCurve spline) {
        this.from = from
        this.to = to
        this.center = null
        this.ccw = true
        this.spline = spline
    }

    boolean isArc() { center != null }

    boolean isLine() { center == null && spline == null }

    double getRadius() { center.distance(from) }

    /** Swept angle of an arc, in (0, 2 pi] */
    double getSweep() {
        double s = atan2(to.y - center.y, to.x - center.x) - atan2(from.y - center.y, from.x - center.x)
        if (!ccw) s = -s
        while (s <= 1e-9) s += 2 * PI
        s
    }

    /** The middle of the arc, or of the line */
    Vec2d getMiddle() {
        if (spline != null) return flat(spline.middle)
        if (!arc) return (from + to) * 0.5d
        double a = atan2(from.y - center.y, from.x - center.x) + (ccw ? 1 : -1) * sweep / 2
        center + new Vec2d(cos(a), sin(a)) * radius
    }

    Seg reversed() { spline != null ? new Seg(to, from, spline.reversed()) : new Seg(to, from, center, center == null || !ccw) }

    Seg moved(Vec2d by) {
        if (spline != null) return new Seg(from + by, to + by, spline.mapped { Vec p -> p + new Vec(by.x, by.y, 0) })
        new Seg(from + by, to + by, center == null ? null : center + by, ccw)
    }

    private static Vec2d flat(Vec p) { new Vec2d(p.x, p.y) }

    /** Points from from to to, the arcs as polylines */
    List<Vec2d> points(int perTurn = 64) {
        if (spline != null) {
            List<Vec2d> points = spline.sample(new Vec(from.x, from.y, 0), new Vec(to.x, to.y, 0), true, perTurn / 2 as int).collect { Vec p -> flat(p) }
            return points
        }
        if (!arc) return [from, to]
        double a0 = atan2(from.y - center.y, from.x - center.x), s = (ccw ? 1 : -1) * sweep
        int n = Math.max(2, (int) ceil(perTurn * abs(s) / (2 * PI)))
        (0..n).collect { int i -> i == n ? to : center + new Vec2d(cos(a0 + s * i / n), sin(a0 + s * i / n)) * radius }
    }

    String key() {
        if (spline != null) return "s${spline.degree}${spline.poles.collect { Vec p -> Shapes.key(p) }.join('')}${spline.knots.collect { double k -> Shapes.num(k) }}${spline.weights?.collect { double w -> Shapes.num(w) } ?: ''}"
        arc ? "a${Shapes.key(to)}${Shapes.key(center)}${ccw ? '+' : '-'}" : "l${Shapes.key(to)}"
    }

    @Override
    String toString() {
        if (spline != null) return "spline(${from}->${to}, degree ${spline.degree}, ${spline.poles.size()} poles)"
        arc ? "arc(${from}->${to} around $center ${ccw ? 'ccw' : 'cw'})" : "line(${from}->${to})"
    }
}

/**
 * A closed loop of segments, each one starting where the previous one ends
 */
@CompileStatic
final class Loop2d {
    final List<Seg> segs

    Loop2d(List<Seg> segs) { this.segs = segs }

    List<Vec2d> polygon() { segs.collectMany { Seg s -> s.points().dropRight(1) } }

    double getArea() {
        List<Vec2d> p = polygon()
        double a = 0
        p.eachWithIndex { Vec2d q, int i -> Vec2d r = p[(i + 1) % p.size()]; a += q.x * r.y - r.x * q.y }
        a / 2
    }

    Loop2d reversed() { new Loop2d(segs.reverse().collect { Seg s -> s.reversed() }) }

    /** Counterclockwise, starting at its lowest point (then leftmost), its lines merged when in line */
    Loop2d normalized() {
        Loop2d l = area < 0 ? reversed() : this
        List<Seg> merged = []
        for (Seg s in l.segs) {
            Seg last = merged ? merged.last() : null
            if (last != null && last.line && s.line && collinear(last, s)) merged[-1] = new Seg(last.from, s.to)
            else merged << s
        }
        if (merged.size() > 1 && merged.first().line && merged.last().line && collinear(merged.last(), merged.first())) {
            merged[0] = new Seg(merged.last().from, merged.first().to)
            merged.removeLast()
        }
        int start = 0
        for (int i = 1; i < merged.size(); i++) {
            Vec2d p = merged[i].from, q = merged[start].from
            long py = round(p.y * 1e6), qy = round(q.y * 1e6)
            if (py < qy || py == qy && round(p.x * 1e6) < round(q.x * 1e6)) start = i
        }
        new Loop2d(merged.subList(start, merged.size()) + merged.subList(0, start))
    }

    private static boolean collinear(Seg a, Seg b) {
        Vec2d u = a.to - a.from, v = b.to - b.from
        double cross = u.x * v.y - u.y * v.x
        abs(cross) < 1e-9 * max(1d, u.distance(new Vec2d()) * v.distance(new Vec2d())) && (u.x * v.x + u.y * v.y) > 0
    }

    boolean contains(Vec2d p) {
        List<Vec2d> poly = polygon()
        boolean inside = false
        for (int i = 0, j = poly.size() - 1; i < poly.size(); j = i++) {
            Vec2d a = poly[i], b = poly[j]
            if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
        }
        inside
    }

    /** A single full circle */
    boolean isCircle() { segs.size() == 1 && segs[0].arc || (segs.size() == 2 && segs.every { it.arc } && Shapes.key(segs[0].center) == Shapes.key(segs[1].center)) }

    Loop2d moved(Vec2d by) { new Loop2d(segs.collect { Seg s -> s.moved(by) }) }

    String key() { segs.collect { Seg s -> s.key() }.join('') }

    @Override
    String toString() { segs.toString() }
}

/**
 * A shape of the DSL, at its anchor
 */
@CompileStatic
abstract class Shape {
    /** Where the shape is drawn from */
    abstract Vec getAnchor()

    /** Same for the same shapes, wherever their anchors */
    abstract String key()

    /** Same for the same shapes, wherever their anchors and however turned */
    String shapeKey() { key() }

    /** The shape turned by the rotation, null when it cannot be */
    Shape rotated(Trsf r) { null }

    /** The same shape written another way (a cylinder from its other end), null when there is none */
    Shape getFlipped() { null }
}

/** An axis-aligned box from its lowest corner */
@CompileStatic
final class BoxShape extends Shape {
    final Vec anchor
    final Vec size

    BoxShape(Vec corner, Vec size) {
        this.anchor = corner
        this.size = size
    }

    @Override
    String key() { "box${Shapes.key(size)}" }
}

/** Cylinder (r1 == r2) or cone, from the center of its base along direction */
@CompileStatic
final class ConeShape extends Shape {
    final Vec anchor
    final Vec direction
    final double r1
    final double r2
    final double height

    ConeShape(Vec base, Vec direction, double r1, double r2, double height) {
        this.anchor = base
        this.direction = direction
        this.r1 = r1
        this.r2 = r2
        this.height = height
    }

    boolean isCylinder() { abs(r1 - r2) < 1e-9 }

    @Override
    String key() { "cone${Shapes.key(direction)}${Shapes.num(r1)},${Shapes.num(r2)},${Shapes.num(height)}" }

    @Override
    String shapeKey() { "cone${Shapes.num(r1)},${Shapes.num(r2)},${Shapes.num(height)}" }

    @Override
    Shape rotated(Trsf r) { new ConeShape(r.apply(anchor), r.applyDir(direction), r1, r2, height) }

    @Override
    Shape getFlipped() { new ConeShape(anchor + direction * height, -direction, r2, r1, height) }
}

@CompileStatic
final class SphereShape extends Shape {
    final Vec anchor
    final double radius

    SphereShape(Vec center, double radius) {
        this.anchor = center
        this.radius = radius
    }

    @Override
    String key() { "sphere${Shapes.num(radius)}" }

    @Override
    Shape rotated(Trsf r) { new SphereShape(r.apply(anchor), radius) }
}

/**
 * Planar loops in a plane through the anchor, of normal normal, (u, v) along x and normal ^ x: the first one the
 * outer one, the others its holes
 */
@CompileStatic
final class Profile {
    final Vec anchor
    final Vec normal
    final Vec x
    final List<Loop2d> loops

    Profile(Vec anchor, Vec normal, Vec x, List<Loop2d> loops) {
        this.anchor = anchor
        this.normal = normal
        this.x = x
        this.loops = loops
    }

    Frame getFrame() { new Frame(anchor, normal, x) }

    /** The same profile, its anchor moved to the start of its first loop */
    Profile anchoredAtStart() {
        Vec2d start = loops[0].segs[0].from
        if (start.distance(new Vec2d()) < 1e-12) return this
        new Profile(frame.at(start), normal, x, loops.collect { Loop2d l -> l.moved(-start) })
    }

    String key() { "${Shapes.key(normal)}${Shapes.key(x)}${shapeKey()}" }

    String shapeKey() { loops.collect { Loop2d l -> l.key() }.join('|') }

    Profile rotated(Trsf r) { new Profile(r.apply(anchor), r.applyDir(normal), r.applyDir(x), loops) }
}

/** A prism of the profile along vector */
@CompileStatic
final class PrismShape extends Shape {
    final Profile profile
    final Vec vector

    PrismShape(Profile profile, Vec vector) {
        this.profile = profile
        this.vector = vector
    }

    @Override
    Vec getAnchor() { profile.anchor }

    @Override
    String key() { "prism${Shapes.key(vector)}${profile.key()}" }

    // its length, on which side of the profile
    @Override
    String shapeKey() { "prism${Shapes.num(org.taack.cad.step.brep.Geometry.dot(vector, profile.normal))}${profile.shapeKey()}" }

    @Override
    Shape rotated(Trsf r) { new PrismShape(profile.rotated(r), r.applyDir(vector)) }
}

/**
 * A revolution of the profile around the axis through its anchor along axis; the profile is in the half-plane of the
 * radial direction x, u the radius and v the height along axis
 */
@CompileStatic
final class RevolutionShape extends Shape {
    final Profile profile
    final Vec axis

    RevolutionShape(Profile profile, Vec axis) {
        this.profile = profile
        this.axis = axis
    }

    @Override
    Vec getAnchor() { profile.anchor }

    @Override
    String key() { "revolution${Shapes.key(axis)}${profile.key()}" }

    @Override
    String shapeKey() { "revolution${profile.shapeKey()}" }

    @Override
    Shape rotated(Trsf r) { new RevolutionShape(profile.rotated(r), r.applyDir(axis)) }
}

/**
 * The edges of the face of the solid furthest along normal, a principal direction, rounded: topZ().fillet(radius)
 */
@CompileStatic
final class FilletShape extends Shape {
    final Vec normal
    final double radius
    // the edges of the holes in the face are rounded too: once they are cut
    final boolean holes

    FilletShape(Vec normal, double radius, boolean holes) {
        this.normal = normal
        this.radius = radius
        this.holes = holes
    }

    @Override
    Vec getAnchor() { null }

    @Override
    String key() { "fillet${Shapes.key(normal)}${Shapes.num(radius)}" }
}

/** A solid written as its faces, as in the STEP file */
@CompileStatic
final class ShellShape extends Shape {
    final Solid solid

    ShellShape(Solid solid) { this.solid = solid }

    @Override
    Vec getAnchor() { null }

    @Override
    String key() { "shell${solid.id}" }
}

/**
 * A step of the building of a solid: a shape fused to it (the first one creating it), or cut from it
 */
@CompileStatic
record Op(Shape shape, boolean cut) {}

/**
 * How a solid is built, and what is not exact in it
 */
@CompileStatic
final class Plan {
    final List<Op> ops
    final List<String> notes

    Plan(List<Op> ops, List<String> notes = []) {
        this.ops = ops
        this.notes = notes
    }
}
