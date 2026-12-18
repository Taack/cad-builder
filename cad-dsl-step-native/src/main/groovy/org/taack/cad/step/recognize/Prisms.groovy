package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.brep.Coedge
import org.taack.cad.step.brep.ConeSurface
import org.taack.cad.step.brep.ExtrusionSurface
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.brep.LineCurve
import org.taack.cad.step.brep.Loop
import org.taack.cad.step.brep.PlaneSurface
import org.taack.cad.step.brep.SplineCurve
import org.taack.cad.step.brep.SplineSurface

import static java.lang.Math.*
import static org.taack.cad.step.brep.Geometry.LIN
import static org.taack.cad.step.brep.Geometry.cross
import static org.taack.cad.step.brep.Geometry.dot
import static org.taack.cad.step.brep.Geometry.parallel
import static org.taack.cad.step.brep.Geometry.perpendicular
import static org.taack.cad.step.brep.Geometry.unit

/**
 * A 2.5D solid along a direction d: all its faces are caps (planes normal to d) or sides (planes and cylinders along
 * d). Between two consecutive heights of its vertices, its section does not change: it is found by walking along the
 * sides, from one edge along d to the next one. A loop found in consecutive sections is a single prism; the prisms
 * of the outer loops are fused, the ones of the holes cut, the islands in the holes fused again...
 */
@CompileStatic
final class Prisms {
    enum Kind { CAP, SIDE }

    private final Vec d
    private final Collection<Face> faces
    private final Set<Loop> ignored
    private final Set<Face> blends

    // the plane of the profiles: its normal (d or -d) and its u direction
    final Vec normal
    final Vec x

    /**
     * @param faces The faces of the solid, or of its base
     * @param ignored Loops of those faces left out: the edges of the features taken away from the base
     */
    Prisms(Vec d, Collection<Face> faces, Set<Loop> ignored = [] as Set<Loop>) {
        this(d, faces, ignored, [] as Set<Face>)
    }

    /**
     * @param blends Fillets rounding the edges of the caps, left out: the prisms are those of the solid with sharp edges
     */
    Prisms(Vec d, Collection<Face> faces, Set<Loop> ignored, Set<Face> blends) {
        this.d = Geometry.canonical(d)
        this.faces = faces.findAll { Face f -> !(f in blends) }
        this.blends = blends
        this.ignored = ignored
        List<Vec> axes = planeAxes(this.d)
        normal = axes[0]
        x = axes[1]
    }

    /**
     * The normal and the u direction of the plane normal to d: those of Frame.xy, Frame.xz and Frame.yz for the
     * principal directions
     */
    static List<Vec> planeAxes(Vec d) {
        if (parallel(d, Vec.vZ)) return [Vec.vZ, Vec.vX]
        if (parallel(d, Vec.vY)) return [-Vec.vY, Vec.vX]
        if (parallel(d, Vec.vX)) return [Vec.vX, Vec.vY]
        [d, Geometry.radial(d)]
    }

    static Kind kind(Face f, Vec d) {
        if (f.surface instanceof PlaneSurface) {
            Vec n = f.surface.frame.z
            if (parallel(n, d)) return Kind.CAP
            return perpendicular(n, d) ? Kind.SIDE : null
        }
        if (f.surface instanceof ConeSurface && ((ConeSurface) f.surface).cylinder && parallel(f.surface.axis, d)) return Kind.SIDE
        if (f.surface instanceof ExtrusionSurface && parallel(((ExtrusionSurface) f.surface).direction, d)) return Kind.SIDE
        if (f.surface instanceof SplineSurface && ruled((SplineSurface) f.surface, d)) return Kind.SIDE
        null
    }

    // Whether the rows of poles along u or along v are lines along d: the surface is swept along d
    private static boolean ruled(SplineSurface s, Vec d) {
        boolean alongV = s.poles.every { List<Vec> row -> row.every { Vec p -> along(p - row[0], d) } }
        boolean alongU = (0..<s.poles[0].size()).every { int j -> s.poles.every { List<Vec> row -> along(row[j] - s.poles[0][j], d) } }
        alongU || alongV
    }

    private static boolean along(Vec v, Vec d) {
        Geometry.norm(v - d * dot(v, d)) < LIN
    }

    // Whether the face is a side swept along d by a curve: a B-spline surface or an extrusion
    private static boolean swept(Face f) {
        f.surface instanceof ExtrusionSurface || f.surface instanceof SplineSurface
    }

    private double h(Vec p) { dot(p, d) }

    private List<Coedge> coedges(Face f) {
        f.loops.findAll { Loop l -> !(l in ignored) }.collectMany { Loop l -> l.coedges }
    }

    /**
     * @return The prisms, null when the faces do not make a 2.5D solid along d
     */
    List<Op> ops() {
        if (faces.any { Face f -> kind(f, d) == null }) return null
        // the vertices of the fillets are not those of the sharp solid, the heights of its caps are
        List<Vec> rounded = blends.collectMany { Face f -> f.coedges.collectMany { Coedge c -> [c.start, c.end] } }
        List<Double> heights = faces.collectMany { Face f ->
            coedges(f).collectMany { Coedge c ->
                [c.start, c.end].findAll { Vec p -> !rounded.any { Vec q -> Geometry.norm(p - q) < LIN } }.collect { Vec p -> h(p) }
            }
        } + faces.findAll { Face f -> kind(f, d) == Kind.CAP }.collect { Face f -> h(f.surface.frame.origin) }
        List<Double> levels = distinct(heights)
        if (levels.size() < 2) return null
        // the heights where the fillets are: the sections are taken out of them
        List<double[]> zones = blends.collect { Face f ->
            List<Double> hs = f.points.collect { Vec p -> h(p) }
            [hs.min(), hs.max()] as double[]
        }
        List<Track> tracks = []
        List<Track> open = []
        for (int i = 0; i + 1 < levels.size(); i++) {
            double z0 = levels[i], z1 = levels[i + 1]
            Double at = outside(z0, z1, zones)
            if (at == null) return null
            List<Loop2d> section = section(at)
            if (section == null) return null
            List<Track> next = []
            section.each { Loop2d l ->
                int depth = section.count { Loop2d o -> !o.is(l) && o.contains(l.segs[0].middle) } as int
                String key = "$depth:${l.key()}"
                Track t = open.find { Track o -> o.key == key }
                if (t == null) {
                    t = new Track(key: key, loop: l, depth: depth, z0: z0)
                    tracks << t
                }
                t.z1 = z1
                next << t
            }
            open = next
        }
        tracks.sort { Track a, Track b -> a.depth <=> b.depth ?: a.z0 <=> b.z0 }.collect { Track t ->
            new Op(new PrismShape(new Profile(d * t.z0, normal, x, [t.loop]), d * (t.z1 - t.z0)), t.depth % 2 == 1)
        }
    }

    // The middle of the largest part of (z0, z1) out of the zones, null when there is none
    private static Double outside(double z0, double z1, List<double[]> zones) {
        List<double[]> free = [[z0, z1] as double[]]
        for (double[] zone in zones) {
            free = free.collectMany { double[] i ->
                if (zone[1] <= i[0] + LIN || zone[0] >= i[1] - LIN) return [i]
                [[i[0], zone[0]] as double[], [zone[1], i[1]] as double[]].findAll { double[] j -> j[1] - j[0] > LIN * 10 }
            }
        }
        double[] largest = free.max { double[] i -> i[1] - i[0] }
        largest == null ? null : (largest[0] + largest[1]) / 2
    }

    private static final class Track {
        String key
        Loop2d loop
        int depth
        double z0, z1
    }

    static List<Double> distinct(List<Double> values) {
        List<Double> levels = []
        for (double z in values.sort()) {
            if (!levels || z - levels.last() > LIN * 10) levels << z
        }
        levels
    }

    // Where a side face is crossed at a height by one of its edges along d, and the way the face goes from there
    private static final class Crossing {
        Coedge coedge
        Vec point
        Vec inward
        boolean visited
    }

    /**
     * The loops of the section at height z, null when it cannot be walked
     */
    private List<Loop2d> section(double z) {
        Map<Face, List<Crossing>> byFace = [:]
        Map<Coedge, Crossing> byCoedge = new IdentityHashMap<>()
        List<Loop2d> loops = []
        for (Face f in faces.findAll { Face s -> kind(s, d) == Kind.SIDE }) {
            List<Coedge> cs = coedges(f)
            List<Double> hs = cs.collectMany { Coedge c -> c.sample().collect { Vec p -> h(p) } }
            if (!hs || hs.min() > z || hs.max() < z) continue
            for (Coedge c in cs) {
                double h0 = h(c.start), h1 = h(c.end)
                if (min(h0, h1) >= z || max(h0, h1) <= z) continue
                if (!(c.edge.curve instanceof LineCurve) || !parallel(((LineCurve) c.edge.curve).direction, d)) return null
                Vec p = c.start + d * (z - h0)
                Vec n = f.normal(p)
                // a swept face goes from one of its edges along d to the other one
                Vec inward = n == null ? new Vec() : cross(n, d * signum(h1 - h0))
                Crossing x = new Crossing(coedge: c, point: p, inward: inward)
                byFace.computeIfAbsent(f) { [] } << x
                byCoedge[c] = x
            }
            if (!byFace[f]) {
                // a whole cylinder, crossed by none of its edges
                if (!(f.surface instanceof ConeSurface)) return null
                ConeSurface s = (ConeSurface) f.surface
                Vec c = axisPoint(s, z)
                Vec start = c + Geometry.radial(d) * s.radius
                loops << toLoop([new Seg(plane(start, z), plane(start, z), plane(c, z), true)])
            }
        }
        for (Crossing first in byCoedge.values()) {
            if (first.visited) continue
            List<Seg> segs = []
            Crossing at = first
            while (true) {
                at.visited = true
                Face f = at.coedge.face
                Crossing to = next(f, at, byFace[f])
                if (to == null) return null
                to.visited = true
                Seg seg = segment(f, at, to, z)
                if (seg == null) return null
                segs << seg
                Coedge partner = to.coedge.partner
                Crossing on = partner == null ? null : byCoedge[partner]
                if (on == null) return null
                if (on.is(first)) break
                if (on.visited || segs.size() > byCoedge.size()) return null
                at = on
            }
            loops << toLoop(segs)
        }
        loops
    }

    // The point of the axis of the cylinder at height z
    private Vec axisPoint(ConeSurface s, double z) {
        Vec o = s.frame.origin, a = s.axis
        o + a * ((z - h(o)) / dot(a, d))
    }

    // The next crossing of the face from at, going the way the face goes; a loop leaves it by its partner
    private Crossing next(Face f, Crossing at, List<Crossing> crossings) {
        Crossing best = null
        double bestDistance = Double.MAX_VALUE
        for (Crossing c in crossings) {
            if (c.is(at) || c.visited) continue
            double distance
            if (f.surface instanceof PlaneSurface) {
                distance = dot(c.point - at.point, at.inward)
                if (distance < LIN) continue
            } else if (swept(f)) {
                distance = Geometry.norm(c.point - at.point)
                if (distance < LIN) continue
            } else {
                // the other side of a seam is at the same point: a whole turn, not 0 as the rounding may give
                distance = Geometry.norm(c.point - at.point) < LIN ? 2 * PI : angle(f, at, c.point)
            }
            // at a seam, both sides are at the same point: the face is behind the one that is reached
            boolean tie = f.surface instanceof ConeSurface && best != null && abs(distance - bestDistance) < 1e-9 && Geometry.norm(c.point - best.point) < LIN
            if (tie ? dot(c.inward, best.inward) < 0 && turning(f, c) != turning(f, at) : distance < bestDistance) {
                best = c
                bestDistance = distance
            }
        }
        best
    }

    // Whether the face goes counterclockwise around d from the crossing
    private boolean turning(Face f, Crossing c) {
        Vec center = Geometry.projected(c.point, f.surface.frame.origin, unit(f.surface.axis))
        dot(c.inward, cross(d, c.point - center)) > 0
    }

    // The angle from at to p around the axis of a cylinder, turning the way the face goes, in (0, 2 pi]
    private double angle(Face f, Crossing at, Vec p) {
        Vec c = Geometry.projected(at.point, f.surface.frame.origin, unit(f.surface.axis))
        Vec e1 = unit(at.point - c), e2 = cross(d, e1)
        double sense = dot(at.inward, e2) > 0 ? 1 : -1
        Vec q = p - c
        double a = sense * atan2(dot(q, e2), dot(q, e1))
        while (a <= 1e-9) a += 2 * PI
        a
    }

    private Seg segment(Face f, Crossing from, Crossing to, double z) {
        Vec2d a = plane(from.point, z), b = plane(to.point, z)
        if (f.surface instanceof PlaneSurface) return new Seg(a, b)
        if (swept(f)) return swept(f, a, b)
        Vec c = Geometry.projected(from.point, f.surface.frame.origin, unit(f.surface.axis))
        // counterclockwise around d, then in the plane, whose normal is d or -d
        boolean ccwAroundD = dot(from.inward, cross(d, unit(from.point - c))) > 0
        new Seg(a, b, plane(c, z), ccwAroundD == (dot(normal, d) > 0))
    }

    /**
     * The segment of a swept face from a to b: its edge across d, in the plane; null when it is not a B-spline from a
     * to b
     */
    private Seg swept(Face f, Vec2d a, Vec2d b) {
        for (Coedge c in coedges(f)) {
            if (!(c.edge.curve instanceof SplineCurve)) continue
            // written as a path of an SVG drawing: lines, quadratic and cubic Bezier curves
            SplineCurve spline = (SplineCurve) c.edge.curve
            if (spline.degree > 3 || spline.beziers == null) return null
            SplineCurve k = ((SplineCurve) c.edge.curve).mapped { Vec p -> Vec2d q = plane(p, 0); new Vec(q.x, q.y, 0) }
            double t0 = k.knots[k.degree], t1 = k.knots[k.knots.length - k.degree - 1]
            Vec2d s = flat(k.point(t0)), e = flat(k.point(t1))
            if (s.distance(a) < LIN && e.distance(b) < LIN) return new Seg(a, b, k)
            if (s.distance(b) < LIN && e.distance(a) < LIN) return new Seg(a, b, k.reversed())
        }
        null
    }

    private static Vec2d flat(Vec p) { new Vec2d(p.x, p.y) }

    // (u, v) of a point in the plane at height z
    private Vec2d plane(Vec p, double z) {
        Vec q = p - d * z
        new Vec2d(dot(q, x), dot(q, cross(normal, x)))
    }

    private static Loop2d toLoop(List<Seg> segs) {
        new Loop2d(segs).normalized()
    }
}
