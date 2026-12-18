package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.brep.Coedge
import org.taack.cad.step.brep.ConeSurface
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.brep.LineCurve
import org.taack.cad.step.brep.Loop
import org.taack.cad.step.brep.PlaneSurface
import org.taack.cad.step.brep.ConicCurve
import org.taack.cad.step.brep.RevolvedSurface
import org.taack.cad.step.brep.SphereSurface
import org.taack.cad.step.brep.Surface
import org.taack.cad.step.brep.TorusSurface

import static java.lang.Math.*
import static org.taack.cad.step.brep.Geometry.cross
import static org.taack.cad.step.brep.Geometry.dot
import static org.taack.cad.step.brep.Geometry.parallel
import static org.taack.cad.step.brep.Geometry.unit

/**
 * Faces turning around an axis: planes normal to it, cylinders, cones, spheres and tori around it. Each one is a
 * segment of the section by a half-plane bounded by the axis (its meridian), in (r, h): the distance to the axis and
 * the height along it. The segments joined make the profile turned around the axis.
 */
@CompileStatic
final class Revolutions {
    // distances under which two points of the meridian are the same, and a point is on the axis
    private static final double TOL = 1e-5

    final Vec origin
    final Vec axis
    // the half-plane of the profile: along x from the axis
    final Vec x

    Revolutions(Vec origin, Vec axis) {
        this.axis = Geometry.canonical(axis)
        // the origin is the point of the axis closest to the global one
        this.origin = Geometry.projected(new Vec(), origin, this.axis)
        this.x = Geometry.radial(this.axis)
    }

    /**
     * @return The axis around which the surface turns, null when it does not: [point, direction]
     */
    static List<Vec> axisOf(Surface s) {
        if (s instanceof ConeSurface || s instanceof TorusSurface || s instanceof SphereSurface || s instanceof RevolvedSurface) {
            return [s.frame.origin, s.frame.z]
        }
        null
    }

    /** Whether the face turns around this axis */
    boolean turns(Face f) {
        Surface s = f.surface
        if (s instanceof PlaneSurface) return parallel(s.frame.z, axis)
        if (s instanceof SphereSurface) return onAxis(s.frame.origin)
        List<Vec> a = axisOf(s)
        a != null && parallel(a[1], axis) && onAxis(a[0])
    }

    private boolean onAxis(Vec p) { Geometry.radius(p, origin, axis) < TOL }

    double r(Vec p) { Geometry.radius(p, origin, axis) }

    double h(Vec p) { dot(p - origin, axis) }

    private Vec2d rh(Vec p) { new Vec2d(r(p), h(p)) }

    /**
     * The profile of a solid of revolution, or of a feature on another solid
     * @param open Whether the meridians may end off the axis (the ends of a feature on the faces of the solid, or of
     * a solid on its features): they are then joined to the axis
     * @param cut Whether the faces may be cut by features: the planes are then disks or rings, whatever their edges
     * @return The loops of the profile in (r, h), null when the faces do not make one
     */
    List<Loop2d> profile(Collection<Face> faces, boolean open, boolean cut = false) {
        List<Seg> segs = []
        for (Face f in faces) {
            if (!turns(f)) return null
            List<Seg> m = meridian(f, cut)
            if (m == null) return null
            segs.addAll(m.findAll { Seg s -> s.arc || s.from.distance(s.to) >= TOL })
        }
        chain(merged(segs), open)
    }

    /**
     * Whether the plane, normal to the axis, is bounded by circles around it: a disk or a ring
     */
    boolean round(Face f) {
        f.loops.every { Loop l ->
            List<Double> rs = l.points.collect { Vec p -> r(p) }
            rs.max() - rs.min() <= TOL
        }
    }

    /**
     * The segments on the same line, or the same circle, overlapping or end to end, merged: faces split in halves (a
     * cylinder cut along its axis) have the same meridian, the parts of a face cut by a feature parts of it
     */
    private static List<Seg> merged(List<Seg> segs) {
        Map<String, List<Seg>> carriers = new LinkedHashMap<>()
        for (Seg s in segs) carriers.computeIfAbsent(carrier(s)) { [] } << s
        carriers.values().collectMany { List<Seg> same -> same[0].arc ? mergedArcs(same) : mergedLines(same) }
    }

    // The line, or the circle, a segment is on
    private static String carrier(Seg s) {
        if (s.arc) return "a${Shapes.key(s.center)}${Shapes.num(s.radius)}"
        Vec2d d = s.to - s.from
        double n = d.distance(new Vec2d())
        Vec2d u = new Vec2d(d.x / n, d.y / n)
        if (u.x < -1e-9 || abs(u.x) <= 1e-9 && u.y < 0) u = -u
        // the distance of the line to the origin, along its normal
        "l${Shapes.key(u)}${Shapes.num(s.from.x * u.y - s.from.y * u.x)}"
    }

    private static List<Seg> mergedLines(List<Seg> segs) {
        Vec2d d = segs[0].to - segs[0].from
        Vec2d u = d * (1d / d.distance(new Vec2d()))
        Vec2d o = segs[0].from
        List<double[]> spans = segs.collect { Seg s ->
            double a = dot2(s.from - o, u), b = dot2(s.to - o, u)
            [min(a, b), max(a, b)] as double[]
        }
        union(spans, Double.NaN).collect { double[] t -> new Seg(o + u * t[0], o + u * t[1]) }
    }

    private static List<Seg> mergedArcs(List<Seg> segs) {
        Vec2d c = segs[0].center
        double radius = segs[0].radius
        if (segs.any { Seg s -> s.from.distance(s.to) < TOL }) return [segs.find { Seg s -> s.from.distance(s.to) < TOL }]
        List<double[]> spans = segs.collect { Seg s ->
            Seg ccw = s.ccw ? s : s.reversed()
            double a = atan2(ccw.from.y - c.y, ccw.from.x - c.x)
            [a, a + ccw.sweep] as double[]
        }
        union(spans, 2 * PI).collect { double[] t ->
            new Seg(c + new Vec2d(cos(t[0]), sin(t[0])) * radius, c + new Vec2d(cos(t[1]), sin(t[1])) * radius, c, true)
        }
    }

    /** The union of intervals; with a period, those of angles */
    private static List<double[]> union(List<double[]> spans, double period) {
        List<double[]> sorted = spans.sort { double[] a, double[] b -> a[0] <=> b[0] }
        List<double[]> result = []
        for (double[] t in sorted) {
            double[] last = result ? result.last() : null
            if (last != null && t[0] <= last[1] + 1e-9) last[1] = max(last[1], t[1])
            else result << ([t[0], t[1]] as double[])
        }
        if (!Double.isNaN(period) && result.size() > 1 && result.last()[1] >= result[0][0] + period - 1e-9) {
            result[0][0] = result.last()[0]
            result[0][1] = max(result[0][1] + period, result.last()[1])
            result.removeLast()
        }
        result
    }

    private static double dot2(Vec2d a, Vec2d b) { a.x * b.x + a.y * b.y }

    /** The meridians of a face, null when they cannot be found */
    private List<Seg> meridian(Face f, boolean cut) {
        Surface s = f.surface
        List<Vec> points = f.points
        if (s instanceof PlaneSurface) {
            double height = h(s.frame.origin)
            List<Loop> loops = f.loops.findAll { Loop l -> !l.points.empty }
            List<Double> radii = []
            for (Loop l in loops) {
                List<Double> rs = l.points.collect { Vec p -> r(p) }
                if (rs.max() - rs.min() > TOL && !cut) return null
                // a hole off the axis, the edge of a feature
                if (cut && !l.outer && loops.size() > 1 && rs.max() - rs.min() > TOL) continue
                radii << (l.outer || loops.size() == 1 ? rs.max() : rs.min())
            }
            if (radii.size() == 1) return [new Seg(new Vec2d(0, height), new Vec2d(radii[0], height))]
            if (radii.size() == 2) return [new Seg(new Vec2d(radii.min(), height), new Vec2d(radii.max(), height))]
            return null
        }
        if (s instanceof ConeSurface) {
            ConeSurface c = (ConeSurface) s
            Vec low = points.min { Vec p -> h(p) }, high = points.max { Vec p -> h(p) }
            if (c.cylinder) return [new Seg(new Vec2d(c.radius, h(low)), new Vec2d(c.radius, h(high)))]
            if (h(high) - h(low) < TOL) {
                // a single circle: the cone goes to its apex
                Vec apex = c.frame.origin + c.frame.z * (-c.radius / tan(c.semiAngle))
                return [new Seg(rh(low), new Vec2d(0, h(apex)))]
            }
            return [new Seg(rh(low), rh(high))]
        }
        if (s instanceof RevolvedSurface) return revolvedMeridian((RevolvedSurface) s, points)
        if (s instanceof SphereSurface || s instanceof TorusSurface) {
            double radius = s instanceof SphereSurface ? ((SphereSurface) s).radius : ((TorusSurface) s).minor
            Vec2d center = new Vec2d(0, h(s.frame.origin))
            if (s instanceof TorusSurface) {
                // the circle of the tube in the half-plane, or the one beyond the axis, for a spindle torus whose tube
                // crosses it
                Vec2d near = new Vec2d(((TorusSurface) s).major, center.y), far = new Vec2d(-((TorusSurface) s).major, center.y)
                Vec2d p = rh(points[0])
                center = abs(p.distance(near) - radius) <= abs(p.distance(far) - radius) ? near : far
            }
            List<Loop> loops = f.loops.findAll { Loop l -> l.coedges }
            List<Double> angles = points.collect { Vec p -> Vec2d q = rh(p) - center; atan2(q.y, q.x) }
            // a face cut by features, or with a seam: the arc through its points
            if (Prisms.distinct(angles.collect { double a -> a * radius }).size() > 2) return arcThrough(points, center, radius)
            if (loops.empty) {
                if (s instanceof TorusSurface) return null
                return [new Seg(center - new Vec2d(0, radius), center + new Vec2d(0, radius), center, true)]
            }
            // the arc starts at a boundary, and goes the way the face goes from it
            Coedge c = loops[0].coedges[0]
            List<Vec> along = c.sample()
            Vec a = along[0]
            Vec inward = cross(f.normal(a), along[1] - along[0])
            Vec2d from = rh(a)
            Vec2d way = new Vec2d(dot(inward, unit(a - Geometry.projected(a, origin, axis))), dot(inward, axis))
            Vec2d radial = from - center
            boolean ccw = radial.x * way.y - radial.y * way.x > 0
            List<Vec2d> others = loops.drop(1).collect { Loop l -> rh(l.points[0]) }
            if (others.size() > 1) return null
            Vec2d to
            if (others) {
                to = others[0]
            } else {
                if (s instanceof TorusSurface) return null
                // a cap: to the pole reached first
                Vec2d north = center + new Vec2d(0, radius), south = center - new Vec2d(0, radius)
                to = new Seg(from, north, center, ccw).sweep < new Seg(from, south, center, ccw).sweep ? north : south
            }
            return [new Seg(from, to, center, ccw)]
        }
        null
    }

    /**
     * The meridian of a surface of revolution of a line or a circle, through the points of its face: its seam is a
     * meridian
     */
    private List<Seg> revolvedMeridian(RevolvedSurface s, List<Vec> points) {
        if (s.generatrix instanceof LineCurve) {
            Vec low = points.min { Vec p -> h(p) }, high = points.max { Vec p -> h(p) }
            return [new Seg(rh(low), rh(high))]
        }
        if (!(s.generatrix instanceof ConicCurve) || !((ConicCurve) s.generatrix).circle) return null
        ConicCurve c = (ConicCurve) s.generatrix
        // the circle is in a plane through the axis
        if (!Geometry.perpendicular(c.axis, axis) || abs(dot(c.center - origin, c.axis)) > TOL) return null
        arcThrough(points, rh(c.center), c.r1)
    }

    // The arc of the circle through the points, around the largest gap between them
    private List<Seg> arcThrough(List<Vec> points, Vec2d center, double radius) {
        List<Double> sorted = points.collect { Vec p -> Vec2d q = rh(p) - center; atan2(q.y, q.x) }.sort()
        int gap = (0..<sorted.size()).max { int i -> (i + 1 < sorted.size() ? sorted[i + 1] : sorted[0] + 2 * PI) - sorted[i] }
        double from = gap + 1 < sorted.size() ? sorted[gap + 1] : sorted[0], to = sorted[gap]
        [new Seg(center + new Vec2d(cos(from), sin(from)) * radius, center + new Vec2d(cos(to), sin(to)) * radius, center, true)]
    }

    /**
     * Joins the segments in loops: the ends left on the axis are joined along it, the other ones to the axis first
     * when open
     */
    private static List<Loop2d> chain(List<Seg> segs, boolean open) {
        List<Seg> all = new ArrayList<>(segs)
        List<Vec2d> ends = loose(all)
        for (Vec2d e in ends) {
            if (e.x < TOL) continue
            if (!open) return null
            all << new Seg(e, new Vec2d(0, e.y))
        }
        List<Vec2d> onAxis = loose(all).sort { Vec2d e -> e.y }
        if (onAxis.size() % 2 != 0 || onAxis.any { Vec2d e -> e.x >= TOL }) return null
        for (int i = 0; i < onAxis.size(); i += 2) all << new Seg(onAxis[i], onAxis[i + 1])
        List<Loop2d> loops = []
        List<Seg> left = new ArrayList<>(all)
        while (left) {
            Seg s = left.removeFirst()
            List<Seg> loop = [s]
            Vec2d start = s.from, at = s.to
            while (at.distance(start) > TOL) {
                Seg n = left.find { Seg o -> o.from.distance(at) < TOL || o.to.distance(at) < TOL }
                if (n == null) return null
                left.remove(n)
                if (n.from.distance(at) >= TOL) n = n.reversed()
                loop << n
                at = n.to
            }
            Loop2d l = new Loop2d(loop).normalized()
            if (folded(l)) return null
            loops << l
        }
        loops
    }

    // Whether a loop goes back on itself: the meridians were not joined right
    private static boolean folded(Loop2d l) {
        int n = l.segs.size()
        abs(l.area) < TOL || (0..<n).any { int i ->
            Seg a = l.segs[i], b = l.segs[(i + 1) % n]
            if (a.arc || b.arc) return false
            Vec2d u = a.to - a.from, v = b.to - b.from
            abs(u.x * v.y - u.y * v.x) < 1e-9 * u.distance(new Vec2d()) * v.distance(new Vec2d()) && u.x * v.x + u.y * v.y < 0
        }
    }

    // The ends of the segments that end no other one
    private static List<Vec2d> loose(List<Seg> segs) {
        List<Vec2d> ends = segs.collectMany { Seg s -> s.arc && s.from.distance(s.to) < TOL ? [] : [s.from, s.to] }
        ends.findAll { Vec2d e -> ends.count { Vec2d o -> o.distance(e) < TOL } == 1 }
    }

    /**
     * Whether the faces turn whole around the axis: their edges along the axis are shared by them only. A face that
     * goes a quarter turn (a fillet along an edge) does not.
     */
    boolean whole(Collection<Face> faces) {
        Set<Face> group = faces as Set<Face>
        faces.every { Face f ->
            f.coedges.every { Coedge c ->
                !(c.edge.curve instanceof LineCurve) || !parallel(((LineCurve) c.edge.curve).direction, axis) ||
                        c.partner?.face in group
            }
        }
    }
}
