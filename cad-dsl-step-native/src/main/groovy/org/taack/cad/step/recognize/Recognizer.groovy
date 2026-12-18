package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.brep.Coedge
import org.taack.cad.step.brep.ConeSurface
import org.taack.cad.step.brep.ExtrusionSurface
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.brep.Loop
import org.taack.cad.step.brep.PlaneSurface
import org.taack.cad.step.brep.Solid
import org.taack.cad.step.brep.SphereSurface
import org.taack.cad.step.brep.ConicCurve
import org.taack.cad.step.brep.Curve
import org.taack.cad.step.brep.LineCurve
import org.taack.cad.step.brep.SplineCurve
import org.taack.cad.step.brep.SplineSurface
import org.taack.cad.step.brep.Surface
import org.taack.cad.step.brep.TorusSurface

import static java.lang.Math.abs
import static org.taack.cad.step.brep.Geometry.dot
import static org.taack.cad.step.brep.Geometry.norm
import static org.taack.cad.step.brep.Geometry.parallel
import static org.taack.cad.step.brep.Geometry.unit

/**
 * Finds how to build a solid with the DSL, from the simplest to the most general form:
 * <ul>
 *     <li>a 2.5D solid along an axis, see {@link Prisms}: a box, a cylinder, prisms fused and cut;</li>
 *     <li>a solid of revolution, see {@link Revolutions};</li>
 *     <li>a 2.5D solid, the edges of its top or bottom faces rounded;</li>
 *     <li>a 2.5D base, or a base of revolution, with features: the holes cut from it, the bosses fused to it, each
 *     one a revolution, and the pockets cut from it, each one a box (a slot, a flat);</li>
 *     <li>else its faces, as in the STEP file, when the DSL has their surfaces and curves;</li>
 *     <li>else its bounding box, noted as such.</li>
 * </ul>
 */
@CompileStatic
final class Recognizer {
    // Most directions tried for a 2.5D solid
    private static final int MAX_AXES = 8

    private Recognizer() {}

    static Plan plan(Solid solid) {
        List<Vec> axes = axes(solid)
        for (Vec d in axes) {
            List<Op> ops = new Prisms(d, solid.faces).ops()
            if (ops != null) return new Plan(simplified(ops))
        }
        Op revolution = revolution(solid)
        if (revolution != null) return new Plan(simplified([revolution]))
        List<Op> rounded = filleted(solid)
        if (rounded != null) return new Plan(rounded)
        List<Vec> bounds = solid.bounds
        List<Op> best = null
        for (Vec d in axes) {
            List<Op> ops = featured(solid, d, bounds)
            if (ops != null && (best == null || ops.size() < best.size())) best = ops
        }
        List<Op> turned = turnedWithFeatures(solid, bounds)
        if (turned != null && (best == null || turned.size() < best.size())) best = turned
        if (best != null) return new Plan(simplified(best))
        if (writable(solid)) return new Plan([new Op(new ShellShape(solid), false)])
        List<Vec> b = solid.bounds
        String kinds = solid.faces.collect { Face f -> f.surface.class.simpleName - 'Surface' }.countBy { it }
                .collect { String k, Integer n -> "$n $k" }.join(', ')
        new Plan([new Op(new BoxShape(b[0], b[1] - b[0]), false)],
                ["not recognized (faces: $kinds): replaced by its bounding box".toString()])
    }

    /**
     * Directions a 2.5D solid may run along: the normals of its planes and the axes of its cylinders, the most frequent
     * first, then the principal ones
     */
    static List<Vec> axes(Solid solid) {
        List<Vec> found = []
        Map<Vec, Integer> counts = [:]
        for (Face f in solid.faces) {
            Vec a = f.surface instanceof PlaneSurface ? f.surface.frame.z :
                    f.surface instanceof ConeSurface && ((ConeSurface) f.surface).cylinder ? f.surface.axis : null
            if (a == null) continue
            Vec known = found.find { Vec o -> parallel(o, a) }
            if (known == null) {
                known = Geometry.canonical(a)
                found << known
            }
            counts[known] = (counts[known] ?: 0) + 1
        }
        List<Vec> axes = found.sort { Vec a -> -counts[a] }.take(MAX_AXES)
        for (Vec p in [Vec.vZ, Vec.vX, Vec.vY]) {
            if (!axes.any { Vec a -> parallel(a, p) }) axes << p
        }
        axes
    }

    /**
     * The solid as prisms with sharp edges, then the edges of their caps rounded, the caps at an end of the solid;
     * null when it is not one
     */
    static List<Op> filleted(Solid solid) {
        Map<Face, Double> blends = new LinkedHashMap<>()
        solid.faces.each { Face f ->
            Double r = blendRadius(f)
            if (r != null) blends[f] = r
        }
        if (!blends) return null
        for (Vec d in axes(solid)) {
            // the fillets along d are sides of the prisms
            Set<Face> across = blends.keySet().findAll { Face f -> Prisms.kind(f, d) == null } as Set<Face>
            if (!across) continue
            List<Op> ops = new Prisms(d, solid.faces, [] as Set<Loop>, across).ops()
            if (ops == null) continue
            List<Op> fillets = capFillets(solid, d, across, blends)
            if (fillets == null) continue
            List<Op> all = simplified(ops)
            // the fillets of the outer edges before the holes are cut, the others at the end
            int base = all.findIndexOf { Op o -> o.cut() }
            fillets.each { Op f ->
                if (((FilletShape) f.shape()).holes || base < 0) all << f
                else all.add(base++, f)
            }
            return all
        }
        null
    }

    /**
     * The radius of a face rounding an edge: a cylinder, a torus or a sphere tangent to two of its neighbors; null when
     * it is none
     */
    private static Double blendRadius(Face f) {
        Double r = f.surface instanceof ConeSurface && ((ConeSurface) f.surface).cylinder ? ((ConeSurface) f.surface).radius :
                f.surface instanceof TorusSurface ? ((TorusSurface) f.surface).minor :
                        f.surface instanceof SphereSurface ? ((SphereSurface) f.surface).radius : null
        if (r == null) return null
        tangentNeighbors(f).size() >= 2 ? r : null
    }

    // The faces next to f, smoothly
    private static Set<Face> tangentNeighbors(Face f) {
        Set<Face> found = [] as Set<Face>
        for (Coedge c in f.coedges) {
            Face g = c.partner?.face
            if (g == null || g.is(f)) continue
            List<Vec> sample = c.sample(4)
            Vec p = sample[sample.size().intdiv(2)]
            Vec n1 = f.normal(p), n2 = g.normal(p)
            if (n1 != null && n2 != null && dot(n1, n2) > 1 - 1e-6) found << g
        }
        found
    }

    /**
     * The fillets of the caps along d: each fillet rounds an edge of a cap at an end of the solid, all the edges of its
     * outer loop and either all or none of the edges of its holes, with one radius
     */
    private static List<Op> capFillets(Solid solid, Vec d, Set<Face> across, Map<Face, Double> blends) {
        Map<Face, Face> capOf = new LinkedHashMap<>()
        across.each { Face f ->
            Face cap = tangentNeighbors(f).find { Face g -> g.surface instanceof PlaneSurface && parallel(g.surface.frame.z, d) }
            if (cap != null) capOf[f] = cap
        }
        // the corners between fillets take the cap of a fillet next to them
        boolean more = true
        while (more) {
            more = false
            across.findAll { Face f -> !capOf.containsKey(f) }.each { Face f ->
                Face next = tangentNeighbors(f).find { Face g -> capOf.containsKey(g) }
                if (next != null) {
                    capOf[f] = capOf[next]
                    more = true
                }
            }
        }
        if (capOf.size() != across.size()) return null
        List<Vec> points = solid.faces.collectMany { Face f -> f.points }
        List<Op> fillets = []
        for (Face cap in new ArrayList<Face>(capOf.values()).unique()) {
            Vec p = cap.points[0]
            Vec n = cap.normal(p)
            if (![Vec.vX, Vec.vY, Vec.vZ].any { Vec a -> parallel(a, n) }) return null
            // at an end of the solid, else topZ() would choose another face
            if (points.any { Vec q -> dot(q - p, n) > Geometry.LIN }) return null
            Set<Face> mine = capOf.findAll { Face f, Face c -> c.is(cap) }.keySet()
            List<Double> radii = mine.collect { Face f -> blends[f] }
            if (radii.any { double r -> abs(r - radii[0]) > Geometry.LIN }) return null
            List<Boolean> rounded = cap.loops.collect { Loop l ->
                List<Boolean> each = l.coedges.collect { Coedge c -> c.partner?.face in mine }
                each.every() ? Boolean.TRUE : each.any() ? null : Boolean.FALSE
            }
            if (rounded.any { it == null } || !rounded[0]) return null
            fillets << new Op(new FilletShape(n, radii[0], rounded.drop(1).any()), false)
        }
        fillets
    }

    /** Whether the DSL has the surfaces and the curves of the faces of the solid, to write them as they are */
    static boolean writable(Solid solid) {
        solid.faces.every { Face f ->
            Surface s = f.surface
            (s instanceof PlaneSurface || s instanceof ConeSurface || s instanceof SphereSurface || s instanceof TorusSurface ||
                    s instanceof SplineSurface || s instanceof ExtrusionSurface && ((ExtrusionSurface) s).curve instanceof SplineCurve) &&
                    f.coedges.every { Coedge c ->
                Curve curve = c.edge.curve
                curve instanceof LineCurve || curve instanceof ConicCurve || curve instanceof SplineCurve
            }
        }
    }

    /** The solid as a revolution, null when it is none */
    private static Op revolution(Solid solid) {
        Face turning = solid.faces.find { Face f -> Revolutions.axisOf(f.surface) != null }
        if (turning == null) return null
        List<Vec> axis = Revolutions.axisOf(turning.surface)
        Revolutions r = new Revolutions(axis[0], axis[1])
        List<Loop2d> loops = r.profile(solid.faces, false)
        loops == null ? null : new Op(revolved(r, loops), false)
    }

    // The profile of a revolution, its anchor the point of the axis at its lowest height
    private static RevolutionShape revolved(Revolutions r, List<Loop2d> loops) {
        double low = loops.collectMany { Loop2d l -> l.polygon() }.collect { Vec2d p -> p.y }.min()
        Vec2d by = new Vec2d(0, -low)
        List<Loop2d> moved = loops.collect { Loop2d l -> l.moved(by).normalized() }.sort { Loop2d l -> -abs(l.area) }
        Vec normal = Geometry.cross(r.x, r.axis)
        new RevolutionShape(new Profile(r.origin + r.axis * low, normal, r.x, moved), r.axis)
    }

    /**
     * A 2.5D base along d, and the features of revolution on it, null when the solid is not one
     */
    private static List<Op> featured(Solid solid, Vec d, List<Vec> bounds) {
        Set<Face> base = solid.faces.findAll { Face f -> Prisms.kind(f, d) != null } as Set<Face>
        List<Set<Face>> groups = connected(solid.faces.findAll { Face f -> !(f in base) })
        if (groups.empty || base.empty) return null
        // the faces of the base bordered by a feature only belong to it: the bottom of a counterbore
        for (Face f in new ArrayList<Face>(base)) {
            Set<Face> around = f.neighbors
            List<Set<Face>> touched = groups.findAll { Set<Face> g -> around.every { Face n -> n in g } }
            if (around && touched.size() == 1) {
                touched[0] << f
                base.remove(f)
            }
        }
        Set<Loop> ignored = [] as Set<Loop>
        Set<Face> featureFaces = groups.collectMany { it } as Set<Face>
        for (Face f in base) {
            for (Loop l in f.loops) {
                List<Boolean> onFeature = l.coedges.collect { Coedge c -> c.partner?.face in featureFaces }
                if (onFeature && onFeature.every()) ignored << l
                else if (onFeature.any()) return null
            }
        }
        List<Op> ops = new Prisms(d, base, ignored).ops()
        ops == null ? null : withFeatures(ops, groups, bounds)
    }

    private static List<Op> withFeatures(List<Op> base, List<Set<Face>> groups, List<Vec> bounds) {
        List<Op> fused = [], cut = []
        for (Set<Face> g in groups) {
            Op op = feature(g) ?: pocket(g, bounds)
            if (op == null) return null
            (op.cut() ? cut : fused) << op
        }
        base + fused + cut
    }

    /**
     * A base of revolution around the main axis of the solid, and its features, null when the solid is not one. The
     * planes normal to the axis that are not disks or rings belong to the features (the shoulder of a flat), but at
     * the ends of the solid.
     */
    private static List<Op> turnedWithFeatures(Solid solid, List<Vec> bounds) {
        Map<String, List<Face>> byAxis = solid.faces.findAll { Face f -> Revolutions.axisOf(f.surface) != null }.groupBy { Face f ->
            List<Vec> a = Revolutions.axisOf(f.surface)
            Revolutions r = new Revolutions(a[0], a[1])
            Shapes.key(r.origin) + Shapes.key(r.axis)
        }
        if (!byAxis) return null
        // the axis of the largest faces: the holes on one line across the base are more faces, but small ones
        Face main = byAxis.values().max { List<Face> fs -> fs.sum { Face f -> extent(f) } as double }[0]
        List<Vec> axis = Revolutions.axisOf(main.surface)
        Revolutions r = new Revolutions(axis[0], axis[1])
        List<Double> heights = solid.faces.collectMany { Face f -> f.points.collect { Vec p -> r.h(p) } }
        double low = heights.min(), high = heights.max()
        List<Face> turning = solid.faces.findAll { Face f -> r.turns(f) }
        // the planes cut by features are disks or rings of the base, but the shoulders of the features
        List<Face> roundOrEnds = turning.findAll { Face f ->
            !(f.surface instanceof PlaneSurface) || r.round(f) ||
                    [low, high].any { double e -> abs(r.h(f.surface.frame.origin) - e) < Geometry.LIN * 10 }
        }
        for (List<Face> base in [turning, roundOrEnds].unique()) {
            List<Face> features = solid.faces.findAll { Face f -> !(f in base) }
            if (!features) continue
            List<Loop2d> loops = r.profile(base, true, true)
            if (loops == null || loops.any { Loop2d l -> abs(l.area) < Geometry.LIN }) continue
            List<Op> ops = withFeatures([new Op(revolved(r, loops), false)], connected(features), bounds)
            if (ops != null) return ops
        }
        null
    }

    /**
     * A pocket: planes normal to the principal axes, bounding a box of void, open where no face bounds it. Each face
     * bounds the void on the side opposite to its normal (out of the material), the void going to the bounds of the
     * solid on the open sides.
     */
    private static Op pocket(Set<Face> faces, List<Vec> bounds) {
        List<Vec> axes = [Vec.vX, Vec.vY, Vec.vZ]
        double margin = 1d
        double[] lower = [bounds[0].x - margin, bounds[0].y - margin, bounds[0].z - margin] as double[]
        double[] upper = [bounds[1].x + margin, bounds[1].y + margin, bounds[1].z + margin] as double[]
        boolean[] lowerSet = new boolean[3], upperSet = new boolean[3]
        for (Face f in faces) {
            if (!(f.surface instanceof PlaneSurface)) return null
            Vec p = f.points[0]
            Vec n = f.normal(p)
            int i = axes.findIndexOf { Vec a -> parallel(a, n) }
            if (i < 0) return null
            double c = dot(p, axes[i])
            if (dot(n, axes[i]) > 0) {
                if (lowerSet[i] && abs(lower[i] - c) > Geometry.LIN) return null
                lower[i] = c
                lowerSet[i] = true
            } else {
                if (upperSet[i] && abs(upper[i] - c) > Geometry.LIN) return null
                upper[i] = c
                upperSet[i] = true
            }
        }
        if ((0..2).any { int i -> lower[i] >= upper[i] }) return null
        Vec low = new Vec(lower[0], lower[1], lower[2]), high = new Vec(upper[0], upper[1], upper[2])
        new Op(new BoxShape(low, high - low), true)
    }

    // A feature of revolution, null when the faces are not one
    private static Op feature(Set<Face> faces) {
        Face turning = faces.find { Face f -> Revolutions.axisOf(f.surface) != null && f.normal(f.points[0]) != null }
        if (turning == null) return null
        List<Vec> axis = Revolutions.axisOf(turning.surface)
        Revolutions r = new Revolutions(axis[0], axis[1])
        if (!r.whole(faces)) return null
        List<Loop2d> loops = r.profile(faces, true)
        if (loops == null) return null
        Vec p = turning.points[0]
        Vec out = p - Geometry.projected(p, r.origin, r.axis)
        boolean hole = norm(out) > Geometry.LIN && dot(turning.normal(p), out) < 0
        new Op(revolved(r, loops), hole)
    }

    // The diagonal of the box of the points of a face
    private static double extent(Face f) {
        List<Vec> p = f.points
        if (!p) return 0
        norm(new Vec(p*.x.max() - p*.x.min(), p*.y.max() - p*.y.min(), p*.z.max() - p*.z.min()))
    }

    private static List<Set<Face>> connected(List<Face> faces) {
        Set<Face> left = faces as Set<Face>
        List<Set<Face>> groups = []
        while (left) {
            Face first = left.first()
            Set<Face> group = [first] as Set<Face>
            List<Face> todo = [first]
            while (todo) {
                for (Face n in todo.removeLast().neighbors) {
                    if (n in left && group.add(n)) todo << n
                }
            }
            left.removeAll(group)
            groups << group
        }
        groups
    }

    /** The shapes as primitives when they are: a box, a cylinder, a cone, a sphere */
    static List<Op> simplified(List<Op> ops) {
        ops.collect { Op op -> new Op(simplified(op.shape()), op.cut()) }
    }

    static Shape simplified(Shape s) {
        if (s instanceof PrismShape) {
            PrismShape p = (PrismShape) s
            if (p.profile.loops.size() != 1) return s
            Loop2d l = p.profile.loops[0]
            Frame f = p.profile.frame
            double height = norm(p.vector)
            if (l.circle) {
                return new ConeShape(f.at(l.segs[0].center), unit(p.vector), l.segs[0].radius, l.segs[0].radius, height)
            }
            if (rectangle(l) && principal(f.z) && principal(f.x)) {
                List<Vec> corners = l.segs.collect { Seg g -> f.at(g.from) }
                corners += corners.collect { Vec c -> c + p.vector }
                Vec low = new Vec(corners*.x.min(), corners*.y.min(), corners*.z.min())
                Vec high = new Vec(corners*.x.max(), corners*.y.max(), corners*.z.max())
                return new BoxShape(low, high - low)
            }
        }
        if (s instanceof RevolutionShape) {
            RevolutionShape r = (RevolutionShape) s
            if (r.profile.loops.size() != 1) return s
            List<Seg> segs = r.profile.loops[0].segs
            Frame f = r.profile.frame
            if (segs.every { Seg g -> g.line }) {
                List<Vec2d> p = segs.collect { Seg g -> g.from }
                // from (0, 0) counterclockwise: along the bottom, up the side, back along the top to the axis
                if (p.size() == 4 && zero(p[0].x) && zero(p[0].y) && zero(p[1].y) && zero(p[3].x) && abs(p[2].y - p[3].y) < 1e-9) {
                    return new ConeShape(r.anchor, r.axis, p[1].x, p[2].x, p[3].y)
                }
                if (p.size() == 3 && zero(p[0].x) && zero(p[0].y) && zero(p[2].x)) {
                    if (zero(p[1].y)) return new ConeShape(r.anchor, r.axis, p[1].x, 0, p[2].y)
                    if (abs(p[1].y - p[2].y) < 1e-9) return new ConeShape(r.anchor, r.axis, 0, p[1].x, p[2].y)
                }
            }
            if (segs.size() == 2 && segs.count { Seg g -> g.arc } == 1 && segs.count { Seg g -> g.line } == 1) {
                Seg arc = segs.find { Seg g -> g.arc }
                if (zero(arc.center.x) && zero(arc.from.x) && zero(arc.to.x)) return new SphereShape(f.at(arc.center), arc.radius)
            }
        }
        s
    }

    private static boolean zero(double v) { abs(v) < 1e-9 }

    private static boolean rectangle(Loop2d l) {
        l.segs.size() == 4 && l.segs.every { Seg g -> g.line && (zero(g.from.x - g.to.x) || zero(g.from.y - g.to.y)) }
    }

    private static boolean principal(Vec v) {
        [Vec.vX, Vec.vY, Vec.vZ].any { Vec a -> parallel(a, v) }
    }
}
