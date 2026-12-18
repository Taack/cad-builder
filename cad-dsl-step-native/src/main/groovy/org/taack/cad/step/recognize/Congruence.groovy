package org.taack.cad.step.recognize

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.step.brep.Edge
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.brep.Solid

import static java.lang.Math.abs
import static java.lang.Math.floor
import static java.lang.Math.sqrt
import static org.taack.cad.step.brep.Geometry.cross
import static org.taack.cad.step.brep.Geometry.dot
import static org.taack.cad.step.brep.Geometry.norm
import static org.taack.cad.step.brep.Geometry.unit

/**
 * A solid that is another one, its base, moved, mirrored and scaled: x -> scale * R x + translation, R a rotation,
 * or a rotation and a mirror when mirrored. Found on the vertices and the middles of the edges of both solids: the
 * transformation taking two points of the base far from its center to two points of the other solid, checked on all
 * the points.
 */
@CompileStatic
final class Congruence {
    /** The relative precision of the points compared */
    private static final double TOL = 1e-6
    /** The most pairs of points tried for a solid */
    private static final int TRIES = 400

    final Solid base
    final double scale
    /** The rotation, rows of 3, with a mirror when its determinant is -1 */
    final double[] rotation
    final Vec translation

    private Congruence(Solid base, double scale, double[] rotation, Vec translation) {
        this.base = base
        this.scale = scale
        this.rotation = rotation
        this.translation = translation
    }

    boolean isMirrored() { determinant(rotation) < 0 }

    boolean isScaled() { abs(scale - 1) > 1e-9 }

    /** Only moved: the same part placed elsewhere */
    boolean isRigid() { !mirrored && !scaled }

    /**
     * The rotation without its mirror, and the translation, once mirrored through the plane YZ (x -> -x) and scaled
     * from the origin
     */
    Trsf getMove() {
        double[] r = mirrored ? [-rotation[0], rotation[1], rotation[2], -rotation[3], rotation[4], rotation[5],
                                 -rotation[6], rotation[7], rotation[8]] as double[] : rotation
        Trsf.ofFrame(translation, new Vec(r[0], r[3], r[6]), new Vec(r[2], r[5], r[8]))
    }

    Vec apply(Vec p) { times(rotation, p) * scale + translation }

    /**
     * The solids the same as an earlier one of the list, each one with its base, a solid of the list that is the same
     * as none before it
     */
    static Map<Solid, Congruence> find(List<Solid> solids) {
        Map<Solid, Congruence> found = new LinkedHashMap<>()
        List<Cloud> bases = []
        for (Solid s in solids) {
            Cloud c = new Cloud(s)
            Congruence same = null
            for (Cloud b in bases) {
                if (b.signature != c.signature || b.points.size() < 3) continue
                same = match(b, c)
                if (same != null) break
            }
            if (same != null) found[s] = same
            else bases << c
        }
        found
    }

    /** The points of a solid, around their center, and what they are made of */
    private static final class Cloud {
        final Solid solid
        final String signature
        final List<Vec> points
        final Vec center
        // the root mean square of the distances of the points to their center
        final double size
        final Map<List<Long>, List<Vec>> grid = [:]

        Cloud(Solid s) {
            solid = s
            List<Edge> edges = s.edges
            Map<String, Integer> kinds = new TreeMap<>()
            s.faces.each { Face f -> kinds.merge(f.surface.class.simpleName, 1, Integer::sum) }
            List<Vec> all = s.vertices.collect { it.point } + edges.collect { Edge e -> e.sample(2)[1] }
            signature = "$kinds ${s.vertices.size()} ${edges.size()}"
            Vec sum = new Vec()
            all.each { Vec p -> sum = sum + p }
            center = sum * (1d / Math.max(1, all.size()))
            double squares = 0
            all.each { Vec p -> squares += dot(p - center, p - center) }
            size = sqrt(squares / Math.max(1, all.size()))
            points = size > 0 ? all.collect { Vec p -> (p - center) * (1d / size) } : []
            points.each { Vec p -> grid.computeIfAbsent(cell(p)) { [] } << p }
        }

        boolean contains(Vec p) {
            List<Long> c = cell(p)
            for (long i = -1; i <= 1; i++) for (long j = -1; j <= 1; j++) for (long k = -1; k <= 1; k++) {
                List<Vec> near = grid[[c[0] + i, c[1] + j, c[2] + k]]
                if (near != null && near.any { Vec q -> norm(q - p) < TOL }) return true
            }
            false
        }

        private static List<Long> cell(Vec p) {
            [(long) floor(p.x / TOL / 2), (long) floor(p.y / TOL / 2), (long) floor(p.z / TOL / 2)]
        }
    }

    private static Congruence match(Cloud a, Cloud b) {
        // two points of the base: the farthest from its center, and the farthest from the line through both
        Vec a1 = a.points.max { Vec p -> norm(p) }
        Vec e1 = unit(a1)
        Vec a2 = a.points.max { Vec p -> norm(p - e1 * dot(p, e1)) }
        if (norm(a2 - e1 * dot(a2, e1)) < 1e-3) return null
        double d1 = norm(a1), d2 = norm(a2), d12 = norm(a1 - a2)
        List<Vec> firsts = b.points.findAll { Vec p -> abs(norm(p) - d1) < TOL * 10 }
        List<Vec> seconds = b.points.findAll { Vec p -> abs(norm(p) - d2) < TOL * 10 }
        double[] from = frame(a1, a2, false)
        int tries = 0
        for (Vec b1 in firsts) {
            for (Vec b2 in seconds) {
                if (abs(norm(b1 - b2) - d12) > TOL * 10) continue
                // the move first, then the mirror
                for (boolean mirror in [false, true]) {
                    if (++tries > TRIES) return null
                    double[] r = snapped(multiply(frame(b1, b2, mirror), transposed(from)))
                    if (a.points.every { Vec p -> b.contains(times(r, p)) }) {
                        double k = b.size / a.size
                        if (abs(k - 1) < 1e-9) k = 1
                        return new Congruence(a.solid, k, r, b.center - times(r, a.center) * k)
                    }
                }
            }
        }
        null
    }

    // The frame of two points as the columns of a matrix, rows of 3: its third axis reversed when mirrored
    private static double[] frame(Vec p1, Vec p2, boolean mirror) {
        Vec x = unit(p1)
        Vec y = unit(p2 - x * dot(p2, x))
        Vec z = cross(x, y)
        if (mirror) z = -z
        [x.x, y.x, z.x, x.y, y.y, z.y, x.z, y.z, z.z] as double[]
    }

    // The terms of a rotation close to 0, 1 or -1 made so: the rotations of a quarter of a turn exact
    private static double[] snapped(double[] m) {
        m.collect { double v -> double r = Math.rint(v); abs(v - r) < 1e-7 ? r : v } as double[]
    }

    private static double[] transposed(double[] m) {
        [m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]] as double[]
    }

    private static double[] multiply(double[] a, double[] b) {
        double[] c = new double[9]
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            c[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
        }
        c
    }

    private static Vec times(double[] m, Vec p) {
        new Vec(m[0] * p.x + m[1] * p.y + m[2] * p.z, m[3] * p.x + m[4] * p.y + m[5] * p.z, m[6] * p.x + m[7] * p.y + m[8] * p.z)
    }

    private static double determinant(double[] m) {
        m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
    }
}
