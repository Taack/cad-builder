package org.taack.cad.step.brep

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Vec

import static java.lang.Math.*

/**
 * Vector helpers, and the tolerances of the converter
 */
@CompileStatic
final class Geometry {
    private Geometry() {}

    /** On lengths, in mm: the STEP files write their points to 1e-6 or 1e-7 */
    static final double LIN = 1e-6
    /** On the cosines of angles */
    static final double COS = 1e-7

    static double dot(Vec a, Vec b) { a.x * b.x + a.y * b.y + a.z * b.z }

    static Vec cross(Vec a, Vec b) { a / b }

    static double norm(Vec a) { sqrt(dot(a, a)) }

    /** Knots repeated, grouped by value */
    static List<List<Double>> grouped(double[] knots) {
        List<List<Double>> groups = []
        for (double k in knots) {
            if (groups && k == groups.last()[0]) groups.last() << k
            else groups << [k]
        }
        groups
    }

    static Vec unit(Vec a) {
        double n = norm(a)
        if (n == 0) throw new IllegalArgumentException('Null direction')
        a * (1d / n)
    }

    static boolean parallel(Vec a, Vec b) { abs(abs(dot(unit(a), unit(b))) - 1) < COS }

    static boolean perpendicular(Vec a, Vec b) { abs(dot(unit(a), unit(b))) < COS }

    static boolean same(Vec a, Vec b, double tol = LIN) { a.distance(b) <= tol }

    /** d, or -d, pointing to +Z (else +Y, else +X) */
    static Vec canonical(Vec d) {
        Vec u = unit(d)
        double eps = 1e-12
        boolean flip = u.z < -eps || (abs(u.z) <= eps && (u.y < -eps || (abs(u.y) <= eps && u.x < 0)))
        flip ? -u : u
    }

    /** The point of the line (origin, unit d) closest to p */
    static Vec projected(Vec p, Vec origin, Vec d) {
        origin + d * dot(p - origin, d)
    }

    /** Distance of p to the line (origin, unit d) */
    static double radius(Vec p, Vec origin, Vec d) {
        Vec v = p - origin
        norm(v - d * dot(v, d))
    }

    /** A unit direction normal to d, a principal axis when one is */
    static Vec radial(Vec d) {
        Vec u = unit(d)
        for (Vec a in [Vec.vX, Vec.vY, Vec.vZ]) {
            if (perpendicular(a, u)) return a
        }
        unit(cross(abs(u.x) < 0.9 ? Vec.vX : Vec.vY, u))
    }
}

/**
 * A 3D curve, with what the recognition needs of it: the points of the arc of it between two of its points
 */
@CompileStatic
abstract class Curve {
    /**
     * @param forward The arc runs along the curve, else against it
     * @param n Most points for a curved arc
     * @return Points of the arc from start to end, both included
     */
    abstract List<Vec> sample(Vec start, Vec end, boolean forward, int n)
}

@CompileStatic
final class LineCurve extends Curve {
    final Vec origin
    final Vec direction

    LineCurve(Vec origin, Vec direction) {
        this.origin = origin
        this.direction = Geometry.unit(direction)
    }

    /** Its ends, and its middle, which is not on the circle its ends may be on */
    @Override
    List<Vec> sample(Vec start, Vec end, boolean forward, int n) { [start, (start + end) * 0.5d, end] }
}

/**
 * Circle and ellipse: the curve turns counterclockwise around z of its frame
 */
@CompileStatic
final class ConicCurve extends Curve {
    final Frame frame
    final double r1
    final double r2

    ConicCurve(Frame frame, double r1, double r2) {
        this.frame = frame
        this.r1 = r1
        this.r2 = r2
    }

    boolean isCircle() { Math.abs(r1 - r2) < Geometry.LIN }

    Vec getCenter() { frame.origin }

    Vec getAxis() { frame.z }

    double angle(Vec p) {
        Vec v = p - frame.origin
        atan2(Geometry.dot(v, frame.y) / r2, Geometry.dot(v, frame.x) / r1)
    }

    Vec point(double angle) {
        frame.origin + frame.x * (r1 * cos(angle)) + frame.y * (r2 * sin(angle))
    }

    /**
     * @return The angle swept from start to end, turning counterclockwise when forward: 2 pi for a closed arc
     */
    double sweep(Vec start, Vec end, boolean forward) {
        double s = forward ? angle(end) - angle(start) : angle(start) - angle(end)
        while (s <= 1e-9) s += 2 * PI
        s
    }

    @Override
    List<Vec> sample(Vec start, Vec end, boolean forward, int n) {
        double a0 = angle(start), s = sweep(start, end, forward) * (forward ? 1 : -1)
        int k = Math.max(2, (int) ceil(n * abs(s) / (2 * PI)))
        (0..k).collect { int i -> i == 0 ? start : i == k ? end : point(a0 + s * i / k) }
    }
}

/**
 * A B-spline curve, rational or not, its whole range the arc of its edge
 */
@CompileStatic
final class SplineCurve extends Curve {
    final int degree
    final List<Vec> poles
    final double[] weights
    final double[] knots

    SplineCurve(int degree, List<Vec> poles, double[] weights, double[] knots) {
        this.degree = degree
        this.poles = poles
        this.weights = weights
        this.knots = knots
    }

    /** The same curve, gone the other way */
    SplineCurve reversed() {
        double sum = knots[0] + knots[knots.length - 1]
        new SplineCurve(degree, poles.reverse(), weights ? (weights.toList().reverse() as double[]) : null,
                knots.toList().reverse().collect { Double k -> sum - k } as double[])
    }

    /** The curve of the poles mapped by an affine map */
    SplineCurve mapped(java.util.function.UnaryOperator<Vec> map) {
        new SplineCurve(degree, poles.collect { Vec p -> map.apply(p) }, weights, knots)
    }

    /**
     * Its pieces as Bezier curves of its degree, the poles of each one, by inserting its inner knots until they are
     * degree times there (Boehm); null when it is rational or its ends are not clamped
     */
    List<List<Vec>> getBeziers() {
        if (weights && weights.any { double w -> Math.abs(w - weights[0]) > 1e-12 }) return null
        int p = degree
        List<Double> u = knots.toList()
        int last = u.size() - 1
        for (int i = 1; i <= p; i++) if (u[i] != u[0] || u[last - i] != u[last]) return null
        List<Vec> q = new ArrayList<Vec>(poles)
        for (List<Double> group in Geometry.grouped(knots).drop(1).dropRight(1)) {
            double t = group[0]
            for (int s = group.size(); s < p; s++) {
                int k = u.findLastIndexOf { Double v -> v == t }
                List<Vec> r = []
                for (int i = 0; i <= k - p; i++) r << q[i]
                for (int i = k - p + 1; i <= k - s; i++) {
                    double a = (t - u[i]) / (u[i + p] - u[i])
                    r << q[i - 1] * (1 - a) + q[i] * a
                }
                for (int i = k - s; i < q.size(); i++) r << q[i]
                q = r
                u.add(k + 1, t)
            }
        }
        List<List<Vec>> pieces = []
        for (int j = 0; j + p < q.size(); j += p) pieces << q.subList(j, j + p + 1)
        pieces
    }

    /** The middle of its range */
    Vec getMiddle() { point((knots[degree] + knots[knots.length - degree - 1]) / 2) }

    /** The distinct knots */
    List<Double> getDistinctKnots() { Geometry.grouped(knots).collect { List<Double> g -> g[0] } }

    /** The multiplicities of the distinct knots */
    List<Integer> getMultiplicities() { Geometry.grouped(knots).collect { List<Double> g -> g.size() } }

    /** de Boor's algorithm, on the homogeneous poles */
    Vec point(double t) {
        int p = degree
        int k = p
        while (k < poles.size() - 1 && t >= knots[k + 1]) k++
        double[][] d = new double[p + 1][4]
        for (int j = 0; j <= p; j++) {
            Vec q = poles[j + k - p]
            double w = weights ? weights[j + k - p] : 1d
            d[j] = [q.x * w, q.y * w, q.z * w, w] as double[]
        }
        for (int r = 1; r <= p; r++) {
            for (int j = p; j >= r; j--) {
                double den = knots[j + 1 + k - r] - knots[j + k - p]
                double a = den == 0 ? 0 : (t - knots[j + k - p]) / den
                for (int c = 0; c < 4; c++) d[j][c] = (1 - a) * d[j - 1][c] + a * d[j][c]
            }
        }
        new Vec(d[p][0] / d[p][3], d[p][1] / d[p][3], d[p][2] / d[p][3])
    }

    @Override
    List<Vec> sample(Vec start, Vec end, boolean forward, int n) {
        double t0 = knots[degree], t1 = knots[knots.length - degree - 1]
        int k = Math.max(2, n)
        List<Vec> points = (0..k).collect { int i -> point(t0 + (t1 - t0) * i / k) }
        if (!forward) points = points.reverse()
        points[0] = start
        points[k] = end
        points
    }
}

/** A curve the converter does not read: its arcs are straight */
@CompileStatic
final class OtherCurve extends Curve {
    final String type

    OtherCurve(String type) { this.type = type }

    @Override
    List<Vec> sample(Vec start, Vec end, boolean forward, int n) { [start, end] }
}

/**
 * A surface, its frame giving its axis for the surfaces of revolution. Its normal points out of the material when the
 * face using it has the same sense.
 */
@CompileStatic
abstract class Surface {
    final Frame frame

    protected Surface(Frame frame) { this.frame = frame }

    /** The axis of a surface of revolution, null for the other ones */
    Vec getAxis() { null }

    abstract Vec normal(Vec p)

    /** The point of the surface nearest p, p itself when it is not known */
    Vec projected(Vec p) { p }
}

@CompileStatic
final class PlaneSurface extends Surface {
    PlaneSurface(Frame frame) { super(frame) }

    @Override
    Vec normal(Vec p) { frame.z }

    @Override
    Vec projected(Vec p) { p - frame.z * Geometry.dot(p - frame.origin, frame.z) }

    double height(Vec p) { Geometry.dot(p - frame.origin, frame.z) }
}

/** Cylinder (angle 0), cone (radius at the origin of its frame, its semi-angle in radians) */
@CompileStatic
final class ConeSurface extends Surface {
    final double radius
    final double semiAngle

    ConeSurface(Frame frame, double radius, double semiAngle) {
        super(frame)
        this.radius = radius
        this.semiAngle = semiAngle
    }

    boolean isCylinder() { abs(semiAngle) < 1e-12 }

    @Override
    Vec getAxis() { frame.z }

    @Override
    Vec normal(Vec p) {
        Vec v = p - frame.origin
        Vec r = v - frame.z * Geometry.dot(v, frame.z)
        Vec out = Geometry.norm(r) < 1e-12 ? frame.x : Geometry.unit(r)
        Geometry.unit(out * cos(semiAngle) - frame.z * sin(semiAngle))
    }

    // in the half-plane of p through the axis, the point of the generatrix nearest it
    @Override
    Vec projected(Vec p) {
        Vec v = p - frame.origin
        double h = Geometry.dot(v, frame.z)
        Vec r = v - frame.z * h
        Vec out = Geometry.norm(r) < 1e-12 ? frame.x : Geometry.unit(r)
        double rho = Geometry.norm(r)
        // from (radius, 0) along (sin, cos) of the semi-angle
        double s = (rho - radius) * sin(semiAngle) + h * cos(semiAngle)
        frame.origin + out * (radius + s * sin(semiAngle)) + frame.z * (s * cos(semiAngle))
    }
}

@CompileStatic
final class SphereSurface extends Surface {
    final double radius

    SphereSurface(Frame frame, double radius) {
        super(frame)
        this.radius = radius
    }

    @Override
    Vec getAxis() { frame.z }

    @Override
    Vec normal(Vec p) { Geometry.unit(p - frame.origin) }

    @Override
    Vec projected(Vec p) { frame.origin + Geometry.unit(p - frame.origin) * radius }
}

@CompileStatic
final class TorusSurface extends Surface {
    final double major
    final double minor

    TorusSurface(Frame frame, double major, double minor) {
        super(frame)
        this.major = major
        this.minor = minor
    }

    @Override
    Vec getAxis() { frame.z }

    /** The center of the minor circle closest to p */
    Vec tubeCenter(Vec p) {
        Vec v = p - frame.origin
        Vec r = v - frame.z * Geometry.dot(v, frame.z)
        frame.origin + Geometry.unit(r) * major
    }

    @Override
    Vec normal(Vec p) { Geometry.unit(p - tubeCenter(p)) }

    @Override
    Vec projected(Vec p) { tubeCenter(p) + Geometry.unit(p - tubeCenter(p)) * minor }
}

/**
 * A curve turned around an axis, the z of its frame: its normal is not known, the meridians of its faces are found
 * from their points
 */
@CompileStatic
final class RevolvedSurface extends Surface {
    final Curve generatrix

    RevolvedSurface(Frame axis, Curve generatrix) {
        super(axis)
        this.generatrix = generatrix
    }

    @Override
    Vec getAxis() { frame.z }

    @Override
    Vec normal(Vec p) { null }
}

/**
 * A B-spline surface: its poles by rows along u, the weights of its poles when it is rational, its knots repeated as
 * many times as their multiplicities
 */
@CompileStatic
final class SplineSurface extends Surface {
    final int uDegree
    final int vDegree
    final List<List<Vec>> poles
    final List<List<Double>> weights
    final double[] uKnots
    final double[] vKnots

    SplineSurface(int uDegree, int vDegree, List<List<Vec>> poles, List<List<Double>> weights, double[] uKnots, double[] vKnots) {
        super(Frame.xy())
        this.uDegree = uDegree
        this.vDegree = vDegree
        this.poles = poles
        this.weights = weights
        this.uKnots = uKnots
        this.vKnots = vKnots
    }

    @Override
    Vec getAxis() { null }

    @Override
    Vec normal(Vec p) { null }
}

/** A surface swept by a curve along a direction (a SURFACE_OF_LINEAR_EXTRUSION) */
@CompileStatic
final class ExtrusionSurface extends Surface {
    final Curve curve
    final Vec direction

    ExtrusionSurface(Curve curve, Vec direction) {
        super(Frame.xy())
        this.curve = curve
        this.direction = Geometry.unit(direction)
    }

    @Override
    Vec normal(Vec p) { null }

    /**
     * The surface as a B-spline surface, along its curve in u and its direction in v, from below to above the points
     * (those of its face): the same surface, its normal the same; null when its curve is not a B-spline
     */
    SplineSurface spline(List<Vec> points) {
        if (!(curve instanceof SplineCurve)) return null
        SplineCurve c = (SplineCurve) curve
        List<Double> heights = (points + c.poles).collect { Vec p -> Geometry.dot(p, direction) }
        List<Double> base = c.poles.collect { Vec p -> Geometry.dot(p, direction) }
        double low = heights.min() - base.max() - 1, high = heights.max() - base.min() + 1
        List<List<Vec>> poles = c.poles.collect { Vec p -> [p + direction * low, p + direction * high] as List<Vec> }
        List<List<Double>> weights = c.weights ? c.weights.collect { double w -> [w, w] as List<Double> } : null
        new SplineSurface(c.degree, 1, poles, weights, c.knots, [0d, 0d, 1d, 1d] as double[])
    }
}

/** A surface the converter does not recognize: offset... */
@CompileStatic
final class OtherSurface extends Surface {
    final String type

    OtherSurface(String type) {
        super(Frame.xy())
        this.type = type
    }

    @Override
    Vec normal(Vec p) { null }
}
